package com.t200b.jarvis;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Eyevue / T200B glasses Wi-Fi channel: joins the glasses access point with
 * WifiNetworkSpecifier (password 12345678), reads /app/getfilelist and downloads files.
 * A Session can be kept open (for the auto-timer mode) and is closed when done.
 */
public final class GlassesWifi {
    private static final String TAG = "T200Jarvis";
    public static final String PASSWORD = "12345678";
    public static final int KIND_PHOTO = 0;
    public static final int KIND_VIDEO = 1;
    public static final int KIND_ANY = 2;

    public interface Progress {
        void onProgress(String message);
    }

    public static final class RemoteFile {
        public String name;
        public long size;
        public long timecode;
        public boolean video;
    }

    public static final class Result {
        public File file;
        public String remoteName;
        public boolean video;
        public long timecode;
        public long size;
    }

    private GlassesWifi() {
    }

    public static boolean isVpnActive(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasWifiPermission(Context ctx) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            return ctx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED;
        }
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isVideoName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".avi") || n.endsWith(".mkv")
                || n.endsWith(".3gp") || n.endsWith(".m4v") || n.endsWith(".webm");
    }

    private static boolean isPhotoName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png");
    }

    private static long parseTimecode(String s) {
        if (s == null) return 0;
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') digits.append(c);
        }
        if (digits.length() == 0) return 0;
        try {
            return Long.parseLong(digits.toString());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Extracts a YYYYMMDDHHMMSS stamp from a capture file name (e.g. EVENT/20261222202124738.jpg). */
    private static long filenameTimecode(String name) {
        if (name == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(20\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})(\\d{2})")
                .matcher(name);
        if (m.find()) {
            try {
                return Long.parseLong(m.group(0));
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    /** Normalises a stamp to YYYYMMDDHHMMSS and rejects implausible values (1970/2098 clock glitches). */
    private static long plausibleTimecode(long tc) {
        if (tc <= 0) return 0;
        while (tc > 99_999_999_999_999L) tc /= 10;
        long year = tc / 10_000_000_000L;
        return (year >= 2020 && year <= 2035) ? tc : 0;
    }

    private static String encodePath(String name) {
        StringBuilder sb = new StringBuilder();
        for (String part : name.split("/")) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            try {
                sb.append(URLEncoder.encode(part, "UTF-8").replace("+", "%20"));
            } catch (Throwable t) {
                sb.append(part);
            }
        }
        return sb.toString();
    }

    /** Selects the best matching file from a manifest. */
    public static RemoteFile chooseFile(List<RemoteFile> files, int kind, long minTimecode, boolean allowOld) {
        List<RemoteFile> matchingKind = new ArrayList<>();
        for (RemoteFile f : files) {
            if (f.name == null || f.name.isEmpty()) continue;
            if (kind == KIND_PHOTO && f.video) continue;
            if (kind == KIND_VIDEO && !f.video) continue;
            if (kind == KIND_PHOTO && !isPhotoName(f.name)) continue;
            if (kind == KIND_VIDEO && !isVideoName(f.name)) continue;
            matchingKind.add(f);
        }
        Collections.sort(matchingKind, (a, b) -> {
            int c = Long.compare(b.timecode, a.timecode);
            return c != 0 ? c : b.name.compareTo(a.name);
        });
        if (matchingKind.isEmpty()) return null;
        if (minTimecode <= 0) return matchingKind.get(0);
        for (RemoteFile f : matchingKind) {
            if (f.timecode >= minTimecode) return f;
        }
        if (allowOld) return matchingKind.get(0);
        return null;
    }

    // ---------------- persistent Wi-Fi session ----------------

    public static final class Session {
        private final Context app;
        private final ConnectivityManager cm;
        private final Network network;
        private final ConnectivityManager.NetworkCallback callback;
        private volatile boolean alive = true;
        private boolean boundNow = false;
        private String baseIp = null;
        private String lastError = null;

        private Session(Context app, ConnectivityManager cm, Network network,
                        ConnectivityManager.NetworkCallback callback) {
            this.app = app;
            this.cm = cm;
            this.network = network;
            this.callback = callback;
        }

        public boolean isAlive() {
            return alive;
        }

        public String getLastError() {
            return lastError;
        }

        private boolean bind() {
            if (boundNow) return true;
            try {
                boolean ok = cm.bindProcessToNetwork(network);
                boundNow = ok;
                Log.i(TAG, "wifi: bindProcessToNetwork=" + ok);
            } catch (Throwable t) {
                Log.w(TAG, "wifi: bindProcessToNetwork error: " + t.getMessage());
                boundNow = false;
            }
            return boundNow;
        }

        private void unbind() {
            if (boundNow) {
                try {
                    cm.bindProcessToNetwork(null);
                } catch (Throwable ignored) {
                }
                boundNow = false;
            }
        }

        private HttpURLConnection openConn(String url, int connectTimeout, int readTimeout) throws Exception {
            HttpURLConnection conn;
            if (boundNow) {
                conn = (HttpURLConnection) new URL(url).openConnection();
            } else {
                // Fallback when a VPN refuses bindProcessToNetwork: per-socket binding.
                conn = (HttpURLConnection) network.openConnection(new URL(url));
            }
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeout);
            conn.setReadTimeout(readTimeout);
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "close");
            conn.setRequestProperty("User-Agent", "JarvisT200B/1.0");
            return conn;
        }

        private String httpGetText(String url, int ct, int rt) throws Exception {
            HttpURLConnection conn = openConn(url, ct, rt);
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream stream = in) {
                    byte[] data = new byte[8192];
                    int n;
                    while ((n = stream.read(data)) > 0 && buf.size() < 1_000_000) {
                        buf.write(data, 0, n);
                    }
                }
            }
            String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code + " " + url + " " + text.substring(0, Math.min(120, text.length())));
            }
            return text;
        }

        public List<RemoteFile> list(Progress progress) throws Exception {
            if (!alive) throw new Exception("Wi‑Fi сессия очков закрыта");
            List<String> bases = new ArrayList<>();
            if (baseIp != null) bases.add(baseIp);
            else {
                bases.add("192.168.169.1");
                bases.add("192.168.49.207");
            }
            Exception last = null;
            bind();
            try {
                if (progress != null) progress.onProgress("Читаю список файлов на очках…");
                for (String base : bases) {
                    try {
                        String url = "http://" + base + "/app/getfilelist";
                        String body = httpGetText(url, 4500, 12000);
                        baseIp = base;
                        List<RemoteFile> files = parseManifest(body);
                        Log.i(TAG, "wifi: file list from " + url + " files=" + files.size());
                        return files;
                    } catch (Exception e) {
                        last = e;
                        Log.w(TAG, "wifi: list via " + base + " failed: " + e.getMessage());
                    }
                }
            } finally {
                unbind();
            }
            String msg = last == null ? "нет ответа" : last.getMessage();
            if (isVpnActive(app)) {
                msg = "VPN блокирует Wi‑Fi очков (" + msg + "). Выключите VPN для чёткого фото.";
            }
            throw new Exception("Не удалось получить список файлов с очков: " + msg);
        }

        public File download(RemoteFile rf, File destDir, Progress progress) throws Exception {
            if (!alive) throw new Exception("Wi‑Fi сессия очков закрыта");
            if (baseIp == null) throw new Exception("Неизвестен адрес очков");
            //noinspection ResultOfMethodCallIgnored
            destDir.mkdirs();
            String safe = rf.name.replace('/', '_').replace('\\', '_');
            File out = new File(destDir, safe);
            String url = "http://" + baseIp + "/" + encodePath(rf.name);
            if (progress != null) {
                progress.onProgress("Скачиваю " + safe + (rf.size > 0 ? " (" + rf.size + " Б)" : "") + "…");
            }
            bind();
            try {
                downloadToFile(url, out, rf.size, progress);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                if (isVpnActive(app)) {
                    throw new Exception("VPN блокирует Wi‑Fi очков (" + msg + "). Выключите VPN для чёткого фото.");
                }
                throw e;
            } finally {
                unbind();
            }
            return out;
        }

        private void downloadToFile(String url, File outFile, long expectedSize, Progress progress) throws Exception {
            HttpURLConnection conn = openConn(url, 6000, 120000);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = "";
                InputStream es = conn.getErrorStream();
                if (es != null) {
                    try (InputStream in = es) {
                        byte[] b = new byte[512];
                        int n = in.read(b);
                        if (n > 0) err = new String(b, 0, n, StandardCharsets.UTF_8);
                    }
                }
                throw new Exception("HTTP " + code + " при скачивании " + url + " " + err);
            }
            long total = conn.getContentLengthLong();
            if (total <= 0) total = expectedSize;
            File tmp = new File(outFile.getAbsolutePath() + ".part");
            long done = 0;
            long lastReport = 0;
            long startAt = System.currentTimeMillis();
            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[131072];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    done += n;
                    if (done > 350L * 1024 * 1024) {
                        throw new Exception("Файл слишком большой (>350 МБ)");
                    }
                    long now = System.currentTimeMillis();
                    if (progress != null && now - lastReport > 900) {
                        lastReport = now;
                        if (total > 0) {
                            int pct = (int) Math.min(100, done * 100 / total);
                            progress.onProgress("Скачиваю файл… " + pct + "% (" + MediaUtils.formatSize(done) + ")");
                        } else {
                            progress.onProgress("Скачиваю файл… " + MediaUtils.formatSize(done));
                        }
                    }
                }
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw e;
            }
            if (done == 0) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new Exception("Пустой файл с очков");
            }
            //noinspection ResultOfMethodCallIgnored
            if (outFile.exists()) outFile.delete();
            if (!tmp.renameTo(outFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new Exception("Не удалось сохранить файл " + outFile.getName());
            }
            long dt = Math.max(1, System.currentTimeMillis() - startAt);
            Log.i(TAG, "wifi: saved " + outFile.getName() + " " + done + "B in " + dt + "ms");
        }

        public void close() {
            alive = false;
            unbind();
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "wifi: session closed");
        }
    }

    public static Session openSession(Context context, String ssid, Progress progress) throws Exception {
        return openSession(context, ssid, progress, 45000, 50000);
    }

    public static Session openSession(Context context, String ssid, Progress progress,
                                      int requestTimeoutMs, int latchTimeoutMs) throws Exception {
        Context app = context.getApplicationContext();
        if (!hasWifiPermission(app)) {
            throw new Exception("Нет разрешения Nearby Wi‑Fi / Геолокация (выдайте в приложении)");
        }
        if (ssid == null || ssid.trim().isEmpty()) {
            throw new Exception("Не известен SSID Wi‑Fi очков");
        }
        String cleanSsid = ssid.trim();
        Log.i(TAG, "wifi: requestNetwork ssid='" + cleanSsid + "'");
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) throw new Exception("ConnectivityManager недоступен");
        WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
                .setSsid(cleanSsid)
                .setWpa2Passphrase(PASSWORD)
                .build();
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Network> networkRef = new AtomicReference<>();
        final AtomicReference<String> unavailable = new AtomicReference<>();
        final AtomicReference<Session> sessionRef = new AtomicReference<>();
        final ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                networkRef.set(network);
                latch.countDown();
            }

            @Override
            public void onUnavailable() {
                unavailable.set("unavailable");
                latch.countDown();
            }

            @Override
            public void onLost(Network network) {
                Log.i(TAG, "wifi: network lost " + network);
                Session s = sessionRef.get();
                if (s != null) s.alive = false;
            }
        };
        if (progress != null) progress.onProgress("Подключаюсь к Wi‑Fi очков…");
        try {
            cm.requestNetwork(request, cb, requestTimeoutMs);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            if (isVpnActive(app)) msg = msg + " (VPN активен — выключите VPN)";
            throw new Exception("Не удалось запросить Wi‑Fi очков: " + msg);
        }
        boolean ok = latch.await(latchTimeoutMs, TimeUnit.MILLISECONDS);
        Network network = networkRef.get();
        if (!ok || network == null) {
            try {
                cm.unregisterNetworkCallback(cb);
            } catch (Throwable ignored) {
            }
            String msg = "Wi‑Fi очков не подключился (" + (unavailable.get() == null ? "таймаут" : "недоступен") + ")";
            if (isVpnActive(app)) msg = msg + ". VPN активен — выключите VPN (Happ) для чёткого фото.";
            throw new Exception(msg);
        }
        Log.i(TAG, "wifi: network available " + network + " vpnActive=" + isVpnActive(app));
        Session s = new Session(app, cm, network, cb);
        sessionRef.set(s);
        return s;
    }

    /** One-shot fetch: opens a Wi-Fi session, picks a file and downloads it, then closes. */
    public static Result fetch(Context context, String ssid, int kind, long minTimecode, boolean allowOld,
                               File destDir, Progress progress) throws Exception {
        Session session = openSession(context, ssid, progress);
        try {
            List<RemoteFile> files = session.list(progress);
            for (RemoteFile rf : files) {
                Log.i(TAG, "wifi: file " + rf.name + " size=" + rf.size + " tc=" + rf.timecode + " video=" + rf.video);
            }
            RemoteFile chosen = chooseFile(files, kind, minTimecode, allowOld);
            if (chosen == null) {
                Log.i(TAG, "wifi: no suitable file kind=" + kind + " min=" + minTimecode);
                return null;
            }
            Log.i(TAG, "wifi: chosen " + chosen.name + " tc=" + chosen.timecode);
            File out = session.download(chosen, destDir, progress);
            Result res = new Result();
            res.file = out;
            res.remoteName = chosen.name;
            res.video = chosen.video;
            res.timecode = chosen.timecode;
            res.size = out.length();
            return res;
        } finally {
            session.close();
        }
    }

    private static List<RemoteFile> parseManifest(String body) throws Exception {
        List<RemoteFile> out = new ArrayList<>();
        JSONObject root = new JSONObject(body);
        JSONArray info = root.optJSONArray("info");
        if (info == null) return out;
        for (int i = 0; i < info.length(); i++) {
            JSONObject group = info.optJSONObject(i);
            if (group == null) continue;
            JSONArray files = group.optJSONArray("files");
            if (files == null) continue;
            for (int j = 0; j < files.length(); j++) {
                JSONObject file = files.optJSONObject(j);
                if (file == null) continue;
                RemoteFile rf = new RemoteFile();
                rf.name = file.optString("name", "").trim();
                rf.size = file.optLong("size", -1L);
                long fromName = filenameTimecode(rf.name);
                long fromManifest = plausibleTimecode(parseTimecode(file.optString("createtimestr", "")));
                // The file name is written by the camera at capture time and is more reliable than
                // the manifest timestamp, which sometimes jumps to 1970/2098 after a clock reset.
                rf.timecode = fromName > 0 ? fromName : fromManifest;
                if (rf.timecode == 0) rf.timecode = plausibleTimecode(parseTimecode(rf.name));
                rf.video = isVideoName(rf.name);
                if (!rf.name.isEmpty()) out.add(rf);
            }
        }
        return out;
    }
}

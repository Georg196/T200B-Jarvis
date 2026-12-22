package com.t200b.jarvis;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Background Jarvis service: keeps the BLE link to the T200B glasses, captures photos/videos
 * (BLE + glasses Wi-Fi), asks the vision model and speaks the answer through TTS.
 */
public final class JarvisService extends Service {
    public static final String TAG = "T200Jarvis";

    public static final String ACTION_PHOTO_WHAT = "com.t200b.jarvis.action.PHOTO_WHAT";
    public static final String ACTION_PHOTO_ANSWER = "com.t200b.jarvis.action.PHOTO_ANSWER";
    public static final String ACTION_PHOTO_ASK = "com.t200b.jarvis.action.PHOTO_ASK";
    public static final String ACTION_PHOTO_DOC = "com.t200b.jarvis.action.PHOTO_DOC";
    public static final String ACTION_TALK_START = "com.t200b.jarvis.action.TALK_START";
    public static final String ACTION_TALK_STOP = "com.t200b.jarvis.action.TALK_STOP";
    public static final String ACTION_AUTO_START = "com.t200b.jarvis.action.AUTO_START";
    public static final String ACTION_AUTO_STOP = "com.t200b.jarvis.action.AUTO_STOP";
    public static final String ACTION_VIDEO_START_WHAT = "com.t200b.jarvis.action.VIDEO_START_WHAT";
    public static final String ACTION_VIDEO_START_ANSWER = "com.t200b.jarvis.action.VIDEO_START_ANSWER";
    public static final String ACTION_VIDEO_STOP = "com.t200b.jarvis.action.VIDEO_STOP";
    public static final String ACTION_IMPORT_WHAT = "com.t200b.jarvis.action.IMPORT_WHAT";
    public static final String ACTION_IMPORT_ANSWER = "com.t200b.jarvis.action.IMPORT_ANSWER";
    public static final String ACTION_ASK_LAST = "com.t200b.jarvis.action.ASK_LAST";
    public static final String ACTION_RECONNECT = "com.t200b.jarvis.action.RECONNECT";
    public static final String ACTION_UPDATE_BUBBLE = "com.t200b.jarvis.action.UPDATE_BUBBLE";
    public static final String ACTION_SPEAK_LAST = "com.t200b.jarvis.action.SPEAK_LAST";
    public static final String ACTION_STOP = "com.t200b.jarvis.action.STOP";

    private static final String CH_STATUS = "jarvis_status";
    private static final String CH_ANSWER = "jarvis_answers";
    private static final int NOTIF_ONGOING = 1001;
    private static final int NOTIF_ANSWER = 1002;
    private static final Object HISTORY_LOCK = new Object();

    private static volatile JarvisService instance;

    public static JarvisService get() {
        return instance;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private Prefs prefs;
    private GlassesBle ble;
    private TtsSpeaker tts;
    private BubbleOverlay bubble;
    private boolean destroyed = false;

    private volatile boolean busy = false;
    private volatile boolean recording = false;
    private volatile boolean autoRunning = false;
    private volatile boolean cycleAuto = false;
    private volatile boolean testsRun = false;
    private int savedMediaVolume = -1;
    private int autoIntervalSec = 15;
    private String autoMode = "what";
    private String autoQuestion = "";
    private GlassesWifi.Session autoSession;
    private String lastAutoAnswer = "";
    private PowerManager.WakeLock wakeLock;
    private int autoErrors = 0;
    private final Runnable autoTick = new Runnable() {
        @Override
        public void run() {
            if (!autoRunning) {
                return;
            }
            if (busy || recording || talking) {
                main.postDelayed(this, 800);
                return;
            }
            runAutoCycle();
        }
    };
    private volatile boolean talking = false;
    private TalkRecorder talkRecorder;
    private File talkFile;
    private long talkStartMs = 0L;
    private String videoMode = "what";
    private String videoQuestion = "";
    private long videoStartMs = 0L;
    private long lastNotificationAt = 0L;

    private final Object photoLock = new Object();
    private CountDownLatch photoLatch;
    private byte[] photoPreview;
    private String photoInfo = "";

    private final Object ssidLock = new Object();
    private String lastSsid;
    private volatile String cachedSsid = "";

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            try {
                if (!ble.isConnected() && !ble.isConnecting()) {
                    ble.connect();
                }
            } catch (Throwable t) {
                Log.w(TAG, "reconnect: " + t.getMessage());
            }
            main.postDelayed(this, 4500);
        }
    };

    private final Runnable autoStopRunnable = () -> {
        if (recording) {
            Log.i(TAG, "video: auto stop after 60s");
            requestVideoStop();
        }
    };

    private final GlassesBle.Listener bleListener = new GlassesBle.Listener() {
        @Override
        public void onBleState(boolean connected, boolean connecting, String detail) {
            AppState.bleConnected = connected;
            AppState.bleConnecting = connecting;
            AppState.bleDetail = detail == null ? "" : detail;
            Log.i(TAG, "state: ble connected=" + connected + " connecting=" + connecting + " detail=" + detail);
            if (connected) {
                if (!AppState.busy) {
                    AppState.status = "Очки на связи";
                }
                ble.sendSetTime();
                ble.queryBattery();
            } else if (!connecting && !AppState.busy) {
                AppState.status = (detail == null || detail.isEmpty()) ? "Поиск очков…" : detail;
            }
            AppState.notifyChanged();
            updateNotification();
        }

        @Override
        public void onNotification(int commandId, byte[] payload) {
            if (commandId == 0x25) {
                String ssid = new String(payload, StandardCharsets.UTF_8).replace("\u0000", "").trim();
                if (!ssid.isEmpty()) {
                    synchronized (ssidLock) {
                        lastSsid = ssid;
                        ssidLock.notifyAll();
                    }
                    cachedSsid = ssid;
                    Log.i(TAG, "state: got glasses SSID '" + ssid + "'");
                    try {
                        Prefs p = Prefs.load(JarvisService.this);
                        if (!ssid.equals(p.lastSsid)) {
                            p.lastSsid = ssid;
                            p.save(JarvisService.this);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        @Override
        public void onPhotoPreview(byte[] jpeg, String info) {
            synchronized (photoLock) {
                photoPreview = jpeg;
                photoInfo = info == null ? "" : info;
                if (photoLatch != null) {
                    photoLatch.countDown();
                }
            }
            Log.i(TAG, "state: BLE photo preview " + (jpeg == null ? "null" : jpeg.length + "B") + " " + info);
        }

        @Override
        public void onBattery(int percent, boolean charging) {
            AppState.battery = percent;
            AppState.charging = charging;
            AppState.notifyChanged();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Log.i(TAG, "service: onCreate");
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "jarvis-worker");
            t.setDaemon(true);
            return t;
        });
        prefs = Prefs.load(this);
        cachedSsid = prefs.lastSsid == null ? "" : prefs.lastSsid.trim();
        PddDb.load(this);
        try {
            File ext = new File(getExternalFilesDir(null), "custom_tests.json");
            if (ext.exists()) {
                String raw = readTextFile(ext);
                int n = PddDb.importCustom(this, raw);
                Log.i(TAG, "pdd: auto-imported custom tests from external file: " + n);
                //noinspection ResultOfMethodCallIgnored
                ext.delete();
            }
        } catch (Throwable t) {
            Log.w(TAG, "pdd: custom import failed: " + t.getMessage());
        }
        if (!cachedSsid.isEmpty()) {
            Log.i(TAG, "service: cached glasses SSID='" + cachedSsid + "'");
        }
        createChannels();
        tts = new TtsSpeaker(this, speaking -> {
            AppState.speaking = speaking;
            AppState.notifyChanged();
        });
        bubble = new BubbleOverlay(this);
        ble = new GlassesBle(this, bleListener);
        AppState.serviceRunning = true;
        AppState.status = "Запуск…";
        AppState.bleConnected = false;
        AppState.bleConnecting = false;
        AppState.busy = false;
        AppState.recording = false;
        startForegroundCompat();
        logAudioDevices();
        main.postDelayed(reconnectRunnable, 400);
        updateBubble();
        AppState.notifyChanged();
    }

    private void startForegroundCompat() {
        Notification n = buildOngoingNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ONGOING, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "service: startForeground type failed: " + t.getMessage());
            try {
                startForeground(NOTIF_ONGOING, n);
            } catch (Throwable t2) {
                Log.e(TAG, "service: startForeground failed", t2);
            }
        }
    }

    private void createChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel status = new NotificationChannel(CH_STATUS, "Джарвис: состояние", NotificationManager.IMPORTANCE_LOW);
        status.setShowBadge(false);
        status.setSound(null, null);
        nm.createNotificationChannel(status);
        NotificationChannel answers = new NotificationChannel(CH_ANSWER, "Джарвис: ответы", NotificationManager.IMPORTANCE_HIGH);
        answers.setSound(null, null);
        answers.enableVibration(false);
        answers.setShowBadge(true);
        nm.createNotificationChannel(answers);
    }

    private void logAudioDevices() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            StringBuilder sb = new StringBuilder();
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (d.isSink()) {
                    sb.append(d.getType()).append(":").append(d.getProductName()).append(" ");
                }
            }
            Log.i(TAG, "audio outputs: " + sb);
        } catch (Throwable ignored) {
        }
    }

    private static String readTextFile(File f) throws Exception {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        String question = intent == null ? null : intent.getStringExtra("question");
        Log.i(TAG, "service: onStartCommand action=" + action + " question=" + question);
        try {
            handleAction(intent, action, question);
        } catch (Throwable t) {
            Log.e(TAG, "service: onStartCommand error", t);
        }
        return START_STICKY;
    }

    private void handleAction(Intent intent, String action, String question) {
        if (action == null) {
            return;
        }
        switch (action) {
            case ACTION_PHOTO_WHAT:
                requestPhoto("what", null);
                break;
            case ACTION_PHOTO_ANSWER:
                requestPhoto("answer", null);
                break;
            case ACTION_PHOTO_ASK: {
                String q = question == null ? "" : question.trim();
                requestPhoto(q.isEmpty() ? "what" : "custom", q);
                break;
            }
            case ACTION_PHOTO_DOC:
                requestPhoto("document", null);
                break;
            case ACTION_TALK_START:
                requestTalkStart();
                break;
            case ACTION_TALK_STOP:
                requestTalkStop();
                break;
            case ACTION_AUTO_START: {
                int interval = intent == null ? -1 : intent.getIntExtra("interval", -1);
                String mode = intent == null ? null : intent.getStringExtra("mode");
                String q = intent == null ? null : intent.getStringExtra("question");
                boolean tests = intent != null && intent.getBooleanExtra("tests", false);
                requestAutoStart(interval, mode, q == null ? question : q, tests);
                break;
            }
            case ACTION_AUTO_STOP:
                requestAutoStop();
                break;
            case ACTION_VIDEO_START_WHAT:
                requestVideoStart("what", null);
                break;
            case ACTION_VIDEO_START_ANSWER:
                requestVideoStart("answer", null);
                break;
            case ACTION_VIDEO_STOP:
                requestVideoStop();
                break;
            case ACTION_IMPORT_WHAT:
                requestImport("what");
                break;
            case ACTION_IMPORT_ANSWER:
                requestImport("answer");
                break;
            case ACTION_ASK_LAST:
                requestAskLast(question);
                break;
            case ACTION_RECONNECT:
                ble.disconnect();
                main.removeCallbacks(reconnectRunnable);
                main.postDelayed(reconnectRunnable, 400);
                break;
            case ACTION_UPDATE_BUBBLE:
                updateBubble();
                break;
            case ACTION_SPEAK_LAST:
                if (AppState.lastAnswer != null && !AppState.lastAnswer.trim().isEmpty()) {
                    main.post(() -> speakWithVolume(AppState.lastAnswer));
                }
                break;
            case ACTION_STOP:
                stopSelf();
                break;
            default:
                Log.w(TAG, "service: unknown action " + action);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        autoRunning = false;
        AppState.autoRunning = false;
        Log.i(TAG, "service: onDestroy");
        main.removeCallbacksAndMessages(null);
        try {
            closeAutoSession();
        } catch (Throwable ignored) {
        }
        testsRun = false;
        releaseWakeLock();
        try {
            worker.shutdownNow();
        } catch (Throwable ignored) {
        }
        try {
            if (talkRecorder != null) {
                talkRecorder.stop();
            }
        } catch (Throwable ignored) {
        }
        try {
            ble.disconnect();
        } catch (Throwable ignored) {
        }
        try {
            tts.shutdown();
        } catch (Throwable ignored) {
        }
        try {
            bubble.hide();
        } catch (Throwable ignored) {
        }
        AppState.serviceRunning = false;
        AppState.bleConnected = false;
        AppState.bleConnecting = false;
        AppState.recording = false;
        AppState.talking = false;
        AppState.autoRunning = false;
        AppState.testsRunning = false;
        AppState.busy = false;
        AppState.status = "Сервис остановлен";
        AppState.notifyChanged();
        instance = null;
        super.onDestroy();
    }

    // ---------------- requests ----------------

    private void requestPhoto(final String mode, final String question) {
        if (recording) {
            setStatus("Сначала остановите запись видео");
            return;
        }
        if (talking) {
            setStatus("Сначала остановите запись разговора");
            return;
        }
        if (autoRunning) {
            setStatus("Сначала остановите авто-режим");
            return;
        }
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        busy = true;
        AppState.busy = true;
        AppState.lastError = "";
        AppState.notifyChanged();
        acquireWakeLock("photo");
        Log.i(TAG, "task: PHOTO mode=" + mode + " question=" + question);
        worker.execute(() -> {
            try {
                doPhoto(mode, question);
            } catch (Throwable t) {
                fail("Фото", t);
            } finally {
                busy = false;
                AppState.busy = false;
                AppState.notifyChanged();
                if (!autoRunning) {
                    releaseWakeLock();
                }
                main.post(this::updateNotification);
            }
        });
    }

    private void requestVideoStart(final String mode, final String question) {
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        if (recording) {
            setStatus("Запись уже идёт");
            return;
        }
        if (talking) {
            setStatus("Сначала остановите запись разговора");
            return;
        }
        if (autoRunning) {
            setStatus("Сначала остановите авто-режим");
            return;
        }
        prefs = Prefs.load(this);
        if (!AppState.bleConnected) {
            setStatus("Очки T200 не подключены — не могу начать запись");
            return;
        }
        videoMode = mode == null ? "what" : mode;
        videoQuestion = question == null ? "" : question.trim();
        videoStartMs = System.currentTimeMillis();
        recording = true;
        AppState.recording = true;
        acquireWakeLock("video");
        ble.startVideo();
        setStatus("Идёт запись видео… нажмите «Стоп»");
        main.removeCallbacks(autoStopRunnable);
        main.postDelayed(autoStopRunnable, 60000);
        updateBubble();
        updateNotification();
        AppState.notifyChanged();
    }

    private void requestVideoStop() {
        if (!recording) {
            return;
        }
        recording = false;
        AppState.recording = false;
        main.removeCallbacks(autoStopRunnable);
        updateBubble();
        updateNotification();
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        acquireWakeLock("video-stop");
        busy = true;
        AppState.busy = true;
        AppState.notifyChanged();
        Log.i(TAG, "task: VIDEO STOP mode=" + videoMode + " startedAt=" + videoStartMs);
        worker.execute(() -> {
            try {
                doVideoStop();
            } catch (Throwable t) {
                fail("Видео", t);
            } finally {
                busy = false;
                AppState.busy = false;
                AppState.notifyChanged();
                if (!autoRunning) {
                    releaseWakeLock();
                }
                main.post(this::updateNotification);
            }
        });
    }

    private void requestImport(final String mode) {
        if (recording) {
            setStatus("Сначала остановите запись видео");
            return;
        }
        if (talking) {
            setStatus("Сначала остановите запись разговора");
            return;
        }
        if (autoRunning) {
            setStatus("Сначала остановите авто-режим");
            return;
        }
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        busy = true;
        AppState.busy = true;
        AppState.lastError = "";
        AppState.notifyChanged();
        Log.i(TAG, "task: IMPORT mode=" + mode);
        worker.execute(() -> {
            try {
                doImport(mode);
            } catch (Throwable t) {
                fail("Импорт", t);
            } finally {
                busy = false;
                AppState.busy = false;
                AppState.notifyChanged();
                main.post(this::updateNotification);
            }
        });
    }

    private void requestAskLast(final String question) {
        if (talking) {
            setStatus("Сначала остановите запись разговора");
            return;
        }
        if (autoRunning) {
            setStatus("Сначала остановите авто-режим");
            return;
        }
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        busy = true;
        AppState.busy = true;
        AppState.notifyChanged();
        Log.i(TAG, "task: ASK_LAST question=" + question);
        worker.execute(() -> {
            try {
                List<File> imgs = new ArrayList<>();
                List<String> paths;
                synchronized (AppState.class) {
                    paths = new ArrayList<>(AppState.lastImagePaths);
                }
                for (String p : paths) {
                    File f = new File(p);
                    if (f.exists()) {
                        imgs.add(f);
                    }
                }
                if (imgs.isEmpty()) {
                    throw new Exception("Сначала сделайте снимок или видео");
                }
                String q = question == null ? "" : question.trim();
                String mode = q.isEmpty() ? (AppState.lastMode == null || AppState.lastMode.isEmpty() ? "what" : AppState.lastMode) : "custom";
                boolean isVideo = AppState.lastMediaPath != null && AppState.lastMediaPath.toLowerCase(Locale.ROOT).matches(".*\\.(mp4|mov|avi|mkv|3gp|webm)$");
                processMedia(imgs, mode, q, AppState.lastSource == null ? "" : AppState.lastSource,
                        AppState.lastMediaPath, isVideo);
            } catch (Throwable t) {
                fail("Вопрос", t);
            } finally {
                busy = false;
                AppState.busy = false;
                AppState.notifyChanged();
                main.post(this::updateNotification);
            }
        });
    }

    private void requestTalkStart() {
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        if (recording) {
            setStatus("Сначала остановите запись видео");
            return;
        }
        if (autoRunning) {
            setStatus("Сначала остановите авто-режим");
            return;
        }
        if (talking) {
            setStatus("Запись разговора уже идёт");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus("Нужно разрешение на микрофон (RECORD_AUDIO)");
            return;
        }
        try {
            File dir = new File(getFilesDir(), "talk");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            talkStartMs = System.currentTimeMillis();
            talkFile = new File(dir, "talk_" + talkStartMs + ".wav");
            talkRecorder = new TalkRecorder(this, talkFile, () -> main.post(this::requestTalkStop));
            talking = true;
            AppState.talking = true;
            acquireWakeLock("talk");
            main.post(() -> tts.stop());
            talkRecorder.start();
            setStatus("Идёт запись разговора… нажмите «Стоп» (до " + TalkRecorder.MAX_SECONDS + " сек)");
            updateBubble();
            updateNotification();
            AppState.notifyChanged();
            Log.i(TAG, "task: TALK START file=" + talkFile);
        } catch (Throwable t) {
            talking = false;
            AppState.talking = false;
            fail("Разговор", t);
        }
    }

    private void requestTalkStop() {
        if (!talking || talkRecorder == null) {
            return;
        }
        talking = false;
        AppState.talking = false;
        final TalkRecorder rec = talkRecorder;
        final File wav = talkFile;
        updateBubble();
        updateNotification();
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        busy = true;
        AppState.busy = true;
        AppState.notifyChanged();
        Log.i(TAG, "task: TALK STOP file=" + wav);
        worker.execute(() -> {
            try {
                File file = rec.stopAndGet(8000);
                String err = rec.getError();
                long secs = Math.max(1, rec.getDataBytes() / (TalkRecorder.SAMPLE_RATE * 2));
                Log.i(TAG, "task: talk stopped file=" + file + " bytes=" + rec.getDataBytes() + " peak="
                        + rec.getPeak() + " route=" + rec.getRoute() + " err=" + err);
                if (file == null || !file.exists()) {
                    throw new Exception(err == null ? "Не удалось записать разговор" : err);
                }
                setStatus("Анализирую разговор…");
                Prefs cfg = Prefs.load(this);
                long started = System.currentTimeMillis();
                String answer = VisionClient.askAudio(cfg, file, secs);
                long took = System.currentTimeMillis() - started;
                Log.i(TAG, "task: talk AI answer in " + took + "ms: " + answer);
                deliverAnswer(answer, "talk", "", "разговор · " + secs + " сек", file.getAbsolutePath(),
                        Collections.<String>emptyList(), false);
            } catch (Throwable t) {
                fail("Разговор", t);
            } finally {
                busy = false;
                AppState.busy = false;
                AppState.notifyChanged();
                if (!autoRunning) {
                    releaseWakeLock();
                }
                main.post(this::updateNotification);
            }
        });
    }

    private void acquireWakeLock(String why) {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "T200BJarvis:bg");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                wakeLock.acquire(45 * 60 * 1000L);
                Log.i(TAG, "wakelock: acquired (" + why + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "wakelock acquire failed: " + t.getMessage());
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
                Log.i(TAG, "wakelock: released");
            }
        } catch (Throwable ignored) {
        }
    }

    private String autoModeLabel(String m) {
        if ("answer".equals(m)) return "тест (буква ответа)";
        if ("document".equals(m)) return "документ/экран";
        if ("custom".equals(m)) return "свой вопрос";
        return "что это?";
    }

    /** Applies the user-configured TTS volume (Prefs.ttsVolume, -1 = leave system volume as is). */
    private void applyTtsVolume() {
        try {
            Prefs p = Prefs.load(this);
            if (p.ttsVolume >= 0) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int v = Math.max(0, Math.min(max, p.ttsVolume));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void speakWithVolume(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        applyTtsVolume();
        tts.speak(text);
    }

    private void lowerVolumeForTests() {
        // Kept intentionally empty: tests mode no longer lowers the volume by itself;
        // volume is controlled by the "Громкость голоса" slider in the app.
    }

    private void restoreVolumeAfterTests() {
        // no-op (see lowerVolumeForTests)
    }

    private void requestAutoStart(int interval, String mode, String question, boolean tests) {
        if (busy) {
            setStatus("Занят: дождитесь завершения текущей команды…");
            return;
        }
        if (recording) {
            setStatus("Сначала остановите запись видео");
            return;
        }
        if (talking) {
            setStatus("Сначала остановите запись разговора");
            return;
        }
        if (autoRunning) {
            setStatus("Авто-режим уже идёт");
            return;
        }
        Prefs p = Prefs.load(this);
        int sec = interval > 0 ? interval : p.autoIntervalSec;
        sec = Math.max(5, Math.min(120, sec));
        String m = (mode == null || mode.trim().isEmpty()) ? p.autoMode : mode.trim();
        if (m == null || m.isEmpty()) m = "what";
        String q = question == null ? "" : question.trim();
        if (!q.isEmpty()) m = "custom";
        if (tests) {
            m = "answer";
            sec = interval > 0 ? Math.max(5, Math.min(120, interval)) : 10;
            q = "";
        }
        testsRun = tests;
        AppState.testsRunning = tests;
        autoIntervalSec = sec;
        autoMode = m;
        autoQuestion = q;
        p.autoIntervalSec = sec;
        p.autoMode = m;
        p.save(this);
        lastAutoAnswer = "";
        autoErrors = 0;
        autoRunning = true;
        AppState.autoRunning = true;
        AppState.autoIntervalSec = sec;
        AppState.lastError = "";
        acquireWakeLock("auto");
        Log.i(TAG, "task: AUTO START interval=" + sec + " mode=" + m + " question=" + q + " tests=" + tests);
        setStatus(tests
                ? "Режим «Тесты»: ответ → сразу следующий снимок (буква/цифра)"
                : "Авто-режим: пауза " + sec + " с после ответа · " + autoModeLabel(m) + (q.isEmpty() ? "" : " («" + q + "»)"));
        main.removeCallbacks(autoTick);
        main.post(autoTick);
        updateBubble();
        updateNotification();
        AppState.notifyChanged();
    }

    private void requestAutoStop() {
        if (!autoRunning) {
            return;
        }
        autoRunning = false;
        AppState.autoRunning = false;
        testsRun = false;
        AppState.testsRunning = false;
        main.removeCallbacks(autoTick);
        releaseWakeLock();
        Log.i(TAG, "task: AUTO STOP");
        setStatus("Авто-режим остановлен");
        updateBubble();
        updateNotification();
        AppState.notifyChanged();
        worker.execute(() -> {
            if (!busy) {
                closeAutoSession();
            }
        });
    }

    private void runAutoCycle() {
        if (!autoRunning || busy) {
            return;
        }
        busy = true;
        AppState.busy = true;
        AppState.notifyChanged();
        final int interval = autoIntervalSec;
        final String mode = autoMode;
        final String q = autoQuestion;
        final long cycleStart = System.currentTimeMillis();
        Log.i(TAG, "task: AUTO cycle start mode=" + mode + " interval=" + interval);
        worker.execute(() -> {
            try {
                if (!autoRunning) {
                    return;
                }
                cycleAuto = true;
                doAutoPhoto(mode, q, cycleStart);
                autoErrors = 0;
            } catch (Throwable t) {
                autoErrors++;
                failQuiet("Авто", t);
            } finally {
                cycleAuto = false;
                busy = false;
                AppState.busy = false;
                AppState.notifyChanged();
                main.post(this::updateNotification);
                if (autoRunning) {
                    // Answer is delivered when the cycle ends: start the next shot right away
                    // (tests mode) or after the chosen pause (auto mode).
                    long elapsed = System.currentTimeMillis() - cycleStart;
                    long delay = testsRun ? 0L : interval * 1000L;
                    Log.i(TAG, "task: AUTO next in " + delay + "ms after answer (cycle " + elapsed + "ms)");
                    main.postDelayed(autoTick, delay);
                } else {
                    closeAutoSession();
                }
            }
        });
    }

    private void doAutoPhoto(String mode, String question, long cycleStart) throws Exception {
        setStatus("Авто: проверяю очки…");
        ensureConnected(12000);
        File capDir = new File(getExternalFilesDir(null), "captures");
        //noinspection ResultOfMethodCallIgnored
        capDir.mkdirs();
        if (autoSession != null) {
            closeAutoSession();
        }
        long t0 = System.currentTimeMillis();
        setStatus("Авто: делаю снимок…");
        ble.takePhoto(0x30);
        try {
            Thread.sleep(900);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        if (!autoRunning) {
            return;
        }
        // Same proven path as the manual photo button: full-resolution frame over glasses Wi-Fi.
        GlassesWifi.Result res = fetchMedia(GlassesWifi.KIND_PHOTO, toTimecode(t0 - 15000), false, capDir, true);
        if (res == null || res.file == null) {
            throw new Exception("Новое фото не появилось в списке очков");
        }
        cleanupCaptures(capDir);
        processMedia(Collections.singletonList(res.file), mode, question, "полный кадр (Wi‑Fi, авто)",
                res.file.getAbsolutePath(), false);
    }

    private void closeAutoSession() {
        GlassesWifi.Session s = autoSession;
        autoSession = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
            try {
                ble.finishTransfer(false);
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "auto: wifi session closed + finishTransfer");
        }
    }

    private void waitForGlassesAp(long openedAt) throws InterruptedException {
        long sinceOpen = System.currentTimeMillis() - openedAt;
        if (sinceOpen >= 19500) {
            return;
        }
        long wait = 19500 - sinceOpen;
        Log.i(TAG, "task: waiting " + wait + "ms for glasses AP to come up");
        long endWait = System.currentTimeMillis() + wait;
        while (System.currentTimeMillis() < endWait) {
            setStatus("Очки запускают Wi‑Fi… " + Math.max(1, (endWait - System.currentTimeMillis()) / 1000) + " с");
            Thread.sleep(Math.min(1000, Math.max(1, endWait - System.currentTimeMillis())));
        }
    }

    private static void deleteRecursive(File f) {
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) {
                deleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private void cleanupCaptures(File capDir) {
        try {
            File[] files = capDir.listFiles();
            if (files == null) return;
            List<File> media = new ArrayList<>();
            for (File f : files) {
                if (f.isFile() && (f.getName().startsWith("EVENT_") || f.getName().startsWith("auto_ble_")
                        || f.getName().startsWith("preview_"))) {
                    media.add(f);
                }
                if (f.isDirectory() && f.getName().startsWith("frames_")
                        && f.lastModified() < System.currentTimeMillis() - 3600_000L) {
                    deleteRecursive(f);
                }
            }
            Collections.sort(media, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (int i = 25; i < media.size(); i++) {
                String p = media.get(i).getAbsolutePath();
                if (!p.equals(AppState.lastImagePath) && !p.equals(AppState.lastMediaPath)) {
                    //noinspection ResultOfMethodCallIgnored
                    media.get(i).delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- worker pipeline ----------------

    private void ensureConnected(long timeoutMs) throws Exception {
        if (AppState.bleConnected) {
            return;
        }
        if (!ble.isConnecting()) {
            ble.connect();
        }
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (AppState.bleConnected) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new Exception("Очки T200 не подключены. Проверьте Bluetooth и закройте EYEVUE.");
    }

    private void doPhoto(String mode, String question) throws Exception {
        setStatus("Проверяю связь с очками…");
        ensureConnected(15000);
        File capDir = new File(getExternalFilesDir(null), "captures");
        //noinspection ResultOfMethodCallIgnored
        capDir.mkdirs();
        long t0 = System.currentTimeMillis();

        CountDownLatch l1 = new CountDownLatch(1);
        synchronized (photoLock) {
            photoPreview = null;
            photoInfo = "";
            photoLatch = l1;
        }
        setStatus("Делаю снимок (очки)…");
        ble.takePhoto(0x30);
        boolean gotPreview = l1.await(2600, TimeUnit.MILLISECONDS);
        File previewFile = null;
        if (gotPreview) {
            byte[] pj;
            synchronized (photoLock) {
                pj = photoPreview;
            }
            if (pj != null) {
                previewFile = new File(capDir, "preview_" + t0 + ".jpg");
                MediaUtils.saveBytes(previewFile, pj);
                Log.i(TAG, "task: BLE preview saved " + pj.length + "B");
            }
        }
        Log.i(TAG, "task: BLE preview arrived=" + gotPreview + " file=" + previewFile);

        File full = null;
        String source = "";
        try {
            setStatus("Забираю полный кадр по Wi‑Fi очков…");
            GlassesWifi.Result res = fetchMedia(GlassesWifi.KIND_PHOTO, toTimecode(t0 - 10000), false, capDir, true);
            if (res != null && res.file != null) {
                full = res.file;
                source = "полный кадр (Wi‑Fi)";
                Log.i(TAG, "task: FULL photo " + full + " " + full.length() + "B remote=" + res.remoteName + " tc=" + res.timecode);
            }
        } catch (Throwable t) {
            Log.w(TAG, "task: Wi-Fi full photo failed: " + t.getMessage());
        }

        if (full == null) {
            if (previewFile == null) {
                setStatus("Снимаю через BLE‑превью…");
                CountDownLatch l2 = new CountDownLatch(1);
                synchronized (photoLock) {
                    photoPreview = null;
                    photoInfo = "";
                    photoLatch = l2;
                }
                ble.takePhoto(0x31);
                boolean ok = l2.await(14000, TimeUnit.MILLISECONDS);
                byte[] pj = null;
                synchronized (photoLock) {
                    pj = photoPreview;
                }
                if (ok && pj != null) {
                    previewFile = new File(capDir, "preview_ble_" + System.currentTimeMillis() + ".jpg");
                    MediaUtils.saveBytes(previewFile, pj);
                    Log.i(TAG, "task: fallback BLE preview saved " + pj.length + "B");
                }
            }
            if (previewFile == null) {
                throw new Exception("Не удалось получить фото с очков (ни Wi‑Fi, ни BLE)");
            }
            full = previewFile;
            source = GlassesWifi.isVpnActive(this)
                    ? "BLE‑превью 320×180 (VPN блокирует Wi‑Fi — выключите VPN!)"
                    : "BLE‑превью 320×180 (Wi‑Fi не ответил)";
        } else if (previewFile != null && !previewFile.equals(full)) {
            //noinspection ResultOfMethodCallIgnored
            previewFile.delete();
        }
        processMedia(Collections.singletonList(full), mode, question, source, full.getAbsolutePath(), false);
    }

    private void doVideoStop() throws Exception {
        ensureConnected(8000);
        setStatus("Останавливаю запись…");
        ble.stopVideo();
        try {
            Thread.sleep(4000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        File capDir = new File(getExternalFilesDir(null), "captures");
        //noinspection ResultOfMethodCallIgnored
        capDir.mkdirs();
        long minTc = toTimecode(videoStartMs - 5000);
        setStatus("Забираю видео по Wi‑Fi очков…");
        GlassesWifi.Result res = null;
        try {
            res = fetchMedia(GlassesWifi.KIND_VIDEO, minTc, false, capDir, true);
        } catch (Throwable t) {
            Log.w(TAG, "video: first fetch failed: " + t.getMessage());
        }
        if (res == null || res.file == null) {
            Log.i(TAG, "video: exact new video not found, trying newest video on glasses");
            res = fetchMedia(GlassesWifi.KIND_VIDEO, 0, true, capDir, true);
            if (res != null && res.file != null && res.timecode > 0
                    && res.timecode < toTimecode(videoStartMs - 180000)) {
                throw new Exception("Новое видео на очках не найдено (запись не сохранилась)");
            }
        }
        if (res == null || res.file == null) {
            throw new Exception("Видео с очков не найдено");
        }
        Log.i(TAG, "task: VIDEO file " + res.file + " " + res.file.length() + "B remote=" + res.remoteName + " tc=" + res.timecode);
        File framesDir = new File(capDir, "frames_" + System.currentTimeMillis());
        setStatus("Извлекаю кадры из видео…");
        List<File> frames = MediaUtils.extractVideoFrames(res.file, framesDir, 6);
        Log.i(TAG, "task: frames extracted=" + frames.size() + " duration frames dir=" + framesDir);
        processMedia(frames, videoMode, videoQuestion, "видео · " + frames.size() + " кадров",
                res.file.getAbsolutePath(), true);
        cleanupOldVideos(capDir);
    }

    private void doImport(String mode) throws Exception {
        setStatus("Проверяю связь с очками…");
        ensureConnected(15000);
        File capDir = new File(getExternalFilesDir(null), "captures");
        //noinspection ResultOfMethodCallIgnored
        capDir.mkdirs();
        setStatus("Забираю последний файл с очков…");
        GlassesWifi.Result res = fetchMedia(GlassesWifi.KIND_ANY, 0, true, capDir, true);
        if (res == null || res.file == null) {
            throw new Exception("На очках не найдено фото или видео");
        }
        if (res.video) {
            File framesDir = new File(capDir, "frames_" + System.currentTimeMillis());
            setStatus("Извлекаю кадры из видео…");
            List<File> frames = MediaUtils.extractVideoFrames(res.file, framesDir, 6);
            processMedia(frames, mode, "", "видео с очков · " + frames.size() + " кадров",
                    res.file.getAbsolutePath(), true);
            cleanupOldVideos(capDir);
        } else {
            processMedia(Collections.singletonList(res.file), mode, "", "фото с очков (Wi‑Fi)",
                    res.file.getAbsolutePath(), false);
        }
    }

    private GlassesWifi.Result fetchMedia(int kind, long minTimecode, boolean allowOld, File destDir, boolean finish)
            throws Exception {
        synchronized (ssidLock) {
            lastSsid = null;
        }
        long openedAt = System.currentTimeMillis();
        setStatus("Открываю Wi‑Fi очков…");
        ble.openWifi();
        String ssid = waitForSsid(16000);
        if (ssid == null || ssid.isEmpty()) {
            throw new Exception("Очки не сообщили SSID Wi‑Fi");
        }
        waitForGlassesAp(openedAt);
        Log.i(TAG, "task: glasses SSID='" + ssid + "' kind=" + kind + " min=" + minTimecode + " allowOld=" + allowOld);
        Exception lastErr = null;
        try {
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    return GlassesWifi.fetch(this, ssid, kind, minTimecode, allowOld, destDir, msg -> {
                        Log.i(TAG, "task: " + msg);
                        setStatus(msg);
                    });
                } catch (Exception e) {
                    lastErr = e;
                    String em = e.getMessage() == null ? "" : e.getMessage();
                    Log.w(TAG, "task: wifi attempt " + attempt + " failed: " + em);
                    if (attempt < 3 && (em.contains("не подключился") || em.contains("таймаут"))) {
                        setStatus("Повторяю подключение к Wi‑Fi очков (" + (attempt + 1) + "/3)…");
                        try {
                            // A second OPEN_WIFI is often needed: the first one right after the photo
                            // is ignored and the glasses announce/start the AP only on the retry.
                            ble.openWifi();
                            Thread.sleep(3000);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        throw e;
                    }
                }
            }
            if (lastErr != null) {
                throw lastErr;
            }
            return null;
        } finally {
            if (finish) {
                ble.finishTransfer(false);
            }
        }
    }

    private String waitForSsid(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (ssidLock) {
            while ((lastSsid == null || lastSsid.isEmpty()) && System.currentTimeMillis() < end) {
                long wait = end - System.currentTimeMillis();
                if (wait <= 0) {
                    break;
                }
                try {
                    ssidLock.wait(Math.min(wait, 500));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (lastSsid != null && !lastSsid.isEmpty()) {
                return lastSsid;
            }
        }
        if (cachedSsid != null && !cachedSsid.isEmpty()) {
            Log.i(TAG, "task: no fresh SSID reply, using cached '" + cachedSsid + "'");
            return cachedSsid;
        }
        return null;
    }

    private void processMedia(List<File> images, String mode, String question, String source,
                              String mediaPath, boolean isVideo) throws Exception {
        setStatus("Спрашиваю ИИ…");
        // Give Android more time to restore the default internet route after glasses Wi-Fi.
        // (Without it the first TLS request often dies with "Software caused connection abort".)
        try {
            Thread.sleep(1200);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        Prefs cfg = Prefs.load(this);
        if ("answer".equals(mode) && images != null && images.size() == 1 && !isVideo) {
            File img = images.get(0);
            try {
                long ocrStart = System.currentTimeMillis();
                JSONObject ocr = VisionClient.readQuestion(cfg, img);
                PddDb.MatchResult mr = PddDb.matchJson(ocr);
                Log.i(TAG, "pdd: OCR in " + (System.currentTimeMillis() - ocrStart) + "ms, match=" + mr);
                if (mr != null) {
                    List<String> paths = new ArrayList<>();
                    paths.add(img.getAbsolutePath());
                    deliverAnswer(String.valueOf(mr.answerN), mode, question,
                            "ППД база · " + mr.ticket, mediaPath, paths, false);
                    return;
                }
                Log.i(TAG, "pdd: no confident DB match, falling back to vision answer");
            } catch (Throwable t) {
                Log.w(TAG, "pdd: OCR/DB failed: " + t.getMessage());
            }
        }
        long started = System.currentTimeMillis();
        String answer = VisionClient.ask(cfg, images, mode, question);
        long took = System.currentTimeMillis() - started;
        Log.i(TAG, "task: AI answer in " + took + "ms: " + answer);
        List<String> paths = new ArrayList<>();
        for (File f : images) {
            paths.add(f.getAbsolutePath());
        }
        deliverAnswer(answer, mode, question, source, mediaPath, paths, isVideo);
    }

    private void deliverAnswer(String answer, String mode, String question, String source,
                               String mediaPath, List<String> paths, boolean isVideo) {
        long now = System.currentTimeMillis();
        List<String> safePaths = paths == null ? Collections.<String>emptyList() : paths;
        boolean isAuto = cycleAuto;
        String sourceText = source == null ? "" : source;
        if (isAuto && !sourceText.startsWith("авто")) {
            sourceText = "авто · " + sourceText;
        }
        final String src = sourceText;
        boolean repeat = isAuto && answer != null && answer.equals(lastAutoAnswer);
        lastAutoAnswer = answer == null ? "" : answer;
        AppState.lastAnswer = answer;
        AppState.lastMode = mode == null ? "" : mode;
        AppState.lastQuestion = question == null ? "" : question;
        AppState.lastImagePath = safePaths.isEmpty() ? "" : safePaths.get(0);
        AppState.lastImagePaths = safePaths;
        AppState.lastMediaPath = mediaPath == null ? "" : mediaPath;
        AppState.lastSource = src;
        AppState.lastError = "";
        AppState.lastAnswerTime = now;
        appendHistory(now, mode, question, answer, mediaPath, safePaths.isEmpty() ? "" : safePaths.get(0), src, isVideo);
        setStatus((isAuto ? "Авто: " : "Ответ: ") + answer);
        AppState.notifyChanged();
        if (repeat) {
            Log.i(TAG, "auto: answer unchanged, skipping TTS/notification");
            main.post(this::updateNotification);
            return;
        }
        main.post(() -> {
            updateNotification();
            showAnswerNotification(answer, src);
            Prefs p = Prefs.load(this);
            if (p.ttsEnabled) {
                String spoken = answer == null ? "" : answer;
                if ("answer".equals(mode)) {
                    String shortA = shortTestAnswer(answer);
                    spoken = shortA.length() <= 24 ? "Ответ: " + shortA : spoken;
                } else if (testsRun && spoken.length() > 90) {
                    spoken = spoken.substring(0, 90);
                }
                speakWithVolume(spoken);
            } else {
                Log.i(TAG, "tts disabled in prefs");
            }
        });
    }

    /** For the "Tests" mode: keep only the short answer itself (letter / number / option), max ~40 chars. */
    private static String shortTestAnswer(String answer) {
        String s = VisionClient.cleanAnswer(answer == null ? "" : answer);
        s = s.replaceAll("(?i)^(ответ|answer)\\s*[:\\-—]?\\s*", "").trim();
        if (s.length() > 40) {
            s = s.substring(0, 40).trim();
        }
        return s.isEmpty() ? "?" : s;
    }

    private void appendHistory(long now, String mode, String question, String answer, String mediaPath,
                               String imagePath, String source, boolean isVideo) {
        try {
            JSONObject j = new JSONObject();
            j.put("ts", now);
            j.put("time", new SimpleDateFormat("dd.MM HH:mm", Locale.US).format(new Date(now)));
            j.put("mode", mode == null ? "" : mode);
            j.put("question", question == null ? "" : question);
            j.put("answer", answer == null ? "" : answer);
            j.put("media", mediaPath == null ? "" : mediaPath);
            j.put("image", imagePath == null ? "" : imagePath);
            j.put("source", source == null ? "" : source);
            j.put("video", isVideo);
            File hist = new File(getFilesDir(), "history.jsonl");
            synchronized (HISTORY_LOCK) {
                try (FileOutputStream out = new FileOutputStream(hist, true)) {
                    out.write((j.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                }
                if (hist.length() > 250_000) {
                    List<String> lines = new ArrayList<>();
                    try (java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(new java.io.FileInputStream(hist), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (!line.trim().isEmpty()) lines.add(line);
                        }
                    }
                    int keep = Math.max(0, lines.size() - 80);
                    StringBuilder sb = new StringBuilder();
                    for (int i = keep; i < lines.size(); i++) {
                        sb.append(lines.get(i)).append('\n');
                    }
                    try (FileOutputStream out = new FileOutputStream(hist, false)) {
                        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "history: append failed: " + t.getMessage());
        }
    }

    private void cleanupOldVideos(File capDir) {
        try {
            File[] files = capDir.listFiles();
            if (files == null) return;
            List<File> vids = new ArrayList<>();
            for (File f : files) {
                String l = f.getName().toLowerCase(Locale.ROOT);
                if (f.isFile() && (l.endsWith(".mp4") || l.endsWith(".mov") || l.endsWith(".avi") || l.endsWith(".mkv"))) {
                    vids.add(f);
                }
            }
            Collections.sort(vids, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (int i = 3; i < vids.size(); i++) {
                //noinspection ResultOfMethodCallIgnored
                vids.get(i).delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static long toTimecode(long epochMs) {
        try {
            return Long.parseLong(new SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(new Date(epochMs)));
        } catch (Throwable t) {
            return 0L;
        }
    }

    private void failQuiet(String what, Throwable t) {
        String msg = t == null ? "неизвестная ошибка" : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        Log.e(TAG, "task failed (" + what + "): " + msg, t);
        AppState.lastError = msg;
        AppState.status = "Ошибка: " + msg;
        AppState.notifyChanged();
        main.post(this::updateNotification);
    }

    private void fail(String what, Throwable t) {
        String msg = t == null ? "неизвестная ошибка" : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        Log.e(TAG, "task failed (" + what + "): " + msg, t);
        AppState.lastError = msg;
        AppState.status = "Ошибка: " + msg;
        AppState.notifyChanged();
        main.post(() -> {
            updateNotification();
            showAnswerNotification("Ошибка: " + msg, null);
            Prefs p = Prefs.load(this);
            if (p.ttsEnabled) {
                String shortMsg = msg.length() > 150 ? msg.substring(0, 150) : msg;
                speakWithVolume("Не получилось. " + shortMsg);
            }
        });
    }

    private void setStatus(String s) {
        AppState.status = s == null ? "" : s;
        AppState.notifyChanged();
        main.post(this::updateNotification);
    }

    // ---------------- notifications & bubble ----------------

    private PendingIntent activityPending() {
        Intent i = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 0, i, flags);
    }

    private PendingIntent servicePending(String action, int reqCode) {
        Intent i = new Intent(this, JarvisService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        if (Build.VERSION.SDK_INT >= 26) {
            return PendingIntent.getForegroundService(this, reqCode, i, flags);
        }
        return PendingIntent.getService(this, reqCode, i, flags);
    }

    private Notification.Action makeAction(int iconRes, String title, String action, int reqCode) {
        Icon icon = Icon.createWithResource(this, iconRes);
        return new Notification.Action.Builder(icon, title, servicePending(action, reqCode)).build();
    }

    private Notification buildOngoingNotification() {
        String title = AppState.bleConnected ? "Джарвис · T200 на связи" : "Джарвис · поиск очков";
        String st = AppState.status == null ? "" : AppState.status;
        if (AppState.bleConnected && AppState.battery >= 0) {
            st = st + "  ·  батарея " + AppState.battery + "%";
        }
        String shortText = st.length() > 140 ? st.substring(0, 138) + "…" : st;
        Notification.Builder b = new Notification.Builder(this, CH_STATUS);
        b.setSmallIcon(android.R.drawable.ic_dialog_info);
        b.setContentTitle(title);
        b.setContentText(shortText);
        b.setStyle(new Notification.BigTextStyle().bigText(st));
        b.setOngoing(true);
        b.setOnlyAlertOnce(true);
        b.setShowWhen(false);
        b.setCategory(Notification.CATEGORY_SERVICE);
        b.setContentIntent(activityPending());
        if (autoRunning) {
            b.addAction(makeAction(android.R.drawable.ic_media_pause, "Стоп авто", ACTION_AUTO_STOP, 17));
        } else if (talking) {
            b.addAction(makeAction(android.R.drawable.ic_media_pause, "Стоп разговор", ACTION_TALK_STOP, 16));
        } else if (recording) {
            b.addAction(makeAction(android.R.drawable.ic_media_pause, "Стоп и спросить", ACTION_VIDEO_STOP, 11));
        } else {
            b.addAction(makeAction(android.R.drawable.ic_menu_camera, "Что это?", ACTION_PHOTO_WHAT, 12));
        }
        if (!talking && !autoRunning) {
            b.addAction(makeAction(android.R.drawable.ic_menu_info_details, "Ответ", ACTION_PHOTO_ANSWER, 13));
        }
        if (!recording && !talking && !autoRunning) {
            b.addAction(makeAction(android.R.drawable.ic_media_play, "Видео", ACTION_VIDEO_START_WHAT, 14));
            b.addAction(makeAction(android.R.drawable.ic_menu_call, "Разговор", ACTION_TALK_START, 15));
        }
        return b.build();
    }

    private void updateNotification() {
        if (destroyed) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.notify(NOTIF_ONGOING, buildOngoingNotification());
        } catch (Throwable t) {
            Log.w(TAG, "notification: update failed: " + t.getMessage());
        }
    }

    private void showAnswerNotification(String answer, String source) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            String text = answer == null ? "" : answer;
            Notification.Builder b = new Notification.Builder(this, CH_ANSWER);
            b.setSmallIcon(android.R.drawable.ic_dialog_info);
            b.setContentTitle("Джарвис · ответ");
            b.setContentText(text.length() > 160 ? text.substring(0, 158) + "…" : text);
            b.setStyle(new Notification.BigTextStyle().bigText(text));
            b.setAutoCancel(true);
            b.setCategory(Notification.CATEGORY_MESSAGE);
            b.setContentIntent(activityPending());
            if (source != null && !source.isEmpty()) {
                b.setSubText(source);
            }
            nm.notify(NOTIF_ANSWER, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notification: answer failed: " + t.getMessage());
        }
    }

    private void updateBubble() {
        main.post(() -> {
            try {
                Prefs p = Prefs.load(this);
                if (p.bubbleEnabled) {
                    if (bubble != null && !bubble.isShown()) {
                        bubble.show();
                    }
                    if (bubble != null) {
                        bubble.updateState(recording, talking, autoRunning);
                    }
                } else if (bubble != null) {
                    bubble.hide();
                }
            } catch (Throwable t) {
                Log.w(TAG, "bubble update failed: " + t.getMessage());
            }
        });
    }
}

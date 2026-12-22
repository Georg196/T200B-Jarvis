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
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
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
    public static final String ACTION_TEST_TTS = "com.t200b.jarvis.action.TEST_TTS";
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
    private PowerManager.WakeLock serviceWake;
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
    private final java.util.Set<String> knownGlassesFiles = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private volatile String lastAutoPhotoName = "";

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
                    AppState.status = "Готов к работе";
                }
                ble.sendSetTime();
                ble.queryBattery();
                ble.setLedBrightness(0);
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
        acquireServiceWake();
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
            case ACTION_TEST_TTS:
                main.post(() -> speakWithVolume("Ответ: два"));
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
        releaseServiceWake();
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
        ble.setLedBrightness(0);
        ble.startVideo();
        ble.setLedBrightness(0);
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

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Short synthesized shutter click played ONLY through the glasses (Bluetooth A2DP output).
     * If the glasses' A2DP output is not present, nothing is played — never the phone speaker.
     */
    private void playShutter() {
        try {
            if (!Prefs.load(this).shutterSound) {
                Log.i(TAG, "shutter: disabled in prefs");
                return;
            }
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            AudioDeviceInfo target = null;
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    String n = d.getProductName() == null ? "" : d.getProductName().toString().toUpperCase(Locale.ROOT);
                    if (n.contains("T200") || n.contains("484B")) {
                        target = d;
                        break;
                    }
                    if (target == null && t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                        target = d;
                    }
                }
            }
            if (target == null) {
                Log.w(TAG, "shutter: glasses A2DP output not found — skipped (not playing on phone speaker)");
                return;
            }
            // Two short noise bursts → camera-shutter-like click, 16-bit mono 44.1 kHz.
            int sr = 44100;
            int n1 = (int) (sr * 0.045);
            int gap = (int) (sr * 0.055);
            int n2 = (int) (sr * 0.075);
            short[] pcm = new short[n1 + gap + n2];
            java.util.Random rnd = new java.util.Random(System.nanoTime());
            for (int i = 0; i < n1; i++) {
                double env = 1.0 - (double) i / n1;
                pcm[i] = (short) (rnd.nextGaussian() * 6500 * env * env);
            }
            for (int i = 0; i < n2; i++) {
                double env = 1.0 - (double) i / n2;
                pcm[n1 + gap + i] = (short) (rnd.nextGaussian() * 9500 * env * env * env);
            }
            final AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(pcm.length * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
            try {
                track.setPreferredDevice(target);
            } catch (Throwable ignored) {
            }
            track.write(pcm, 0, pcm.length);
            track.play();
            Log.i(TAG, "shutter: played on " + target.getType() + " '" + target.getProductName() + "'");
            main.postDelayed(() -> {
                try {
                    track.stop();
                    track.release();
                } catch (Throwable ignored) {
                }
            }, 400);
        } catch (Throwable t) {
            Log.w(TAG, "shutter: failed: " + t.getMessage());
        }
    }

    private void acquireServiceWake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (serviceWake == null) {
                serviceWake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "T200BJarvis:service");
                serviceWake.setReferenceCounted(false);
            }
            if (!serviceWake.isHeld()) {
                serviceWake.acquire();
                Log.i(TAG, "wakelock: service held");
            }
        } catch (Throwable t) {
            Log.w(TAG, "wakelock service failed: " + t.getMessage());
        }
    }

    private void releaseServiceWake() {
        try {
            if (serviceWake != null && serviceWake.isHeld()) {
                serviceWake.release();
                Log.i(TAG, "wakelock: service released");
            }
        } catch (Throwable ignored) {
        }
    }

    /** Sets status and appends a timestamped line to the "ЧТО ПРОИСХОДИТ" log in the app. */
    private void step(String s) {
        AppState.status = s == null ? "" : s;
        AppState.addStep(s == null ? "" : s);
        AppState.notifyChanged();
        main.post(this::updateNotification);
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
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                // Make sure media audio (TTS) is routed normally (to Bluetooth A2DP glasses when connected).
                if (am.getMode() != AudioManager.MODE_NORMAL) {
                    am.setMode(AudioManager.MODE_NORMAL);
                }
            }
        } catch (Throwable ignored) {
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
        try {
            ble.setLedBrightness(0);
        } catch (Throwable ignored) {
        }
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
            boolean failed = false;
            try {
                if (!autoRunning) {
                    return;
                }
                cycleAuto = true;
                doAutoPhoto(mode, q, cycleStart);
                autoErrors = 0;
            } catch (Throwable t) {
                String em = t.getMessage() == null ? "" : t.getMessage();
                if ("__auto_stopped__".equals(em) || !autoRunning) {
                    Log.i(TAG, "task: AUTO cycle stopped");
                } else if (testsRun) {
                    failed = true;
                    autoErrors++;
                    Log.w(TAG, "task: TESTS cycle failed quietly: " + em);
                    String shortMsg = em.length() > 64 ? em.substring(0, 62) + "…" : em;
                    AppState.addStep("Тесты: " + shortMsg + " — продолжаю");
                    setStatus("Тесты: нет нового кадра — пробую снова");
                } else {
                    failed = true;
                    autoErrors++;
                    failQuiet("Авто", t);
                }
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
                    long delay = testsRun ? (failed ? 1600L : 0L) : interval * 1000L;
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
        step("Тесты: делаю снимок очками…");
        ble.sendSetTime();
        ble.setLedBrightness(0);
        sleepQuiet(120);
        playShutter();
        ble.takePhoto(0x30);
        ble.setLedBrightness(0);
        try {
            Thread.sleep(350);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
        }
        ble.setLedBrightness(0);
        if (!autoRunning) {
            return;
        }
        // Same proven path as the manual photo button: full-resolution frame over glasses Wi-Fi.
        GlassesWifi.Result res = fetchMedia(GlassesWifi.KIND_PHOTO, toTimecode(t0 - 15000), false, capDir, true);
        ble.setLedBrightness(0);
        if (!autoRunning) {
            return;
        }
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
        step("1/6 Проверяю связь с очками…");
        ensureConnected(15000);
        File capDir = new File(getExternalFilesDir(null), "captures");
        //noinspection ResultOfMethodCallIgnored
        capDir.mkdirs();
        long t0 = System.currentTimeMillis();

        step("2/6 Делаю снимок очками…");
        ble.setLedBrightness(0);
        sleepQuiet(120);
        playShutter();
        ble.takePhoto(0x30);
        try {
            Thread.sleep(300);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        // The capture itself may switch the fill light on, so extinguish it again right after.
        ble.setLedBrightness(0);

        File full = null;
        File previewFile = null;
        String source = "";
        try {
            step("3/6 Открываю Wi‑Fi очков…");
            GlassesWifi.Result res = fetchMedia(GlassesWifi.KIND_PHOTO, toTimecode(t0 - 10000), false, capDir, true);
            if (res != null && res.file != null) {
                full = res.file;
                source = "полный кадр (Wi‑Fi)";
                Log.i(TAG, "task: FULL photo " + full + " " + full.length() + "B remote=" + res.remoteName + " tc=" + res.timecode);
            }
        } catch (Throwable t) {
            Log.w(TAG, "task: Wi-Fi full photo failed: " + t.getMessage());
            step("Wi‑Fi очков не сработал: " + t.getMessage());
        }

        if (full == null) {
            step("Запасной путь: BLE‑превью 320×180…");
            CountDownLatch l2 = new CountDownLatch(1);
            synchronized (photoLock) {
                photoPreview = null;
                photoInfo = "";
                photoLatch = l2;
            }
            playShutter();
            ble.setLedBrightness(0);
            ble.takePhoto(0x31);
            boolean ok = l2.await(14000, TimeUnit.MILLISECONDS);
            byte[] pj = null;
            synchronized (photoLock) {
                pj = photoPreview;
            }
            if (ok && pj != null) {
                previewFile = new File(capDir, "preview_ble_" + System.currentTimeMillis() + ".jpg");
                MediaUtils.saveBytes(previewFile, pj);
                full = previewFile;
                source = GlassesWifi.isVpnActive(this)
                        ? "BLE‑превью 320×180 (VPN блокирует Wi‑Fi — выключите VPN!)"
                        : "BLE‑превью 320×180 (Wi‑Fi не ответил)";
                Log.i(TAG, "task: fallback BLE preview saved " + pj.length + "B");
            }
        }
        if (full == null) {
            throw new Exception("Не удалось получить фото с очков (ни Wi‑Fi, ни BLE)");
        }
        ble.setLedBrightness(0);
        step("Кадр получен: " + MediaUtils.formatSize(full.length()));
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
        ble.setLedBrightness(0);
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
        ensureConnected(8000);
        String ssid = null;
        long openAt = 0L;
        // OPEN_WIFI handshake: the glasses may ignore the first command right after a photo/session,
        // so repeat until they answer with a fresh SSID (0x25) — that means the AP is starting.
        for (int i = 0; i < 4; i++) {
            synchronized (ssidLock) {
                lastSsid = null;
            }
            long sentAt = System.currentTimeMillis();
            ble.openWifi();
            String fresh = waitForFreshSsid(2600);
            if (fresh != null) {
                ssid = fresh;
                openAt = sentAt;
                Log.i(TAG, "task: fresh SSID '" + fresh + "' in " + (System.currentTimeMillis() - sentAt)
                        + "ms (open_wifi try " + (i + 1) + ")");
                break;
            }
            Log.w(TAG, "task: no 0x25 reply to OPEN_WIFI (try " + (i + 1) + ")");
            try {
                Thread.sleep(250);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (ssid == null) {
            ssid = cachedSsid;
            openAt = System.currentTimeMillis();
            Log.w(TAG, "task: no fresh SSID, using cached '" + ssid + "'");
        }
        if (ssid == null || ssid.isEmpty()) {
            throw new Exception("Не известен SSID Wi‑Fi очков");
        }
        Log.i(TAG, "task: glasses SSID='" + ssid + "' kind=" + kind + " min=" + minTimecode + " allowOld=" + allowOld);
        Exception lastErr = null;
        boolean connectLogged = false;
        boolean reOpened = false;
        try {
            long deadline = openAt + 95000;
            while (System.currentTimeMillis() < deadline) {
                if (cycleAuto && !autoRunning) {
                    throw new Exception("__auto_stopped__");
                }
                long sinceOpen = System.currentTimeMillis() - openAt;
                if (sinceOpen < 19000) {
                    long left = 19000 - sinceOpen;
                    // The AP of the glasses needs ~20 s after OPEN_WIFI before it starts beaconing.
                    setStatus("Очки запускают Wi‑Fi… " + Math.max(1, (left + 999) / 1000) + " с");
                    try {
                        Thread.sleep(Math.min(700, Math.max(1, left)));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }
                if (!connectLogged) {
                    connectLogged = true;
                    step("4/6 Подключаюсь к Wi‑Fi очков…");
                } else {
                    setStatus("Подключаюсь к Wi‑Fi очков…");
                }
                GlassesWifi.Session session = null;
                try {
                    session = GlassesWifi.openSession(this, ssid, msg -> {
                        Log.i(TAG, "task: " + msg);
                        setStatus("Wi‑Fi: " + msg);
                    }, 5000, 9000);
                    Log.i(TAG, "task: wifi connected after " + (System.currentTimeMillis() - openAt) + "ms");
                    List<GlassesWifi.RemoteFile> files = session.list(msg -> {
                        Log.i(TAG, "task: " + msg);
                        setStatus(msg);
                    });
                    for (GlassesWifi.RemoteFile rf : files) {
                        Log.i(TAG, "wifi: file " + rf.name + " size=" + rf.size + " tc=" + rf.timecode + " video=" + rf.video);
                    }
                    GlassesWifi.RemoteFile chosen = null;
                    // Exclude the exact file that was already answered by the current auto session.
                    List<GlassesWifi.RemoteFile> candidates = new ArrayList<>(files);
                    if (cycleAuto && kind == GlassesWifi.KIND_PHOTO) {
                        String lastName = lastAutoPhotoName;
                        if (lastName != null && !lastName.isEmpty()) {
                            for (int ci = candidates.size() - 1; ci >= 0; ci--) {
                                if (lastName.equals(candidates.get(ci).name)) candidates.remove(ci);
                            }
                        }
                    }
                    // The glasses' clock can reset (manifest timestamps then jump to 1970/2098), so
                    // prefer a file whose name was not present in the previous listing.
                    if (kind == GlassesWifi.KIND_PHOTO && !allowOld) {
                        List<GlassesWifi.RemoteFile> fresh = new ArrayList<>();
                        for (GlassesWifi.RemoteFile rf : candidates) {
                            if (!rf.video && rf.name != null && !rf.name.isEmpty()
                                    && (knownGlassesFiles.isEmpty() || !knownGlassesFiles.contains(rf.name))) {
                                fresh.add(rf);
                            }
                        }
                        if (!fresh.isEmpty()) {
                            Collections.sort(fresh, (a, b) -> {
                                int c = Long.compare(b.timecode, a.timecode);
                                return c != 0 ? c : b.name.compareTo(a.name);
                            });
                            chosen = fresh.get(0);
                            Log.i(TAG, "task: chosen fresh file by name diff: " + chosen.name
                                    + " tc=" + chosen.timecode + " (new=" + fresh.size() + ")");
                        }
                    }
                    if (chosen == null) {
                        chosen = GlassesWifi.chooseFile(candidates, kind, minTimecode, allowOld);
                    }
                    knownGlassesFiles.clear();
                    for (GlassesWifi.RemoteFile rf : files) {
                        if (rf.name != null) knownGlassesFiles.add(rf.name);
                    }
                    if (chosen == null) {
                        Log.i(TAG, "task: no suitable file kind=" + kind + " min=" + minTimecode);
                        return null;
                    }
                    Log.i(TAG, "task: chosen " + chosen.name + " tc=" + chosen.timecode);
                    String shortName = chosen.name.substring(Math.max(0, chosen.name.lastIndexOf('/') + 1));
                    setStatus("5/6 Скачиваю " + shortName + "…");
                    File out = session.download(chosen, destDir, msg -> {
                        Log.i(TAG, "task: " + msg);
                        setStatus(msg);
                    });
                    if (cycleAuto && kind == GlassesWifi.KIND_PHOTO) {
                        lastAutoPhotoName = chosen.name;
                    }
                    GlassesWifi.Result res = new GlassesWifi.Result();
                    res.file = out;
                    res.remoteName = chosen.name;
                    res.video = chosen.video;
                    res.timecode = chosen.timecode;
                    res.size = out.length();
                    return res;
                } catch (Exception e) {
                    lastErr = e;
                    Log.w(TAG, "task: wifi attempt failed: " + e.getMessage());
                } finally {
                    if (session != null) {
                        try {
                            session.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                try {
                    Thread.sleep(700);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                // If the AP still is not visible after ~40 s, re-issue OPEN_WIFI once.
                if (!reOpened && lastErr != null && System.currentTimeMillis() - openAt > 42000) {
                    reOpened = true;
                    Log.i(TAG, "task: re-issuing OPEN_WIFI after 42s");
                    ble.openWifi();
                }
            }
            throw lastErr != null ? lastErr : new Exception("Wi‑Fi очков не подключился (таймаут)");
        } finally {
            try {
                ble.setLedBrightness(0);
            } catch (Throwable ignored) {
            }
            if (finish) {
                try {
                    ble.finishTransfer(false);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private String waitForFreshSsid(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (ssidLock) {
            while ((lastSsid == null || lastSsid.isEmpty()) && System.currentTimeMillis() < end) {
                long wait = end - System.currentTimeMillis();
                if (wait <= 0) {
                    break;
                }
                try {
                    ssidLock.wait(Math.min(wait, 400));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (lastSsid == null || lastSsid.isEmpty()) {
                return null;
            }
            return lastSsid;
        }
    }

    private GlassesWifi.Result fetchMediaOldUnused(int kind, long minTimecode, boolean allowOld, File destDir, boolean finish)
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
        // Give Android a moment to restore the default internet route after glasses Wi-Fi
        // (postWithRetry retries if the first TLS connection is aborted).
        try {
            Thread.sleep(800);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        Prefs cfg = Prefs.load(this);
        if ("answer".equals(mode) && images != null && images.size() == 1 && !isVideo && testsRun) {
            // "Tests" silent mode: answer ONLY when a test question is recognised and found in the DB.
            File img = images.get(0);
            try {
                step("6/6 Распознаю тест (OCR)…");
                JSONArray tasks = VisionClient.readTasks(cfg, img);
                int total = tasks == null ? 0 : tasks.length();
                List<String> parts = new ArrayList<>();
                String tickets = "";
                for (int ti = 0; ti < total; ti++) {
                    JSONObject task = tasks.optJSONObject(ti);
                    if (task == null) continue;
                    PddDb.MatchResult mr = PddDb.matchJson(task);
                    if (mr == null) continue;
                    String label = mr.answerLabel == null || mr.answerLabel.trim().isEmpty()
                            ? String.valueOf(mr.answerN) : mr.answerLabel.trim();
                    if (total > 1) {
                        String num = taskNumber(task.optString("label", ""), ti + 1);
                        parts.add("Задание " + num + " — ответ " + label);
                    } else {
                        parts.add("Ответ: " + label);
                    }
                    tickets = tickets.isEmpty() ? mr.ticket : tickets + ", " + mr.ticket;
                }
                if (parts.isEmpty()) {
                    AppState.addStep("Тест не распознан / нет в базе — молчу");
                    setStatus("Тесты: нет теста в кадре — молчу");
                    return;
                }
                StringBuilder sb = new StringBuilder();
                for (String p : parts) {
                    if (sb.length() > 0) sb.append(". ");
                    sb.append(p);
                }
                String answerText = sb.toString();
                AppState.addStep("Тест-ответ: " + answerText + " [" + tickets + "]");
                List<String> paths = new ArrayList<>();
                paths.add(img.getAbsolutePath());
                deliverAnswer(answerText, "answer", question, "ППД база · " + tickets, mediaPath, paths, false);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "tests: OCR failed, staying silent: " + t.getMessage());
                AppState.addStep("Тесты: не вижу тест (" + t.getMessage() + ") — молчу");
                setStatus("Тесты: тест не распознан — молчу");
                return;
            }
        }
        if ("answer".equals(mode) && images != null && images.size() == 1 && !isVideo) {
            File img = images.get(0);
            try {
                step("6/6 Распознаю вопрос с фото (OCR)…");
                long ocrStart = System.currentTimeMillis();
                JSONObject ocr = VisionClient.readQuestion(cfg, img);
                PddDb.MatchResult mr = PddDb.matchJson(ocr);
                Log.i(TAG, "pdd: OCR in " + (System.currentTimeMillis() - ocrStart) + "ms, match=" + mr);
                if (mr != null) {
                    AppState.addStep("Ответ из базы (" + mr.ticket + "): " + mr.answerN);
                    List<String> paths = new ArrayList<>();
                    paths.add(img.getAbsolutePath());
                    deliverAnswer(String.valueOf(mr.answerN), mode, question,
                            "ППД база · " + mr.ticket, mediaPath, paths, false);
                    return;
                }
                Log.i(TAG, "pdd: no confident DB match, falling back to vision answer");
                step("6/6 В базе нет — спрашиваю ИИ по фото…");
            } catch (Throwable t) {
                Log.w(TAG, "pdd: OCR/DB failed: " + t.getMessage());
                step("6/6 OCR не сработал (" + t.getMessage() + ") — спрашиваю ИИ…");
            }
        } else {
            step("6/6 Спрашиваю ИИ…");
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
        // In silent "Tests" mode always voice a recognised test (even if the same question is in view again);
        // in the other auto modes keep the duplicate suppression.
        boolean repeat = isAuto && !testsRun && answer != null && answer.equals(lastAutoAnswer);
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
        String ansLog = answer == null ? "" : answer;
        if (ansLog.length() > 90) {
            ansLog = ansLog.substring(0, 90) + "…";
        }
        AppState.addStep((isAuto ? "Авто-ответ: " : "Ответ: ") + ansLog + (sourceText.isEmpty() ? "" : "  [" + sourceText + "]"));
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
                    String clean = VisionClient.cleanAnswer(answer == null ? "" : answer);
                    if (clean.startsWith("Задание") || clean.startsWith("Вопрос")
                            || clean.startsWith("Ответ:") || clean.contains(" — ответ ")) {
                        // Single ("Ответ: 2") and multi-task ("Задание 1 — ответ А. …") lines are
                        // already in the exact form the user wants to hear.
                        spoken = clean.length() > 220 ? clean.substring(0, 220) : clean;
                    } else {
                        String shortA = shortTestAnswer(answer);
                        spoken = shortA.length() <= 24 ? "Ответ: " + shortA : shortA;
                    }
                } else if (testsRun && spoken.length() > 90) {
                    spoken = spoken.substring(0, 90);
                }
                speakWithVolume(spoken);
            } else {
                Log.i(TAG, "tts disabled in prefs");
            }
        });
    }

    /** Extracts the task number from OCR label ("Задание 3", "Вопрос 7") or falls back to its position. */
    private static String taskNumber(String label, int fallback) {
        if (label != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)").matcher(label);
            if (m.find()) {
                return m.group(1);
            }
        }
        return String.valueOf(fallback);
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
        AppState.addStep("Ошибка (" + what + "): " + msg);
        AppState.notifyChanged();
        main.post(this::updateNotification);
    }

    private void fail(String what, Throwable t) {
        String msg = t == null ? "неизвестная ошибка" : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        Log.e(TAG, "task failed (" + what + "): " + msg, t);
        AppState.lastError = msg;
        AppState.status = "Ошибка: " + msg;
        AppState.addStep("Ошибка (" + what + "): " + msg);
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
            b.addAction(makeAction(android.R.drawable.ic_media_pause, testsRun ? "Стоп тесты" : "Стоп авто",
                    ACTION_AUTO_STOP, 17));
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

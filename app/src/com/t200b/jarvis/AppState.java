package com.t200b.jarvis;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Process-wide observable state shared by JarvisService and MainActivity. */
public final class AppState {
    public interface Listener {
        void onStateChanged();
    }

    private static final List<Listener> listeners = new ArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());

    public static volatile boolean serviceRunning;
    public static volatile boolean bleConnected;
    public static volatile boolean bleConnecting;
    public static volatile boolean recording;
    public static volatile boolean talking;
    public static volatile boolean autoRunning;
    public static volatile boolean testsRunning;
    public static volatile int autoIntervalSec = 15;
    public static volatile boolean busy;
    public static volatile boolean speaking;
    public static volatile int battery = -1;
    public static volatile boolean charging;
    public static volatile String status = "Запуск…";
    public static volatile String bleDetail = "";
    public static volatile String lastAnswer = "";
    public static volatile String lastMode = "";
    public static volatile String lastQuestion = "";
    public static volatile String lastImagePath = "";
    public static volatile String lastMediaPath = "";
    public static volatile String lastSource = "";
    public static volatile String lastError = "";
    public static volatile long lastAnswerTime = 0L;
    public static volatile List<String> lastImagePaths = Collections.emptyList();

    private static final List<String> steps = Collections.synchronizedList(new ArrayList<>());

    private AppState() {
    }

    /** Adds a timestamped progress line shown in the UI ("ЧТО ПРОИСХОДИТ"). */
    public static void addStep(String line) {
        if (line == null || line.trim().isEmpty()) {
            return;
        }
        String t = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date());
        steps.add(t + "  " + line.trim());
        while (steps.size() > 40) {
            steps.remove(0);
        }
        notifyChanged();
    }

    public static List<String> stepsSnapshot() {
        synchronized (steps) {
            return new ArrayList<>(steps);
        }
    }

    public static void clearSteps() {
        steps.clear();
        notifyChanged();
    }

    public static void addListener(Listener l) {
        synchronized (listeners) {
            if (!listeners.contains(l)) {
                listeners.add(l);
            }
        }
    }

    public static void removeListener(Listener l) {
        synchronized (listeners) {
            listeners.remove(l);
        }
    }

    public static void notifyChanged() {
        main.post(() -> {
            List<Listener> copy;
            synchronized (listeners) {
                copy = new ArrayList<>(listeners);
            }
            for (Listener l : copy) {
                try {
                    l.onStateChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }
}

package com.t200b.jarvis;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.Locale;

/** Speaks answers aloud through the phone's TTS (routed to the glasses' Bluetooth audio by the OS). */
public final class TtsSpeaker {
    public interface Listener {
        void onSpeaking(boolean speaking);
    }

    private final Context app;
    private final Listener listener;
    private TextToSpeech tts;
    private volatile boolean ready;
    private volatile String pending;
    private volatile boolean speaking;

    public TtsSpeaker(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.listener = listener;
        init();
    }

    private void init() {
        try {
            tts = new TextToSpeech(app, status -> {
                Log.i("T200Jarvis", "tts init status=" + status);
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int r = tts.setLanguage(new Locale("ru", "RU"));
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        int r2 = tts.setLanguage(Locale.getDefault());
                        Log.w("T200Jarvis", "tts: ru-RU unavailable r=" + r + ", default r=" + r2);
                    } else {
                        Log.i("T200Jarvis", "tts: ru-RU set r=" + r);
                    }
                    tts.setSpeechRate(1.02f);
                    tts.setPitch(1.0f);
                    try {
                        tts.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    } catch (Throwable ignored) {
                    }
                    ready = true;
                    String p = pending;
                    pending = null;
                    if (p != null) {
                        speak(p);
                    }
                } else {
                    Log.w("T200Jarvis", "tts init failed status=" + status);
                }
            });
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    setSpeaking(true);
                }

                @Override
                public void onDone(String utteranceId) {
                    setSpeaking(false);
                }

                @Override
                public void onError(String utteranceId) {
                    setSpeaking(false);
                }
            });
        } catch (Throwable t) {
            Log.w("T200Jarvis", "tts create failed: " + t.getMessage());
        }
    }

    private void setSpeaking(boolean value) {
        if (speaking != value) {
            speaking = value;
            if (listener != null) {
                listener.onSpeaking(value);
            }
        }
    }

    public void speak(String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        text = VisionClient.cleanAnswer(text);
        if (text.trim().isEmpty()) {
            return;
        }
        if (!ready || tts == null) {
            pending = text.trim();
            Log.i("T200Jarvis", "tts: not ready, queued");
            return;
        }
        try {
            int r = tts.speak(text.trim(), TextToSpeech.QUEUE_FLUSH, (Bundle) null,
                    "jarvis-" + System.currentTimeMillis());
            Log.i("T200Jarvis", "tts: speak result=" + r + " text='" + text.trim() + "'");
        } catch (Throwable t) {
            Log.w("T200Jarvis", "tts speak failed: " + t.getMessage());
        }
    }

    public void stop() {
        try {
            if (tts != null) {
                tts.stop();
            }
        } catch (Throwable ignored) {
        }
        setSpeaking(false);
    }

    public void shutdown() {
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (Throwable ignored) {
        }
        tts = null;
        ready = false;
    }
}

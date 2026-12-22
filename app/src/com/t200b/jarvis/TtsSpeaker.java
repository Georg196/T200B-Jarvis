package com.t200b.jarvis;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Speaks answers through the glasses' Bluetooth A2DP output.
 *
 * Instead of letting the system TTS play at the standard 0 dBFS level, speech is synthesized to a
 * WAV file, run through a soft-saturation loudness maximizer (about +10 dB of drive, peaks limited
 * softly at 96 %) and played with AudioTrack. That makes the voice clearly louder than the glasses'
 * own "max" while still scaling with the phone's STREAM_MUSIC volume buttons (+/-).
 */
public final class TtsSpeaker {
    private static final String TAG = "T200Jarvis";
    /** Input drive before soft limiting: 3.2 ≈ +10 dB, so quiet syllables rise above the old max. */
    private static final double VOICE_DRIVE = 3.2;
    /** Output ceiling after soft saturation (0..1), leaves a little headroom against clipping. */
    private static final double OUTPUT_LIMIT = 0.96;

    public interface Listener {
        void onSpeaking(boolean speaking);
    }

    private final Context app;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService player = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "jarvis-tts-play");
        t.setDaemon(true);
        return t;
    });

    private TextToSpeech tts;
    private volatile boolean ready;
    private volatile String pending;
    private volatile boolean speaking;
    private volatile int generation = 0;

    private int seq = 0;
    private boolean directSpeak = false;
    private boolean synthDone = false;
    private String activeId = "";
    private String activeText = "";
    private File activeFile;
    private final Runnable synthTimeout = this::onSynthesisTimeout;

    private final Object trackLock = new Object();
    private AudioTrack currentTrack;
    private int sampleRateForLog;

    public TtsSpeaker(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.listener = listener;
        cleanupOldFiles();
        init();
    }

    private void cleanupOldFiles() {
        try {
            File dir = app.getCacheDir();
            File[] files = dir == null ? null : dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                if (f.isFile() && f.getName().startsWith("jarvis_tts_")) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void init() {
        try {
            tts = new TextToSpeech(app, status -> {
                Log.i(TAG, "tts init status=" + status);
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int r = tts.setLanguage(new Locale("ru", "RU"));
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        int r2 = tts.setLanguage(Locale.getDefault());
                        Log.w(TAG, "tts: ru-RU unavailable r=" + r + ", default r=" + r2);
                    } else {
                        Log.i(TAG, "tts: ru-RU set r=" + r);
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
                    Log.w(TAG, "tts init failed status=" + status);
                }
            });
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    main.post(() -> {
                        if (utteranceId != null && utteranceId.equals(activeId) && directSpeak) {
                            setSpeaking(true);
                        }
                    });
                }

                @Override
                public void onDone(String utteranceId) {
                    main.post(() -> handleDone(utteranceId));
                }

                @Override
                public void onError(String utteranceId) {
                    main.post(() -> handleError(utteranceId, -1));
                }

                @Override
                public void onError(String utteranceId, int errorCode) {
                    main.post(() -> handleError(utteranceId, errorCode));
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "tts create failed: " + t.getMessage());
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

    /** Queue a phrase; synthesizes to WAV, boosts it and plays through the glasses A2DP output. */
    public void speak(final String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        final String clean = VisionClient.cleanAnswer(text);
        if (clean.trim().isEmpty()) {
            return;
        }
        main.post(() -> speakOnMain(clean.trim()));
    }

    private void speakOnMain(String text) {
        if (tts == null) {
            return;
        }
        if (!ready) {
            pending = text;
            Log.i(TAG, "tts: not ready, queued");
            return;
        }
        final int gen = ++generation;
        main.removeCallbacks(synthTimeout);
        stopTrack();
        try {
            tts.stop();
        } catch (Throwable ignored) {
        }
        cleanupActiveFile();
        activeText = text;
        directSpeak = false;
        synthDone = false;
        activeId = "jarvis-tts-" + gen + "-" + (++seq);
        activeFile = new File(app.getCacheDir(), "jarvis_tts_" + gen + "_" + seq + ".wav");
        //noinspection ResultOfMethodCallIgnored
        activeFile.delete();
        int r;
        try {
            r = tts.synthesizeToFile(text, (Bundle) null, activeFile, activeId);
        } catch (Throwable t) {
            Log.w(TAG, "tts: synthesizeToFile failed: " + t.getMessage());
            r = TextToSpeech.ERROR;
        }
        Log.i(TAG, "tts: synth start result=" + r + " id=" + activeId + " text='" + shorten(text) + "'");
        if (r != TextToSpeech.SUCCESS) {
            fallbackDirect(text, gen, "synthesize returned " + r);
            return;
        }
        main.postDelayed(synthTimeout, 5000);
    }

    private void onSynthesisTimeout() {
        int gen = generation;
        if (!synthDone && !directSpeak) {
            fallbackDirect(activeText, gen, "synthesis timeout");
        }
    }

    private void handleDone(String utteranceId) {
        if (utteranceId == null || !utteranceId.equals(activeId)) return;
        if (directSpeak) {
            setSpeaking(false);
            activeId = "";
            return;
        }
        synthDone = true;
        main.removeCallbacks(synthTimeout);
        final int gen = generation;
        final File file = activeFile;
        activeId = "";
        if (file == null || !file.exists() || file.length() < 44) {
            fallbackDirect(activeText, gen, "synthesized file is empty");
            return;
        }
        try {
            player.execute(() -> playBoosted(file, gen));
        } catch (Throwable t) {
            Log.w(TAG, "tts: player execute failed: " + t.getMessage());
            setSpeaking(false);
        }
    }

    private void handleError(String utteranceId, int code) {
        if (utteranceId == null || !utteranceId.equals(activeId)) return;
        if (directSpeak) {
            setSpeaking(false);
            activeId = "";
            Log.w(TAG, "tts: direct speak error code=" + code);
            return;
        }
        fallbackDirect(activeText, generation, "synth error code=" + code);
    }

    /** Keeps a voice answer audible if synthesis/WAV boost is unavailable on this TTS engine. */
    private void fallbackDirect(String text, int gen, String why) {
        if (gen != generation) return;
        Log.w(TAG, "tts: boost unavailable (" + why + "), direct TTS fallback");
        main.removeCallbacks(synthTimeout);
        cleanupActiveFile();
        if (tts == null || text == null || text.trim().isEmpty()) {
            setSpeaking(false);
            return;
        }
        directSpeak = true;
        synthDone = true;
        activeId = "jarvis-direct-" + (++seq);
        int r;
        try {
            r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, (Bundle) null, activeId);
        } catch (Throwable t) {
            r = TextToSpeech.ERROR;
            Log.w(TAG, "tts: direct speak failed: " + t.getMessage());
        }
        if (r != TextToSpeech.SUCCESS) {
            directSpeak = false;
            activeId = "";
            setSpeaking(false);
            Log.w(TAG, "tts: direct speak result=" + r);
        } else {
            Log.i(TAG, "tts: direct speak started id=" + activeId);
        }
    }

    private void playBoosted(File file, int gen) {
        if (gen != generation) {
            deleteQuiet(file);
            return;
        }
        byte[] raw = null;
        try {
            raw = readAll(file);
        } catch (Throwable t) {
            Log.w(TAG, "tts: read wav failed: " + t.getMessage());
        }
        deleteQuiet(file);
        if (raw == null) {
            main.post(() -> fallbackDirect(activeText, gen, "read wav failed"));
            return;
        }
        WavData wav;
        try {
            wav = parseWav(raw);
        } catch (Throwable t) {
            Log.w(TAG, "tts: parse wav failed: " + t.getMessage());
            main.post(() -> fallbackDirect(activeText, gen, "parse wav failed"));
            return;
        }
        short[] boosted = boost(wav.pcm, wav.sampleRate, wav.channels);
        if (gen != generation) return;

        AudioDeviceInfo target = findGlassesOutput();
        if (target == null) {
            Log.w(TAG, "tts: glasses A2DP output not found — skipped (not playing on phone speaker)");
            if (gen == generation) setSpeaking(false);
            return;
        }
        int channelMask = wav.channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBuf = AudioTrack.getMinBufferSize(wav.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        int bufferSize = Math.max(minBuf > 0 ? minBuf : 4096, 8192);
        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(wav.sampleRate)
                            .setChannelMask(channelMask)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            try {
                track.setPreferredDevice(target);
            } catch (Throwable ignored) {
            }
            synchronized (trackLock) {
                if (gen != generation) {
                    safeRelease(track);
                    return;
                }
                currentTrack = track;
            }
            sampleRateForLog = wav.sampleRate;
            setSpeaking(true);
            track.play();
            Log.i(TAG, "tts: playing boosted wav sr=" + wav.sampleRate + " ch=" + wav.channels
                    + " samples=" + boosted.length + " durationMs="
                    + (int) (boosted.length * 1000L / Math.max(1, wav.channels * wav.sampleRate))
                    + " gainDrive=" + VOICE_DRIVE + " on " + target.getProductName());
            int written = 0;
            while (written < boosted.length && gen == generation) {
                int chunk = Math.min(2048, boosted.length - written);
                int n = track.write(boosted, written, chunk, AudioTrack.WRITE_BLOCKING);
                if (n <= 0) {
                    Log.w(TAG, "tts: AudioTrack.write error=" + n);
                    break;
                }
                written += n;
            }
            if (gen == generation && written > 0) {
                long totalFrames = written / Math.max(1, wav.channels);
                long deadline = System.currentTimeMillis()
                        + totalFrames * 1000L / Math.max(1, wav.sampleRate) + 1500L;
                while (gen == generation && System.currentTimeMillis() < deadline) {
                    int head = track.getPlaybackHeadPosition();
                    if (head >= totalFrames) break;
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "tts: play boosted failed: " + t.getMessage());
        } finally {
            synchronized (trackLock) {
                if (currentTrack == track) currentTrack = null;
            }
            safeRelease(track);
            if (gen == generation) setSpeaking(false);
        }
    }

    private AudioDeviceInfo findGlassesOutput() {
        try {
            AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return null;
            AudioDeviceInfo fallback = null;
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || t == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    String n = d.getProductName() == null ? "" : d.getProductName().toString().toUpperCase(Locale.ROOT);
                    if (n.contains("T200") || n.contains("484B")) {
                        return d;
                    }
                    if (fallback == null && t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                        fallback = d;
                    }
                }
            }
            return fallback;
        } catch (Throwable t) {
            return null;
        }
    }

    private void stopTrack() {
        synchronized (trackLock) {
            AudioTrack t = currentTrack;
            currentTrack = null;
            if (t != null) {
                try {
                    t.pause();
                    t.flush();
                } catch (Throwable ignored) {
                }
                safeRelease(t);
            }
        }
    }

    private static void safeRelease(AudioTrack t) {
        if (t == null) return;
        try {
            t.stop();
        } catch (Throwable ignored) {
        }
        try {
            t.release();
        } catch (Throwable ignored) {
        }
    }

    public void stop() {
        main.post(() -> {
            generation++;
            main.removeCallbacks(synthTimeout);
            activeId = "";
            pending = null;
            directSpeak = false;
            synthDone = false;
            cleanupActiveFile();
            stopTrack();
            try {
                if (tts != null) tts.stop();
            } catch (Throwable ignored) {
            }
            setSpeaking(false);
        });
    }

    public void shutdown() {
        main.removeCallbacks(synthTimeout);
        generation++;
        activeId = "";
        pending = null;
        cleanupActiveFile();
        stopTrack();
        setSpeaking(false);
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (Throwable ignored) {
        }
        tts = null;
        ready = false;
        try {
            player.shutdownNow();
        } catch (Throwable ignored) {
        }
    }

    private void cleanupActiveFile() {
        File f = activeFile;
        activeFile = null;
        deleteQuiet(f);
    }

    private static void deleteQuiet(File f) {
        try {
            if (f != null && f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String shorten(String s) {
        if (s == null) return "";
        return s.length() > 80 ? s.substring(0, 78) + "…" : s;
    }

    private static byte[] readAll(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 16 * 1024 * 1024) throw new Exception("WAV слишком большой");
            }
        }
        return bos.toByteArray();
    }

    private static final class WavData {
        short[] pcm;
        int sampleRate;
        int channels;
    }

    private static WavData parseWav(byte[] b) throws Exception {
        if (b == null || b.length < 44) throw new Exception("Слишком короткий WAV");
        String riff = new String(b, 0, 4, StandardCharsets.US_ASCII);
        String wave = new String(b, 8, 4, StandardCharsets.US_ASCII);
        if (!"RIFF".equals(riff) || !"WAVE".equals(wave)) {
            String head = new String(b, 0, Math.min(12, b.length), StandardCharsets.US_ASCII);
            throw new Exception("Не WAV-формат (" + head.replaceAll("[^\\x20-\\x7e]", ".") + ")");
        }
        int fmt = 0, channels = 1, sampleRate = 22050, bits = 16;
        int dataOff = -1, dataLen = 0;
        int pos = 12;
        while (pos + 8 <= b.length) {
            String id = new String(b, pos, 4, StandardCharsets.US_ASCII);
            int size = le32(b, pos + 4);
            pos += 8;
            if ("fmt ".equals(id) && pos + 16 <= b.length) {
                fmt = le16(b, pos);
                channels = le16(b, pos + 2);
                sampleRate = le32(b, pos + 4);
                bits = le16(b, pos + 14);
            } else if ("data".equals(id)) {
                dataOff = pos;
                int avail = b.length - pos;
                dataLen = size > 0 ? Math.min(size, avail) : avail;
                break;
            }
            if (size < 0) break;
            pos += size + (size & 1);
        }
        if (fmt != 1 || bits != 16 || channels < 1 || channels > 2) {
            throw new Exception("PCM16 только (fmt=" + fmt + " bits=" + bits + " ch=" + channels + ")");
        }
        if (dataOff < 0 || dataLen < 2) throw new Exception("Нет data-секции");
        int frames = dataLen / 2;
        short[] pcm = new short[frames];
        for (int i = 0; i < frames; i++) {
            int lo = b[dataOff + i * 2] & 0xFF;
            int hi = b[dataOff + i * 2 + 1];
            pcm[i] = (short) ((hi << 8) | lo);
        }
        WavData w = new WavData();
        w.pcm = pcm;
        w.sampleRate = sampleRate > 0 ? sampleRate : 22050;
        w.channels = channels;
        return w;
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    /**
     * Soft-saturation loudness maximizer: quiet parts get VOICE_DRIVE gain, peaks are smoothly
     * limited to OUTPUT_LIMIT, so speech RMS is noticeably louder than at standard full scale.
     */
    private static short[] boost(short[] pcm, int sampleRate, int channels) {
        short[] out = new short[pcm.length];
        double limit = OUTPUT_LIMIT;
        double drive = VOICE_DRIVE;
        int ch = Math.max(1, channels);
        for (int i = 0; i < pcm.length; i++) {
            double x = pcm[i] / 32768.0;
            double y = limit * Math.tanh(drive * x);
            int s = (int) Math.round(y * 32767.0);
            if (s > 32767) s = 32767;
            if (s < -32768) s = -32768;
            out[i] = (short) s;
        }
        return out;
    }
}

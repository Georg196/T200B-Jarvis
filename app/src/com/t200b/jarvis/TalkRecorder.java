package com.t200b.jarvis;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

/** Records a conversation from the glasses' Bluetooth headset microphone into a 16 kHz mono WAV. */
public final class TalkRecorder {
    private static final String TAG = "T200Jarvis";
    public static final int SAMPLE_RATE = 16000;
    public static final int MAX_SECONDS = 90;

    public interface Listener {
        void onAutoStop();
    }

    private final Context app;
    private final File wavFile;
    private final Listener listener;
    private Thread thread;
    private volatile boolean stopRequested;
    private volatile File result;
    private volatile String error;
    private volatile int peak;
    private volatile long dataBytes;
    private volatile String route = "";

    public TalkRecorder(Context context, File wavFile, Listener listener) {
        this.app = context.getApplicationContext();
        this.wavFile = wavFile;
        this.listener = listener;
    }

    public void start() {
        thread = new Thread(this::run, "jarvis-talk");
        thread.start();
    }

    public void stop() {
        stopRequested = true;
    }

    public boolean isRecording() {
        return thread != null && thread.isAlive() && !stopRequested;
    }

    public File stopAndGet(long timeoutMs) {
        stop();
        try {
            if (thread != null) {
                thread.join(timeoutMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return result;
    }

    public String getError() {
        return error;
    }

    public int getPeak() {
        return peak;
    }

    public long getDataBytes() {
        return dataBytes;
    }

    public String getRoute() {
        return route;
    }

    private void run() {
        AudioManager am = null;
        boolean commSet = false;
        boolean scoStarted = false;
        AudioRecord rec = null;
        FileOutputStream fos = null;
        long start = SystemClock.elapsedRealtime();
        try {
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw new Exception("Нет разрешения на микрофон (RECORD_AUDIO)");
            }
            //noinspection ResultOfMethodCallIgnored
            wavFile.getParentFile().mkdirs();
            am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                try {
                    am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                } catch (Throwable ignored) {
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        AudioDeviceInfo pick = null;
                        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                            int t = d.getType();
                            if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                                pick = d;
                                break;
                            }
                            if (pick == null && (t == AudioDeviceInfo.TYPE_BLE_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADSET)) {
                                pick = d;
                            }
                        }
                        if (pick != null) {
                            commSet = am.setCommunicationDevice(pick);
                            Log.i(TAG, "talk: setCommunicationDevice type=" + pick.getType() + " name="
                                    + pick.getProductName() + " ok=" + commSet);
                        } else {
                            Log.w(TAG, "talk: no bluetooth communication device in available list");
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "talk: setCommunicationDevice failed: " + t.getMessage());
                    }
                }
                if (!commSet) {
                    try {
                        am.startBluetoothSco();
                        am.setBluetoothScoOn(true);
                        scoStarted = true;
                    } catch (Throwable t) {
                        Log.w(TAG, "talk: startBluetoothSco failed: " + t.getMessage());
                    }
                }
            }
            try {
                Thread.sleep(900);
            } catch (InterruptedException e) {
                // continue
            }
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf * 2, 6400);
            AudioRecord r = null;
            try {
                r = new AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .build())
                        .setBufferSizeInBytes(bufSize)
                        .build();
            } catch (Throwable t) {
                Log.w(TAG, "talk: AudioRecord.Builder failed: " + t.getMessage());
            }
            if (r == null || r.getState() != AudioRecord.STATE_INITIALIZED) {
                if (r != null) {
                    try {
                        r.release();
                    } catch (Throwable ignored) {
                    }
                }
                r = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufSize);
            }
            if (r.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new Exception("AudioRecord не инициализирован");
            }
            rec = r;
            if (am != null) {
                try {
                    for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                        if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            boolean ok = rec.setPreferredDevice(d);
                            Log.i(TAG, "talk: setPreferredDevice SCO name=" + d.getProductName() + " ok=" + ok);
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new Exception("Не удалось начать запись");
            }
            try {
                AudioDeviceInfo rd = rec.getRoutedDevice();
                if (rd != null) {
                    route = rd.getType() + ":" + rd.getProductName();
                }
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "talk: recording started source=VOICE_COMMUNICATION routed=" + route + " sampleRate=" + SAMPLE_RATE);
            fos = new FileOutputStream(wavFile);
            fos.write(new byte[44]);
            byte[] buf = new byte[3200]; // 100 ms of PCM16 mono 16 kHz
            long lastLog = 0;
            while (!stopRequested) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) {
                    fos.write(buf, 0, n);
                    dataBytes += n;
                    for (int i = 0; i + 1 < n; i += 2) {
                        int s = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
                        if (s < 0) s = -s;
                        if (s > peak) peak = s;
                    }
                    long elapsed = SystemClock.elapsedRealtime() - start;
                    if (elapsed - lastLog > 5000) {
                        lastLog = elapsed;
                        Log.i(TAG, "talk: recording " + elapsed + "ms bytes=" + dataBytes + " peak=" + peak);
                    }
                    if (elapsed >= MAX_SECONDS * 1000L) {
                        Log.i(TAG, "talk: auto stop at " + MAX_SECONDS + "s");
                        if (listener != null) {
                            listener.onAutoStop();
                        }
                        break;
                    }
                } else if (n < 0) {
                    Log.w(TAG, "talk: AudioRecord read error " + n);
                    break;
                }
            }
        } catch (Throwable t) {
            error = t.getMessage() == null ? t.toString() : t.getMessage();
            Log.e(TAG, "talk: recording error: " + error, t);
        } finally {
            if (fos != null) {
                try {
                    fos.flush();
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
            if (rec != null) {
                try {
                    if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        rec.stop();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    rec.release();
                } catch (Throwable ignored) {
                }
            }
            if (am != null) {
                try {
                    if (Build.VERSION.SDK_INT >= 31 && commSet) {
                        am.clearCommunicationDevice();
                    }
                } catch (Throwable ignored) {
                }
                try {
                    if (scoStarted) {
                        am.stopBluetoothSco();
                        am.setBluetoothScoOn(false);
                    }
                } catch (Throwable ignored) {
                }
                try {
                    am.setMode(AudioManager.MODE_NORMAL);
                } catch (Throwable ignored) {
                }
            }
            long durMs = SystemClock.elapsedRealtime() - start;
            Log.i(TAG, "talk: recording finished bytes=" + dataBytes + " (~" + (dataBytes / (SAMPLE_RATE * 2)) + "s) peak="
                    + peak + " routed=" + route + " tookMs=" + durMs + " error=" + error);
            if (error == null && dataBytes >= 16000) { // at least ~0.5 s
                try {
                    patchWavHeader(wavFile, dataBytes);
                    result = wavFile;
                } catch (Throwable t) {
                    error = "WAV header: " + t.getMessage();
                    Log.e(TAG, "talk: wav header failed", t);
                }
            } else if (error == null) {
                error = "Слишком короткая запись разговора";
            }
        }
    }

    private static void patchWavHeader(File file, long dataLen) throws Exception {
        byte[] h = wavHeader(dataLen);
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.seek(0);
            raf.write(h);
            raf.setLength(44 + dataLen);
        }
    }

    private static byte[] wavHeader(long dataLen) {
        int byteRate = SAMPLE_RATE * 2;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        b.putInt((int) (36 + dataLen));
        b.put("WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) 1);
        b.putInt(SAMPLE_RATE);
        b.putInt(byteRate);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        b.putInt((int) dataLen);
        return b.array();
    }
}

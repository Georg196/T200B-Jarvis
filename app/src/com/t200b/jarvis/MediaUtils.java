package com.t200b.jarvis;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Image compression and video frame extraction helpers. */
public final class MediaUtils {
    private static final String TAG = "T200Jarvis";

    private MediaUtils() {
    }

    public static void saveBytes(File file, byte[] data) throws IOException {
        File parent = file.getParentFile();
        if (parent != null) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
        }
    }

    /** Decodes src, scales down so the longest side is <= maxDim and returns JPEG bytes. */
    public static byte[] compressImageToBytes(File src, int maxDim, int quality) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IOException("Не удалось декодировать изображение " + src.getName());
        }
        int sample = 1;
        int longSide = Math.max(bounds.outWidth, bounds.outHeight);
        while (longSide / (sample * 2) >= maxDim) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
        if (bmp == null) {
            throw new IOException("Не удалось декодировать изображение " + src.getName());
        }
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int max = Math.max(w, h);
            if (max > maxDim) {
                float scale = (float) maxDim / (float) max;
                int nw = Math.max(1, Math.round(w * scale));
                int nh = Math.max(1, Math.round(h * scale));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                if (scaled != bmp) {
                    bmp.recycle();
                    bmp = scaled;
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)) {
                throw new IOException("Сжатие JPEG не удалось");
            }
            return bos.toByteArray();
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    /** Extracts up to maxFrames JPEG frames evenly spread over the video. */
    public static List<File> extractVideoFrames(File video, File outDir, int maxFrames) throws IOException {
        List<File> out = new ArrayList<>();
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(video.getAbsolutePath());
            String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durMs = 4000L;
            try {
                if (durStr != null) {
                    durMs = Long.parseLong(durStr.trim());
                }
            } catch (Throwable ignored) {
            }
            if (durMs <= 0) {
                durMs = 4000L;
            }
            int count = durMs < 2200L ? 3 : durMs < 6000L ? 4 : 6;
            count = Math.min(count, maxFrames);
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
            for (int i = 0; i < count; i++) {
                double frac = 0.06 + 0.88 * (i + 0.5) / count;
                long tMs = (long) (durMs * frac);
                if (tMs >= durMs) {
                    tMs = Math.max(0, durMs - 80);
                }
                Bitmap bmp = null;
                try {
                    bmp = mmr.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                } catch (Throwable ignored) {
                }
                if (bmp == null) {
                    try {
                        bmp = mmr.getFrameAtTime(tMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } catch (Throwable ignored) {
                    }
                }
                if (bmp == null) {
                    continue;
                }
                try {
                    int w = bmp.getWidth();
                    int h = bmp.getHeight();
                    int max = Math.max(w, h);
                    int maxDim = 1280;
                    if (max > maxDim) {
                        float scale = (float) maxDim / (float) max;
                        Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * scale)),
                                Math.max(1, Math.round(h * scale)), true);
                        if (scaled != bmp) {
                            bmp.recycle();
                            bmp = scaled;
                        }
                    }
                    File f = new File(outDir, "frame_" + (i + 1) + ".jpg");
                    try (FileOutputStream fos = new FileOutputStream(f)) {
                        bmp.compress(Bitmap.CompressFormat.JPEG, 82, fos);
                    }
                    out.add(f);
                    Log.i(TAG, "frame " + (i + 1) + " at " + tMs + "ms -> " + bmp.getWidth() + "x" + bmp.getHeight()
                            + " " + f.length() + "B");
                } finally {
                    if (bmp != null && !bmp.isRecycled()) {
                        bmp.recycle();
                    }
                }
            }
        } finally {
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
        if (out.isEmpty()) {
            throw new IOException("Не удалось извлечь кадры из видео");
        }
        return out;
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " Б";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f КБ", bytes / 1024.0);
        return String.format(java.util.Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0));
    }
}

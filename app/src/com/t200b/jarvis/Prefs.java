package com.t200b.jarvis;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** AI settings kept on the phone (SharedPreferences); seeded once from assets/ai_config.json. */
public final class Prefs {
    private static final String TAG = "T200Jarvis";
    private static final String SP = "jarvis";

    public String baseUrl = "https://opencode.ai/inference/go/openai/v1";
    public String apiKey = "";
    public String chatModel = "deepseek-v4.1-flash";
    public String fallbackModels = "glm-5.3-flash,qwen3.8-flash";
    public String audioModel = "mimo-v2.6-flash";
    public String ocrModel = "glm-5.3-flash";
    public String sessionId = "";
    public int ttsVolume = -1;
    public boolean ttsEnabled = true;
    public boolean bubbleEnabled = false;
    public boolean shutterSound = true;
    public int autoIntervalSec = 15;
    public String autoMode = "what";
    public String lastSsid = "";



    public static Prefs load(Context context) {
        Context app = context.getApplicationContext();
        SharedPreferences sp = app.getSharedPreferences(SP, Context.MODE_PRIVATE);
        Prefs p = new Prefs();
        p.baseUrl = sp.getString("base_url", p.baseUrl);
        p.apiKey = sp.getString("api_key", p.apiKey);
        p.chatModel = sp.getString("chat_model", p.chatModel);
        p.fallbackModels = sp.getString("fallback_models", p.fallbackModels);
        p.audioModel = sp.getString("audio_model", p.audioModel);
        p.ocrModel = sp.getString("ocr_model", p.ocrModel);
        p.ttsVolume = sp.getInt("tts_volume", -1);
        p.sessionId = sp.getString("session_id", "");
        p.ttsEnabled = sp.getBoolean("tts_enabled", true);
        p.bubbleEnabled = sp.getBoolean("bubble_enabled", false);
        p.shutterSound = sp.getBoolean("shutter_sound", true);
        p.autoIntervalSec = sp.getInt("auto_interval_sec", 15);
        p.autoMode = sp.getString("auto_mode", "what");
        p.lastSsid = sp.getString("last_ssid", "");
        if (p.sessionId == null || p.sessionId.trim().isEmpty()) {
            p.sessionId = "t200b-jarvis-" + UUID.randomUUID();
            sp.edit().putString("session_id", p.sessionId).apply();
        }
        if (!sp.getBoolean("seeded", false)) {
            applyJsonFile(app, p, readAsset(app, "ai_config.json"));
            sp.edit().putBoolean("seeded", true).apply();
            p.save(app);
        }
        File ext = new File(app.getExternalFilesDir(null), "ai_config.json");
        if (ext.exists()) {
            applyJsonFile(app, p, readFile(ext));
            p.save(app);
            //noinspection ResultOfMethodCallIgnored
            ext.delete();
        }
        return p;
    }

    public void save(Context context) {
        context.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
                .putString("base_url", trim(baseUrl))
                .putString("api_key", trim(apiKey))
                .putString("chat_model", trim(chatModel))
                .putString("fallback_models", trim(fallbackModels))
                .putString("audio_model", trim(audioModel))
                .putString("ocr_model", trim(ocrModel))
                .putInt("tts_volume", ttsVolume)
                .putString("session_id", trim(sessionId))
                .putBoolean("tts_enabled", ttsEnabled)
                .putBoolean("bubble_enabled", bubbleEnabled)
                .putBoolean("shutter_sound", shutterSound)
                .putInt("auto_interval_sec", autoIntervalSec)
                .putString("auto_mode", trim(autoMode))
                .putString("last_ssid", trim(lastSsid))
                .apply();
    }

    public List<String> models() {
        List<String> out = new ArrayList<>();
        addModel(out, chatModel);
        if (fallbackModels != null) {
            for (String s : fallbackModels.split("[,;\\n]")) {
                addModel(out, s);
            }
        }
        return out;
    }

    /** OCR model first (for reading test questions), then the vision chat model and fallbacks. */
    public List<String> ocrModels() {
        List<String> out = new ArrayList<>();
        addModel(out, ocrModel);
        addModel(out, chatModel);
        if (fallbackModels != null) {
            for (String s : fallbackModels.split("[,;\\n]")) {
                addModel(out, s);
            }
        }
        return out;
    }

    public List<String> audioModels() {
        List<String> out = new ArrayList<>();
        addModel(out, audioModel);
        addModel(out, "mimo-v2.6-pro");
        return out;
    }

    private static void addModel(List<String> out, String m) {
        if (m == null) {
            return;
        }
        String v = m.trim();
        if (!v.isEmpty() && !out.contains(v)) {
            out.add(v);
        }
    }

    private static void applyJsonFile(Context app, Prefs p, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return;
        }
        try {
            JSONObject j = new JSONObject(raw);
            if (j.has("base_url")) p.baseUrl = j.optString("base_url", p.baseUrl);
            if (j.has("api_key")) p.apiKey = j.optString("api_key", p.apiKey);
            if (j.has("chat_model")) p.chatModel = j.optString("chat_model", p.chatModel);
            if (j.has("fallback_models")) p.fallbackModels = j.optString("fallback_models", p.fallbackModels);
            if (j.has("audio_model")) p.audioModel = j.optString("audio_model", p.audioModel);
            if (j.has("ocr_model")) p.ocrModel = j.optString("ocr_model", p.ocrModel);
            if (j.has("tts_volume")) p.ttsVolume = j.optInt("tts_volume", p.ttsVolume);
            if (j.has("session_id")) p.sessionId = j.optString("session_id", p.sessionId);
            if (j.has("tts_enabled")) p.ttsEnabled = j.optBoolean("tts_enabled", p.ttsEnabled);
            if (j.has("bubble_enabled")) p.bubbleEnabled = j.optBoolean("bubble_enabled", p.bubbleEnabled);
            if (j.has("shutter_sound")) p.shutterSound = j.optBoolean("shutter_sound", p.shutterSound);
            if (j.has("auto_interval_sec")) p.autoIntervalSec = j.optInt("auto_interval_sec", p.autoIntervalSec);
            if (j.has("auto_mode")) p.autoMode = j.optString("auto_mode", p.autoMode);
            if (j.has("last_ssid")) p.lastSsid = j.optString("last_ssid", p.lastSsid);
            Log.i(TAG, "prefs: imported ai_config.json (model=" + p.chatModel + ", key="
                    + (p.apiKey == null || p.apiKey.isEmpty() ? "empty" : "set") + ")");
        } catch (Throwable t) {
            Log.w(TAG, "prefs: bad ai_config.json: " + t.getMessage());
        }
    }

    private static String readAsset(Context app, String name) {
        try (java.io.InputStream in = app.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readFile(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    public boolean isOpenCodeGo() {
        return baseUrl != null && baseUrl.toLowerCase(Locale.ROOT).contains("opencode.ai");
    }
}

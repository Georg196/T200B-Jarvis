package com.t200b.jarvis;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** OpenAI-compatible vision + audio chat client (OpenCode Go / OpenRouter / any compatible endpoint). */
public final class VisionClient {
    private static final String TAG = "T200Jarvis";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0 Safari/537.36";
    private static final String SYSTEM_PROMPT = "Ты — Джарвис, дружелюбный и умный голосовой помощник в умных очках "
            + "с камерой и микрофоном. Отвечай на русском языке кратко и по делу, без markdown, без списков "
            + "и без эмодзи, потому что твой ответ читается вслух.";

    private VisionClient() {
    }

    public static String ask(Prefs cfg, List<File> images, String mode, String question) throws Exception {
        if (cfg.apiKey == null || cfg.apiKey.trim().isEmpty()) {
            throw new Exception("В настройках не задан API-ключ");
        }
        if (images == null || images.isEmpty()) {
            throw new Exception("Нет изображения для вопроса");
        }
        boolean many = images.size() > 1;
        String q = question == null ? "" : question.trim();
        String m = mode == null ? "what" : mode;
        StringBuilder prompt = new StringBuilder();
        boolean detailed = false;
        if ("answer".equals(m)) {
            if (many) {
                prompt.append("На этих кадрах из видео показан вопрос с вариантами ответа. ");
            } else {
                prompt.append("На изображении вопрос с вариантами ответа (тест или задание). ");
            }
            prompt.append("Определи правильный вариант и ответь ТОЛЬКО его буквой или номером (например: Б), ")
                    .append("без текста варианта и без пояснений. ")
                    .append("Если вариантов ответа нет, но есть вопрос — кратко ответь на него. ")
                    .append("Если вопроса нет — скажи, что изображено, 1–2 предложениями.");
            detailed = true;
        } else if ("document".equals(m)) {
            prompt.append(many ? "Это кадры из видео с документом или экраном. " : "На изображении документ, книга или экран. ")
                    .append("Прочитай текст и кратко перескажи главное по-русски (1–3 предложения). ")
                    .append("Если на изображении есть вопрос или задание — дай ответ, а если это тест с вариантами — ")
                    .append("назови букву правильного варианта.");
            detailed = true;
        } else if (!q.isEmpty()) {
            if (many) {
                prompt.append("Это кадры из короткого видео, расположенные по порядку. ");
            }
            prompt.append("Вопрос пользователя: ").append(q)
                    .append("\nОтветь кратко по-русски, опираясь на изображение.");
            detailed = true;
        } else if (many) {
            prompt.append("Это кадры из короткого видео по порядку. Что происходит на видео? ")
                    .append("Кратко опиши по-русски, 1–2 предложения.");
        } else {
            prompt.append("Что это? Определи, что изображено перед камерой, и назови это кратко и понятно по-русски. ")
                    .append("Если это текст или вопрос — прочитай суть и ответь по делу. 1–2 предложения.");
        }

        int maxDim = detailed ? 2200 : 1600;
        int quality = detailed ? 88 : 85;
        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text", prompt.toString()));
        int added = 0;
        for (File f : images) {
            if (f == null || !f.exists()) {
                continue;
            }
            byte[] jpeg = MediaUtils.compressImageToBytes(f, maxDim, quality);
            String url = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP);
            JSONObject block = new JSONObject();
            block.put("type", "image_url");
            block.put("image_url", new JSONObject().put("url", url));
            content.put(block);
            added++;
            Log.i(TAG, "ai: image " + f.getName() + " -> " + jpeg.length + "B (maxDim=" + maxDim + ")");
        }
        if (added == 0) {
            throw new Exception("Файлы изображений не найдены");
        }

        Exception last = null;
        for (String model : cfg.models()) {
            try {
                Log.i(TAG, "ai: asking model " + model + " (" + added + " img, mode=" + m + ")");
                String answer = postWithRetry(cfg, model, content, true);
                if (answer != null && !answer.trim().isEmpty()) {
                    Log.i(TAG, "ai: answer from " + model + ": " + answer);
                    return answer.trim();
                }
                last = new Exception("Пустой ответ модели " + model);
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "ai: model " + model + " failed: " + e.getMessage());
            }
        }
        throw new Exception(last != null && last.getMessage() != null ? last.getMessage() : "ИИ недоступен");
    }

    /** Sends a WAV recording to an audio-capable model for transcription, summary and logic analysis. */
    public static String askAudio(Prefs cfg, File wav, long seconds) throws Exception {
        if (cfg.apiKey == null || cfg.apiKey.trim().isEmpty()) {
            throw new Exception("В настройках не задан API-ключ");
        }
        if (wav == null || !wav.exists() || wav.length() < 1000) {
            throw new Exception("Запись разговора пустая");
        }
        byte[] bytes = new byte[(int) Math.min(wav.length(), 25L * 1024 * 1024)];
        try (java.io.FileInputStream in = new java.io.FileInputStream(wav)) {
            int off = 0;
            while (off < bytes.length) {
                int n = in.read(bytes, off, bytes.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off < bytes.length) {
                bytes = java.util.Arrays.copyOf(bytes, off);
            }
        }
        String prompt = "Прослушай запись разговора (длительность около " + Math.max(1, seconds) + " сек). "
                + "Сделай краткое резюме разговора по-русски (2–3 предложения), затем проанализируй логику оппонента: "
                + "какие аргументы он приводит, где они сильные или слабые, есть ли логические ошибки или манипуляции. "
                + "Пиши без markdown, без списков и эмодзи, 4–6 предложений, чтобы ответ можно было прочитать вслух.";
        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text", prompt));
        JSONObject audio = new JSONObject();
        audio.put("data", Base64.encodeToString(bytes, Base64.NO_WRAP));
        audio.put("format", "wav");
        content.put(new JSONObject().put("type", "input_audio").put("input_audio", audio));
        Exception last = null;
        for (String model : cfg.audioModels()) {
            try {
                Log.i(TAG, "ai: asking audio model " + model + " (" + bytes.length + "B wav)");
                String answer = postWithRetry(cfg, model, content, false);
                if (answer != null && !answer.trim().isEmpty()) {
                    Log.i(TAG, "ai: audio answer from " + model + ": " + answer);
                    return answer.trim();
                }
                last = new Exception("Пустой ответ модели " + model);
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "ai: audio model " + model + " failed: " + e.getMessage());
            }
        }
        throw new Exception(last != null && last.getMessage() != null ? last.getMessage() : "ИИ недоступен");
    }

    /**
     * Reads a test/exam question from the photo: returns {"question":"...","options":[{"n":1,"text":"..."}]}.
     * Used together with the offline PDD database so the answer number comes from the DB, not from the LLM's reasoning.
     */
    public static JSONObject readQuestion(Prefs cfg, File image) throws Exception {
        if (cfg.apiKey == null || cfg.apiKey.trim().isEmpty()) {
            throw new Exception("В настройках не задан API-ключ");
        }
        if (image == null || !image.exists()) {
            throw new Exception("Файл изображения не найден");
        }
        String prompt = "На изображении вопрос теста или экзамена с пронумерованными вариантами ответа. "
                + "Перепиши дословно текст вопроса и каждый видимый вариант ответа вместе с его номером на экране. "
                + "Не решай. Верни ТОЛЬКО JSON без markdown: "
                + "{\"question\":\"<текст>\",\"options\":[{\"n\":1,\"text\":\"<вариант 1>\"},{\"n\":2,\"text\":\"<вариант 2>\"}]}. "
                + "Если номера не видны — нумеруй по порядку сверху вниз.";
        byte[] jpeg = MediaUtils.compressImageToBytes(image, 1700, 84);
        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text", prompt));
        JSONObject img = new JSONObject();
        img.put("type", "image_url");
        img.put("image_url", new JSONObject().put("url", "data:image/jpeg;base64,"
                + Base64.encodeToString(jpeg, Base64.NO_WRAP)));
        content.put(img);
        Exception last = null;
        for (String model : cfg.ocrModels()) {
            try {
                // deepseek-v4.1-flash spends ~2.5k tokens on reasoning even at "low" effort,
                // so the OCR request needs a generous max_tokens or the content comes back empty.
                String txt = postWithRetry(cfg, model, content, true, 5000);
                JSONObject obj = extractJsonObject(txt);
                if (obj != null && obj.optString("question", "").trim().length() >= 3) {
                    Log.i(TAG, "ai: OCR " + model + " -> " + txt.replace('\n', ' ').substring(0, Math.min(300, txt.length())));
                    return obj;
                }
                last = new Exception("OCR: не JSON (" + (txt == null ? "" : txt.substring(0, Math.min(120, txt.length()))) + ")");
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "ai: OCR model " + model + " failed: " + e.getMessage());
            }
        }
        throw last != null ? last : new Exception("OCR недоступен");
    }

    /**
     * OCR for "Tests" mode: finds all test tasks on the photo.
     * Returns a JSONArray of {"label":"Задание 1", "question":"...", "options":[{"label":"1","text":"..."}]}
     * (empty array when the photo has no test question).
     */
    public static JSONArray readTasks(Prefs cfg, File image) throws Exception {
        if (cfg.apiKey == null || cfg.apiKey.trim().isEmpty()) {
            throw new Exception("В настройках не задан API-ключ");
        }
        if (image == null || !image.exists()) {
            throw new Exception("Файл изображения не найден");
        }
        String prompt = "На изображении страница теста или экзамена. Найди ВСЕ вопросы с вариантами ответов "
                + "(одно или несколько заданий). Для каждого задания перепиши дословно: его номер/название, если видно "
                + "(например «Задание 1», «Вопрос 4»), текст вопроса и каждый вариант ответа вместе с его обозначением "
                + "на экране (цифра 1/2/3 или буква А/Б/В/A/B/C). Не решай. "
                + "Верни ТОЛЬКО JSON без markdown: {\"tasks\":[{\"label\":\"Задание 1\",\"question\":\"<текст вопроса>\","
                + "\"options\":[{\"label\":\"1\",\"text\":\"<вариант>\"},{\"label\":\"2\",\"text\":\"<вариант>\"}]}]}. "
                + "Если на изображении нет тестового вопроса с вариантами ответов — верни {\"tasks\":[]}.";
        byte[] jpeg = MediaUtils.compressImageToBytes(image, 1700, 84);
        JSONArray content = new JSONArray();
        content.put(new JSONObject().put("type", "text").put("text", prompt));
        JSONObject img = new JSONObject();
        img.put("type", "image_url");
        img.put("image_url", new JSONObject().put("url", "data:image/jpeg;base64,"
                + Base64.encodeToString(jpeg, Base64.NO_WRAP)));
        content.put(img);
        Exception last = null;
        for (String model : cfg.ocrModels()) {
            try {
                String txt = postWithRetry(cfg, model, content, true, 5000);
                JSONObject obj = extractJsonObject(txt);
                if (obj != null) {
                    JSONArray tasks = obj.optJSONArray("tasks");
                    if (tasks != null) {
                        Log.i(TAG, "ai: OCR tasks " + model + " -> " + tasks.length() + " " + txt.replace('\n', ' ').substring(0, Math.min(300, txt.length())));
                        return tasks;
                    }
                    if (obj.optString("question", "").trim().length() >= 3) {
                        // legacy single-task shape
                        JSONArray arr = new JSONArray();
                        arr.put(obj);
                        return arr;
                    }
                    if (txt.replace(" ", "").contains("\"tasks\":[]")) {
                        return new JSONArray();
                    }
                }
                last = new Exception("OCR: не JSON (" + (txt == null ? "" : txt.substring(0, Math.min(120, txt.length()))) + ")");
            } catch (Exception e) {
                last = e;
                Log.w(TAG, "ai: OCR tasks model " + model + " failed: " + e.getMessage());
            }
        }
        throw last != null ? last : new Exception("OCR недоступен");
    }

    private static JSONObject extractJsonObject(String text) {
        if (text == null) return null;
        String s = text.trim();
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) {
            return null;
        }
        try {
            return new JSONObject(s.substring(a, b + 1));
        } catch (Throwable t) {
            return null;
        }
    }

    private static String postWithRetry(Prefs cfg, String model, JSONArray content, boolean allowReasoningLow)
            throws Exception {
        return postWithRetry(cfg, model, content, allowReasoningLow, 1400);
    }

    private static String postWithRetry(Prefs cfg, String model, JSONArray content, boolean allowReasoningLow,
                                        int maxTokens) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return postChat(cfg, model, content, allowReasoningLow, maxTokens);
            } catch (Exception e) {
                last = e;
                String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
                boolean transientErr = m.contains("abort") || m.contains("timed out") || m.contains("timeout")
                        || m.contains("reset") || m.contains("refused") || m.contains("unable to resolve")
                        || m.contains("failed to connect") || m.contains("broken pipe") || m.contains("eof");
                if (attempt < 3 && transientErr) {
                    Log.w(TAG, "ai: transient error (" + e.getMessage() + "), retry " + attempt + " " + model);
                    try {
                        Thread.sleep(1300L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    continue;
                }
                throw e;
            }
        }
        throw last != null ? last : new Exception("ИИ недоступен");
    }

    private static String postChat(Prefs cfg, String model, JSONArray userContent, boolean allowReasoningLow,
                                   int maxTokens) throws Exception {
        JSONObject req = new JSONObject();
        req.put("model", model);
        req.put("temperature", 0.2);
        req.put("max_tokens", maxTokens);
        if (allowReasoningLow) {
            String ml = model.toLowerCase(java.util.Locale.ROOT);
            if (ml.contains("deepseek") || ml.contains("qwen")) {
                req.put("reasoning_effort", "low");
            }
        }
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
        messages.put(new JSONObject().put("role", "user").put("content", userContent));
        req.put("messages", messages);

        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) {
            throw new Exception("Не задан Base URL");
        }
        URL url = new URL(base + "/chat/completions");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(150000);
        conn.setDoOutput(true);
        conn.setUseCaches(false);
        conn.setRequestProperty("Authorization", "Bearer " + cfg.apiKey.trim());
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", UA);
        if (cfg.isOpenCodeGo() && cfg.sessionId != null && !cfg.sessionId.trim().isEmpty()) {
            conn.setRequestProperty("x-opencode-session", cfg.sessionId.trim());
        }
        byte[] body = req.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body);
        }
        int code = conn.getResponseCode();
        InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (stream != null) {
            try (InputStream in = stream) {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0 && buf.size() < 3_000_000) {
                    buf.write(b, 0, n);
                }
            }
        }
        String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        if (code < 200 || code >= 300) {
            String shortMsg = text.length() > 220 ? text.substring(0, 220) : text;
            throw new Exception("HTTP " + code + ": " + shortMsg);
        }
        JSONObject json = new JSONObject(text);
        JSONArray choices = json.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            throw new Exception("Пустой ответ модели");
        }
        JSONObject choice = choices.optJSONObject(0);
        JSONObject message = choice == null ? null : choice.optJSONObject("message");
        String answer = "";
        if (message != null) {
            Object c = message.opt("content");
            if (c instanceof String) {
                answer = ((String) c).trim();
            }
        }
        if ("null".equalsIgnoreCase(answer)) {
            answer = "";
        }
        answer = cleanAnswer(answer);
        if (answer.isEmpty()) {
            String finish = choice == null ? "" : choice.optString("finish_reason", "");
            throw new Exception("Модель вернула пустой ответ (finish=" + finish + ")");
        }
        return answer;
    }

    public static String cleanAnswer(String s) {
        if (s == null) return "";
        String out = s.replace("**", "").replace("__", "").replace("`", "");
        out = out.replaceAll("(?m)^\\s*[#*•\\-]+\\s*", "");
        out = out.replaceAll("\\s+", " ").trim();
        return out;
    }
}

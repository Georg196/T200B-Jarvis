package com.t200b.jarvis;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Offline database of official Russian PDD exam tickets (categories A/B, 40 tickets,
 * ~790 questions with correct answers) used to answer "Tests" mode reliably:
 * the vision model only transcribes the question + options, the answer number is
 * looked up locally in this database.
 */
public final class PddDb {
    private static final String TAG = "T200Jarvis";
    private static final Set<String> STOP = new HashSet<>();

    static {
        // NB: "не" must NOT be a stop word — "Обязан" vs "Не обязан" differ only by it.
        String[] sw = {"и", "в", "на", "что", "как", "с", "по", "для", "или", "а", "о", "от", "до", "за",
                "при", "это", "вы", "вас", "вам", "его", "она", "они", "если", "то", "же", "но", "из", "у",
                "к", "во", "со", "ли", "бы", "через", "чем", "об"};
        for (String s : sw) {
            STOP.add(s);
        }
    }

    public static final class Entry {
        String ticket;
        String question;
        String[] answers;
        int correct;

        Set<String> qTokens;
        List<Set<String>> aTokens;
    }

    public static final class MatchResult {
        public int answerN;
        public int chosenIndex = -1;
        /** Label of the chosen option as printed on screen ("1", "А", "Б", ...). */
        public String answerLabel = "";
        public float confidence;
        public float qScore;
        public float optScore;
        public String ticket;
        public String dbQuestion;
        public String correctText;
        public String ocrText;

        @Override
        public String toString() {
            return "answerN=" + answerN + " conf=" + confidence + " q=" + qScore + " opt=" + optScore
                    + " [" + ticket + "] " + correctText;
        }
    }

    private static volatile List<Entry> entries;
    private static volatile boolean loading;
    private static volatile int customCount;

    private PddDb() {
    }

    public static int size() {
        List<Entry> e = entries;
        return e == null ? 0 : e.size();
    }

    public static int customCount() {
        return customCount;
    }

    public static int pddCount() {
        return size() - customCount;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream input = in) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = input.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static JSONArray extractArray(String raw) throws Exception {
        String t = raw == null ? "" : raw.trim();
        if (t.startsWith("\uFEFF")) {
            t = t.substring(1);
        }
        if (t.startsWith("[")) {
            return new JSONArray(t);
        }
        int a = t.indexOf('[');
        int b = t.lastIndexOf(']');
        if (a >= 0 && b > a) {
            return new JSONArray(t.substring(a, b + 1));
        }
        JSONObject obj = new JSONObject(t);
        JSONArray arr = obj.optJSONArray("questions");
        if (arr == null) arr = obj.optJSONArray("questions_list");
        if (arr == null) arr = obj.optJSONArray("items");
        if (arr == null) arr = obj.optJSONArray("tests");
        if (arr == null) throw new Exception("Ожидается JSON-массив вопросов");
        return arr;
    }

    private static List<Entry> parseEntries(JSONArray arr) {
        List<Entry> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String q = firstNonEmpty(o, "q", "question", "вопрос", "text");
            JSONArray a = o.optJSONArray("a");
            if (a == null) a = o.optJSONArray("options");
            if (a == null) a = o.optJSONArray("answers");
            if (a == null || a.length() == 0 || q.trim().isEmpty()) continue;
            int len = a.length();
            String[] answers = new String[len];
            for (int j = 0; j < len; j++) {
                Object it = a.opt(j);
                if (it instanceof JSONObject) {
                    JSONObject ao = (JSONObject) it;
                    String txt = firstNonEmpty(ao, "text", "answer_text", "answer", "вариант");
                    answers[j] = txt;
                } else {
                    answers[j] = it == null ? "" : String.valueOf(it);
                }
            }
            int c = -1;
            if (o.has("c")) {
                c = o.optInt("c", -1); // 0-based index
            } else if (o.has("correct")) {
                Object cv = o.opt("correct");
                if (cv instanceof Number) {
                    c = ((Number) cv).intValue(); // 0-based index
                } else if (cv instanceof Boolean) {
                    c = ((Boolean) cv) ? 0 : 1;
                } else if (cv instanceof String) {
                    String s = ((String) cv).trim();
                    if (s.matches("\\d+")) {
                        c = Integer.parseInt(s); // 0-based index
                    } else {
                        c = letterIndex(s);
                    }
                }
            } else if (o.has("answer")) {
                Object av = o.opt("answer");
                if (av instanceof Number) {
                    c = ((Number) av).intValue() - 1; // 1-based number (as in tests)
                } else if (av instanceof String) {
                    String s = ((String) av).trim();
                    if (s.matches("\\d+")) {
                        c = Integer.parseInt(s) - 1;
                    } else {
                        c = letterIndex(s);
                    }
                }
            }
            if (c < 0 || c >= len) {
                // fallback: look for answer object with is_correct (PDD format)
                for (int j = 0; j < len; j++) {
                    Object it = a.opt(j);
                    if (it instanceof JSONObject && ((JSONObject) it).optBoolean("is_correct", false)) {
                        c = j;
                        break;
                    }
                }
            }
            if (c < 0 || c >= len) continue;
            Entry e = new Entry();
            e.ticket = firstNonEmpty(o, "t", "ticket", "title", "label");
            if (e.ticket.trim().isEmpty()) e.ticket = "Свой вопрос " + (list.size() + 1);
            e.question = q.trim();
            e.answers = answers;
            e.correct = c;
            e.qTokens = tokens(e.question);
            e.aTokens = new ArrayList<>(len);
            for (String ans : answers) {
                e.aTokens.add(tokens(ans));
            }
            list.add(e);
        }
        return list;
    }

    private static int letterIndex(String raw) {
        if (raw == null) return -1;
        String s = raw.trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
        if (s.isEmpty()) return -1;
        switch (s.charAt(0)) {
            case 'а': case 'a': return 0;
            case 'б': case 'b': return 1;
            case 'в': case 'c': return 2;
            case 'г': case 'd': return 3;
            case 'д': case 'e': return 4;
            default: return -1;
        }
    }

    private static String firstNonEmpty(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, "");
            if (v != null && !v.trim().isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static void reload(Context context) {
        List<Entry> list = new ArrayList<>();
        try {
            AssetManager am = context.getApplicationContext().getAssets();
            list.addAll(parseEntries(new JSONArray(readAll(am.open("pdd_ab.json")))));
        } catch (Throwable t) {
            Log.e(TAG, "pdd: asset load failed: " + t.getMessage(), t);
        }
        int custom = 0;
        try {
            File f = new File(context.getFilesDir(), "custom_tests.json");
            if (f.exists()) {
                List<Entry> c = parseEntries(extractArray(readAll(new java.io.FileInputStream(f))));
                custom = c.size();
                list.addAll(c);
            }
        } catch (Throwable t) {
            Log.w(TAG, "pdd: custom DB load failed: " + t.getMessage());
        }
        entries = list;
        customCount = custom;
        Log.i(TAG, "pdd: loaded DB questions=" + list.size() + " (pdd=" + (list.size() - custom) + ", custom=" + custom + ")");
    }

    public static synchronized void load(Context context) {
        if (entries != null || loading) {
            return;
        }
        loading = true;
        try {
            reload(context);
        } finally {
            loading = false;
        }
    }

    /**
     * Imports user's own test questions with answers (JSON array). Accepted fields per item:
     * question/q, options/a/answers, and c (0-based index) or answer (1-based number) or correct (letter/number).
     * Returns the number of imported questions.
     */
    public static synchronized int importCustom(Context context, String raw) throws Exception {
        JSONArray arr = extractArray(raw);
        List<Entry> list = parseEntries(arr);
        if (list.isEmpty()) {
            throw new Exception("В файле не найдено ни одного вопроса с вариантами и правильным ответом");
        }
        JSONArray clean = new JSONArray();
        for (Entry e : list) {
            JSONObject o = new JSONObject();
            o.put("t", e.ticket);
            o.put("q", e.question);
            JSONArray a = new JSONArray();
            for (String s : e.answers) a.put(s);
            o.put("a", a);
            o.put("c", e.correct);
            clean.put(o);
        }
        File f = new File(context.getApplicationContext().getFilesDir(), "custom_tests.json");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, false)) {
            out.write(clean.toString().getBytes("UTF-8"));
        }
        entries = null;
        loading = false;
        load(context);
        Log.i(TAG, "pdd: imported custom questions=" + list.size());
        return list.size();
    }

    public static synchronized void clearCustom(Context context) {
        File f = new File(context.getApplicationContext().getFilesDir(), "custom_tests.json");
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        entries = null;
        loading = false;
        load(context);
    }

    public static String norm(String s) {
        if (s == null) return "";
        String t = s.toLowerCase(new Locale("ru", "RU")).replace('ё', 'е');
        StringBuilder sb = new StringBuilder(t.length());
        boolean lastSpace = true;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean keep = (c >= 'а' && c <= 'я') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (keep) {
                sb.append(c);
                lastSpace = false;
            } else if (!lastSpace) {
                sb.append(' ');
                lastSpace = true;
            }
        }
        return sb.toString().trim();
    }

    public static Set<String> tokens(String s) {
        Set<String> out = new HashSet<>();
        for (String w : norm(s).split(" ")) {
            if (w.length() >= 2 && !STOP.contains(w)) {
                out.add(w);
            }
        }
        return out;
    }

    public static float dice(Set<String> a, Set<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return 0f;
        }
        Set<String> small = a.size() <= b.size() ? a : b;
        Set<String> big = a.size() <= b.size() ? b : a;
        int inter = 0;
        for (String w : small) {
            if (big.contains(w)) {
                inter++;
            }
        }
        return (2f * inter) / (a.size() + b.size());
    }

    /**
     * Matches a transcribed question against the database.
     *
     * @param question   question text as read from the photo by the vision model
     * @param optNumbers option numbers as shown on screen (1-based, may be non-contiguous if some options were cut off)
     * @param optTexts   option texts
     * @return match result with the answer number to say, or null when not confident
     */
    public static MatchResult match(String question, int[] optNumbers, String[] optTexts) {
        List<Entry> db = entries;
        if (db == null || db.isEmpty() || question == null || question.trim().isEmpty()) {
            return null;
        }
        Set<String> qt = tokens(question);
        if (qt.isEmpty()) {
            return null;
        }
        int optCount = optTexts == null ? 0 : optTexts.length;
        Set<String>[] optTokens = new HashSet[optCount];
        for (int i = 0; i < optCount; i++) {
            optTokens[i] = tokens(optTexts[i]);
        }
        Entry best = null;
        float bestCombined = 0f, bestQ = 0f, bestOpt = 0f;
        for (Entry e : db) {
            float qs = dice(qt, e.qTokens);
            if (qs < 0.34f) {
                continue;
            }
            float optScore = 0f;
            if (optCount > 0) {
                float sum = 0f;
                for (Set<String> ot : optTokens) {
                    float mx = 0f;
                    for (Set<String> at : e.aTokens) {
                        float s = dice(ot, at);
                        if (s > mx) mx = s;
                    }
                    sum += mx;
                }
                optScore = sum / optCount;
                if (optScore < 0.30f) {
                    // options do not look like this question's answers at all
                    continue;
                }
            }
            float combined = 0.62f * qs + 0.38f * optScore;
            if (combined > bestCombined) {
                bestCombined = combined;
                bestQ = qs;
                bestOpt = optScore;
                best = e;
            }
        }
        if (best == null) {
            return null;
        }
        if (bestQ < 0.5f && bestOpt < 0.55f) {
            return null;
        }
        if (bestCombined < 0.58f) {
            return null;
        }
        Set<String> correctTokens = best.aTokens.get(best.correct);
        // Case A: no options read -> trust DB order (official tickets keep order)
        if (optCount == 0) {
            if (bestQ >= 0.72f) {
                MatchResult r = new MatchResult();
                r.answerN = best.correct + 1;
                r.confidence = bestCombined;
                r.qScore = bestQ;
                r.optScore = 0f;
                r.ticket = best.ticket;
                r.dbQuestion = best.question;
                r.correctText = best.answers[best.correct];
                r.ocrText = "";
                return r;
            }
            return null;
        }
        // Case B: pick the transcribed option which matches the correct DB answer better than any other DB option
        int bestIdx = -1;
        float bestSc = 0f, bestMargin = -1f;
        for (int i = 0; i < optCount; i++) {
            float sc = dice(optTokens[i], correctTokens);
            float other = 0f;
            for (int k = 0; k < best.aTokens.size(); k++) {
                if (k == best.correct) continue;
                float s = dice(optTokens[i], best.aTokens.get(k));
                if (s > other) other = s;
            }
            float margin = sc - other;
            if (sc > bestSc || (sc == bestSc && margin > bestMargin)) {
                bestSc = sc;
                bestMargin = margin;
                bestIdx = i;
            }
        }
        if (bestIdx < 0 || bestSc < 0.55f || bestMargin < 0.04f) {
            Log.i(TAG, "pdd: weak option match q=" + bestQ + " opt=" + bestOpt + " sc=" + bestSc
                    + " margin=" + bestMargin + " [" + best.ticket + "]");
            return null;
        }
        MatchResult r = new MatchResult();
        int n = optNumbers != null && bestIdx < optNumbers.length ? optNumbers[bestIdx] : bestIdx + 1;
        if (n <= 0) n = bestIdx + 1;
        r.answerN = n;
        r.chosenIndex = bestIdx;
        r.answerLabel = String.valueOf(n);
        r.confidence = bestCombined;
        r.qScore = bestQ;
        r.optScore = bestOpt;
        r.ticket = best.ticket;
        r.dbQuestion = best.question;
        r.correctText = best.answers[best.correct];
        r.ocrText = optTexts[bestIdx];
        return r;
    }

    /** Convenience: match from the OCR JSON {"question": "...", "options":[{"n":1,"text":"..."}]} */
    public static MatchResult matchJson(JSONObject ocr) {
        if (ocr == null) return null;
        String q = ocr.optString("question", "");
        JSONArray opts = ocr.optJSONArray("options");
        int len = opts == null ? 0 : opts.length();
        int[] nums = new int[len];
        String[] labels = new String[len];
        String[] texts = new String[len];
        for (int i = 0; i < len; i++) {
            Object item = opts.opt(i);
            if (item instanceof JSONObject) {
                JSONObject o = (JSONObject) item;
                nums[i] = o.optInt("n", i + 1);
                labels[i] = o.optString("label", "").trim();
                texts[i] = o.optString("text", o.optString("answer_text", ""));
            } else {
                nums[i] = i + 1;
                labels[i] = "";
                texts[i] = String.valueOf(item);
            }
        }
        MatchResult r = match(q, nums, texts);
        if (r != null) {
            String label = "";
            if (r.chosenIndex >= 0 && r.chosenIndex < len) {
                label = labels[r.chosenIndex];
            }
            label = cleanOptionLabel(label);
            r.answerLabel = label.isEmpty() ? String.valueOf(r.answerN) : label;
        }
        return r;
    }

    private static String cleanOptionLabel(String s) {
        if (s == null) return "";
        String t = s.trim();
        while (t.endsWith(".") || t.endsWith(")") || t.endsWith(":")) {
            t = t.substring(0, t.length() - 1).trim();
        }
        if (t.length() > 3) {
            t = t.substring(0, 3).trim();
        }
        return t;
    }
}

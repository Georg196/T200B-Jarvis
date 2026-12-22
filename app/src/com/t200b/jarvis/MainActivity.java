package com.t200b.jarvis;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Single-screen Jarvis control panel. */
public class MainActivity extends Activity implements AppState.Listener {
    private static final int BG = 0xFF071021;
    private static final int TEXT = 0xFFEAF2FF;
    private static final int MUTED = 0xFF9FB3D1;
    private static final int CYAN = 0xFF5CE1FF;
    private static final int VIOLET = 0xFFA78BFA;
    private static final int PINK = 0xFFFF7AD9;
    private static final int REQ_PERMS = 777;
    private static final int REQ_PICK_TESTS = 778;
    private TextView testsDbText;
    private TextView lastPhotoInfo;
    private ImageView lastPhotoView;
    private String lastPhotoShownPath = "";
    private long lastPhotoShownMtime = -1L;
    private long lastPhotoScanAt = 0L;
    private File latestPhotoFile;
    private TextView voiceVolLabel;
    private FrameLayout dimOverlay;
    private TextView dimClock;
    private TextView dimDate;
    private boolean dimmed = false;
    private final Handler dimHandler = new Handler(Looper.getMainLooper());

    private TextView statusText;
    private TextView deviceText;
    private Button talkBtn;
    private Button testsBtn;
    private Button autoStartBtn;
    private Button auto10;
    private Button auto15;
    private Button auto20;
    private Button autoWhat;
    private Button autoAnswer;
    private Button autoDoc;
    private Button stopVideoBtn;
    private LinearLayout startVideoRow;
    private LinearLayout importRow;
    private LinearLayout photoButtons;
    private LinearLayout customRow;
    private EditText questionInput;
    private TextView answerText;
    private TextView answerSource;
    private ImageView answerImage;
    private TextView historyText;
    private Button bubbleBtn;
    private Button speakBtn;
    private long shownAnswerTime = -1;
    private String shownImagePath = null;

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundRect(int fill, int strokeColor, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            g.setStroke(Math.max(1, dp(1)), strokeColor);
        }
        return g;
    }

    private TextView makeText(String text, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLineSpacing(dp(2), 1f);
        return t;
    }

    private Button makeButton(String text, int c1, int c2, float sizeSp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{c1, c2});
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), 0x44FFFFFF);
        b.setBackground(g);
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        b.setMinHeight(dp(52));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeSmallButton(String text, int fill, int stroke) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        b.setTextColor(TEXT);
        b.setBackground(roundRect(fill, stroke, 14));
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setMinHeight(dp(46));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), dp(4), dp(3), dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout makeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private TextView sectionHeader(String text) {
        TextView t = makeText(text, 12.5f, MUTED, true);
        t.setLetterSpacing(0.08f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(18);
        lp.bottomMargin = dp(2);
        t.setLayoutParams(lp);
        return t;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.addView(buildUi(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dimOverlay = buildDimOverlay();
        rootFrame.addView(dimOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rootFrame);
        AppState.addListener(this);
        new Thread(() -> {
            try {
                PddDb.load(getApplicationContext());
            } catch (Throwable ignored) {
            }
            runOnUiThread(this::refresh);
        }, "pdd-load").start();
        requestAllPermissions();
        try {
            startForegroundService(new Intent(this, JarvisService.class));
        } catch (Throwable t) {
            toast("Не удалось запустить сервис: " + t.getMessage());
        }
        refresh();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, dp(42), pad, dp(36));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF071021, 0xFF0C1730, 0xFF101B3A});
        scroll.setBackground(bg);

        // Header
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView logo = makeText("JARVIS", 32f, CYAN, true);
        logo.setLetterSpacing(0.12f);
        head.addView(logo);
        TextView ver = makeText("  ·  T200B", 15f, VIOLET, true);
        head.addView(ver);
        root.addView(head);
        TextView sub = makeText("Умные очки · фоновый ассистент · ИИ-камера и разговор", 12.5f, MUTED, false);
        root.addView(sub);

        // Status card
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(roundRect(0xCC122140, 0x555CE1FF, 22));
        statusCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(14);
        statusCard.setLayoutParams(slp);
        statusText = makeText("Запуск…", 16f, TEXT, true);
        statusCard.addView(statusText);
        deviceText = makeText("", 12.5f, MUTED, false);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(4);
        deviceText.setLayoutParams(dlp);
        statusCard.addView(deviceText);
        root.addView(statusCard);

        // Photo actions
        root.addView(sectionHeader("ФОТО С ОЧКОВ  (T200B → телефон → ИИ → голос)"));
        photoButtons = new LinearLayout(this);
        photoButtons.setOrientation(LinearLayout.VERTICAL);
        root.addView(photoButtons);
        Button bWhat = makeButton("👁  Что это?", 0xFF1565A8, 0xFF2C3E9E, 15.5f);
        bWhat.setOnClickListener(v -> sendAction(JarvisService.ACTION_PHOTO_WHAT, null));
        photoButtons.addView(bWhat);
        Button bAns = makeButton("🎯  Тест / вопрос — назвать букву ответа", 0xFF4B2E9E, 0xFF7A2E9E, 15.5f);
        bAns.setOnClickListener(v -> sendAction(JarvisService.ACTION_PHOTO_ANSWER, null));
        photoButtons.addView(bAns);
        Button bDoc = makeButton("📄  Документ / экран — прочитать и ответить", 0xFF0E6B7A, 0xFF1D4E9E, 15.5f);
        bDoc.setOnClickListener(v -> sendAction(JarvisService.ACTION_PHOTO_DOC, null));
        photoButtons.addView(bDoc);

        // Custom question
        questionInput = new EditText(this);
        questionInput.setHint("Свой вопрос к фото (необязательно)…");
        questionInput.setTextColor(TEXT);
        questionInput.setHintTextColor(0x889FB3D1);
        questionInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        questionInput.setBackground(roundRect(0xCC122140, 0x44FFFFFF, 14));
        questionInput.setPadding(dp(12), dp(11), dp(12), dp(11));
        questionInput.setSingleLine(true);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = dp(10);
        questionInput.setLayoutParams(qlp);
        root.addView(questionInput);
        customRow = makeRow();
        Button bAsk = makeSmallButton("📷 Спросить по фото", 0xCC1B2B4D, 0x885CE1FF);
        bAsk.setOnClickListener(v -> {
            String q = questionInput.getText().toString().trim();
            sendAction(JarvisService.ACTION_PHOTO_ASK, q.isEmpty() ? null : q);
        });
        Button bAskLast = makeSmallButton("🔁 По последнему кадру", 0xCC1B2B4D, 0x88A78BFA);
        bAskLast.setOnClickListener(v -> {
            String q = questionInput.getText().toString().trim();
            sendAction(JarvisService.ACTION_ASK_LAST, q.isEmpty() ? null : q);
        });
        customRow.addView(bAsk);
        customRow.addView(bAskLast);
        root.addView(customRow);

        // Video
        root.addView(sectionHeader("ВИДЕО С ОЧКОВ  (запись → кадры → ИИ)"));
        startVideoRow = makeRow();
        Button bVidWhat = makeSmallButton("🎥 Видео → что это?", 0xCC1B2B4D, 0x88FF7AD9);
        bVidWhat.setOnClickListener(v -> sendAction(JarvisService.ACTION_VIDEO_START_WHAT, null));
        Button bVidAns = makeSmallButton("🎥 Видео → тест", 0xCC1B2B4D, 0x88FF7AD9);
        bVidAns.setOnClickListener(v -> sendAction(JarvisService.ACTION_VIDEO_START_ANSWER, null));
        startVideoRow.addView(bVidWhat);
        startVideoRow.addView(bVidAns);
        root.addView(startVideoRow);
        stopVideoBtn = makeButton("⏹  Остановить видео и спросить", 0xFF8E1F4B, 0xFFB5356E, 15.5f);
        stopVideoBtn.setVisibility(View.GONE);
        stopVideoBtn.setOnClickListener(v -> sendAction(JarvisService.ACTION_VIDEO_STOP, null));
        root.addView(stopVideoBtn);

        // Import
        importRow = makeRow();
        Button bImpWhat = makeSmallButton("📥 Забрать с очков → что это?", 0xCC1B2B4D, 0x885CE1FF);
        bImpWhat.setOnClickListener(v -> sendAction(JarvisService.ACTION_IMPORT_WHAT, null));
        Button bImpAns = makeSmallButton("📥 Забрать с очков → тест", 0xCC1B2B4D, 0x885CE1FF);
        bImpAns.setOnClickListener(v -> sendAction(JarvisService.ACTION_IMPORT_ANSWER, null));
        importRow.addView(bImpWhat);
        importRow.addView(bImpAns);
        root.addView(importRow);

        // Conversation
        root.addView(sectionHeader("РАЗГОВОР  (микрофон очков → резюме + анализ логики)"));
        talkBtn = makeButton("🎙  Записать разговор и проанализировать", 0xFF0E6B5A, 0xFF1565A8, 15.5f);
        talkBtn.setOnClickListener(v -> sendAction(AppState.talking
                ? JarvisService.ACTION_TALK_STOP : JarvisService.ACTION_TALK_START, null));
        root.addView(talkBtn);
        TextView talkHint = makeText("До 90 секунд. ИИ сделает краткое резюме и разберёт аргументы оппонента.", 12f, MUTED, false);
        root.addView(talkHint);

        // "Tests" preset: short answer letter/number; right after the answer the next shot starts
        root.addView(sectionHeader("ТЕСТЫ  (ответ → сразу следующий снимок)"));
        testsBtn = makeButton("📝  Запустить «Тесты»", 0xFF6A2E9E, 0xFF9B3FA8, 16f);
        testsBtn.setOnClickListener(v -> toggleTests());
        root.addView(testsBtn);
        TextView testsHint = makeText("Короткий ответ буквой или цифрой. Как только бот ответил и озвучил ответ — сразу делает следующий снимок и обрабатывает его (без паузы). Громкость голоса — ползунком ниже. Сам цикл (Wi‑Fi очков + OCR) занимает ~30–90 с.", 12f, MUTED, false);
        root.addView(testsHint);
        testsDbText = makeText("", 12f, MUTED, false);
        root.addView(testsDbText);
        LinearLayout dbRow = makeRow();
        Button loadTestsBtn = makeSmallButton("📚 Загрузить свои тесты (JSON)", 0xCC1B2B4D, 0x66FFFFFF);
        loadTestsBtn.setOnClickListener(v -> openTestsFilePicker());
        Button clearTestsBtn = makeSmallButton("🗑 Очистить свои", 0xCC1B2B4D, 0x66FFFFFF);
        clearTestsBtn.setOnClickListener(v -> confirmClearCustomTests());
        dbRow.addView(loadTestsBtn);
        dbRow.addView(clearTestsBtn);
        root.addView(dbRow);
        TextView fmtText = makeText("Как подготовить файл своих тестов (JSON):\n"
                + "[\n"
                + "  {\"q\":\"Столица Франции?\",\"a\":[\"Берлин\",\"Париж\",\"Мадрид\"],\"answer\":2},\n"
                + "  {\"q\":\"Какой газ преобладает в воздухе?\",\"a\":[\"Кислород\",\"Азот\"],\"c\":1}\n"
                + "]\n"
                + "• q / question — текст вопроса\n"
                + "• a / options / answers — варианты ответов (строки)\n"
                + "• answer — номер правильного варианта (1, 2, 3…), или c — индекс с 0, или correct — буква «Б»\n"
                + "• t / ticket — необязательная подпись (например «Билет 5 · Вопрос 3»)\n"
                + "• Билеты ПДД можно брать в исходном виде (question/options/answer_text/is_correct)\n"
                + "Файл: .json (или .txt с JSON внутри) — кнопка «Загрузить свои тесты».",
                11.5f, 0xAA9FB3D1, false);
        LinearLayout.LayoutParams fmtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fmtLp.topMargin = dp(6);
        fmtText.setLayoutParams(fmtLp);
        root.addView(fmtText);

        // Auto timer mode
        root.addView(sectionHeader("АВТО-РЕЖИМ  (фото по таймеру → ИИ отвечает)"));
        LinearLayout autoRow1 = makeRow();
        auto10 = makeSmallButton("10 сек", 0xCC1B2B4D, 0x66FFFFFF);
        auto10.setOnClickListener(v -> setAutoInterval(10));
        auto15 = makeSmallButton("15 сек", 0xCC1B2B4D, 0x66FFFFFF);
        auto15.setOnClickListener(v -> setAutoInterval(15));
        auto20 = makeSmallButton("20 сек", 0xCC1B2B4D, 0x66FFFFFF);
        auto20.setOnClickListener(v -> setAutoInterval(20));
        autoRow1.addView(auto10);
        autoRow1.addView(auto15);
        autoRow1.addView(auto20);
        root.addView(autoRow1);
        LinearLayout autoRow2 = makeRow();
        autoWhat = makeSmallButton("Что это?", 0xCC1B2B4D, 0x66FFFFFF);
        autoWhat.setOnClickListener(v -> setAutoMode("what"));
        autoAnswer = makeSmallButton("Тест (буква)", 0xCC1B2B4D, 0x66FFFFFF);
        autoAnswer.setOnClickListener(v -> setAutoMode("answer"));
        autoDoc = makeSmallButton("Документ", 0xCC1B2B4D, 0x66FFFFFF);
        autoDoc.setOnClickListener(v -> setAutoMode("document"));
        autoRow2.addView(autoWhat);
        autoRow2.addView(autoAnswer);
        autoRow2.addView(autoDoc);
        root.addView(autoRow2);
        autoStartBtn = makeButton("▶  Запустить авто-режим", 0xFF7A4A00, 0xFFB35F1E, 15.5f);
        autoStartBtn.setOnClickListener(v -> toggleAuto());
        root.addView(autoStartBtn);
        TextView autoHint = makeText("Интервал — минимальная пауза между циклами. Чёткий кадр 3200×2400 скачивается по Wi‑Fi очков, поэтому реальный цикл ~30–90 с (очки поднимают Wi‑Fi ~20–45 с). Если поле «Свой вопрос» заполнено, авто-режим отвечает на него. Одинаковые ответы подряд не озвучиваются. VPN (Happ) должен быть выключен.", 12f, MUTED, false);
        root.addView(autoHint);

        // Voice volume + dim screen
        root.addView(sectionHeader("ГОЛОС И ЭКРАН"));
        voiceVolLabel = makeText("", 13f, TEXT, true);
        root.addView(voiceVolLabel);
        SeekBar volBar = new SeekBar(this);
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        int maxVol = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
        if (maxVol < 1) maxVol = 1;
        Prefs vp = Prefs.load(this);
        int curVol = vp.ttsVolume >= 0 ? vp.ttsVolume : (am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : maxVol / 2);
        volBar.setMax(maxVol);
        volBar.setProgress(Math.max(0, Math.min(maxVol, curVol)));
        final int maxVolF = maxVol;
        updateVoiceLabel(volBar.getProgress(), maxVolF);
        volBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateVoiceLabel(progress, maxVolF);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int v = seekBar.getProgress();
                Prefs p = Prefs.load(MainActivity.this);
                p.ttsVolume = v;
                p.save(MainActivity.this);
                try {
                    AudioManager a = (AudioManager) getSystemService(AUDIO_SERVICE);
                    if (a != null) {
                        a.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
                    }
                } catch (Throwable ignored) {
                }
                toast("Громкость голоса: " + v + " из " + maxVolF);
            }
        });
        root.addView(volBar);
        Button dimBtn = makeButton("🌑 Приглушить экран (муляж блокировки)", 0xFF1B2B4D, 0xFF2C3E6B, 14.5f);
        dimBtn.setOnClickListener(v -> enterDim());
        root.addView(dimBtn);
        TextView dimHint = makeText("Экран станет чёрным, как заблокированный (часы + дата), но телефон не блокируется: Wi‑Fi к очкам и «Тесты» продолжают работать на полной скорости. Нажмите в любом месте — вернуться.", 12f, MUTED, false);
        root.addView(dimHint);

        // Answer card
        root.addView(sectionHeader("ПОСЛЕДНИЙ ОТВЕТ"));
        LinearLayout ansCard = new LinearLayout(this);
        ansCard.setOrientation(LinearLayout.VERTICAL);
        ansCard.setBackground(roundRect(0xCC122140, 0x555CE1FF, 22));
        ansCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        answerSource = makeText("Ответ появится здесь", 12f, CYAN, true);
        ansCard.addView(answerSource);
        answerImage = new ImageView(this);
        answerImage.setAdjustViewBounds(true);
        answerImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        answerImage.setVisibility(View.GONE);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(8);
        answerImage.setLayoutParams(ilp);
        answerImage.setMaxHeight(dp(300));
        ansCard.addView(answerImage);
        answerText = makeText("", 18f, TEXT, true);
        LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        atlp.topMargin = dp(10);
        answerText.setLayoutParams(atlp);
        ansCard.addView(answerText);
        speakBtn = makeSmallButton("🔊 Озвучить ещё раз", 0xCC1B2B4D, 0x885CE1FF);
        speakBtn.setOnClickListener(v -> sendAction(JarvisService.ACTION_SPEAK_LAST, null));
        LinearLayout speakRow = makeRow();
        speakRow.addView(speakBtn);
        ansCard.addView(speakRow);
        root.addView(ansCard);

        // Latest photo review: check how the glasses are aimed
        root.addView(sectionHeader("ПОСЛЕДНЕЕ ФОТО  (как наведены очки — для оценки кадра)"));
        lastPhotoView = new ImageView(this);
        lastPhotoView.setAdjustViewBounds(true);
        lastPhotoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        lastPhotoView.setBackground(roundRect(0xCC122140, 0x555CE1FF, 14));
        lastPhotoView.setPadding(dp(3), dp(3), dp(3), dp(3));
        LinearLayout.LayoutParams pvlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pvlp.topMargin = dp(6);
        lastPhotoView.setLayoutParams(pvlp);
        lastPhotoView.setVisibility(View.GONE);
        root.addView(lastPhotoView);
        lastPhotoInfo = makeText("Фото ещё не сделано. Нажмите «Что это?» или «Тесты» — здесь появится последний снимок с очков (3200×2400 или BLE‑превью) с размером и разрешением.", 12f, MUTED, false);
        LinearLayout.LayoutParams pilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pilp.topMargin = dp(6);
        lastPhotoInfo.setLayoutParams(pilp);
        root.addView(lastPhotoInfo);
        LinearLayout photoRow = makeRow();
        Button refreshPhotoBtn = makeSmallButton("🔄 Обновить фото", 0xCC1B2B4D, 0x66FFFFFF);
        refreshPhotoBtn.setOnClickListener(v -> {
            lastPhotoShownPath = "";
            lastPhotoScanAt = 0L;
            refresh();
        });
        Button savePhotoBtn = makeSmallButton("💾 В галерею (Pictures/T200B)", 0xCC1B2B4D, 0x66FFFFFF);
        savePhotoBtn.setOnClickListener(v -> exportLatestPhotoToGallery());
        photoRow.addView(refreshPhotoBtn);
        photoRow.addView(savePhotoBtn);
        root.addView(photoRow);

        // History
        root.addView(sectionHeader("ИСТОРИЯ"));
        historyText = makeText("Пока пусто", 12.5f, MUTED, false);
        root.addView(historyText);

        // Footer controls
        root.addView(sectionHeader("НАСТРОЙКИ И ДОСТУПЫ"));
        LinearLayout footerRow = makeRow();
        Button bSettings = makeSmallButton("⚙ Настройки ИИ", 0xCC1B2B4D, 0x66FFFFFF);
        bSettings.setOnClickListener(v -> showSettingsDialog());
        Button bPerms = makeSmallButton("🔔 Разрешения и батарея", 0xCC1B2B4D, 0x66FFFFFF);
        bPerms.setOnClickListener(v -> showPermissionsDialog());
        footerRow.addView(bSettings);
        footerRow.addView(bPerms);
        root.addView(footerRow);
        LinearLayout footerRow2 = makeRow();
        bubbleBtn = makeSmallButton("◉ Плавающая кнопка", 0xCC1B2B4D, 0x66FFFFFF);
        bubbleBtn.setOnClickListener(v -> toggleBubble());
        footerRow2.addView(bubbleBtn);
        Button bReload = makeSmallButton("⟳ Переподключить очки", 0xCC1B2B4D, 0x66FFFFFF);
        bReload.setOnClickListener(v -> sendAction(JarvisService.ACTION_RECONNECT, null));
        footerRow2.addView(bReload);
        root.addView(footerRow2);

        TextView footer = makeText("Совет: для документов и тестов держите очки ровно, 25–45 см от текста. EYEVUE не должен быть открыт — BLE-связь держит Джарвис.", 11.5f, 0x889FB3D1, false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = dp(14);
        footer.setLayoutParams(flp);
        root.addView(footer);

        return scroll;
    }

    private void setAutoInterval(int sec) {
        Prefs p = Prefs.load(this);
        p.autoIntervalSec = sec;
        p.save(this);
        refresh();
    }

    private void setAutoMode(String mode) {
        Prefs p = Prefs.load(this);
        p.autoMode = mode;
        p.save(this);
        refresh();
    }

    private void toggleTests() {
        if (AppState.autoRunning) {
            sendAction(JarvisService.ACTION_AUTO_STOP, null);
            return;
        }
        if (AppState.recording || AppState.talking) {
            toast("Сначала остановите видео/разговор");
            return;
        }
        try {
            Intent i = new Intent(this, JarvisService.class)
                    .setAction(JarvisService.ACTION_AUTO_START)
                    .putExtra("interval", 10)
                    .putExtra("mode", "answer")
                    .putExtra("tests", true);
            startForegroundService(i);
        } catch (Throwable t) {
            toast("Ошибка запуска «Тесты»: " + t.getMessage());
        }
    }

    private void openTestsFilePicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
            startActivityForResult(i, REQ_PICK_TESTS);
        } catch (Throwable t) {
            try {
                Intent g = new Intent(Intent.ACTION_GET_CONTENT);
                g.setType("*/*");
                startActivityForResult(g, REQ_PICK_TESTS);
            } catch (Throwable t2) {
                toast("Не удалось открыть выбор файла: " + t2.getMessage());
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_TESTS || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        new Thread(() -> {
            try {
                String raw;
                try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                    }
                    raw = new String(bos.toByteArray(), "UTF-8");
                }
                final int count = PddDb.importCustom(getApplicationContext(), raw);
                runOnUiThread(() -> {
                    toast("Загружено вопросов: " + count);
                    refresh();
                });
            } catch (Throwable t) {
                final String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                runOnUiThread(() -> toast("Ошибка импорта: " + msg));
            }
        }, "import-tests").start();
    }

    private void confirmClearCustomTests() {
        if (PddDb.customCount() == 0) {
            toast("Свои тесты не загружены");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Очистить свои тесты?")
                .setMessage("Будут удалены все загруженные вами вопросы (" + PddDb.customCount() + "). Встроенная база ПДД останется.")
                .setPositiveButton("Очистить", (d, w) -> {
                    PddDb.clearCustom(getApplicationContext());
                    toast("Свои тесты удалены");
                    refresh();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void toggleAuto() {
        if (AppState.autoRunning) {
            sendAction(JarvisService.ACTION_AUTO_STOP, null);
            return;
        }
        Prefs p = Prefs.load(this);
        String q = questionInput.getText().toString().trim();
        String mode = p.autoMode == null ? "what" : p.autoMode;
        try {
            Intent i = new Intent(this, JarvisService.class)
                    .setAction(JarvisService.ACTION_AUTO_START)
                    .putExtra("interval", p.autoIntervalSec)
                    .putExtra("mode", mode);
            if (!q.isEmpty()) {
                i.putExtra("question", q);
            }
            startForegroundService(i);
        } catch (Throwable t) {
            toast("Ошибка запуска авто-режима: " + t.getMessage());
        }
    }

    private void styleToggle(Button b, boolean selected, int accent) {
        if (b == null) return;
        b.setBackground(roundRect(selected ? 0xCC234A7A : 0xCC1B2B4D, selected ? accent : 0x55FFFFFF, 14));
        b.setTextColor(selected ? Color.WHITE : TEXT);
    }

    private void sendAction(String action, String question) {
        try {
            Intent i = new Intent(this, JarvisService.class).setAction(action);
            if (question != null && !question.isEmpty()) {
                i.putExtra("question", question);
            }
            startForegroundService(i);
        } catch (Throwable t) {
            toast("Ошибка запуска команды: " + t.getMessage());
        }
    }

    private void toast(String s) {
        try {
            Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private void requestAllPermissions() {
        List<String> ask = new ArrayList<>();
        List<String> wanted = new ArrayList<>();
        wanted.add(Manifest.permission.RECORD_AUDIO);
        wanted.add(Manifest.permission.ACCESS_FINE_LOCATION);
        wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS);
            wanted.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            wanted.add(Manifest.permission.BLUETOOTH_SCAN);
            wanted.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            wanted.add(Manifest.permission.BLUETOOTH);
            wanted.add(Manifest.permission.BLUETOOTH_ADMIN);
        }
        for (String p : wanted) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                ask.add(p);
            }
        }
        if (!ask.isEmpty()) {
            try {
                requestPermissions(ask.toArray(new String[0]), REQ_PERMS);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        refresh();
    }

    private boolean batteryUnrestricted() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private void showPermissionsDialog() {
        String msg = "Для работы в фоне (в т.ч. с выключенным экраном):\n"
                + "• Разрешения: Bluetooth, Nearby Wi‑Fi, Уведомления, Микрофон.\n"
                + "• «Батарея»: разрешить работу без ограничений (HyperOS иначе усыпляет фон).\n"
                + "• Плавающая кнопка: «Поверх других окон».\n\n"
                + "Сейчас: Bluetooth=" + granted(Manifest.permission.BLUETOOTH_CONNECT)
                + ", Wi‑Fi=" + granted(Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION)
                + ", Микрофон=" + granted(Manifest.permission.RECORD_AUDIO)
                + ", Уведомления=" + granted(Manifest.permission.POST_NOTIFICATIONS)
                + ", Батарея без ограничений=" + (batteryUnrestricted() ? "да" : "нет");
        new AlertDialog.Builder(this)
                .setTitle("Доступы и фоновая работа")
                .setMessage(msg)
                .setPositiveButton("Выдать разрешения", (d, w) -> requestAllPermissions())
                .setNeutralButton("Батарея без ограничений", (d, w) -> openBatterySettings())
                .setNegativeButton("Настройки приложения", (d, w) -> openAppSettings())
                .show();
    }

    private String granted(String p) {
        try {
            return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED ? "да" : "нет";
        } catch (Throwable t) {
            return "?";
        }
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            toast("Не удалось открыть настройки");
        }
    }

    private void openBatterySettings() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                    return;
                }
            }
            openAppSettings();
        } catch (Throwable t) {
            openAppSettings();
        }
    }

    private void toggleBubble() {
        Prefs p = Prefs.load(this);
        boolean want = !p.bubbleEnabled;
        if (want && Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            try {
                toast("Разрешите «Поверх других окон» для плавающей кнопки");
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                toast("Откройте настройки приложения → Поверх других окон");
            }
            return;
        }
        p.bubbleEnabled = want;
        p.save(this);
        sendAction(JarvisService.ACTION_UPDATE_BUBBLE, null);
        refresh();
    }

    private EditText dialogField(LinearLayout box, String label, String value, boolean secret) {
        TextView l = makeText(label, 12.5f, MUTED, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        l.setLayoutParams(lp);
        box.addView(l);
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(value == null ? "" : value);
        e.setTextColor(TEXT);
        e.setHintTextColor(0x889FB3D1);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        e.setBackground(roundRect(0xCC122140, 0x44FFFFFF, 12));
        e.setPadding(dp(10), dp(9), dp(10), dp(9));
        if (secret) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        }
        box.addView(e);
        return e;
    }

    private void showSettingsDialog() {
        Prefs p = Prefs.load(this);
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(6), dp(18), dp(10));
        sv.addView(box);
        EditText base = dialogField(box, "Base URL (OpenAI-совместимый API)", p.baseUrl, false);
        EditText key = dialogField(box, "API key", p.apiKey, true);
        EditText model = dialogField(box, "Модель (vision) для фото/видео", p.chatModel, false);
        EditText fallbacks = dialogField(box, "Резервные модели (через запятую)", p.fallbackModels, false);
        EditText audioModel = dialogField(box, "Модель для аудио (разговор)", p.audioModel, false);
        EditText ocrModel = dialogField(box, "Модель OCR для «Тестов» (текст вопроса)", p.ocrModel, false);
        EditText session = dialogField(box, "x-opencode-session (для OpenCode Go)", p.sessionId, false);
        final android.widget.CheckBox ttsBox = new android.widget.CheckBox(this);
        ttsBox.setText("Озвучивать ответы (TTS)");
        ttsBox.setTextColor(TEXT);
        ttsBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        ttsBox.setChecked(p.ttsEnabled);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(12);
        ttsBox.setLayoutParams(clp);
        box.addView(ttsBox);
        TextView note = makeText("По умолчанию используется OpenCode Go (та же подписка, что у OpenCode): "
                + "base URL https://opencode.ai/inference/go/openai/v1, модели deepseek-v4.1-flash (vision), "
                + "mimo-v2.6-flash (аудио). Ключ хранится только на телефоне.", 11.5f, MUTED, false);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(10);
        note.setLayoutParams(nlp);
        box.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("Настройки Джарвиса")
                .setView(sv)
                .setPositiveButton("Сохранить", (d, w) -> {
                    Prefs c = new Prefs();
                    c.baseUrl = base.getText().toString().trim();
                    c.apiKey = key.getText().toString().trim();
                    c.chatModel = model.getText().toString().trim();
                    c.fallbackModels = fallbacks.getText().toString().trim();
                    c.audioModel = audioModel.getText().toString().trim();
                    c.ocrModel = ocrModel.getText().toString().trim();
                    c.sessionId = session.getText().toString().trim();
                    c.ttsEnabled = ttsBox.isChecked();
                    c.bubbleEnabled = Prefs.load(this).bubbleEnabled;
                    if (c.baseUrl.isEmpty()) c.baseUrl = "https://opencode.ai/inference/go/openai/v1";
                    if (c.chatModel.isEmpty()) c.chatModel = "deepseek-v4.1-flash";
                    if (c.audioModel.isEmpty()) c.audioModel = "mimo-v2.6-flash";
                    if (c.ocrModel.isEmpty()) c.ocrModel = "deepseek-v4.1-flash";
                    if (c.sessionId.isEmpty()) c.sessionId = "t200b-jarvis-" + java.util.UUID.randomUUID();
                    c.save(this);
                    toast("Настройки сохранены");
                    refresh();
                })
                .setNegativeButton("Закрыть", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppState.addListener(this);
        sendAction(JarvisService.ACTION_UPDATE_BUBBLE, null);
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        AppState.removeListener(this);
    }

    @Override
    public void onStateChanged() {
        runOnUiThread(this::refresh);
    }

    private void refresh() {
        if (statusText == null) return;
        String st = AppState.status == null ? "Запуск…" : AppState.status;
        statusText.setText(st);
        StringBuilder dev = new StringBuilder();
        dev.append(AppState.bleConnected ? "🟢 Очки T200 на связи" : (AppState.bleConnecting ? "🟡 Подключение…" : "🔴 Очки не подключены"));
        if (AppState.battery >= 0 && AppState.bleConnected) {
            dev.append(" · батарея ").append(AppState.battery).append('%');
            if (AppState.charging) dev.append(" ⚡");
        }
        if (AppState.busy) dev.append(" · выполняю…");
        if (AppState.speaking) dev.append(" · говорю");
        if (GlassesWifi.isVpnActive(this)) {
            dev.append("\n⚠ VPN включён: Wi‑Fi очков блокируется — для чёткого фото выключите VPN (Happ)");
        }
        deviceText.setText(dev.toString());

        stopVideoBtn.setVisibility(AppState.recording ? View.VISIBLE : View.GONE);
        boolean idle = !AppState.recording && !AppState.talking && !AppState.autoRunning;
        boolean noBlock = !AppState.recording && !AppState.talking;
        if (startVideoRow != null) {
            setEnabledRecursive(startVideoRow, noBlock);
        }
        if (importRow != null) {
            setEnabledRecursive(importRow, idle);
        }
        if (photoButtons != null) {
            setEnabledRecursive(photoButtons, idle);
        }
        if (customRow != null) {
            setEnabledRecursive(customRow, idle);
        }
        if (talkBtn != null) {
            talkBtn.setText(AppState.talking ? "⏹  Остановить и проанализировать разговор" : "🎙  Записать разговор и проанализировать");
            talkBtn.setEnabled(!AppState.recording && !AppState.autoRunning);
            talkBtn.setAlpha(talkBtn.isEnabled() ? 1f : 0.45f);
        }
        Prefs ap = Prefs.load(this);
        int iv = ap.autoIntervalSec;
        styleToggle(auto10, iv == 10, PINK);
        styleToggle(auto15, iv == 15, PINK);
        styleToggle(auto20, iv == 20, PINK);
        String am = ap.autoMode == null ? "what" : ap.autoMode;
        styleToggle(autoWhat, "what".equals(am), CYAN);
        styleToggle(autoAnswer, "answer".equals(am), VIOLET);
        styleToggle(autoDoc, "document".equals(am), CYAN);
        boolean autoControls = !AppState.autoRunning && !AppState.recording && !AppState.talking;
        if (auto10 != null) {
            setEnabledRecursive(auto10, autoControls);
            setEnabledRecursive(auto15, autoControls);
            setEnabledRecursive(auto20, autoControls);
            setEnabledRecursive(autoWhat, autoControls);
            setEnabledRecursive(autoAnswer, autoControls);
            setEnabledRecursive(autoDoc, autoControls);
        }
        if (testsBtn != null) {
            boolean tr = AppState.testsRunning;
            testsBtn.setText(tr ? "⏹  Остановить «Тесты»" : "📝  Запустить «Тесты» (сразу следующий снимок)");
            testsBtn.setEnabled(tr || (!AppState.autoRunning && !AppState.busy && !AppState.recording && !AppState.talking));
            testsBtn.setAlpha(testsBtn.isEnabled() ? 1f : 0.5f);
        }
        if (testsDbText != null) {
            testsDbText.setText("База знаний: ПДД " + PddDb.pddCount() + " вопр. · свои " + PddDb.customCount() + " вопр.");
        }
        if (autoStartBtn != null) {
            autoStartBtn.setText(AppState.autoRunning
                    ? "⏹  Остановить авто-режим"
                    : "▶  Запустить авто-режим (каждые " + iv + " сек)");
            autoStartBtn.setEnabled(AppState.autoRunning || (!AppState.busy && !AppState.recording && !AppState.talking));
            autoStartBtn.setAlpha(autoStartBtn.isEnabled() ? 1f : 0.5f);
        }
        if (answerText != null) {
            String ans = AppState.lastAnswer == null ? "" : AppState.lastAnswer;
            if (ans.isEmpty() && AppState.lastError != null && !AppState.lastError.isEmpty()) {
                ans = "Ошибка: " + AppState.lastError;
            }
            answerText.setText(ans.isEmpty() ? "Пока нет ответа. Нажмите кнопку выше — очки сделают снимок." : ans);
            answerSource.setText(ans.isEmpty() ? "Ответ появится здесь" : (AppState.lastSource == null ? "Ответ" : AppState.lastSource));
        }
        if (answerImage != null && shownAnswerTime != AppState.lastAnswerTime) {
            shownAnswerTime = AppState.lastAnswerTime;
            String path = AppState.lastImagePath == null ? "" : AppState.lastImagePath;
            if (!path.isEmpty() && !path.equals(shownImagePath)) {
                shownImagePath = path;
                showImage(path);
            }
        }
        if (historyText != null && AppState.lastAnswerTime != historyShown) {
            historyShown = AppState.lastAnswerTime;
            refreshHistory();
        }
        if (bubbleBtn != null) {
            boolean on = Prefs.load(this).bubbleEnabled;
            bubbleBtn.setText(on ? "◉ Плавающая кнопка: ВКЛ" : "◉ Плавающая кнопка: выкл");
        }
        refreshLatestPhoto();
    }

    private void updateVoiceLabel(int v, int max) {
        if (voiceVolLabel == null) return;
        int pct = max > 0 ? Math.round(v * 100f / max) : 0;
        voiceVolLabel.setText("Громкость голоса Джарвиса (TTS): " + v + " из " + max + " (" + pct + "%)");
    }

    private FrameLayout buildDimOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xFF000000);
        overlay.setVisibility(View.GONE);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> exitDim());
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER;
        box.setLayoutParams(blp);
        dimClock = new TextView(this);
        dimClock.setTextColor(0xFFEAF2FF);
        dimClock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 92f);
        dimClock.setGravity(Gravity.CENTER);
        dimClock.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        box.addView(dimClock);
        dimDate = new TextView(this);
        dimDate.setTextColor(0xFF9FB3D1);
        dimDate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        dimDate.setGravity(Gravity.CENTER);
        box.addView(dimDate);
        TextView sub = new TextView(this);
        sub.setText("\nJarvis T200B работает в фоне\n(съёмка и тесты идут)\n\nНажмите в любом месте, чтобы вернуться");
        sub.setTextColor(0xFF7F93B2);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(26);
        sub.setLayoutParams(slp);
        box.addView(sub);
        overlay.addView(box);
        return overlay;
    }

    private void enterDim() {
        if (dimmed || dimOverlay == null) return;
        dimmed = true;
        updateDimClock();
        dimOverlay.setVisibility(View.VISIBLE);
        dimHandler.removeCallbacksAndMessages(null);
        dimHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!dimmed) return;
                updateDimClock();
                dimHandler.postDelayed(this, 10000);
            }
        }, 10000);
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = 0.01f;
            getWindow().setAttributes(lp);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {
        }
    }

    private void exitDim() {
        if (!dimmed) return;
        dimmed = false;
        dimHandler.removeCallbacksAndMessages(null);
        if (dimOverlay != null) dimOverlay.setVisibility(View.GONE);
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            getWindow().setAttributes(lp);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {
        }
    }

    private void updateDimClock() {
        Date now = new Date();
        if (dimClock != null) {
            dimClock.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(now));
        }
        if (dimDate != null) {
            dimDate.setText(new SimpleDateFormat("EEEE, d MMMM", new Locale("ru", "RU")).format(now));
        }
    }

    /** Scans captures/ for the newest photo and shows it with resolution/size to judge framing. */
    private void refreshLatestPhoto() {
        if (lastPhotoView == null || lastPhotoInfo == null) return;
        long now = System.currentTimeMillis();
        if (now - lastPhotoScanAt < 700 && lastPhotoView.getVisibility() == View.VISIBLE) {
            return;
        }
        lastPhotoScanAt = now;
        try {
            File dir = new File(getExternalFilesDir(null), "captures");
            File latest = null;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile()) continue;
                    String n = f.getName().toLowerCase(Locale.ROOT);
                    if (!(n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png"))) continue;
                    if (latest == null || f.lastModified() > latest.lastModified()) {
                        latest = f;
                    }
                }
            }
            latestPhotoFile = latest;
            if (latest == null) {
                lastPhotoView.setVisibility(View.GONE);
                lastPhotoInfo.setText("Фото ещё не сделано. Нажмите «Что это?» или «Тесты» — здесь появится последний снимок с очков.");
                lastPhotoShownPath = "";
                lastPhotoShownMtime = -1L;
                return;
            }
            final String path = latest.getAbsolutePath();
            final long mtime = latest.lastModified();
            if (path.equals(lastPhotoShownPath) && mtime == lastPhotoShownMtime) {
                return;
            }
            lastPhotoShownPath = path;
            lastPhotoShownMtime = mtime;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            int sample = 1;
            int maxSide = Math.max(w, h);
            while (maxSide / (sample * 2) > 1200) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(path, opts);
            if (bmp != null) {
                lastPhotoView.setImageBitmap(bmp);
                lastPhotoView.setVisibility(View.VISIBLE);
            } else {
                lastPhotoView.setVisibility(View.GONE);
            }
            String name = latest.getName();
            String kind = name.startsWith("EVENT_") ? "полный кадр (Wi‑Fi)"
                    : name.startsWith("preview_") ? "BLE‑превью 320×180" : "BLE‑превью";
            StringBuilder sb = new StringBuilder();
            sb.append(kind).append(" · ").append(w).append("×").append(h).append(" px · ")
                    .append(MediaUtils.formatSize(latest.length())).append(" · ")
                    .append(new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(mtime)));
            sb.append("\nФайл: ").append(name);
            if (w > 0 && w <= 800) {
                sb.append("\n⚠ Это размытое BLE‑превью (мало пикселей) — для чтения текста нужен полный кадр по Wi‑Fi (3200×2400).");
            }
            lastPhotoInfo.setText(sb.toString());
        } catch (Throwable t) {
            lastPhotoInfo.setText("Не удалось прочитать фото: " + t.getMessage());
        }
    }

    /** Copies the newest captured photo to public Pictures/T200B so it can be opened in the gallery. */
    private void exportLatestPhotoToGallery() {
        try {
            File dir = new File(getExternalFilesDir(null), "captures");
            File latest = null;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile()) continue;
                    if (!f.getName().toLowerCase(Locale.ROOT).endsWith(".jpg")) continue;
                    if (latest == null || f.lastModified() > latest.lastModified()) {
                        latest = f;
                    }
                }
            }
            if (latest == null) {
                toast("Фото ещё нет");
                return;
            }
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "T200B_"
                    + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(latest.lastModified())) + ".jpg");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/T200B");
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new Exception("MediaStore отказал");
            }
            try (FileInputStream in = new FileInputStream(latest);
                 OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new Exception("нет потока записи");
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            toast("Сохранено в Галерею → Pictures/T200B");
        } catch (Throwable t) {
            toast("Не удалось сохранить в галерею: " + t.getMessage());
        }
    }

    private long historyShown = -2;

    private void setEnabledRecursive(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.45f);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                setEnabledRecursive(g.getChildAt(i), enabled);
            }
        }
    }

    private void showImage(String path) {
        try {
            File f = new File(path);
            if (!f.exists()) {
                answerImage.setVisibility(View.GONE);
                return;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int sample = 1;
            int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxSide / (sample * 2) > 1200) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(path, opts);
            if (bmp == null) {
                answerImage.setVisibility(View.GONE);
                return;
            }
            answerImage.setImageBitmap(bmp);
            answerImage.setVisibility(View.VISIBLE);
        } catch (Throwable t) {
            answerImage.setVisibility(View.GONE);
        }
    }

    private void refreshHistory() {
        try {
            File hist = new File(getFilesDir(), "history.jsonl");
            if (!hist.exists()) {
                historyText.setText("Пока пусто");
                return;
            }
            List<String> lines = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(hist), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.trim().isEmpty()) lines.add(line);
                }
            }
            if (lines.isEmpty()) {
                historyText.setText("Пока пусто");
                return;
            }
            StringBuilder sb = new StringBuilder();
            int shown = 0;
            for (int i = lines.size() - 1; i >= 0 && shown < 6; i--, shown++) {
                try {
                    JSONObject j = new JSONObject(lines.get(i));
                    String time = j.optString("time", "");
                    String src = j.optString("source", "");
                    String ans = j.optString("answer", "");
                    if (ans.length() > 160) ans = ans.substring(0, 158) + "…";
                    if (sb.length() > 0) sb.append("\n\n");
                    sb.append("• ").append(time).append("  ·  ").append(src).append("\n").append(ans);
                } catch (Throwable ignored) {
                }
            }
            historyText.setText(sb.length() == 0 ? "Пока пусто" : sb.toString());
        } catch (Throwable t) {
            historyText.setText("Пока пусто");
        }
    }
}

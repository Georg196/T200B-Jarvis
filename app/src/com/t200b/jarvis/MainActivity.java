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
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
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

/**
 * Jarvis T200B — bottom-tab UI: Перевод / Тесты / Вопросы / Ассистент.
 * Common settings live in the top bar; each mode keeps its own settings in its tab.
 */
public class MainActivity extends Activity implements AppState.Listener {
    private static final int BG = 0xFF060B14;
    private static final int TEXT = 0xFFF2F7FF;
    private static final int MUTED = 0xFF8FA3C0;
    private static final int FAINT = 0xFF5E718F;
    private static final int CYAN = 0xFF5CE1FF;
    private static final int VIOLET = 0xFFA78BFA;
    private static final int PINK = 0xFFFF6EB4;
    private static final int AMBER = 0xFFFFB454;
    private static final int GREEN = 0xFF48E0A4;
    private static final int CARD = 0xFF101A2C;
    private static final int CARD_STROKE = 0x1FFFFFFF;
    private static final int FIELD = 0xFF0A1322;
    private static final int REQ_PERMS = 777;
    private static final int REQ_PICK_TESTS = 778;
    private static final int TAB_TRANSLATE = 0;
    private static final int TAB_TESTS = 1;
    private static final int TAB_QUESTIONS = 2;
    private static final int TAB_ASSISTANT = 3;

    // Header / live state
    private TextView deviceText;
    private TextView statusText;
    private TextView progressText;

    // Tabs
    private int currentTab = TAB_TESTS;
    private final View[] tabViews = new View[4];
    private final LinearLayout[] navItems = new LinearLayout[4];
    private final TextView[] navIcons = new TextView[4];
    private final TextView[] navLabels = new TextView[4];
    private FrameLayout contentHost;

    // Tests tab
    private Button testsBtn;
    private TextView testsStateBadge;
    private TextView testsDbText;
    private EditText ocrInput;
    private Switch shutterSwitch;
    private boolean updatingUi = false;

    // Volume (kept in sync in both Tests and Assistant tabs)
    private SeekBar volBarTests;
    private SeekBar volBarAssist;
    private TextView voiceVolLabelTests;
    private TextView voiceVolLabelAssist;
    private boolean volTracking = false;
    private int maxMusicVolume = 15;

    // Assistant tab
    private LinearLayout quickBox;
    private LinearLayout photoRowMain;
    private LinearLayout customRow;
    private EditText questionInput;
    private LinearLayout autoIntervalRow;
    private LinearLayout autoModeRow;
    private Button autoStartBtn;
    private Button auto10, auto15, auto20, autoWhat, autoAnswer, autoDoc;
    private Button stopVideoBtn;
    private Button talkBtn;
    private Button bubbleBtn;
    private LinearLayout startVideoRow;
    private LinearLayout importRow;
    private TextView answerSource;
    private TextView answerText;
    private ImageView answerImage;
    private long shownAnswerTime = -1;
    private String shownImagePath = null;
    private long historyShown = -2;
    private long lastStepsRefresh = 0L;
    private TextView lastPhotoInfo;
    private ImageView lastPhotoView;
    private String lastPhotoShownPath = "";
    private long lastPhotoShownMtime = -1L;
    private long lastPhotoScanAt = 0L;
    private TextView historyText;

    // Fake lock screen (dim overlay)
    private FrameLayout dimOverlay;
    private TextView dimClock;
    private TextView dimDate;
    private TextView dimStatus;
    private Button dimMainBtn;
    private boolean dimmed = false;
    private boolean dimStopsTests = false;
    private final Handler dimHandler = new Handler(Looper.getMainLooper());

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundRect(int fill, int strokeColor, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            g.setStroke(Math.max(1, dp(1)), strokeColor);
        }
        return g;
    }

    private GradientDrawable gradient(int c1, int c2, int strokeColor, float radiusDp) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{c1, c2});
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            g.setStroke(Math.max(1, dp(1)), strokeColor);
        }
        return g;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private TextView makeText(String text, float sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLineSpacing(dp(2), 1.0f);
        return t;
    }

    private TextView makeBadge(String text, int color) {
        TextView t = makeText(text, 10.5f, color, true);
        t.setLetterSpacing(0.09f);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(11), dp(5), dp(11), dp(5));
        t.setBackground(roundRect(withAlpha(color, 0x24), withAlpha(color, 0x66), 12));
        return t;
    }

    private void styleBadge(TextView badge, String text, int color) {
        if (badge == null) return;
        badge.setText(text);
        badge.setTextColor(color);
        badge.setBackground(roundRect(withAlpha(color, 0x24), withAlpha(color, 0x66), 12));
    }

    private Button makePrimaryButton(String text, int c1, int c2, float sizeSp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(gradient(c1, c2, 0x33FFFFFF, 20));
        b.setPadding(dp(16), dp(13), dp(16), dp(13));
        b.setMinHeight(dp(56));
        b.setMinimumHeight(dp(56));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeSmallButton(String text, int fill, int stroke) {
        return makeSmallButton(text, fill, stroke, TEXT);
    }

    private Button makeSmallButton(String text, int fill, int stroke, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setTextColor(textColor);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundRect(fill, stroke, 14));
        b.setPadding(dp(8), dp(9), dp(8), dp(10));
        b.setMinHeight(dp(46));
        b.setMinimumHeight(dp(46));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), dp(4), dp(3), dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private Button makePillButton(String text, int fill, int stroke, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        b.setTextColor(textColor);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundRect(fill, stroke, 14));
        b.setPadding(dp(14), dp(9), dp(14), dp(10));
        b.setMinHeight(dp(46));
        b.setMinimumHeight(dp(46));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        return b;
    }

    private LinearLayout makeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private LinearLayout makeCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundRect(CARD, CARD_STROKE, 22));
        c.setPadding(dp(16), dp(15), dp(16), dp(15));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(16), dp(6), dp(16), dp(6));
        c.setLayoutParams(lp);
        return c;
    }

    private TextView sectionLabel(String text) {
        TextView t = makeText(text, 11f, MUTED, true);
        t.setLetterSpacing(0.12f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(20), dp(14), dp(20), dp(2));
        t.setLayoutParams(lp);
        return t;
    }

    private TextView hint(String text) {
        TextView t = makeText(text, 11.8f, FAINT, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(7);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView cardTitle(String text) {
        return makeText(text, 16f, TEXT, true);
    }

    private TextView cardSub(String text) {
        TextView t = makeText(text, 12.5f, MUTED, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        t.setLayoutParams(lp);
        return t;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(0x16FFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(4);
        v.setLayoutParams(lp);
        return v;
    }

    private ScrollView makeTabScroll() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setClipToPadding(false);
        sv.setBackgroundColor(BG);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, dp(4), 0, dp(30));
        sv.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private LinearLayout tabRoot(ScrollView sv) {
        return (LinearLayout) sv.getChildAt(0);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        maxMusicVolume = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
        if (maxMusicVolume < 1) maxMusicVolume = 1;
        try {
            Prefs pv = Prefs.load(this);
            if (pv.ttsVolume < 0) {
                int dv = Math.max(1, Math.round(maxMusicVolume * 0.85f));
                pv.ttsVolume = dv;
                pv.save(this);
                if (am != null) am.setStreamVolume(AudioManager.STREAM_MUSIC, dv, 0);
            }
        } catch (Throwable ignored) {
        }
        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(BG);
        rootFrame.addView(buildRoot(), new FrameLayout.LayoutParams(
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
        selectTab(TAB_TESTS);
        refresh();
    }

    private View buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.addView(buildHeader());
        root.addView(buildLiveCard());

        contentHost = new FrameLayout(this);
        root.addView(contentHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        ScrollView translateTab = buildTranslateTab();
        ScrollView testsTab = buildTestsTab();
        ScrollView questionsTab = buildQuestionsTab();
        ScrollView assistantTab = buildAssistantTab();
        tabViews[TAB_TRANSLATE] = translateTab;
        tabViews[TAB_TESTS] = testsTab;
        tabViews[TAB_QUESTIONS] = questionsTab;
        tabViews[TAB_ASSISTANT] = assistantTab;
        for (View v : tabViews) {
            v.setVisibility(View.GONE);
            contentHost.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        root.addView(buildBottomNav());
        return root;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(12), dp(12), dp(2));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = makeText("Jarvis", 23f, TEXT, true);
        title.setLetterSpacing(0.01f);
        titleRow.addView(title);
        TextView chip = makeText("T200B", 10.5f, CYAN, true);
        chip.setLetterSpacing(0.08f);
        chip.setPadding(dp(8), dp(3), dp(8), dp(3));
        chip.setBackground(roundRect(withAlpha(CYAN, 0x1C), withAlpha(CYAN, 0x55), 10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = dp(8);
        chip.setLayoutParams(clp);
        titleRow.addView(chip);
        titleCol.addView(titleRow);

        TextView sub = makeText("Ассистент умных очков", 11.5f, FAINT, false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(1);
        sub.setLayoutParams(slp);
        titleCol.addView(sub);
        header.addView(titleCol);

        Button gear = makePillButton("⚙", 0xFF101A2C, CARD_STROKE, TEXT);
        gear.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        gear.setPadding(dp(12), dp(6), dp(12), dp(8));
        gear.setMinWidth(dp(46));
        gear.setMinimumWidth(dp(46));
        gear.setMinHeight(dp(46));
        gear.setMinimumHeight(dp(46));
        gear.setContentDescription("Общие настройки");
        gear.setOnClickListener(v -> showCommonSettingsDialog());
        header.addView(gear);
        return header;
    }

    private View buildLiveCard() {
        LinearLayout card = makeCard();
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) card.getLayoutParams();
        lp.topMargin = dp(8);
        lp.bottomMargin = dp(4);
        card.setPadding(dp(16), dp(12), dp(16), dp(12));

        deviceText = makeText("", 11.5f, MUTED, false);
        deviceText.setSingleLine(false);
        card.addView(deviceText);

        statusText = makeText("Запуск…", 15f, TEXT, true);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(4);
        statusText.setLayoutParams(stlp);
        card.addView(statusText);

        progressText = makeText("", 10.5f, 0xFF9DB4D4, false);
        progressText.setTypeface(Typeface.MONOSPACE);
        progressText.setLineSpacing(dp(1), 1f);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(5);
        progressText.setLayoutParams(plp);
        card.addView(progressText);
        return card;
    }

    private View buildBottomNav() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF080F1B);
        bar.setPadding(dp(6), dp(7), dp(6), dp(8));
        String[] icons = {"🌐", "📝", "❓", "🤖"};
        String[] labels = {"Перевод", "Тесты", "Вопросы", "Ассистент"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(4), dp(6), dp(4), dp(6));
            item.setClickable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            item.setLayoutParams(lp);
            item.setOnClickListener(v -> selectTab(idx));

            TextView icon = new TextView(this);
            icon.setText(icons[i]);
            icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
            icon.setGravity(Gravity.CENTER);
            item.addView(icon);

            TextView label = new TextView(this);
            label.setText(labels[i]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
            label.setTypeface(Typeface.DEFAULT_BOLD);
            label.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llp.topMargin = dp(2);
            label.setLayoutParams(llp);
            item.addView(label);

            navItems[i] = item;
            navIcons[i] = icon;
            navLabels[i] = label;
            bar.addView(item);
        }
        return bar;
    }

    private void selectTab(int idx) {
        if (idx < 0 || idx >= 4) return;
        currentTab = idx;
        for (int i = 0; i < 4; i++) {
            View v = tabViews[i];
            if (v != null) v.setVisibility(i == idx ? View.VISIBLE : View.GONE);
            LinearLayout item = navItems[i];
            if (item != null) {
                boolean sel = i == idx;
                item.setBackground(roundRect(sel ? 0xFF142440 : 0x00000000,
                        sel ? withAlpha(CYAN, 0x55) : 0, 16));
                item.setAlpha(sel ? 1f : 0.82f);
                if (navIcons[i] != null) navIcons[i].setAlpha(sel ? 1f : 0.75f);
                if (navLabels[i] != null) navLabels[i].setTextColor(sel ? CYAN : MUTED);
            }
        }
    }

    private ScrollView buildTranslateTab() {
        ScrollView sv = makeTabScroll();
        LinearLayout root = tabRoot(sv);
        root.addView(sectionLabel("ПЕРЕВОД"));
        LinearLayout hero = makeCard();
        hero.setPadding(dp(18), dp(20), dp(18), dp(18));
        TextView icon = makeText("🌐", 38f, CYAN, false);
        hero.addView(icon);
        TextView title = makeText("Перевод — скоро", 22f, TEXT, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        title.setLayoutParams(tlp);
        hero.addView(title);
        hero.addView(cardSub("Наведёшь очки на текст, меню или вывеску — Джарвис распознает надпись, переведёт её и озвучит результат в очки."));
        Button go = makePrimaryButton("Открыть Ассистент", 0xFF1565A8, 0xFF2C3E9E, 15f);
        go.setOnClickListener(v -> selectTab(TAB_ASSISTANT));
        hero.addView(go);
        root.addView(hero);

        LinearLayout what = makeCard();
        what.addView(cardTitle("Что появится"));
        what.addView(cardSub("• Перевод текста с фото очков\n• Озвучка перевода в наушники/очки\n• История последних переводов"));
        root.addView(what);
        return sv;
    }

    private ScrollView buildQuestionsTab() {
        ScrollView sv = makeTabScroll();
        LinearLayout root = tabRoot(sv);
        root.addView(sectionLabel("ВОПРОСЫ"));
        LinearLayout hero = makeCard();
        hero.setPadding(dp(18), dp(20), dp(18), dp(18));
        hero.addView(makeText("❓", 38f, VIOLET, false));
        TextView title = makeText("Вопросы — скоро", 22f, TEXT, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(8);
        title.setLayoutParams(tlp);
        hero.addView(title);
        hero.addView(cardSub("Спроси голосом или текстом о том, что видят очки, либо по своим документам и базе знаний — ответ придёт в очки."));
        Button go = makePrimaryButton("Открыть Ассистент", 0xFF5B2BE0, 0xFF7C4DE0, 15f);
        go.setOnClickListener(v -> selectTab(TAB_ASSISTANT));
        hero.addView(go);
        root.addView(hero);

        LinearLayout now = makeCard();
        now.addView(cardTitle("Уже доступно"));
        now.addView(cardSub("На вкладке «Тесты» — автоответ по базе ПДД и своим тестам. На вкладке «Ассистент» — свой вопрос к фото и документ/экран."));
        root.addView(now);
        return sv;
    }

    private ScrollView buildTestsTab() {
        ScrollView sv = makeTabScroll();
        LinearLayout root = tabRoot(sv);

        root.addView(sectionLabel("ТЕСТЫ"));

        // Hero
        LinearLayout hero = makeCard();
        hero.setPadding(dp(18), dp(18), dp(18), dp(18));
        testsStateBadge = makeBadge("●  ГОТОВ", CYAN);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        testsStateBadge.setLayoutParams(blp);
        hero.addView(testsStateBadge);

        TextView title = makeText("Автоответ по тестовым билетам", 23f, TEXT, true);
        title.setLineSpacing(dp(2), 0.98f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        title.setLayoutParams(tlp);
        hero.addView(title);

        hero.addView(cardSub("Очки делают кадр, бот ищет вопрос и варианты в базе. Нашёл — короткий ответ и сразу следующий кадр. Нет теста в кадре — молчит."));

        testsBtn = makePrimaryButton("▶  Запустить тесты", 0xFF5B2BE0, 0xFFB23BD6, 16.5f);
        testsBtn.setOnClickListener(v -> toggleTests());
        hero.addView(testsBtn);
        hero.addView(hint("Экран погаснет, появится заглушка блокировки. Разблокировать — двойной тап, кнопка 🔓 или большая красная кнопка «Остановить тесты»."));
        root.addView(hero);

        root.addView(sectionLabel("НАСТРОЙКИ РЕЖИМА"));

        // Knowledge base
        LinearLayout kb = makeCard();
        kb.addView(cardTitle("База знаний"));
        testsDbText = makeText("", 12.8f, CYAN, true);
        LinearLayout.LayoutParams dblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dblp.topMargin = dp(6);
        testsDbText.setLayoutParams(dblp);
        kb.addView(testsDbText);
        kb.addView(cardSub("ПДД России A/B встроена офлайн. Свои вопросы можно загрузить JSON-файлом."));

        LinearLayout loadRow = makeRow();
        Button loadTestsBtn = makeSmallButton("📥  Загрузить свои тесты (JSON)", 0x1F5CE1FF, 0x665CE1FF, CYAN);
        loadTestsBtn.setOnClickListener(v -> openTestsFilePicker());
        loadRow.addView(loadTestsBtn);
        LinearLayout.LayoutParams lrlp = (LinearLayout.LayoutParams) loadRow.getLayoutParams();
        lrlp.topMargin = dp(6);
        kb.addView(loadRow);

        LinearLayout toolsRow = makeRow();
        Button fmtBtn = makeSmallButton("Формат файла", FIELD, CARD_STROKE, MUTED);
        fmtBtn.setOnClickListener(v -> showTestsFormatDialog());
        Button clearTestsBtn = makeSmallButton("Очистить свои", FIELD, 0x44FF6EB4, 0xFFFF9EC7);
        clearTestsBtn.setOnClickListener(v -> confirmClearCustomTests());
        toolsRow.addView(fmtBtn);
        toolsRow.addView(clearTestsBtn);
        kb.addView(toolsRow);
        root.addView(kb);

        // OCR model
        LinearLayout ocrCard = makeCard();
        ocrCard.addView(cardTitle("Распознавание вопроса"));
        ocrCard.addView(cardSub("OCR-модель читает текст вопроса и обозначения вариантов с кадра."));
        LinearLayout ocrRow = makeRow();
        ocrRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams orlp = (LinearLayout.LayoutParams) ocrRow.getLayoutParams();
        orlp.topMargin = dp(10);
        ocrInput = new EditText(this);
        ocrInput.setSingleLine(true);
        ocrInput.setHint("glm-5.3-flash");
        ocrInput.setTextColor(TEXT);
        ocrInput.setHintTextColor(FAINT);
        ocrInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        ocrInput.setBackground(roundRect(FIELD, 0x30FFFFFF, 14));
        ocrInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams oilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ocrInput.setLayoutParams(oilp);
        ocrRow.addView(ocrInput);
        Button saveOcrBtn = makePillButton("Сохранить", 0x1F5CE1FF, 0x665CE1FF, CYAN);
        LinearLayout.LayoutParams solp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        solp.leftMargin = dp(8);
        saveOcrBtn.setLayoutParams(solp);
        saveOcrBtn.setOnClickListener(v -> saveOcrModel());
        ocrRow.addView(saveOcrBtn);
        ocrCard.addView(ocrRow);
        ocrCard.addView(hint("По умолчанию glm-5.3-flash — быстрая и стабильная."));
        root.addView(ocrCard);

        // Sound & voice
        LinearLayout sound = makeCard();
        sound.addView(cardTitle("Звук"));

        LinearLayout swRow = makeRow();
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams swlp = (LinearLayout.LayoutParams) swRow.getLayoutParams();
        swlp.topMargin = dp(10);
        LinearLayout swText = new LinearLayout(this);
        swText.setOrientation(LinearLayout.VERTICAL);
        swText.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        swText.addView(makeText("Звук затвора", 14f, TEXT, true));
        swText.addView(makeText("Короткий клик в очках (Bluetooth), не в динамике телефона.", 11.5f, FAINT, false));
        swRow.addView(swText);
        shutterSwitch = new Switch(this);
        final Prefs ap0 = Prefs.load(this);
        shutterSwitch.setChecked(ap0.shutterSound);
        shutterSwitch.setOnCheckedChangeListener((CompoundButton buttonView, boolean isChecked) -> {
            if (updatingUi) return;
            Prefs p = Prefs.load(MainActivity.this);
            p.shutterSound = isChecked;
            p.save(MainActivity.this);
            toast(isChecked ? "Звук затвора: ВКЛ (в очках)" : "Звук затвора: выкл");
        });
        swRow.addView(shutterSwitch);
        sound.addView(swRow);

        sound.addView(divider());
        sound.addView(makeVolumeBlock(true));
        sound.addView(hint("Голос усилен примерно на +10 дБ поверх стандартного максимума очков. Клавиши громкости телефона +/− регулируют и запоминают уровень."));
        root.addView(sound);

        // How it works
        LinearLayout how = makeCard();
        how.addView(cardTitle("Как это работает"));
        how.addView(cardSub("1. Наводишь очки на билет или задание целиком.\n2. Нажимаешь «Запустить тесты» — экран гаснет.\n3. Бот отвечает только по базе: «Ответ: 1» или «Задание 1 — ответ А».\n4. Сразу после ответа делает следующий снимок."));
        root.addView(how);
        return sv;
    }

    private LinearLayout makeVolumeBlock(boolean testsMode) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(8);
        col.setLayoutParams(clp);

        TextView label = makeText("Громкость голоса", 13f, TEXT, true);
        if (testsMode) voiceVolLabelTests = label;
        else voiceVolLabelAssist = label;
        col.addView(label);

        SeekBar bar = new SeekBar(this);
        bar.setMax(maxMusicVolume);
        bar.setPadding(0, 0, 0, 0);
        int cur = currentMediaVolume();
        bar.setProgress(cur);
        if (testsMode) volBarTests = bar;
        else volBarAssist = bar;
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateVolumeLabels(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                volTracking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                volTracking = false;
                int v = seekBar.getProgress();
                Prefs p = Prefs.load(MainActivity.this);
                p.ttsVolume = v;
                p.save(MainActivity.this);
                try {
                    AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                    if (am != null) am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
                } catch (Throwable ignored) {
                }
                if (volBarTests != null && volBarTests != seekBar) volBarTests.setProgress(v);
                if (volBarAssist != null && volBarAssist != seekBar) volBarAssist.setProgress(v);
                updateVolumeLabels(v);
                toast("Громкость голоса: " + v + " из " + maxMusicVolume);
            }
        });
        col.addView(bar);
        return col;
    }

    private int currentMediaVolume() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                int v = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                return Math.max(0, Math.min(maxMusicVolume, v));
            }
        } catch (Throwable ignored) {
        }
        int v = Prefs.load(this).ttsVolume;
        if (v < 0) v = Math.max(1, Math.round(maxMusicVolume * 0.85f));
        return Math.max(0, Math.min(maxMusicVolume, v));
    }

    private void syncVolumeUi(int v) {
        int cur = Math.max(0, Math.min(maxMusicVolume, v));
        if (volBarTests != null && volBarTests.getProgress() != cur) volBarTests.setProgress(cur);
        if (volBarAssist != null && volBarAssist.getProgress() != cur) volBarAssist.setProgress(cur);
        updateVolumeLabels(cur);
    }

    /** Hardware volume keys calibrate the media stream that carries the boosted voice to the glasses. */
    private void adjustMediaVolume(int direction) {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    direction > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI);
            int v = Math.max(0, Math.min(maxMusicVolume, am.getStreamVolume(AudioManager.STREAM_MUSIC)));
            Prefs p = Prefs.load(this);
            p.ttsVolume = v;
            p.save(this);
            syncVolumeUi(v);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                adjustMediaVolume(code == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void updateVolumeLabels(int v) {
        int pct = maxMusicVolume > 0 ? Math.round(v * 100f / maxMusicVolume) : 0;
        String txt = "Громкость голоса · " + pct + "%";
        if (voiceVolLabelTests != null) voiceVolLabelTests.setText(txt);
        if (voiceVolLabelAssist != null) voiceVolLabelAssist.setText(txt);
    }

    private ScrollView buildAssistantTab() {
        ScrollView sv = makeTabScroll();
        LinearLayout root = tabRoot(sv);

        root.addView(sectionLabel("БЫСТРЫЕ ДЕЙСТВИЯ"));
        quickBox = new LinearLayout(this);
        quickBox.setOrientation(LinearLayout.VERTICAL);
        quickBox.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Button bWhat = makePrimaryButton("👁  Что это?", 0xFF1565A8, 0xFF2C3E9E, 16f);
        LinearLayout.LayoutParams wlp = (LinearLayout.LayoutParams) bWhat.getLayoutParams();
        wlp.topMargin = 0;
        bWhat.setLayoutParams(wlp);
        bWhat.setOnClickListener(v -> sendAction(JarvisService.ACTION_PHOTO_WHAT, null));
        quickBox.addView(bWhat);
        photoRowMain = makeRow();
        Button bAns = makeSmallButton("🎯  Тест (буква)", 0x1FA78BFA, 0x66A78BFA, 0xFFD5C8FF);
        bAns.setOnClickListener(v -> sendAction(JarvisService.ACTION_PHOTO_ANSWER, null));
        Button bDoc = makeSmallButton("📄  Документ / экран", 0x1F5CE1FF, 0x665CE1FF, 0xFFC9F4FF);
        bDoc.setOnClickListener(v -> sendAction(JarvisService.ACTION_PHOTO_DOC, null));
        photoRowMain.addView(bAns);
        photoRowMain.addView(bDoc);
        quickBox.addView(photoRowMain);
        root.addView(quickBox);
        root.addView(hint("Наведи очки и нажми — очки снимут кадр и пришлют ответ."));
        // Hint is outside a card; add side margins by wrapping? Keep as simple padded text.
        setSideMargins(root.getChildAt(root.getChildCount() - 1), 20);

        root.addView(sectionLabel("СВОЙ ВОПРОС"));
        LinearLayout qCard = makeCard();
        questionInput = new EditText(this);
        questionInput.setHint("Что спросить по фото? (необязательно)");
        questionInput.setTextColor(TEXT);
        questionInput.setHintTextColor(FAINT);
        questionInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        questionInput.setBackground(roundRect(FIELD, 0x30FFFFFF, 14));
        questionInput.setPadding(dp(12), dp(11), dp(12), dp(11));
        questionInput.setSingleLine(true);
        qCard.addView(questionInput);
        customRow = makeRow();
        Button bAsk = makeSmallButton("📷  Спросить по фото", 0x1F5CE1FF, 0x665CE1FF, CYAN);
        bAsk.setOnClickListener(v -> {
            String q = questionInput.getText().toString().trim();
            sendAction(JarvisService.ACTION_PHOTO_ASK, q.isEmpty() ? null : q);
        });
        Button bAskLast = makeSmallButton("🔁  По последнему кадру", FIELD, CARD_STROKE, TEXT);
        bAskLast.setOnClickListener(v -> {
            String q = questionInput.getText().toString().trim();
            sendAction(JarvisService.ACTION_ASK_LAST, q.isEmpty() ? null : q);
        });
        customRow.addView(bAsk);
        customRow.addView(bAskLast);
        qCard.addView(customRow);
        root.addView(qCard);

        root.addView(sectionLabel("АВТО-РЕЖИМ"));
        LinearLayout autoCard = makeCard();
        autoCard.addView(cardSub("Фото по таймеру, пауза после ответа. Кнопка запускает выбранный режим."));
        autoIntervalRow = makeRow();
        auto10 = makeSmallButton("10 с", FIELD, CARD_STROKE);
        auto10.setOnClickListener(v -> setAutoInterval(10));
        auto15 = makeSmallButton("15 с", FIELD, CARD_STROKE);
        auto15.setOnClickListener(v -> setAutoInterval(15));
        auto20 = makeSmallButton("20 с", FIELD, CARD_STROKE);
        auto20.setOnClickListener(v -> setAutoInterval(20));
        autoIntervalRow.addView(auto10);
        autoIntervalRow.addView(auto15);
        autoIntervalRow.addView(auto20);
        autoCard.addView(autoIntervalRow);
        autoModeRow = makeRow();
        autoWhat = makeSmallButton("Что это?", FIELD, CARD_STROKE);
        autoWhat.setOnClickListener(v -> setAutoMode("what"));
        autoAnswer = makeSmallButton("Тест", FIELD, CARD_STROKE);
        autoAnswer.setOnClickListener(v -> setAutoMode("answer"));
        autoDoc = makeSmallButton("Документ", FIELD, CARD_STROKE);
        autoDoc.setOnClickListener(v -> setAutoMode("document"));
        autoModeRow.addView(autoWhat);
        autoModeRow.addView(autoAnswer);
        autoModeRow.addView(autoDoc);
        autoCard.addView(autoModeRow);
        autoStartBtn = makePrimaryButton("▶  Запустить авто-режим", 0xFFB35F1E, 0xFFE59A4B, 15.5f);
        autoStartBtn.setOnClickListener(v -> toggleAuto());
        autoCard.addView(autoStartBtn);
        autoCard.addView(hint("Полный чёткий кадр по Wi‑Fi очков занимает 30–90 с. VPN должен быть выключен."));
        root.addView(autoCard);

        root.addView(sectionLabel("ПОСЛЕДНИЙ ОТВЕТ"));
        LinearLayout ansCard = makeCard();
        answerSource = makeText("Ответ появится здесь", 11.5f, CYAN, true);
        ansCard.addView(answerSource);
        answerImage = new ImageView(this);
        answerImage.setAdjustViewBounds(true);
        answerImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        answerImage.setVisibility(View.GONE);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(8);
        answerImage.setLayoutParams(ilp);
        answerImage.setMaxHeight(dp(280));
        ansCard.addView(answerImage);
        answerText = makeText("Пока нет ответа.", 17f, TEXT, true);
        LinearLayout.LayoutParams atlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        atlp.topMargin = dp(8);
        answerText.setLayoutParams(atlp);
        ansCard.addView(answerText);
        LinearLayout speakRow = makeRow();
        Button speakBtn = makeSmallButton("🔊  Озвучить ещё раз", 0x1F5CE1FF, 0x665CE1FF, CYAN);
        speakBtn.setOnClickListener(v -> sendAction(JarvisService.ACTION_SPEAK_LAST, null));
        speakRow.addView(speakBtn);
        ansCard.addView(speakRow);
        root.addView(ansCard);

        root.addView(sectionLabel("ПОСЛЕДНЕЕ ФОТО"));
        LinearLayout photoCard = makeCard();
        lastPhotoView = new ImageView(this);
        lastPhotoView.setAdjustViewBounds(true);
        lastPhotoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        lastPhotoView.setVisibility(View.GONE);
        photoCard.addView(lastPhotoView);
        lastPhotoInfo = makeText("Фото ещё не сделано.", 12f, MUTED, false);
        LinearLayout.LayoutParams pilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pilp.topMargin = dp(8);
        lastPhotoInfo.setLayoutParams(pilp);
        photoCard.addView(lastPhotoInfo);
        LinearLayout photoBtns = makeRow();
        Button refreshPhotoBtn = makeSmallButton("🔄  Обновить", FIELD, CARD_STROKE);
        refreshPhotoBtn.setOnClickListener(v -> {
            lastPhotoShownPath = "";
            lastPhotoScanAt = 0L;
            refresh();
        });
        Button savePhotoBtn = makeSmallButton("💾  В галерею", FIELD, CARD_STROKE);
        savePhotoBtn.setOnClickListener(v -> exportLatestPhotoToGallery());
        photoBtns.addView(refreshPhotoBtn);
        photoBtns.addView(savePhotoBtn);
        photoCard.addView(photoBtns);
        root.addView(photoCard);

        root.addView(sectionLabel("ВИДЕО, РАЗГОВОР, ИМПОРТ"));
        LinearLayout mediaCard = makeCard();
        startVideoRow = makeRow();
        Button bVidWhat = makeSmallButton("🎥  Видео → что это?", 0x1FFF6EB4, 0x66FF6EB4, 0xFFFFC2DE);
        bVidWhat.setOnClickListener(v -> sendAction(JarvisService.ACTION_VIDEO_START_WHAT, null));
        Button bVidAns = makeSmallButton("🎥  Видео → тест", 0x1FFF6EB4, 0x66FF6EB4, 0xFFFFC2DE);
        bVidAns.setOnClickListener(v -> sendAction(JarvisService.ACTION_VIDEO_START_ANSWER, null));
        startVideoRow.addView(bVidWhat);
        startVideoRow.addView(bVidAns);
        mediaCard.addView(startVideoRow);
        stopVideoBtn = makePrimaryButton("⏹  Остановить видео и спросить", 0xFF8E1F4B, 0xFFC43D72, 15f);
        stopVideoBtn.setVisibility(View.GONE);
        stopVideoBtn.setOnClickListener(v -> sendAction(JarvisService.ACTION_VIDEO_STOP, null));
        mediaCard.addView(stopVideoBtn);
        mediaCard.addView(divider());
        importRow = makeRow();
        Button bImpWhat = makeSmallButton("📥  С очков → что это?", FIELD, CARD_STROKE);
        bImpWhat.setOnClickListener(v -> sendAction(JarvisService.ACTION_IMPORT_WHAT, null));
        Button bImpAns = makeSmallButton("📥  С очков → тест", FIELD, CARD_STROKE);
        bImpAns.setOnClickListener(v -> sendAction(JarvisService.ACTION_IMPORT_ANSWER, null));
        importRow.addView(bImpWhat);
        importRow.addView(bImpAns);
        mediaCard.addView(importRow);
        talkBtn = makePrimaryButton("🎙  Записать разговор и проанализировать", 0xFF0E6B5A, 0xFF1788A8, 14.5f);
        talkBtn.setOnClickListener(v -> sendAction(AppState.talking
                ? JarvisService.ACTION_TALK_STOP : JarvisService.ACTION_TALK_START, null));
        mediaCard.addView(talkBtn);
        mediaCard.addView(hint("До 90 секунд с микрофона очков: резюме разговора и анализ аргументов оппонента."));
        root.addView(mediaCard);

        root.addView(sectionLabel("ИСТОРИЯ"));
        LinearLayout histCard = makeCard();
        historyText = makeText("Пока пусто", 12.5f, MUTED, false);
        histCard.addView(historyText);
        root.addView(histCard);

        root.addView(sectionLabel("ГОЛОС И ЭКРАН · НАСТРОЙКИ АССИСТЕНТА"));
        LinearLayout vsCard = makeCard();
        vsCard.addView(makeVolumeBlock(false));
        LinearLayout vsRow = makeRow();
        Button voiceTestBtn = makeSmallButton("🔈  Проверить голос", 0x1F5CE1FF, 0x665CE1FF, CYAN);
        voiceTestBtn.setOnClickListener(v -> sendAction(JarvisService.ACTION_TEST_TTS, null));
        Button dimBtn = makeSmallButton("🌑  Приглушить экран", 0x1FFF6EB4, 0x66FF6EB4, 0xFFFFC2DE);
        dimBtn.setOnClickListener(v -> enterDim(false));
        vsRow.addView(voiceTestBtn);
        vsRow.addView(dimBtn);
        vsCard.addView(vsRow);
        vsCard.addView(hint("Голос звучит в очках (Bluetooth A2DP), усилен примерно на +10 дБ поверх стандартного максимума. Клавиши +/− телефона тоже регулируют громкость. Приглушённый экран — чёрные часы; разблокировка двойным тапом или кнопкой 🔓."));
        root.addView(vsCard);

        root.addView(sectionLabel("ПРОЧЕЕ"));
        LinearLayout miscCard = makeCard();
        LinearLayout miscRow1 = makeRow();
        bubbleBtn = makeSmallButton("◉  Плавающая кнопка", FIELD, CARD_STROKE);
        bubbleBtn.setOnClickListener(v -> toggleBubble());
        miscRow1.addView(bubbleBtn);
        Button bReload = makeSmallButton("⟳  Переподключить очки", FIELD, CARD_STROKE);
        bReload.setOnClickListener(v -> sendAction(JarvisService.ACTION_RECONNECT, null));
        miscRow1.addView(bReload);
        miscCard.addView(miscRow1);
        LinearLayout miscRow2 = makeRow();
        Button permsBtn = makeSmallButton("🔐  Доступы и батарея", FIELD, CARD_STROKE);
        permsBtn.setOnClickListener(v -> showPermissionsDialog());
        miscRow2.addView(permsBtn);
        Button commonBtn = makeSmallButton("⚙  Общие настройки", FIELD, CARD_STROKE);
        commonBtn.setOnClickListener(v -> showCommonSettingsDialog());
        miscRow2.addView(commonBtn);
        miscCard.addView(miscRow2);
        miscCard.addView(hint("Совет: очки держи ровно, вопрос и все варианты — в кадре. EYEVUE не должен быть открыт. VPN выключай на время скачивания фото."));
        root.addView(miscCard);

        return sv;
    }

    private void setSideMargins(View v, float dp) {
        if (v == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof LinearLayout.LayoutParams) {
            ((LinearLayout.LayoutParams) lp).leftMargin = dp(dp);
            ((LinearLayout.LayoutParams) lp).rightMargin = dp(dp);
            v.setLayoutParams(lp);
        }
    }

    private void saveOcrModel() {
        if (ocrInput == null) return;
        String m = ocrInput.getText().toString().trim();
        if (m.isEmpty()) m = "glm-5.3-flash";
        Prefs p = Prefs.load(this);
        p.ocrModel = m;
        p.save(this);
        toast("OCR-модель: " + m);
    }

    // ---------------- fake lock screen (dim overlay) ----------------

    private FrameLayout buildDimOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF04070C, 0xFF081120}));
        overlay.setVisibility(View.GONE);
        overlay.setClickable(true);
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                unlockDim();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                return true;
            }
        });
        overlay.setOnTouchListener((v, e) -> {
            gd.onTouchEvent(e);
            return true;
        });

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        clp.leftMargin = dp(20);
        clp.rightMargin = dp(20);
        center.setLayoutParams(clp);

        TextView badge = makeBadge("●  JARVIS · T200B", CYAN);
        center.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dimClock = new TextView(this);
        dimClock.setTextColor(TEXT);
        dimClock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 98f);
        dimClock.setGravity(Gravity.CENTER);
        dimClock.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        LinearLayout.LayoutParams clklp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clklp.topMargin = dp(4);
        dimClock.setLayoutParams(clklp);
        center.addView(dimClock);

        dimDate = new TextView(this);
        dimDate.setTextColor(MUTED);
        dimDate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        dimDate.setGravity(Gravity.CENTER);
        center.addView(dimDate);

        dimStatus = new TextView(this);
        dimStatus.setTextColor(0xFFB9CBE5);
        dimStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        dimStatus.setGravity(Gravity.CENTER);
        dimStatus.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(26);
        dimStatus.setLayoutParams(stlp);
        center.addView(dimStatus);
        overlay.addView(center);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM;
        blp.leftMargin = dp(20);
        blp.rightMargin = dp(20);
        blp.bottomMargin = dp(28);
        bottom.setLayoutParams(blp);

        TextView tapHint = makeText("Двойной тап по экрану — разблокировать", 12f, FAINT, false);
        tapHint.setGravity(Gravity.CENTER);
        bottom.addView(tapHint);

        LinearLayout btnRow = makeRow();
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams brlp = (LinearLayout.LayoutParams) btnRow.getLayoutParams();
        brlp.topMargin = dp(10);

        dimMainBtn = new Button(this);
        dimMainBtn.setText("⏹  Остановить тесты");
        dimMainBtn.setAllCaps(false);
        dimMainBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        dimMainBtn.setTextColor(Color.WHITE);
        dimMainBtn.setTypeface(Typeface.DEFAULT_BOLD);
        dimMainBtn.setBackground(gradient(0xFFC21F4E, 0xFFFF5C8A, 0x44FFFFFF, 20));
        dimMainBtn.setPadding(dp(16), dp(13), dp(16), dp(14));
        dimMainBtn.setMinWidth(0);
        dimMainBtn.setMinimumWidth(0);
        dimMainBtn.setMinHeight(dp(56));
        dimMainBtn.setMinimumHeight(dp(56));
        dimMainBtn.setStateListAnimator(null);
        LinearLayout.LayoutParams dmlp = new LinearLayout.LayoutParams(0, dp(56), 1f);
        dimMainBtn.setLayoutParams(dmlp);
        dimMainBtn.setOnClickListener(v -> unlockDim());
        btnRow.addView(dimMainBtn);

        Button unlock = new Button(this);
        unlock.setText("🔓");
        unlock.setAllCaps(false);
        unlock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        unlock.setTextColor(TEXT);
        unlock.setBackground(roundRect(0xFF142033, 0x44FFFFFF, 20));
        unlock.setPadding(0, 0, 0, 0);
        unlock.setMinWidth(0);
        unlock.setMinimumWidth(0);
        unlock.setMinHeight(0);
        unlock.setMinimumHeight(0);
        unlock.setStateListAnimator(null);
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(dp(56), dp(56));
        ulp.leftMargin = dp(10);
        unlock.setLayoutParams(ulp);
        unlock.setOnClickListener(v -> unlockDim());
        btnRow.addView(unlock);

        bottom.addView(btnRow);
        overlay.addView(bottom);
        return overlay;
    }

    private void enterDim(boolean stopsTests) {
        if (dimOverlay == null) return;
        dimStopsTests = stopsTests;
        if (dimMainBtn != null) {
            dimMainBtn.setText(stopsTests ? "⏹  Остановить тесты" : "🔓  Разблокировать");
        }
        if (!dimmed) {
            dimmed = true;
            updateDimClock();
            dimOverlay.setVisibility(View.VISIBLE);
            dimOverlay.bringToFront();
            dimHandler.removeCallbacksAndMessages(null);
            dimHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!dimmed) return;
                    updateDimClock();
                    dimHandler.postDelayed(this, 1000);
                }
            }, 1000);
            try {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = 0.01f;
                getWindow().setAttributes(lp);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } catch (Throwable ignored) {
            }
        }
    }

    private void unlockDim() {
        if (dimStopsTests && (AppState.testsRunning || AppState.autoRunning)) {
            sendAction(JarvisService.ACTION_AUTO_STOP, null);
        }
        dimStopsTests = false;
        exitDim();
        refresh();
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
        if (dimStatus != null) {
            String st = AppState.status == null ? "" : AppState.status.trim();
            if (st.isEmpty()) st = "Тесты идут…";
            if (st.length() > 110) st = st.substring(0, 108) + "…";
            dimStatus.setText(st);
        }
    }

    // ---------------- actions ----------------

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

    private void toggleTests() {
        if (AppState.autoRunning || AppState.testsRunning) {
            sendAction(JarvisService.ACTION_AUTO_STOP, null);
            if (dimmed) exitDim();
            return;
        }
        if (AppState.recording || AppState.talking || AppState.busy) {
            toast("Занято: дождись завершения текущей операции");
            return;
        }
        try {
            Intent i = new Intent(this, JarvisService.class)
                    .setAction(JarvisService.ACTION_AUTO_START)
                    .putExtra("interval", 10)
                    .putExtra("mode", "answer")
                    .putExtra("tests", true);
            startForegroundService(i);
            enterDim(true);
        } catch (Throwable t) {
            toast("Ошибка запуска «Тесты»: " + t.getMessage());
        }
    }

    private void toggleAuto() {
        if (AppState.autoRunning) {
            sendAction(JarvisService.ACTION_AUTO_STOP, null);
            return;
        }
        Prefs p = Prefs.load(this);
        String q = questionInput == null ? "" : questionInput.getText().toString().trim();
        String mode = p.autoMode == null ? "what" : p.autoMode;
        try {
            Intent i = new Intent(this, JarvisService.class)
                    .setAction(JarvisService.ACTION_AUTO_START)
                    .putExtra("interval", p.autoIntervalSec)
                    .putExtra("mode", mode);
            if (!q.isEmpty()) i.putExtra("question", q);
            startForegroundService(i);
        } catch (Throwable t) {
            toast("Ошибка запуска авто-режима: " + t.getMessage());
        }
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

    private void styleSeg(Button b, boolean selected, int accent) {
        if (b == null) return;
        int fill = selected ? withAlpha(accent, 0x33) : FIELD;
        int stroke = selected ? withAlpha(accent, 0xAA) : 0x22FFFFFF;
        b.setBackground(roundRect(fill, stroke, 14));
        b.setTextColor(selected ? Color.WHITE : MUTED);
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

    private void showTestsFormatDialog() {
        String msg = "Файл — JSON-массив вопросов. Поля:\n"
                + "• q / question — текст вопроса\n"
                + "• a / options / answers — варианты ответов\n"
                + "• правильный ответ: answer — номер (1,2,3…), или c — индекс с 0, или correct — буква («Б»)\n"
                + "• t / ticket — необязательная подпись\n\n"
                + "Пример:\n"
                + "[\n"
                + " {\"q\":\"Столица Франции?\",\"a\":[\"Берлин\",\"Париж\",\"Мадрид\"],\"answer\":2},\n"
                + " {\"q\":\"Какой газ преобладает в воздухе?\",\"a\":[\"Кислород\",\"Азот\"],\"c\":1}\n"
                + "]\n\n"
                + "Билеты ПДД можно брать в исходном виде (question/options/answer_text/is_correct).\n"
                + "Загрузка: кнопка «Загрузить свои тесты (JSON)» или файл custom_tests.json в Android/data/com.t200b.jarvis/files/.";
        new AlertDialog.Builder(this)
                .setTitle("Формат своих тестов")
                .setMessage(msg)
                .setPositiveButton("Понятно", null)
                .show();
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

    // ---------------- permissions & settings ----------------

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
                + "• «Батарея без ограничений» (HyperOS иначе усыпляет фон).\n"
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
                toast("Разреши «Поверх других окон» для плавающей кнопки");
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) {
                toast("Открой настройки приложения → Поверх других окон");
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
        e.setHintTextColor(FAINT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        e.setBackground(roundRect(FIELD, 0x30FFFFFF, 12));
        e.setPadding(dp(10), dp(9), dp(10), dp(9));
        if (secret) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        }
        box.addView(e);
        return e;
    }

    /** Common settings: API keys, base URL, models for answers/audio, TTS on/off, permissions. */
    private void showCommonSettingsDialog() {
        Prefs p = Prefs.load(this);
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(4), dp(20), dp(12));
        sv.addView(box);
        box.addView(makeText("Общие для всех режимов", 12f, FAINT, false));

        EditText base = dialogField(box, "Base URL (OpenAI-совместимый API)", p.baseUrl, false);
        EditText key = dialogField(box, "API key", p.apiKey, true);
        EditText model = dialogField(box, "Модель ответов (vision) для фото/видео", p.chatModel, false);
        EditText fallbacks = dialogField(box, "Резервные модели (через запятую)", p.fallbackModels, false);
        EditText audioModel = dialogField(box, "Модель для аудио (разговор)", p.audioModel, false);
        EditText session = dialogField(box, "x-opencode-session (для OpenCode Go)", p.sessionId, false);

        Switch ttsSwitch = new Switch(this);
        ttsSwitch.setText("Озвучивать ответы (TTS)");
        ttsSwitch.setTextColor(TEXT);
        ttsSwitch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        ttsSwitch.setChecked(p.ttsEnabled);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(12);
        ttsSwitch.setLayoutParams(clp);
        box.addView(ttsSwitch);

        TextView note = makeText("Модель OCR, база знаний и звук затвора — в настройках режима «Тесты». "
                + "Громкость голоса — в настройках «Тесты» и «Ассистент».\n"
                + "По умолчанию: OpenCode Go (https://opencode.ai/inference/go/openai/v1), deepseek-v4.1-flash. Ключ хранится только на телефоне.",
                11.5f, MUTED, false);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = dp(12);
        note.setLayoutParams(nlp);
        box.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("Общие настройки")
                .setView(sv)
                .setPositiveButton("Сохранить", (d, w) -> {
                    Prefs c = Prefs.load(this);
                    c.baseUrl = base.getText().toString().trim();
                    c.apiKey = key.getText().toString().trim();
                    c.chatModel = model.getText().toString().trim();
                    c.fallbackModels = fallbacks.getText().toString().trim();
                    c.audioModel = audioModel.getText().toString().trim();
                    c.sessionId = session.getText().toString().trim();
                    c.ttsEnabled = ttsSwitch.isChecked();
                    if (c.baseUrl.isEmpty()) c.baseUrl = "https://opencode.ai/inference/go/openai/v1";
                    if (c.chatModel.isEmpty()) c.chatModel = "deepseek-v4.1-flash";
                    if (c.audioModel.isEmpty()) c.audioModel = "mimo-v2.6-flash";
                    if (c.sessionId.isEmpty()) c.sessionId = "t200b-jarvis-" + java.util.UUID.randomUUID();
                    c.save(this);
                    toast("Общие настройки сохранены");
                    refresh();
                })
                .setNeutralButton("Доступы и батарея", (d, w) -> showPermissionsDialog())
                .setNegativeButton("Закрыть", null)
                .show();
    }

    // ---------------- lifecycle & refresh ----------------

    @Override
    protected void onResume() {
        super.onResume();
        AppState.addListener(this);
        sendAction(JarvisService.ACTION_UPDATE_BUBBLE, null);
        if (AppState.testsRunning && !dimmed) {
            // Returning to the app while the tests loop is active: show the fake lock screen again.
            enterDim(true);
        }
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        AppState.removeListener(this);
    }

    @Override
    public void onBackPressed() {
        if (dimmed) return;
        if (currentTab != TAB_TESTS && contentHost != null) {
            selectTab(TAB_TESTS);
            return;
        }
        super.onBackPressed();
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
        if (AppState.bleConnected) {
            dev.append("🟢 Очки на связи");
            if (AppState.battery >= 0) {
                dev.append(" · ").append(AppState.battery).append('%');
                if (AppState.charging) dev.append(" ⚡");
            }
        } else if (AppState.bleConnecting) {
            dev.append("🟡 Подключаю очки…");
        } else {
            dev.append("🔴 Очки не подключены");
        }
        if (AppState.busy) dev.append(" · выполняю…");
        if (AppState.speaking) dev.append(" · говорю");
        if (AppState.testsRunning) dev.append(" · ТЕСТЫ");
        else if (AppState.autoRunning) dev.append(" · АВТО");
        if (GlassesWifi.isVpnActive(this)) {
            dev.append("\n⚠ VPN включён: Wi‑Fi очков блокируется — выключи VPN (Happ) для чёткого фото");
        }
        deviceText.setText(dev.toString());

        long now = System.currentTimeMillis();
        if (progressText != null && now - lastStepsRefresh > 200) {
            lastStepsRefresh = now;
            List<String> steps = AppState.stepsSnapshot();
            if (steps.isEmpty()) {
                progressText.setText("Ход выполнения появится здесь.");
            } else {
                int from = Math.max(0, steps.size() - 3);
                StringBuilder sb = new StringBuilder();
                for (int i = from; i < steps.size(); i++) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(steps.get(i));
                }
                progressText.setText(sb.toString());
            }
        }

        Prefs ap = Prefs.load(this);

        boolean tr = AppState.testsRunning || (AppState.autoRunning && dimmed);
        if (testsBtn != null) {
            testsBtn.setText(tr ? "⏹  Остановить тесты" : "▶  Запустить тесты");
            testsBtn.setBackground(tr
                    ? gradient(0xFFC21F4E, 0xFFFF5C8A, 0x44FFFFFF, 20)
                    : gradient(0xFF5B2BE0, 0xFFB23BD6, 0x33FFFFFF, 20));
            testsBtn.setEnabled(tr || (!AppState.autoRunning && !AppState.busy && !AppState.recording && !AppState.talking));
            testsBtn.setAlpha(testsBtn.isEnabled() ? 1f : 0.45f);
        }
        if (testsStateBadge != null) {
            if (tr) styleBadge(testsStateBadge, "●  ТЕСТЫ ИДУТ", PINK);
            else if (AppState.autoRunning) styleBadge(testsStateBadge, "●  АВТО-РЕЖИМ", VIOLET);
            else styleBadge(testsStateBadge, "●  ГОТОВ", GREEN);
        }
        if (testsDbText != null) {
            testsDbText.setText("ПДД A/B · " + PddDb.pddCount() + " вопросов\nСвои тесты · " + PddDb.customCount() + " вопросов");
        }
        if (ocrInput != null && !ocrInput.hasFocus()) {
            String cur = ap.ocrModel == null ? "" : ap.ocrModel;
            if (!cur.equals(ocrInput.getText().toString())) {
                ocrInput.setText(cur);
            }
        }
        if (shutterSwitch != null && shutterSwitch.isChecked() != ap.shutterSound) {
            updatingUi = true;
            shutterSwitch.setChecked(ap.shutterSound);
            updatingUi = false;
        }
        if (!volTracking) {
            int curVol = currentMediaVolume();
            if (volBarTests != null && volBarTests.getProgress() != curVol) volBarTests.setProgress(curVol);
            if (volBarAssist != null && volBarAssist.getProgress() != curVol) volBarAssist.setProgress(curVol);
            updateVolumeLabels(curVol);
        }

        if (stopVideoBtn != null) stopVideoBtn.setVisibility(AppState.recording ? View.VISIBLE : View.GONE);
        boolean idle = !AppState.recording && !AppState.talking && !AppState.autoRunning;
        boolean noTalk = !AppState.recording && !AppState.talking;
        if (startVideoRow != null) setEnabledRecursive(startVideoRow, noTalk);
        if (importRow != null) setEnabledRecursive(importRow, idle);
        if (quickBox != null) setEnabledRecursive(quickBox, idle);
        if (photoRowMain != null) setEnabledRecursive(photoRowMain, idle);
        if (customRow != null) setEnabledRecursive(customRow, idle);
        if (talkBtn != null) {
            talkBtn.setText(AppState.talking ? "⏹  Остановить и проанализировать разговор" : "🎙  Записать разговор и проанализировать");
            talkBtn.setBackground(AppState.talking
                    ? gradient(0xFF8E1F4B, 0xFFC43D72, 0x33FFFFFF, 20)
                    : gradient(0xFF0E6B5A, 0xFF1788A8, 0x33FFFFFF, 20));
            talkBtn.setEnabled(!AppState.recording && !AppState.autoRunning);
            talkBtn.setAlpha(talkBtn.isEnabled() ? 1f : 0.45f);
        }
        int iv = ap.autoIntervalSec;
        styleSeg(auto10, iv == 10, PINK);
        styleSeg(auto15, iv == 15, PINK);
        styleSeg(auto20, iv == 20, PINK);
        String am = ap.autoMode == null ? "what" : ap.autoMode;
        styleSeg(autoWhat, "what".equals(am), CYAN);
        styleSeg(autoAnswer, "answer".equals(am), VIOLET);
        styleSeg(autoDoc, "document".equals(am), CYAN);
        boolean autoControls = !AppState.autoRunning && !AppState.recording && !AppState.talking;
        if (autoIntervalRow != null) setEnabledRecursive(autoIntervalRow, autoControls);
        if (autoModeRow != null) setEnabledRecursive(autoModeRow, autoControls);
        if (autoStartBtn != null) {
            autoStartBtn.setText(AppState.autoRunning
                    ? "⏹  Остановить авто-режим"
                    : "▶  Запустить авто-режим (пауза " + iv + " с)");
            autoStartBtn.setBackground(AppState.autoRunning
                    ? gradient(0xFFC21F4E, 0xFFFF5C8A, 0x44FFFFFF, 20)
                    : gradient(0xFFB35F1E, 0xFFE59A4B, 0x33FFFFFF, 20));
            autoStartBtn.setEnabled(AppState.autoRunning || (!AppState.busy && !AppState.recording && !AppState.talking));
            autoStartBtn.setAlpha(autoStartBtn.isEnabled() ? 1f : 0.5f);
        }

        if (answerText != null) {
            String ans = AppState.lastAnswer == null ? "" : AppState.lastAnswer;
            if (ans.isEmpty() && AppState.lastError != null && !AppState.lastError.isEmpty()) {
                ans = "Ошибка: " + AppState.lastError;
            }
            answerText.setText(ans.isEmpty() ? "Пока нет ответа." : ans);
            answerSource.setText(ans.isEmpty() ? "Ответ появится здесь" : (AppState.lastSource == null ? "Ответ" : AppState.lastSource));
        }
        if (answerImage != null && shownAnswerTime != AppState.lastAnswerTime) {
            shownAnswerTime = AppState.lastAnswerTime;
            String path = AppState.lastImagePath == null ? "" : AppState.lastImagePath;
            if (path.isEmpty()) {
                shownImagePath = "";
                answerImage.setVisibility(View.GONE);
            } else if (!path.equals(shownImagePath)) {
                shownImagePath = path;
                showImage(path);
            }
        }
        if (historyText != null && AppState.lastAnswerTime != historyShown) {
            historyShown = AppState.lastAnswerTime;
            refreshHistory();
        }
        if (bubbleBtn != null) {
            bubbleBtn.setText(ap.bubbleEnabled ? "◉  Плавающая кнопка: ВКЛ" : "◉  Плавающая кнопка");
        }
        refreshLatestPhoto();
        if (dimmed) updateDimClock();
    }

    private void setEnabledRecursive(View v, boolean enabled) {
        if (v == null) return;
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.42f);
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
            while (maxSide / (sample * 2) > 1000) {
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
            if (latest == null) {
                lastPhotoView.setVisibility(View.GONE);
                lastPhotoInfo.setText("Фото ещё не сделано.");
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
            while (maxSide / (sample * 2) > 1100) {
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
                sb.append("\n⚠ Это размытое BLE‑превью — для чтения текста нужен полный кадр по Wi‑Fi (3200×2400).");
            }
            lastPhotoInfo.setText(sb.toString());
        } catch (Throwable t) {
            lastPhotoInfo.setText("Не удалось прочитать фото: " + t.getMessage());
        }
    }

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

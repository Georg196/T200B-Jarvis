package com.t200b.jarvis;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Optional floating bubble over other apps: quick "what is it / answer / video" buttons. */
public final class BubbleOverlay {
    private static final String TAG = "T200Jarvis";
    private final Context ctx;
    private final WindowManager wm;
    private LinearLayout root;
    private LinearLayout panel;
    private TextView bubble;
    private TextView videoBtn;
    private TextView talkBtn;
    private TextView autoBtn;
    private WindowManager.LayoutParams params;
    private boolean added;
    private boolean recording;
    private boolean talking;
    private boolean autoRunning;
    private boolean expanded;

    public BubbleOverlay(Context context) {
        this.ctx = context.getApplicationContext();
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    private int dp(float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private TextView circleButton(String text, int sizeDp, int bg, int stroke) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(sizeDp >= 56 ? 22f : 19f);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(bg);
        g.setStroke(dp(1.5f), stroke);
        t.setBackground(g);
        int s = dp(sizeDp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        lp.topMargin = dp(6);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        t.setLayoutParams(lp);
        t.setElevation(dp(6));
        return t;
    }

    public void show() {
        if (added) {
            return;
        }
        if (!Settings.canDrawOverlays(ctx)) {
            Log.w(TAG, "bubble: no overlay permission");
            return;
        }
        if (wm == null) {
            return;
        }
        try {
            root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_HORIZONTAL);
            root.setPadding(dp(4), dp(4), dp(4), dp(4));

            bubble = circleButton("J", 56, 0xE60E2A5C, 0xFF5CE1FF);
            bubble.setOnTouchListener(new View.OnTouchListener() {
                float downRawX, downRawY;
                int startX, startY;
                boolean moved;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downRawX = e.getRawX();
                            downRawY = e.getRawY();
                            startX = params.x;
                            startY = params.y;
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float dx = e.getRawX() - downRawX;
                            float dy = e.getRawY() - downRawY;
                            if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) {
                                moved = true;
                            }
                            if (moved) {
                                int sw = ctx.getResources().getDisplayMetrics().widthPixels;
                                int sh = ctx.getResources().getDisplayMetrics().heightPixels;
                                params.x = Math.max(0, Math.min(sw - dp(64), startX + (int) dx));
                                params.y = Math.max(0, Math.min(sh - dp(64), startY + (int) dy));
                                try {
                                    wm.updateViewLayout(root, params);
                                } catch (Throwable ignored) {
                                }
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (!moved) {
                                togglePanel();
                            }
                            return true;
                        default:
                            return false;
                    }
                }
            });
            root.addView(bubble);

            panel = new LinearLayout(ctx);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setGravity(Gravity.CENTER_HORIZONTAL);
            panel.setVisibility(View.GONE);

            TextView whatBtn = circleButton("👁", 50, 0xD91B2B4D, 0xAA5CE1FF);
            whatBtn.setOnClickListener(v -> {
                collapse();
                fire(JarvisService.ACTION_PHOTO_WHAT);
            });
            TextView ansBtn = circleButton("🎯", 50, 0xD91B2B4D, 0xAAA78BFA);
            ansBtn.setOnClickListener(v -> {
                collapse();
                fire(JarvisService.ACTION_PHOTO_ANSWER);
            });
            videoBtn = circleButton("🎥", 50, 0xD91B2B4D, 0xAAFF7AD9);
            videoBtn.setOnClickListener(v -> {
                collapse();
                fire(recording ? JarvisService.ACTION_VIDEO_STOP : JarvisService.ACTION_VIDEO_START_WHAT);
            });
            talkBtn = circleButton("🎙", 50, 0xD91B2B4D, 0xAA5CE1FF);
            talkBtn.setOnClickListener(v -> {
                collapse();
                fire(talking ? JarvisService.ACTION_TALK_STOP : JarvisService.ACTION_TALK_START);
            });
            autoBtn = circleButton("🔁", 50, 0xD91B2B4D, 0xAAFFB347);
            autoBtn.setOnClickListener(v -> {
                collapse();
                fire(autoRunning ? JarvisService.ACTION_AUTO_STOP : JarvisService.ACTION_AUTO_START);
            });
            panel.addView(whatBtn);
            panel.addView(ansBtn);
            panel.addView(videoBtn);
            panel.addView(talkBtn);
            panel.addView(autoBtn);
            root.addView(panel);

            int sw = ctx.getResources().getDisplayMetrics().widthPixels;
            int sh = ctx.getResources().getDisplayMetrics().heightPixels;
            params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            params.x = Math.max(0, sw - dp(72));
            params.y = Math.max(0, sh / 2 - dp(30));
            wm.addView(root, params);
            added = true;
            updateState(recording, talking, autoRunning);
            Log.i(TAG, "bubble: shown");
        } catch (Throwable t) {
            Log.w(TAG, "bubble: show failed: " + t.getMessage());
            added = false;
        }
    }

    private void togglePanel() {
        expanded = !expanded;
        if (panel != null) {
            panel.setVisibility(expanded ? View.VISIBLE : View.GONE);
        }
    }

    private void collapse() {
        expanded = false;
        if (panel != null) {
            panel.setVisibility(View.GONE);
        }
    }

    private void fire(String action) {
        try {
            Intent i = new Intent(ctx, JarvisService.class).setAction(action);
            ctx.startForegroundService(i);
            Log.i(TAG, "bubble: fired " + action);
        } catch (Throwable t) {
            Log.w(TAG, "bubble: fire failed: " + t.getMessage());
        }
    }

    public void updateState(boolean rec, boolean talk, boolean auto) {
        recording = rec;
        talking = talk;
        autoRunning = auto;
        if (videoBtn != null) {
            videoBtn.setText(rec ? "⏹" : "🎥");
        }
        if (talkBtn != null) {
            talkBtn.setText(talk ? "⏹" : "🎙");
        }
        if (autoBtn != null) {
            autoBtn.setText(auto ? "⏹" : "🔁");
        }
    }

    public void updateState(boolean rec, boolean talk) {
        updateState(rec, talk, autoRunning);
    }

    public void hide() {
        if (!added || wm == null || root == null) {
            return;
        }
        try {
            wm.removeView(root);
        } catch (Throwable ignored) {
        }
        root = null;
        panel = null;
        bubble = null;
        videoBtn = null;
        talkBtn = null;
        autoBtn = null;
        added = false;
        expanded = false;
        Log.i(TAG, "bubble: hidden");
    }

    public boolean isShown() {
        return added;
    }
}

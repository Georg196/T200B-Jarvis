package com.t200b.jarvis;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** Automation / ADB entry point: maps CMD_* broadcasts to JarvisService actions. */
public class CommandReceiver extends BroadcastReceiver {
    private static final String TAG = "T200Jarvis";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String a = intent.getAction();
        String question = intent.getStringExtra("question");
        String action = null;
        switch (a) {
            case "com.t200b.jarvis.CMD_PHOTO_WHAT":
                action = JarvisService.ACTION_PHOTO_WHAT;
                break;
            case "com.t200b.jarvis.CMD_PHOTO_ANSWER":
                action = JarvisService.ACTION_PHOTO_ANSWER;
                break;
            case "com.t200b.jarvis.CMD_PHOTO_ASK":
                action = JarvisService.ACTION_PHOTO_ASK;
                break;
            case "com.t200b.jarvis.CMD_PHOTO_DOC":
                action = JarvisService.ACTION_PHOTO_DOC;
                break;
            case "com.t200b.jarvis.CMD_AUTO_START":
                action = JarvisService.ACTION_AUTO_START;
                break;
            case "com.t200b.jarvis.CMD_AUTO_STOP":
                action = JarvisService.ACTION_AUTO_STOP;
                break;
            case "com.t200b.jarvis.CMD_TALK_START":
                action = JarvisService.ACTION_TALK_START;
                break;
            case "com.t200b.jarvis.CMD_TALK_STOP":
                action = JarvisService.ACTION_TALK_STOP;
                break;
            case "com.t200b.jarvis.CMD_VIDEO_START_WHAT":
                action = JarvisService.ACTION_VIDEO_START_WHAT;
                break;
            case "com.t200b.jarvis.CMD_VIDEO_START_ANSWER":
                action = JarvisService.ACTION_VIDEO_START_ANSWER;
                break;
            case "com.t200b.jarvis.CMD_VIDEO_STOP":
                action = JarvisService.ACTION_VIDEO_STOP;
                break;
            case "com.t200b.jarvis.CMD_IMPORT_WHAT":
                action = JarvisService.ACTION_IMPORT_WHAT;
                break;
            case "com.t200b.jarvis.CMD_IMPORT_ANSWER":
                action = JarvisService.ACTION_IMPORT_ANSWER;
                break;
            case "com.t200b.jarvis.CMD_ASK_LAST":
                action = JarvisService.ACTION_ASK_LAST;
                break;
            case "com.t200b.jarvis.CMD_RECONNECT":
                action = JarvisService.ACTION_RECONNECT;
                break;
            case "com.t200b.jarvis.CMD_UPDATE_BUBBLE":
                action = JarvisService.ACTION_UPDATE_BUBBLE;
                break;
            case "com.t200b.jarvis.CMD_TEST_TTS":
                action = JarvisService.ACTION_TEST_TTS;
                break;
            case "com.t200b.jarvis.CMD_SPEAK_LAST":
                action = JarvisService.ACTION_SPEAK_LAST;
                break;
            case "com.t200b.jarvis.CMD_VOL_TEST":
                action = JarvisService.ACTION_VOL_TEST;
                break;
            default:
                return;
        }
        Log.i(TAG, "CommandReceiver: " + a + " -> " + action);
        Intent si = new Intent(context, JarvisService.class).setAction(action);
        if (question != null) {
            si.putExtra("question", question);
        }
        if (intent.hasExtra("interval")) {
            si.putExtra("interval", intent.getIntExtra("interval", -1));
        }
        if (intent.hasExtra("mode")) {
            si.putExtra("mode", intent.getStringExtra("mode"));
        }
        if (intent.hasExtra("tests")) {
            si.putExtra("tests", intent.getBooleanExtra("tests", false));
        }
        if (intent.hasExtra("vol_type")) {
            si.putExtra("vol_type", intent.getIntExtra("vol_type", 1));
        }
        if (intent.hasExtra("vol_value")) {
            si.putExtra("vol_value", intent.getIntExtra("vol_value", 16));
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(si);
            } else {
                context.startService(si);
            }
        } catch (Throwable t) {
            Log.e(TAG, "CommandReceiver: start failed: " + t.getMessage());
        }
    }
}

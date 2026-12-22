package com.t200b.jarvis;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Starts the Jarvis foreground service after reboot or app update. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("T200Jarvis", "BootReceiver: " + (intent == null ? "" : intent.getAction()));
        try {
            Intent i = new Intent(context, JarvisService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(i);
            } else {
                context.startService(i);
            }
        } catch (Throwable t) {
            Log.w("T200Jarvis", "BootReceiver: start failed: " + t.getMessage());
        }
    }
}

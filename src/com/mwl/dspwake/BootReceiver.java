package com.mwl.dspwake;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "DspWakeBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "null";
        Log.i(TAG, "onReceive: " + action);
        Prefs.appendLog(context, "BOOT/UPDATE: " + action + " (a11yRunning=" + DspBridgeAccessibilityService.isRunning() + ")");
        DspBridgeAccessibilityService.schedulePostBootHeal(context.getApplicationContext(), action);
    }
}

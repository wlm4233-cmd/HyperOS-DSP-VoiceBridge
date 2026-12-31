package com.mwl.dspwake;

import android.app.Activity;
import android.app.KeyguardManager;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;

public class WakeTrampolineActivity extends Activity {
    private static final String TAG = "DspWakeTrampoline";
    public static final String EXTRA_TARGET = "target";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final String target = getIntent() != null ? getIntent().getStringExtra(EXTRA_TARGET) : null;
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            Prefs.appendLog(this, "Trampoline: keyguard locked, requesting dismiss for " + target);
            km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override
                public void onDismissSucceeded() {
                    Log.i(TAG, "Keyguard dismissed, launching target=" + target);
                    Prefs.appendLog(WakeTrampolineActivity.this, "Keyguard unlocked -> launch " + target);
                    DspBridgeAccessibilityService.launchAfterUnlock(WakeTrampolineActivity.this, target);
                    finish();
                }

                @Override
                public void onDismissCancelled() {
                    Prefs.appendLog(WakeTrampolineActivity.this, "Keyguard dismiss cancelled");
                    finish();
                }

                @Override
                public void onDismissError() {
                    Prefs.appendLog(WakeTrampolineActivity.this, "Keyguard dismiss error, fallback launch");
                    DspBridgeAccessibilityService.launchAfterUnlock(WakeTrampolineActivity.this, target);
                    finish();
                }
            });
        } else {
            DspBridgeAccessibilityService.launchAfterUnlock(this, target);
            finish();
        }
    }
}

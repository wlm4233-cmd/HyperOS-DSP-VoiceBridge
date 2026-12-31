package com.mwl.dspwake;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

/**
 * Lightweight zero-UI permission trampoline: ensures RECORD_AUDIO & SYSTEM_ALERT_WINDOW
 * are granted, then immediately launches LiveVoiceOverlayService (true always-on-top overlay)
 * and finishes itself.
 */
public class LiveVoiceOverlayActivity extends Activity {
    private static final int REQ_AUDIO = 3001;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        checkAndLaunch();
    }

    private void checkAndLaunch() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请授予 DSP语音桥 悬浮窗权限以实现永远置顶", Toast.LENGTH_LONG).show();
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            finish();
            return;
        }
        LiveVoiceOverlayService.startOverlay(this);
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_AUDIO && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            checkAndLaunch();
        } else {
            Toast.makeText(this, "未授予麦克风权限，无法启动语音助手", Toast.LENGTH_SHORT).show();
            finish();
        }
    }
}

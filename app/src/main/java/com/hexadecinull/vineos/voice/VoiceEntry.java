package com.hexadecinull.vineos.voice;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.Toast;

/** Host launcher for builds with optional microphone support. Never records audio. */
public final class VoiceEntry extends Activity {
    private static final int AUDIO = 31;
    private static final int NOTIFY = 32;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { open(); return; }
        if (state != null && state.getBoolean("requesting")) { requesting = true; return; }
        new AlertDialog.Builder(this)
            .setTitle("Wayondroid · 语音通道")
            .setMessage("允许后，内嵌系统中已获录音权限的应用可以使用手机麦克风。启动语音会话后才会收音。可随时从通知关闭后台通道。")
            .setPositiveButton("开启语音通道", (dialog, which) -> ask())
            .setNegativeButton("仅进入系统", (dialog, which) -> open())
            .setOnCancelListener(dialog -> finish()).show();
    }
    private boolean requesting;
    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("requesting", requesting);
        super.onSaveInstanceState(out);
    }
    private void ask() {
        requesting = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO);
        } else if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
        } else {

            open();
        }
    }
    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code != AUDIO && code != NOTIFY) return;
        if (results.length != 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            ask();
        } else {
            Toast.makeText(this, "后台语音通道未开启，可从系统设置管理权限", Toast.LENGTH_LONG).show();
            open();
        }
    }
    private void open() {
        startActivity(new Intent().setClassName(this, "com.hexadecinull.vineos.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }
}

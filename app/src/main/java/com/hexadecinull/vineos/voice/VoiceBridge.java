package com.hexadecinull.vineos.voice;

import android.app.*;
import android.content.*;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.util.Log;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/** Bridges only physical switch transitions into the one active embedded system. */
public final class VoiceBridge extends ContentProvider implements Application.ActivityLifecycleCallbacks {
    private static final String KEY = "zte_keypad_slide_on_or_off";
    private static final String ACTION = "com.zte.sw_keypad_slide";
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean foreground;
    private int last = -1;
    private long lastHardwareEvent;
    private Boolean lastOpen;
    private Application app;
    private final Runnable observe = () -> {
        if (SystemClock.elapsedRealtime() - lastHardwareEvent < 1000) return;
        int now = position();
        if (now < 0 || now == last) return;
        int before = last;
        last = now;
        if (before >= 0) forward(now == 1);
    };
    private int position() {
        try { return Settings.Global.getInt(app.getContentResolver(), KEY, -1); }
        catch (SecurityException blocked) { return -1; }
    }
    private void changed() {
        main.removeCallbacks(observe);
        main.postDelayed(observe, 100);
    }
    static File instanceFiles(Context ctx) {
        // Android may expose the app's own storage through /data/data or /data/user/0.
        // Resolve that trusted prefix first. Never follow links below it.
        File base;
        try { base = new File(ctx.getFilesDir().getCanonicalFile(), "instances"); }
        catch (IOException invalid) { return null; }
        File[] dirs = base.listFiles(f -> f.isDirectory() && f.getName().matches("[0-9a-f-]{36}"));
        if (dirs == null || dirs.length != 1) return null;
        File dir = new File(dirs[0], "rootless/data/data/ai.agentos.console/files");
        try {
            if (!dir.getCanonicalFile().equals(dir) || !dir.isDirectory()) return null;
        } catch (IOException invalid) { return null; }
        return dir;
    }
    static boolean active(Context ctx) {
        File dir = instanceFiles(ctx);
        if (dir == null) return false;
        long now = System.currentTimeMillis();
        return freshMarker(new File(dir, "voice.active"), now)
                || freshMarker(new File(dir, "wake.active"), now);
    }
    static boolean freshMarker(File marker, long now) {
        try {
            if (!Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
            long age = now - Files.getLastModifiedTime(marker.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis();
            return age >= -1000 && age < 5500;
        } catch (IOException unavailable) {
            return false;
        }
    }
    private void forward(boolean open) {
        if (open && (!foreground || app.getSystemService(KeyguardManager.class).isKeyguardLocked()
                || !app.getSystemService(PowerManager.class).isInteractive())) return;
        File dir = instanceFiles(app);
        if (dir == null) return;
        File marker = new File(dir, "a11y.enabled");
        if (open && Math.abs(System.currentTimeMillis()-marker.lastModified()) > 12000) return;
        try {
            File temp = File.createTempFile(".side", ".tmp", dir);
            try {
                Files.write(temp.toPath(), (open ? "start" : "stop").getBytes(StandardCharsets.US_ASCII));
                if (!temp.renameTo(new File(dir,"side-switch"))) throw new IOException("switch publish");
                Log.i("VoiceBridge", open ? "slider start" : "slider stop");
            } finally { temp.delete(); }
        } catch (IOException bad) { Log.w("VoiceBridge","Switch delivery failed"); }
    }
    /**
     * Dual volume-key shortcut: asks the embedded AgentOS to toggle its voice session. Unlike the side slider,
     * the guest decides the direction from its own VoiceSessionService state, so a muted session still ends.
     * Returns true when the request was published to the one active embedded system.
     */
    public static boolean toggleVoice(Context ctx) {
        return publishShortcut(ctx, "toggle") == null;
    }

    // The guest also rejects commands older than 2.5 s. Do not enqueue a
    // command for a stopped instance or wait for a future boot to deliver it.
    private static String publishShortcut(Context ctx, String value) {
        File dir = instanceFiles(ctx);
        if (dir == null) return "未找到唯一的内嵌系统控制台目录";
        File marker = new File(dir, "a11y.enabled");
        long age = System.currentTimeMillis() - marker.lastModified();
        if (!marker.isFile() || Files.isSymbolicLink(marker.toPath()) || age < -1000 || age > 12000)
            return "AgentOS 无障碍服务未就绪，请检查内嵌系统";
        File temp = null;
        try {
            temp = File.createTempFile("voice-", ".tmp", dir);
            try (FileOutputStream stream = new FileOutputStream(temp)) {
                stream.write(value.getBytes(StandardCharsets.US_ASCII));
            }
            if (!temp.renameTo(new File(dir, "side-switch"))) return "语音请求发布失败";
            return null;
        } catch (IOException bad) {
            return "语音请求写入失败";
        } finally {
            if (temp != null) temp.delete();
        }
    }

    private static final java.util.concurrent.Executor shortcutWorker =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "AgentOS-volume"));

    public static void requestVoiceToggle(Context ctx) {
        Context appContext = ctx.getApplicationContext();
        shortcutWorker.execute(() -> {
            String error;
            try { error = publishShortcut(appContext, "toggle"); }
            catch (RuntimeException ex) { error = "无法访问内嵌系统语音通道"; }
            if (error == null) return;
            final String message = error;
            new Handler(Looper.getMainLooper()).post(() ->
                    android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_SHORT).show());
        });
    }
    @Override public boolean onCreate() {
        app = (Application)getContext().getApplicationContext();
        if (app == null) return false;
        app.registerActivityLifecycleCallbacks(this);
        last = position();
        Log.i("VoiceBridge","Slider state available: " + (last >= 0));
        try {
            app.getContentResolver().registerContentObserver(Settings.Global.getUriFor(KEY),false,
                new ContentObserver(main) { @Override public void onChange(boolean self) { changed(); }});
        } catch (SecurityException ignored) { }
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (!ACTION.equals(intent.getAction()) || !intent.hasExtra("slideOpen")) return;
                // This receiver is private to the app and Android system. Do not
                // wait for the OEM setting: some builds store the feature toggle there.
                if (Build.VERSION.SDK_INT < 33) { changed(); return; }
                boolean open = intent.getBooleanExtra("slideOpen", false);
                long time = SystemClock.elapsedRealtime();
                if (lastOpen != null && lastOpen == open && time - lastHardwareEvent < 350) return;
                lastHardwareEvent = time;
                lastOpen = open;
                last = position();
                main.removeCallbacks(observe);
                Log.i("VoiceBridge", "switch=" + open + " foreground=" + foreground);
                forward(open);
            }
        };
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver,new IntentFilter(ACTION),Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(receiver,new IntentFilter(ACTION));
        return true;
    }
    @Override public void onActivityResumed(Activity a) {
        if (!a.getClass().getName().equals("com.hexadecinull.vineos.MainActivity")) return;
        last = position();
        foreground = true;
        MicrophoneSession.end(app);
    }
    @Override public void onActivityPaused(Activity a) {
        if (!a.getClass().getName().equals("com.hexadecinull.vineos.MainActivity")) return;
        foreground = false;
        if (active(app)) {
            try { MicrophoneSession.arm(app); } catch (IllegalStateException | SecurityException ignored) { }
        }
    }
    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityStopped(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    @Override public void onActivityDestroyed(Activity a) {}
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u,ContentValues v) { return null; }
    @Override public int delete(Uri u,String s,String[] a) { return 0; }
    @Override public int update(Uri u,ContentValues v,String s,String[] a) { return 0; }
}

package ai.agentos.console;

import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Handles one explicitly requested host transfer through the app-private mailbox. */
final class GuestClipboard {
    private static final String PREFIX = "clipboard.v1.";
    private static final String REPLY_SUFFIX = ".reply";
    private static final String SENSITIVE = "android.content.extra.IS_SENSITIVE";
    private static final long REPLY_LIFETIME_MS = 8_000;
    private static final long FOCUS_TIMEOUT_MS = 1_200;
    private static final long FOCUS_SETTLE_MS = 100;

    private final Context context;
    private final Handler handler;
    private final BooleanSupplier isProtectedWindow;
    private final ClipboardManager clipboard;
    private final WindowManager window;
    private final KeyguardManager keyguard;
    private final PowerManager power;
    private final File request;
    private final File ready;
    private final Map<String, Long> handled = new HashMap<>();
    private final Runnable waitForFocus = this::waitForFocus;
    private GuestClipboardRequest pending;
    private TextView overlay;
    private long focusStarted;

    GuestClipboard(Context context, Handler handler, BooleanSupplier isProtectedWindow) {
        this.context = context;
        this.handler = handler;
        this.isProtectedWindow = isProtectedWindow;
        clipboard = context.getSystemService(ClipboardManager.class);
        window = context.getSystemService(WindowManager.class);
        keyguard = context.getSystemService(KeyguardManager.class);
        power = context.getSystemService(PowerManager.class);
        request = new File(context.getFilesDir(), PREFIX + "request");
        ready = new File(context.getFilesDir(), PREFIX + "ready");
    }

    void start() {
        cleanPreviousReplies();
        if (clipboard == null || window == null || keyguard == null || power == null) return;
        try {
            AgentFiles.publish(ready, new byte[0]);
        } catch (IOException | SecurityException error) {
            ready.delete();
        }
    }

    void close() {
        dismiss();
        ready.delete();
    }

    boolean isPullActive() {
        return pending != null;
    }

    void blockPull() {
        if (pending != null) finish(pending, "blocked", null);
    }

    void poll() {
        if (!Files.isRegularFile(ready.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        long now = SystemClock.uptimeMillis();
        handled.values().removeIf(deadline -> deadline <= now);
        GuestClipboardRequest current = readRequest();
        if (pending != null) {
            if (!pending.matches(current)) dismiss();
            else if (isBlocked()) blockPull();
            return;
        }
        if (current == null || handled.containsKey(current.id)
                || Files.isRegularFile(replyFile(current).toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        handled.put(current.id, now + REPLY_LIFETIME_MS);
        if (isBlocked()) {
            finish(current, "blocked", null);
        } else if (current.push) {
            setClipboard(current);
        } else {
            showPullOverlay(current);
        }
    }

    private boolean isBlocked() {
        try {
            return !power.isInteractive() || keyguard.isKeyguardLocked() || keyguard.isDeviceLocked()
                    || isProtectedWindow.getAsBoolean();
        } catch (RuntimeException error) {
            return true;
        }
    }

    private void setClipboard(GuestClipboardRequest current) {
        String status = GuestClipboardRequest.textStatus(current.text);
        if ("ok".equals(status)) {
            if (isBlocked()) {
                status = "blocked";
            } else {
                if (!current.matches(readRequest())) return;
                try {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Wayondroid", current.text));
                } catch (RuntimeException error) {
                    status = "error";
                }
            }
        }
        finish(current, status, null);
    }

    private void showPullOverlay(GuestClipboardRequest current) {
        TextView chip = new TextView(context);
        boolean english = context.getSharedPreferences("ConsoleActivity", Context.MODE_PRIVATE)
                .getBoolean("english", false);
        chip.setText(english ? "Getting clipboard text" : "正在取回剪贴板");
        chip.setTextColor(0xfff6faff);
        chip.setTextSize(14);
        chip.setPadding(dp(16), dp(8), dp(16), dp(8));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xff103a89);
        background.setCornerRadius(dp(20));
        chip.setBackground(background);
        chip.setFocusableInTouchMode(true);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(-2, -2,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(12);
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN;
        params.setTitle("AgentOS clipboard");
        pending = current;
        overlay = chip;
        focusStarted = SystemClock.uptimeMillis();
        try {
            window.addView(chip, params);
            chip.requestFocus();
            handler.postDelayed(waitForFocus, FOCUS_SETTLE_MS);
        } catch (RuntimeException error) {
            finish(current, "error", null);
        }
    }

    private void waitForFocus() {
        GuestClipboardRequest current = pending;
        if (current == null) return;
        if (!current.matches(readRequest())) {
            dismiss();
        } else if (isBlocked()) {
            finish(current, "blocked", null);
        } else if (SystemClock.uptimeMillis() - focusStarted >= FOCUS_TIMEOUT_MS) {
            finish(current, "error", null);
        } else if (overlay.hasWindowFocus() && overlay.isShown()) {
            readClipboard(current);
        } else {
            handler.postDelayed(waitForFocus, 50);
        }
    }

    private void readClipboard(GuestClipboardRequest current) {
        if (!current.matches(readRequest())) {
            dismiss();
            return;
        }
        String status;
        String text = null;
        try {
            status = descriptionStatus(clipboard.getPrimaryClipDescription());
            if ("ok".equals(status)) {
                if (!current.matches(readRequest())) {
                    dismiss();
                    return;
                }
                ClipData clip = clipboard.getPrimaryClip();
                status = descriptionStatus(clip == null ? null : clip.getDescription());
                if ("ok".equals(status)) {
                    CharSequence item = extractText(clip);
                    status = item == null ? "unsupported" : GuestClipboardRequest.textStatus(item);
                    if ("ok".equals(status)) text = item.toString();
                }
            }
            if (isBlocked() || !overlay.hasWindowFocus()) status = "blocked";
        } catch (RuntimeException error) {
            status = "error";
        }
        finish(current, status, text);
    }

    static String descriptionStatus(ClipDescription description) {
        if (description == null) return "empty";
        PersistableBundle extras = description.getExtras();
        if (extras != null && extras.getBoolean(SENSITIVE)) return "sensitive";
        return hasTextType(description)
                || description.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST) ? "ok" : "unsupported";
    }

    static CharSequence extractText(ClipData clip) {
        if (clip.getItemCount() != 1) return null;
        ClipData.Item item = clip.getItemAt(0);
        if (item.getIntent() != null) return null;
        Uri uri = item.getUri();
        if (uri == null) {
            return hasTextType(clip.getDescription()) ? item.getText() : null;
        }
        if (item.getText() != null || item.getHtmlText() != null) return null;
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return null;
        String host = uri.getHost();
        return host != null && !host.isEmpty() ? uri.toString() : null;
    }

    private static boolean hasTextType(ClipDescription description) {
        return description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)
                || description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML);
    }

    private void dismiss() {
        pending = null;
        handler.removeCallbacks(waitForFocus);
        if (overlay == null) return;
        try {
            window.removeViewImmediate(overlay);
        } catch (IllegalArgumentException ignored) {
            // A failed add or service disconnect can already have removed the window.
        } finally {
            overlay = null;
        }
    }

    private GuestClipboardRequest readRequest() {
        try {
            FileDescriptor fd = Os.open(request.getPath(),
                    OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK, 0);
            try {
                StructStat stat = Os.fstat(fd);
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size <= 0
                        || stat.st_size > GuestClipboardRequest.MAX_WIRE_BYTES) return null;
                ByteArrayOutputStream data = new ByteArrayOutputStream((int) stat.st_size);
                byte[] buffer = new byte[8192];
                int count;
                while ((count = Os.read(fd, buffer, 0, buffer.length)) > 0) {
                    if (data.size() + count > GuestClipboardRequest.MAX_WIRE_BYTES) return null;
                    data.write(buffer, 0, count);
                }
                return GuestClipboardRequest.decode(data.toByteArray(), System.currentTimeMillis());
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | IOException | SecurityException error) {
            return null;
        }
    }

    private void finish(GuestClipboardRequest current, String status, String text) {
        if (pending == current) dismiss();
        if (!current.matches(readRequest())) return;
        File response = replyFile(current);
        try {
            AgentFiles.publish(response, current.reply(status, text));
            expireReply(response, REPLY_LIFETIME_MS);
        } catch (IOException | SecurityException ignored) {
            // The host handles a missing response as a timeout.
        }
    }

    private File replyFile(GuestClipboardRequest current) {
        return new File(context.getFilesDir(), PREFIX + current.id + REPLY_SUFFIX);
    }

    private void cleanPreviousReplies() {
        try (DirectoryStream<Path> replies = Files.newDirectoryStream(context.getFilesDir().toPath(),
                PREFIX + "*" + REPLY_SUFFIX)) {
            long now = System.currentTimeMillis();
            for (Path path : replies) {
                String name = path.getFileName().toString();
                String id = name.substring(PREFIX.length(), name.length() - REPLY_SUFFIX.length());
                if (!GuestClipboardRequest.validId(id)) continue;
                long modified = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
                expireReply(path.toFile(), Math.max(0, Math.min(REPLY_LIFETIME_MS,
                        REPLY_LIFETIME_MS - (now - modified))));
            }
        } catch (IOException | SecurityException ignored) {
            // The host also removes each reply when its request finishes.
        }
    }

    private void expireReply(File file, long delay) {
        handler.postDelayed(file::delete, delay);
    }

    private int dp(int amount) {
        return Math.round(amount * context.getResources().getDisplayMetrics().density);
    }
}

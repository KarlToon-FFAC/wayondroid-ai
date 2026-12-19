package ai.agentos.console;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Pattern;

final class ApprovalPrompt {
    private static final String TAG = "AgentOSApproval";
    private static final long TIMEOUT_MS = 40_000;
    private static final long MAX_REQUEST_BYTES = 16_384;
    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final int FOREST = 0xff103a89;
    private static final int PAPER = 0xfff6faff;
    private static final int TINT = 0xffdbeaff;

    private final AccessibilityService context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WindowManager window;
    private final File request;
    private final File response;
    private final FileObserver observer;
    private Request displayed;
    private FrameLayout overlay;
    private String answeredId = "";
    private boolean closed;

    static boolean allowAll(Context context) {
        return context.getSharedPreferences("action_approval", Context.MODE_PRIVATE)
                .getBoolean("allow_all", false);
    }

    static void configure(Context context, boolean enabled) {
        context.getSharedPreferences("action_approval", Context.MODE_PRIVATE)
                .edit().putBoolean("allow_all", enabled).apply();
    }

    ApprovalPrompt(AccessibilityService context) {
        this.context = context;
        window = context.getSystemService(WindowManager.class);
        File directory = context.getFilesDir();
        request = new File(directory, "approval.request");
        response = new File(directory, "approval.response");
        observer = new FileObserver(directory.getPath(), FileObserver.DELETE | FileObserver.MOVED_FROM) {
            @Override public void onEvent(int event, String path) {
                if (request.getName().equals(path)) main.post(() -> {
                    if (!closed) dismiss();
                });
            }
        };
        observer.startWatching();
    }

    boolean update(boolean canDisplay) {
        Request pending = readRequest();
        if (pending == null) {
            dismiss();
            return false;
        }
        if (pending.expired()) {
            if (!alreadyAnswered(pending)) respond(pending, false);
            dismiss();
            return true;
        }
        if (alreadyAnswered(pending)) {
            dismiss();
            return true;
        }
        if (canDisplay && allowAll(context)) {
            respond(pending, true);
            return true;
        }
        if (canDisplay && !pending.matches(displayed)) {
            dismiss();
            try {
                show(pending);
            } catch (WindowManager.BadTokenException | SecurityException error) {
                Log.w(TAG, "Could not show approval prompt", error);
                respond(pending, false);
            }
        }
        return true;
    }

    void close() {
        closed = true;
        observer.stopWatching();
        dismiss();
    }

    private Request readRequest() {
        long size = request.length();
        if (size <= 0 || size > MAX_REQUEST_BYTES) return null;
        try {
            long timestamp = request.lastModified();
            String payload = new String(Files.readAllBytes(request.toPath()), StandardCharsets.UTF_8);
            int lineBreak = payload.indexOf('\n');
            if (lineBreak < 0) return null;
            String id = payload.substring(0, lineBreak).trim();
            String operation = payload.substring(lineBreak + 1).trim();
            if (!REQUEST_ID.matcher(id).matches() || operation.isEmpty() || timestamp == 0) return null;
            return new Request(id, operation, timestamp);
        } catch (IOException error) {
            return null;
        }
    }

    private boolean alreadyAnswered(Request pending) {
        if (pending.id.equals(answeredId)) return true;
        long size = response.length();
        if (size <= 0 || size > 160) return false;
        try {
            String text = new String(Files.readAllBytes(response.toPath()), StandardCharsets.UTF_8);
            String[] lines = text.trim().split("\n", 3);
            if (lines.length == 2 && pending.id.equals(lines[0])
                    && (lines[1].equals("allow") || lines[1].equals("deny"))) {
                answeredId = pending.id;
                return true;
            }
        } catch (IOException ignored) {
            // A previous response may have just been removed by the requester.
        }
        return false;
    }

    private void respond(Request expected, boolean allow) {
        Request current = readRequest();
        if (!expected.matches(current) || alreadyAnswered(expected)) {
            dismiss();
            return;
        }
        String decision = allow && !current.expired() ? "allow" : "deny";
        try {
            byte[] encoded = (expected.id + "\n" + decision + "\n").getBytes(StandardCharsets.UTF_8);
            AgentFiles.publish(response, encoded);
            answeredId = expected.id;
            dismiss();
        } catch (IOException error) {
            Log.w(TAG, "Could not publish approval response", error);
        }
    }

    private void dismiss() {
        if (overlay != null) window.removeViewImmediate(overlay);
        overlay = null;
        displayed = null;
    }

    private void show(Request pending) {
        FrameLayout scrim = new FrameLayout(context);
        scrim.setBackgroundColor(0x99041436);
        scrim.setClickable(true);
        scrim.setFocusableInTouchMode(true);
        if (Build.VERSION.SDK_INT >= 28) scrim.setAccessibilityPaneTitle(local("操作确认", "Action approval"));

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(16));
        card.setBackground(shape(PAPER, 24));
        card.setElevation(dp(12));
        int screenWidth = context.getResources().getDisplayMetrics().widthPixels;
        int cardWidth = Math.min(dp(348), screenWidth - dp(32));
        scrim.addView(card, new FrameLayout.LayoutParams(cardWidth, -2, Gravity.CENTER));

        TextView title = text(local("允许 AgentOS 执行操作？", "Allow AgentOS to act?"), 21, true);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        card.addView(title);

        ScrollView detail = new ScrollView(context);
        detail.setBackground(shape(TINT, 12));
        detail.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView operation = text(pending.operation, 15, false);
        detail.addView(operation, new ScrollView.LayoutParams(-1, -2));
        LinearLayout.LayoutParams details = new LinearLayout.LayoutParams(-1, dp(112));
        details.topMargin = dp(12);
        card.addView(detail, details);

        LinearLayout actions = new LinearLayout(context);
        Button deny = button(local("拒绝", "Deny"), TINT, FOREST);
        deny.setOnClickListener(view -> respond(pending, false));
        Button allow = button(local("仅允许这次", "Allow this time"), FOREST, PAPER);
        allow.setOnClickListener(view -> respond(pending, true));
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, dp(48), 1);
        left.rightMargin = dp(8);
        actions.addView(deny, left);
        actions.addView(allow, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams buttonRow = new LinearLayout.LayoutParams(-1, -2);
        buttonRow.topMargin = dp(12);
        card.addView(actions, buttonRow);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(-1, -1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, 0, PixelFormat.TRANSLUCENT);
        params.setTitle("AgentOS action approval");
        window.addView(scrim, params);
        scrim.requestFocus();
        displayed = pending;
        overlay = scrim;
    }

    private TextView text(String value, int size, boolean heading) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(FOREST);
        if (heading) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String label, int background, int foreground) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(foreground);
        button.setBackground(shape(background, 14));
        button.setFilterTouchesWhenObscured(true);
        button.setStateListAnimator(null);
        return button;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private String local(String chinese, String english) {
        return context.getSharedPreferences("ConsoleActivity", Context.MODE_PRIVATE)
                .getBoolean("english", false) ? english : chinese;
    }

    private int dp(int amount) {
        return Math.round(amount * context.getResources().getDisplayMetrics().density);
    }

    private static final class Request {
        final String id;
        final String operation;
        final long timestamp;

        Request(String id, String operation, long timestamp) {
            this.id = id;
            this.operation = operation;
            this.timestamp = timestamp;
        }

        boolean expired() {
            long age = System.currentTimeMillis() - timestamp;
            return age < -5000 || age >= TIMEOUT_MS;
        }

        boolean matches(Request other) {
            return other != null && id.equals(other.id) && operation.equals(other.operation)
                    && timestamp == other.timestamp;
        }
    }
}

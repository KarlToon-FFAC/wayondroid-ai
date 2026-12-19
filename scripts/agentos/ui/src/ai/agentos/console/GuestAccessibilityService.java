package ai.agentos.console;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.Manifest;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Build;
import android.os.Bundle;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.Xml;
import android.view.Choreographer;
import android.view.Display;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import android.util.Base64;

public final class GuestAccessibilityService extends AccessibilityService {
    private static final String TAG = "AgentOSAccessibility";
    private static final int MAX_NODES = 240;
    private static final int MAX_DEPTH = 24;
    private static final int MAX_XML_CHARS = 40_000;
    private static final int MAX_REQUEST_BYTES = 128 * 1024;
    private static final int MAX_TEXT_BYTES = 64 * 1024;
    private static final long GESTURE_CALLBACK_GRACE_MS = 2_000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::poll;
    private final DisplayMetrics displayMetrics = new DisplayMetrics();
    private File request;
    private File claimed;
    private File response;
    private File marker;
    private File displaySize;
    private int publishedWidth;
    private int publishedHeight;
    private int publishedRotation;
    private static volatile boolean serviceConnected;
    private boolean connected;
    private PendingGesture pendingGesture;
    private long lastHeartbeat;
    private long lastPermissionCheck;
    private FloatingConsole floating;
    private ApprovalPrompt approval;
    private LiveFeedback feedback;
    private ScreenAnnotations annotations;
    private GuestClipboard clipboard;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        request = new File(getFilesDir(), "a11y.request");
        claimed = new File(getFilesDir(), "a11y.inflight");
        response = new File(getFilesDir(), "a11y.response");
        marker = new File(getFilesDir(), "a11y.enabled");
        displaySize = new File(getFilesDir(), "display.size");
        publishedWidth = 0;
        publishedHeight = 0;
        connected = false;
        if (pendingGesture != null) pendingGesture.finish(false, "Accessibility service reconnected");
        connected = true;
        serviceConnected = true;
        publishDisplayGeometry();
        lastHeartbeat = SystemClock.uptimeMillis() - 2000;
        if (approval != null) approval.close();
        approval = new ApprovalPrompt(this);
        if (feedback != null) feedback.close();
        feedback = new LiveFeedback(this);
        if (annotations != null) annotations.clear();
        annotations = new ScreenAnnotations(this);
        refreshPermissionWindow();
        if (clipboard == null) clipboard = new GuestClipboard(this, handler, this::isProtectedClipboardWindow);
        else clipboard.close();
        clipboard.start();
        handler.removeCallbacks(poll);
        handler.post(poll);
        if (floating != null) floating.close();
        floating = new FloatingConsole(this);
        try {
            floating.show();
        } catch (WindowManager.BadTokenException error) {
            Log.w(TAG, "Could not add accessibility overlay", error);
        }
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        disconnect();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        disconnect();
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (feedback == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        if (isPermissionController(event.getPackageName())) {
            feedback.setPermissionWindow(true);
            if (annotations != null) annotations.clear();
            if (clipboard != null) clipboard.blockPull();
        } else if (feedback.isPermissionWindow()) {
            refreshPermissionWindow();
        }
    }

    @Override public void onInterrupt() {
        if (clipboard != null) clipboard.blockPull();
    }

    static boolean isConnected() {
        return serviceConnected;
    }

    private void disconnect() {
        connected = false;
        serviceConnected = false;
        handler.removeCallbacks(poll);
        if (clipboard != null) clipboard.close();
        if (pendingGesture != null) pendingGesture.finish(false, "Accessibility service disconnected");
        if (marker != null) marker.delete();
        if (displaySize != null) displaySize.delete();
        if (approval != null) {
            approval.close();
            approval = null;
        }
        if (feedback != null) {
            feedback.close();
            feedback = null;
        }
        if (annotations != null) {
            annotations.clear();
            annotations = null;
        }
        if (floating != null) {
            floating.close();
            floating = null;
        }
    }

    private void consumeSwitch(boolean blocked) {
        File signal = new File(getFilesDir(), "side-switch");
        if (!signal.isFile()) return;
        File claim = new File(getFilesDir(), ".claimed-switch");
        if (!signal.renameTo(claim)) return;
        try {
            if (claim.length() > 8 || Files.isSymbolicLink(claim.toPath())) return;
            String value = new String(Files.readAllBytes(claim.toPath()), StandardCharsets.US_ASCII);
            if ("stop".equals(value)) {
                if (VoiceSessionService.isRunning()) {
                    Log.i(TAG, "Volume shortcut: ending active voice session");
                    VoiceSessionService.end(this);
                }
            } else if ("toggle".equals(value)) {
                long age = Math.abs(System.currentTimeMillis() - claim.lastModified());
                if (age >= 2500) {
                    Log.i(TAG, "Volume shortcut: ignored stale toggle");
                } else if (VoiceSessionService.isRunning()) {
                    Log.i(TAG, "Volume shortcut: ending active voice session");
                    VoiceSessionService.end(this);
                } else if (blocked) {
                    Toast.makeText(this, "请先处理权限或审批提示，再按双音量键", Toast.LENGTH_SHORT).show();
                } else {
                    startVoiceFromVolumeShortcut();
                }
            } else if (!blocked && "start".equals(value) && floating != null
                    && Math.abs(System.currentTimeMillis() - claim.lastModified()) < 2500) {
                floating.openVoiceSession();
            }
        } catch (IOException ex) {
            Log.w(TAG, "Could not read switch state");
        } finally {
            claim.delete();
        }
    }

    private void startVoiceFromVolumeShortcut() {
        boolean microphoneGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        boolean notificationsGranted = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        if (microphoneGranted && notificationsGranted) {
            try {
                Log.i(TAG, "Volume shortcut: starting voice service directly");
                VoiceSessionService.begin(this);
                return;
            } catch (RuntimeException failure) {
                Log.w(TAG, "Volume shortcut: direct voice start failed; opening UI", failure);
            }
        } else {
            Log.i(TAG, "Volume shortcut: opening UI for missing "
                    + (!microphoneGranted ? "microphone" : "notification") + " permission");
        }

        // A failed foreground service launch needs a visible activity.
        // The floating shortcut would retry the same background start.
        if ((!microphoneGranted || !notificationsGranted) && floating != null) {
            floating.openVoiceSession();
            return;
        }
        Intent intent = new Intent(this, VoiceSessionActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                        | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        intent.putExtra(VoiceSessionActivity.EXTRA_START, true);
        try {
            startActivity(intent);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Volume shortcut: could not open voice permission UI", failure);
            Toast.makeText(this, "语音启动失败，请打开 AgentOS 检查权限", Toast.LENGTH_SHORT).show();
        }
    }

    private void poll() {
        if (!connected) return;
        publishDisplayGeometry();
        long now = SystemClock.uptimeMillis();
        if (now - lastHeartbeat >= 2000) {
            try {
                if (!marker.exists()) AgentFiles.publish(marker, new byte[0]);
                marker.setLastModified(System.currentTimeMillis());
            } catch (IOException error) {
                Log.w(TAG, "Could not publish service state", error);
            }
            lastHeartbeat = now;
        }
        boolean awaitingApproval = approval.update(pendingGesture == null);
        consumeSwitch(awaitingApproval || (feedback != null && feedback.isPermissionWindow()));
        boolean settingsForeground = SettingsActivity.isForeground();
        boolean consoleForeground = ConsoleActivity.isForeground() || settingsForeground;
        if (floating != null) floating.setSuppressed(awaitingApproval || consoleForeground);
        if (feedback != null) {
            if (feedback.isPermissionWindow() && now - lastPermissionCheck >= 500) refreshPermissionWindow();
            feedback.update(now, awaitingApproval || consoleForeground);
        }
        if (annotations != null) {
            annotations.poll(awaitingApproval || settingsForeground
                    || (feedback != null && feedback.isPermissionWindow()));
        }
        clipboard.poll();
        if (pendingGesture == null && !clipboard.isPullActive() && request.renameTo(claimed)) {
            receive(awaitingApproval);
        }
        handler.postDelayed(poll, 200);
    }

    private int updateDisplayMetrics() {
        Display display = getSystemService(WindowManager.class).getDefaultDisplay();
        display.getRealMetrics(displayMetrics);
        return display.getRotation();
    }

    private void publishDisplayGeometry() {
        int rotation = updateDisplayMetrics();
        int width = displayMetrics.widthPixels;
        int height = displayMetrics.heightPixels;
        if (width <= 0 || height <= 0) {
            displaySize.delete();
            publishedWidth = 0;
            publishedHeight = 0;
            return;
        }
        if (width == publishedWidth && height == publishedHeight && rotation == publishedRotation) return;
        if (annotations != null && publishedWidth > 0) annotations.clear();
        try {
            String size = width + " " + height + " " + rotation + "\n";
            AgentFiles.publish(displaySize, size.getBytes(StandardCharsets.US_ASCII));
            publishedWidth = width;
            publishedHeight = height;
            publishedRotation = rotation;
        } catch (IOException failure) {
            displaySize.delete();
            publishedWidth = 0;
            publishedHeight = 0;
            Log.w(TAG, "Could not publish display geometry", failure);
        }
    }

    private void receive(boolean awaitingApproval) {
        String id = "";
        try {
            if (claimed.length() > MAX_REQUEST_BYTES) throw new IllegalArgumentException("Request is too long");
            String[] lines = new String(Files.readAllBytes(claimed.toPath()), StandardCharsets.UTF_8).split("\n", 3);
            if (lines.length > 1 && !lines[1].trim().isEmpty()) {
                String candidate = lines[1].trim();
                if (!candidate.matches("[A-Za-z0-9_-]{1,80}")) throw new IllegalArgumentException("Invalid request ID");
                id = candidate;
            }
            if (awaitingApproval) {
                reply(id, false, "Action approval is awaiting an on-screen decision");
            } else {
                execute(lines[0].trim().split("\\s+"), id, null);
            }
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            reply(id, false, error.getMessage() == null ? "Accessibility request failed" : error.getMessage());
        } finally {
            claimed.delete();
        }
    }

    private String scriptId = "";
    private String scriptPackage = "";

    private void checkScriptWindow(String stepScriptId) throws IOException {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) throw new IOException("No active window for script");
        try {
            CharSequence pkg = root.getPackageName();
            if (pkg == null || pkg.length() == 0 || isPermissionController(pkg)
                    || getPackageName().contentEquals(pkg) || "com.android.systemui".contentEquals(pkg)) {
                throw new IOException("Script cannot run in this window");
            }
            if (!stepScriptId.equals(scriptId)) {
                scriptId = stepScriptId;
                scriptPackage = pkg.toString();
            } else if (!scriptPackage.contentEquals(pkg)) {
                throw new IOException("Foreground application changed");
            }
        } finally {
            root.recycle();
        }
    }

    private void execute(String[] args, String id, String stepScriptId) throws IOException {
        if (SettingsActivity.isForeground() && !"dump".equals(args[0]) && !"key".equals(args[0])) {
            throw new IllegalArgumentException("AgentOS settings require direct user interaction");
        }
        switch (args[0]) {
            case "script":
                if (args.length < 3 || !args[1].matches("[a-f0-9]{32}")
                        || !("tap".equals(args[2]) || "swipe".equals(args[2]))) {
                    throw new IllegalArgumentException("Invalid automation step");
                }
                checkScriptWindow(args[1]);
                execute(java.util.Arrays.copyOfRange(args, 2, args.length), id, args[1]);
                break;
            case "dump":
                requireCount(args, 1);
                reply(id, true, dump());
                break;
            case "tap":
                requireCount(args, 3);
                gesture(id, stepScriptId, Integer.parseInt(args[1]), Integer.parseInt(args[2]),
                        Integer.parseInt(args[1]), Integer.parseInt(args[2]), 55);
                break;
            case "swipe":
                requireCount(args, 6);
                gesture(id, stepScriptId, Integer.parseInt(args[1]), Integer.parseInt(args[2]),
                        Integer.parseInt(args[3]), Integer.parseInt(args[4]), Long.parseLong(args[5]));
                break;
            case "key":
                requireCount(args, 2);
                int keyCode = Integer.parseInt(args[1]);
                int action = globalAction(keyCode);
                boolean performed = performGlobalAction(action);
                if (performed && feedback != null) feedback.key(keyCode);
                reply(id, performed, performed ? "" : "System action is unavailable");
                break;
            case "text":
                requireCount(args, 2);
                setFocusedText(id, args[1]);
                break;
            default:
                throw new IllegalArgumentException("Unsupported accessibility command");
        }
    }

    private void setFocusedText(String id, String encoded) throws IOException {
        if (encoded.length() > ((MAX_TEXT_BYTES + 2) / 3) * 4) {
            throw new IllegalArgumentException("Text is too long");
        }
        byte[] bytes;
        try {
            bytes = Base64.decode(encoded, Base64.NO_WRAP);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Text payload is not valid Base64");
        }
        if (bytes.length == 0 || bytes.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("Text must be between 1 byte and 64 KiB");
        }

        final String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("Text payload is not valid UTF-8");
        }
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            if (codePoint == 0 || (Character.isISOControl(codePoint)
                    && codePoint != '\n' && codePoint != '\r' && codePoint != '\t')) {
                throw new IllegalArgumentException("Text contains an unsupported control character");
            }
            offset += Character.charCount(codePoint);
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) throw new IOException("No active window is available");
        AccessibilityNodeInfo target = null;
        try {
            if (isPermissionController(root.getPackageName())) {
                throw new IllegalArgumentException("Text entry is unavailable on system permission screens");
            }
            target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (target == null || !target.isFocused() || !target.isEditable()
                    || !target.isEnabled() || !target.isVisibleToUser()) {
                throw new IllegalArgumentException("Focus an enabled, visible editable field first");
            }
            if (isPassword(target)) {
                throw new IllegalArgumentException("Text entry is not allowed in password fields");
            }

            Bundle arguments = new Bundle();
            arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
                throw new IOException("The focused field rejected the text");
            }
            if (!target.refresh() || !text.contentEquals(target.getText())) {
                throw new IOException("Text entry could not be verified");
            }
            reply(id, true, "");
        } finally {
            if (target != null) target.recycle();
            root.recycle();
        }
    }

    private void requireCount(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException("Incorrect argument count");
    }

    private int globalAction(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_HOME: return GLOBAL_ACTION_HOME;
            case KeyEvent.KEYCODE_BACK: return GLOBAL_ACTION_BACK;
            case KeyEvent.KEYCODE_APP_SWITCH: return GLOBAL_ACTION_RECENTS;
            default: throw new IllegalArgumentException("Unsupported global key");
        }
    }

    private void gesture(String id, String stepScriptId, int x1, int y1, int x2, int y2, long duration) {
        updateDisplayMetrics();
        if (x1 < 0 || x1 >= displayMetrics.widthPixels || x2 < 0 || x2 >= displayMetrics.widthPixels
                || y1 < 0 || y1 >= displayMetrics.heightPixels || y2 < 0 || y2 >= displayMetrics.heightPixels) {
            throw new IllegalArgumentException("Coordinates are outside the display");
        }
        if (duration < 1 || duration > GestureDescription.getMaxGestureDuration()) {
            throw new IllegalArgumentException("Gesture duration is outside the supported range");
        }
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration)).build();
        // Android cancels active touches when dispatchGesture starts a new gesture.
        if (floating != null && floating.isDockPressed()) {
            reply(id, false, "The floating control is being held");
            return;
        }
        PendingGesture operation = new PendingGesture(id, floating);
        pendingGesture = operation;
        handler.postDelayed(operation.timeout, duration + GESTURE_CALLBACK_GRACE_MS);
        Runnable dispatch = () -> {
            if (pendingGesture != operation) return;
            if (operation.dock != null && operation.dock.isDockPressed()) {
                operation.finish(false, "The floating control is being held");
                return;
            }
            try {
                if (!dispatchGesture(gesture, operation, handler)) {
                    operation.finish(false, "Unable to dispatch gesture");
                    return;
                }
            } catch (RuntimeException error) {
                operation.finish(false, "Unable to dispatch gesture");
                Log.w(TAG, "Could not dispatch accessibility gesture", error);
                return;
            }
            operation.dispatched = true;
            if (feedback != null) feedback.gesture(x1, y1, x2, y2, duration);
        };
        try {
            if (operation.dock == null || !operation.dock.prepareGesture(x1, y1, x2, y2)) {
                dispatch.run();
                return;
            }
            // Let the window traversal and the following frame publish the input flags first.
            Choreographer choreographer = Choreographer.getInstance();
            choreographer.postFrameCallback(frame -> choreographer.postFrameCallback(nextFrame -> {
                if (pendingGesture != operation) return;
                try {
                    if (approval.update(false)) throw new IOException("Action approval is awaiting an on-screen decision");
                    if (SettingsActivity.isForeground()) throw new IOException("AgentOS settings require direct user interaction");
                    if (stepScriptId != null) checkScriptWindow(stepScriptId);
                } catch (IOException error) {
                    operation.finish(false, error.getMessage());
                    return;
                } catch (RuntimeException error) {
                    operation.finish(false, "Unable to verify gesture target");
                    Log.w(TAG, "Could not verify accessibility gesture target", error);
                    return;
                }
                dispatch.run();
            }));
        } catch (RuntimeException error) {
            operation.finish(false, "Unable to make the floating control touch-through");
            Log.w(TAG, "Could not prepare floating control for gesture", error);
        }
    }

    private final class PendingGesture extends GestureResultCallback {
        final String id;
        final FloatingConsole dock;
        final Runnable timeout = () -> finish(false, "Gesture did not finish in time");
        boolean dispatched;

        PendingGesture(String id, FloatingConsole dock) {
            this.id = id;
            this.dock = dock;
        }

        @Override public void onCompleted(GestureDescription description) {
            finish(true, "");
        }

        @Override public void onCancelled(GestureDescription description) {
            finish(false, "Gesture was cancelled");
        }

        void finish(boolean success, String details) {
            if (pendingGesture != this) return;
            pendingGesture = null;
            handler.removeCallbacks(timeout);
            if (dock != null) {
                try {
                    dock.restoreDockTouch();
                } catch (RuntimeException error) {
                    Log.w(TAG, "Could not restore floating control touch", error);
                }
            }
            if (!success && dispatched && feedback != null) feedback.cancelledGesture();
            if (connected) reply(id, success, details);
        }
    }

    private void refreshPermissionWindow() {
        lastPermissionCheck = SystemClock.uptimeMillis();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            feedback.setPermissionWindow(isPermissionController(root.getPackageName()));
        } finally {
            root.recycle();
        }
    }

    private boolean isPermissionController(CharSequence packageName) {
        return packageName != null && ("com.android.permissioncontroller".contentEquals(packageName)
                || "com.google.android.permissioncontroller".contentEquals(packageName)
                || "com.android.packageinstaller".contentEquals(packageName));
    }

    private boolean isProtectedClipboardWindow() {
        if (!connected || pendingGesture != null || approval.update(false)
                || feedback.isPermissionWindow()) return true;
        // The clipboard chip may be focused while a permission dialog is still visible beneath it.
        boolean permissionWindow = false;
        for (AccessibilityWindowInfo window : getWindows()) {
            try {
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                        && window.getType() != AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root != null) {
                    try {
                        permissionWindow |= isPermissionController(root.getPackageName());
                    } finally {
                        root.recycle();
                    }
                }
            } finally {
                window.recycle();
            }
        }
        return permissionWindow;
    }

    private String dump() throws IOException {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) throw new IOException("No active window is available");
        try {
            StringWriter buffer = new StringWriter();
            XmlSerializer xml = Xml.newSerializer();
            xml.setOutput(buffer);
            xml.startDocument("UTF-8", true);
            xml.startTag(null, "hierarchy");
            int rotation = updateDisplayMetrics();
            xml.attribute(null, "rotation", Integer.toString(rotation));
            xml.attribute(null, "width", Integer.toString(displayMetrics.widthPixels));
            xml.attribute(null, "height", Integer.toString(displayMetrics.heightPixels));
            appendNode(root, xml, buffer, 0, 0, new int[1]);
            xml.endTag(null, "hierarchy");
            xml.endDocument();
            return buffer.toString();
        } finally {
            root.recycle();
        }
    }

    private void appendNode(AccessibilityNodeInfo node, XmlSerializer xml, StringWriter buffer,
            int index, int depth, int[] count) throws IOException {
        if (depth > MAX_DEPTH || count[0] >= MAX_NODES || buffer.getBuffer().length() >= MAX_XML_CHARS
                || isPassword(node)) return;
        count[0]++;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        xml.startTag(null, "node");
        xml.attribute(null, "index", Integer.toString(index));
        xml.attribute(null, "text", safeAttribute(node.getText()));
        xml.attribute(null, "resource-id", safeAttribute(node.getViewIdResourceName()));
        xml.attribute(null, "class", safeAttribute(node.getClassName()));
        xml.attribute(null, "package", safeAttribute(node.getPackageName()));
        xml.attribute(null, "content-desc", safeAttribute(node.getContentDescription()));
        xml.attribute(null, "clickable", Boolean.toString(node.isClickable()));
        xml.attribute(null, "enabled", Boolean.toString(node.isEnabled()));
        xml.attribute(null, "focusable", Boolean.toString(node.isFocusable()));
        xml.attribute(null, "focused", Boolean.toString(node.isFocused()));
        xml.attribute(null, "scrollable", Boolean.toString(node.isScrollable()));
        xml.attribute(null, "selected", Boolean.toString(node.isSelected()));
        xml.attribute(null, "bounds", "[" + bounds.left + "," + bounds.top + "][" + bounds.right + "," + bounds.bottom + "]");
        xml.flush();
        if (depth < MAX_DEPTH) {
            for (int child = 0; child < node.getChildCount() && count[0] < MAX_NODES
                    && buffer.getBuffer().length() < MAX_XML_CHARS; child++) {
                AccessibilityNodeInfo info = node.getChild(child);
                if (info != null) {
                    try {
                        appendNode(info, xml, buffer, child, depth + 1, count);
                    } finally {
                        info.recycle();
                    }
                }
            }
        }
        xml.endTag(null, "node");
    }

    private boolean isPassword(AccessibilityNodeInfo node) {
        int inputType = node.getInputType();
        int category = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        return node.isPassword() || (category == InputType.TYPE_CLASS_NUMBER
                && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                || (category == InputType.TYPE_CLASS_TEXT && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
    }

    private String safeAttribute(CharSequence text) {
        if (text == null) return "";
        String value = text.toString();
        StringBuilder result = new StringBuilder();
        for (int offset = 0; offset < value.length() && result.length() < 128;) {
            int point = value.codePointAt(offset);
            if (point == 9 || point == 10 || point == 13 || point >= 32 && point <= 0xd7ff
                    || point >= 0xe000 && point <= 0xfffd || point >= 0x10000 && point <= 0x10ffff) {
                result.appendCodePoint(point);
            }
            offset += Character.charCount(point);
        }
        return result.toString();
    }

    private void reply(String id, boolean success, String details) {
        String header = success ? "OK\n" : "ERROR\n";
        String content = header + (id.isEmpty() ? "" : id + "\n") + details;
        try {
            AgentFiles.publish(response, content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) {
            Log.w(TAG, "Could not publish accessibility response", error);
        }
    }
}

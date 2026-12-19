package ai.agentos.console;

import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputBinding;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class SystemEditorService extends InputMethodService {
    private static final long VERIFICATION_GRACE_MS = 100;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private File requestFile;
    private File claimedFile;
    private File responseFile;
    private EditorInfo startedEditor;
    private Operation active;

    @Override public void onCreate() {
        super.onCreate();
        requestFile = new File(getFilesDir(), "system_editor.request");
        claimedFile = new File(getFilesDir(), "system_editor.claimed");
        responseFile = new File(getFilesDir(), "system_editor.response");
        claimedFile.delete();
    }

    @Override public boolean onEvaluateInputViewShown() {
        return false;
    }

    @Override public boolean onEvaluateFullscreenMode() {
        return false;
    }

    @Override public void onStartInput(EditorInfo info, boolean restarting) {
        super.onStartInput(info, restarting);
        boolean interrupted = active != null;
        endEditor();
        startedEditor = info;
        if (!interrupted && info != null && Build.VERSION.SDK_INT >= 33) {
            // The controller publishes the one-time request before choosing this input method.
            acceptRequest(info);
        }
    }

    @Override public void onFinishInput() {
        endEditor();
    }

    @Override public void onFinishInputView(boolean finishingInput) {
        // The base implementation clears the composing span even without a request.
    }

    @Override public void onUnbindInput() {
        endEditor();
        super.onUnbindInput();
    }

    @Override public void onDestroy() {
        endEditor();
        reader.shutdownNow();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void endEditor() {
        startedEditor = null;
        if (active != null) active.fail("The focused editor changed");
    }

    private void acceptRequest(EditorInfo info) {
        if (!requestFile.renameTo(claimedFile)) return;
        String id = "";
        try {
            if (!Files.isRegularFile(claimedFile.toPath(), LinkOption.NOFOLLOW_LINKS)
                    || claimedFile.length() > SystemEditorText.MAX_REQUEST_BYTES) return;
            String[] lines = new String(Files.readAllBytes(claimedFile.toPath()), StandardCharsets.US_ASCII)
                    .split("\n", -1);
            if (!SystemEditorText.validId(lines[0])) return;
            id = lines[0];
            long receivedAt = SystemClock.uptimeMillis();
            SystemEditorText.Request request = SystemEditorText.parse(lines, System.currentTimeMillis());
            // Keep only a cancellable claim marker. Opening without CREATE respects controller cancellation.
            try (FileChannel claim = FileChannel.open(claimedFile.toPath(), StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                claim.truncate(0);
            }
            InputBinding binding = getCurrentInputBinding();
            InputConnection connection = getCurrentInputConnection();
            if (binding == null || connection == null || !getCurrentInputStarted()
                    || getCurrentInputEditorInfo() != info || !request.packageName.equals(info.packageName)) {
                reply(id, false, "The expected application has no focused editor");
                return;
            }
            if (SystemEditorText.protectedPackage(info.packageName) || !deviceReady()
                    || !SystemEditorText.allowsEditor(info.inputType, info.fieldName,
                            info.hintText, info.label, info.actionLabel, info.privateImeOptions)) {
                reply(id, false, "The focused editor is not eligible for system text entry");
                return;
            }
            getSystemService(AppOpsManager.class).checkPackage(binding.getUid(), request.packageName);
            Operation operation = new Operation(request, info, binding, connection, receivedAt + request.remainingMs);
            active = operation;
            handler.postAtTime(operation.timeout, operation.deadline);
            operation.read(operation::select);
        } catch (IOException | RuntimeException failure) {
            if (active != null) active.fail("The system editor request could not be started");
            else if (!id.isEmpty()) reply(id, false, "The system editor request could not be started");
        } finally {
            if (active == null) claimedFile.delete();
        }
    }

    private boolean deviceReady() {
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        PowerManager power = getSystemService(PowerManager.class);
        return keyguard != null && power != null && power.isInteractive()
                && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked();
    }

    private static SystemEditorText.Snapshot snapshot(InputConnection connection) {
        SurroundingText surrounding = connection.getSurroundingText(
                SystemEditorText.READ_LENGTH, SystemEditorText.READ_LENGTH, 0);
        if (surrounding != null) {
            return SystemEditorText.Snapshot.whole(surrounding.getText(),
                    surrounding.getSelectionStart(), surrounding.getSelectionEnd(), surrounding.getOffset());
        }
        ExtractedTextRequest request = new ExtractedTextRequest();
        request.hintMaxChars = SystemEditorText.READ_LENGTH;
        ExtractedText extracted = connection.getExtractedText(request, 0);
        if (extracted == null || extracted.startOffset != 0
                || extracted.partialStartOffset != -1 || extracted.partialEndOffset != -1) return null;
        return SystemEditorText.Snapshot.whole(extracted.text, extracted.selectionStart, extracted.selectionEnd, 0);
    }

    private void reply(String id, boolean ok, String details) {
        String response = (ok ? "OK\n" : "ERROR\n") + id + "\n" + details;
        try {
            AgentFiles.publish(responseFile, response.getBytes(StandardCharsets.US_ASCII));
        } catch (IOException ignored) {
            // The controller times out if the private response cannot be published.
        }
    }

    private final class Operation {
        final SystemEditorText.Request request;
        final EditorInfo editor;
        final InputBinding binding;
        final InputConnection connection;
        final long deadline;
        final Runnable timeout = () -> fail("System text entry timed out");
        volatile boolean finished;
        boolean committed;

        Operation(SystemEditorText.Request request, EditorInfo editor, InputBinding binding,
                InputConnection connection, long deadline) {
            this.request = request;
            this.editor = editor;
            this.binding = binding;
            this.connection = connection;
            this.deadline = deadline;
        }

        boolean stillFocused() {
            if (active != this) return false;
            if (expired()) {
                timeout.run();
                return false;
            }
            if (!claimedFile.isFile()) {
                fail("The system editor request was canceled");
                return false;
            }
            if (startedEditor != editor || !getCurrentInputStarted() || getCurrentInputEditorInfo() != editor
                    || getCurrentInputBinding() != binding || getCurrentInputConnection() != connection || !deviceReady()) {
                fail("The focused editor changed");
                return false;
            }
            return true;
        }

        boolean expired() {
            return SystemClock.uptimeMillis() >= deadline || System.currentTimeMillis() >= request.expiresAt;
        }

        void read(Consumer<SystemEditorText.Snapshot> ready) {
            if (!stillFocused()) return;
            reader.execute(() -> {
                if (finished || expired() || !claimedFile.isFile()) return;
                SystemEditorText.Snapshot result;
                try {
                    result = snapshot(connection);
                } catch (RuntimeException failure) {
                    result = null;
                }
                SystemEditorText.Snapshot state = result;
                handler.post(() -> {
                    try {
                        if (stillFocused()) ready.accept(state);
                    } catch (RuntimeException failure) {
                        fail("System text entry could not be verified");
                    }
                });
            });
        }

        void select(SystemEditorText.Snapshot before) {
            if (before == null || !before.usableBeforeSelect(editor.initialSelStart, editor.initialSelEnd)) {
                fail("The editor did not provide a complete field for replacement");
                return;
            }
            if (before.offset == 0 && request.text.equals(before.text)) {
                finish(true, "system_editor");
                return;
            }
            // Active composition would take precedence over the selected range on commitText.
            if (!connection.finishComposingText()) {
                fail("The editor did not finish composing the active text");
                return;
            }
            if (!stillFocused()) return;
            if (!connection.setSelection(0, before.text.length())) {
                fail("The editor did not accept whole-field selection");
                return;
            }
            read(selected -> commit(before, selected, true));
        }

        void commit(SystemEditorText.Snapshot before, SystemEditorText.Snapshot selected, boolean recheck) {
            if (selected == null || !selected.selectedAllOf(before)) {
                if (selected != null && before.text.equals(selected.text) && recheck) {
                    handler.postDelayed(() -> read(next -> commit(before, next, false)), VERIFICATION_GRACE_MS);
                } else {
                    fail("Whole-field selection could not be verified");
                }
                return;
            }
            committed = true;
            if (!connection.commitText(request.text, 1)) {
                fail("The editor rejected the replacement");
                return;
            }
            read(result -> verify(result, true));
        }

        void verify(SystemEditorText.Snapshot result, boolean recheck) {
            if (result != null && result.matchesCommit(request.text)) {
                finish(true, "system_editor");
            } else if (result != null && recheck) {
                // Some editors publish their new value after returning from commitText.
                handler.postDelayed(() -> read(next -> verify(next, false)), VERIFICATION_GRACE_MS);
            } else {
                fail("The replacement could not be verified");
            }
        }

        void fail(String details) {
            finish(false, committed ? details + ". Check the field before retrying." : details);
        }

        void finish(boolean ok, String details) {
            if (active != this) return;
            active = null;
            finished = true;
            handler.removeCallbacks(timeout);
            claimedFile.delete();
            reply(request.id, ok, details);
        }
    }
}

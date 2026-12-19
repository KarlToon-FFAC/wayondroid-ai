package ai.agentos.console;

import android.content.Context;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;

/**
 * Passive overlay only. The guest input dispatcher works with this service
 * absent. This listener can yield the dock or visualize an action, but has no
 * entry point for injecting a gesture, key or text.
 */
final class SystemInputOverlay {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File marker, request, ack, cue;
    private final FloatingConsole dock;
    private final LiveFeedback feedback;
    private final WindowManager windows;
    private final FileObserver observer;
    private String active = "";
    private String lastCue = "";
    private boolean closed;
    private long heartbeat;
    private long releaseBy;

    SystemInputOverlay(Context context, FloatingConsole dock, LiveFeedback feedback) {
        File dir = context.getFilesDir();
        this.dock = dock;
        this.feedback = feedback;
        windows = context.getSystemService(WindowManager.class);
        marker = new File(dir, "system_dock.active");
        request = new File(dir, "system_dock.yield");
        ack = new File(dir, "system_dock.ack");
        cue = new File(dir, "system_input.cue");
        observer = new FileObserver(dir.getPath(), FileObserver.MOVED_TO | FileObserver.DELETE) {
            @Override public void onEvent(int event, String path) {
                if (request.getName().equals(path)) main.post(SystemInputOverlay.this::updateDock);
                if (cue.getName().equals(path) && event == MOVED_TO) main.post(SystemInputOverlay.this::visualize);
            }
        };
        observer.startWatching();
    }

    void tick(long now) {
        if (closed) return;
        if (!active.isEmpty() && (now >= releaseBy || !request.exists())) release();
        if (now >= heartbeat) {
            heartbeat = now + 1500;
            try {
                if (!marker.exists()) marker.createNewFile();
                marker.setLastModified(System.currentTimeMillis());
            } catch (IOException ignored) { }
        }
    }

    boolean busy() { return !active.isEmpty(); }

    private static JSONObject read(File path, long maxAge) throws IOException, JSONException {
        if (!Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS) || path.length() > 1024) return null;
        JSONObject msg = new JSONObject(new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8));
        long age = System.currentTimeMillis() - msg.getLong("at_ms");
        if (!msg.getString("id").matches("[0-9a-f]{32}") || age < -500 || age > maxAge) return null;
        return msg;
    }

    private void updateDock() {
        if (closed) return;
        try {
            JSONObject msg = read(request, 500);
            if (msg == null) {
                if (!request.exists()) release();
                return;
            }
            String id = msg.getString("id");
            if (id.equals(active)) return;
            release();
            if (dock.isDockPressed() || SettingsActivity.isForeground()) {
                send(id, "busy");
                return;
            }
            JSONArray p = msg.getJSONArray("points");
            if (p.length() != 2 && p.length() != 4 && p.length() != 8) return;
            active = id;
            releaseBy = android.os.SystemClock.uptimeMillis() + 8500;
            boolean yield = false;
            for (int i = 0; i < p.length(); i += 4) {
                int j = p.length() == 2 ? i : i + 2;
                yield |= dock.prepareGesture(p.getInt(i), p.getInt(i + 1), p.getInt(j), p.getInt(j + 1));
            }
            if (!yield) {
                send(id, "ok");
                return;
            }
            Choreographer choreographer = Choreographer.getInstance();
            choreographer.postFrameCallback(frame -> choreographer.postFrameCallback(next -> {
                if (!closed && id.equals(active) && request.exists()) send(id, dock.isDockPressed() ? "busy" : "ok");
            }));
        } catch (IOException | JSONException | RuntimeException ignored) { release(); }
    }

    private void send(String id, String status) {
        try { AgentFiles.publish(ack, (id + " " + status).getBytes(StandardCharsets.US_ASCII)); }
        catch (IOException ignored) { }
    }

    private void release() {
        if (active.isEmpty()) return;
        active = "";
        try { dock.restoreDockTouch(); } catch (RuntimeException ignored) { }
    }

    private void visualize() {
        if (closed) return;
        try {
            JSONObject msg = read(cue, 1200);
            if (msg == null || lastCue.equals(msg.getString("id"))) return;
            lastCue = msg.getString("id");
            if (msg.has("rotation") && msg.getInt("rotation") != windows.getDefaultDisplay().getRotation()) return;
            String action = msg.getString("action");
            if ("keyevent".equals(action)) {
                feedback.key(msg.getInt("x1"));
            } else if ("tap".equals(action) || "swipe".equals(action) || "draganddrop".equals(action)) {
                feedback.gesture(msg.getInt("x1"), msg.getInt("y1"), msg.getInt("x2"), msg.getInt("y2"),
                        Math.min(450, Math.max(55, msg.optInt("duration_ms"))));
            }
        } catch (IOException | JSONException | RuntimeException ignored) { }
    }

    void close() {
        closed = true;
        observer.stopWatching();
        marker.delete();
        release();
    }
}

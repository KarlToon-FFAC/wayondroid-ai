package ai.agentos.nativeprobe;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 指导会话的屏幕读取与标注工具。只读取目标窗口，任何敏感、安全窗口、锁屏或前台变化都以固定错误码拒绝。 */
final class GuideCapture {
    static final int MAX_W = 480;
    static final int MAX_H = 1024;
    static final int MAX_PNG = 6 * 1024 * 1024;
    static final int MAX_ITEMS = 16;
    static final long APPROVAL_MS = 25_000L;
    private static final long SHOT_MS = 8_000L;

    private final GuideService svc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    // 最近一次通过校验的图像映射
    private long mapSession;
    private int mapWindow;
    private long mapGen;
    private int mapW, mapH;
    private Rect mapBounds;
    private long gen;

    GuideCapture(GuideService service) { this.svc = service; }

    /** 页面变化或会话结束：丢弃图像映射，之后的标注必须先重新截图。 */
    void invalidate() {
        synchronized (lock) {
            gen++;
            mapBounds = null;
            mapW = mapH = 0;
            mapWindow = 0;
            mapSession = 0;
        }
    }

    JSONObject dispatch(String tool, JSONObject args) throws Exception {
        JSONObject r = run(tool, args);
        r.put("ok", true); // GuideBridge.shapeResponse 要求成功结果带布尔 ok
        return r;
    }

    private JSONObject run(String tool, JSONObject args) throws Exception {
        if (tool == null) throw new Exception("bad_tool");
        if (args == null) args = new JSONObject();
        switch (tool) {
            case "screenshot": return screenshot(args.optBoolean("original", false), false);
            case "ui_dump": return screenshot(false, true);
            case "annotate_screen": return annotate(args);
            case "request_approval": return approval(args);
            case "end_voice_session": return endVoice();
            default: throw new Exception("bad_tool");
        }
    }

    // ---- 守卫 ----

    private static final class View {
        long session;
        int windowId;
        long gen;
        Rect bounds;
        AccessibilityNodeInfo root;
        CharSequence title;
    }

    private View guard() throws Exception {
        if (!svc.active()) throw new Exception("not_active");
        long sid = svc.sessionId();
        int wid = svc.targetWindowId();
        String pkg = svc.targetPackage();
        if (pkg == null || wid < 0) throw new Exception("no_target");
        KeyguardManager km = (KeyguardManager) svc.getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || km.isKeyguardLocked() || km.isDeviceLocked()) throw new Exception("locked");
        List<AccessibilityWindowInfo> ws = svc.getWindows();
        AccessibilityWindowInfo target = null;
        if (ws != null) for (AccessibilityWindowInfo w : ws) if (w.getId() == wid) { target = w; break; }
        if (target == null || target.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) throw new Exception("not_foreground");
        if (!target.isActive() && !GuideService.ownPanelOver(svc, ws, target)) throw new Exception("not_foreground");
        // 目标窗口之上不允许有其他应用窗口或输入法窗口覆盖（本应用的无障碍浮层除外）
        for (AccessibilityWindowInfo w : ws) {
            if (w.getId() == wid || w.getLayer() <= target.getLayer()) continue;
            int t = w.getType();
            if (t != AccessibilityWindowInfo.TYPE_APPLICATION && t != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
            Rect wb = new Rect();
            w.getBoundsInScreen(wb);
            AccessibilityNodeInfo wr = w.getRoot();
            if (wr != null && wr.getPackageName() != null && svc.getPackageName().contentEquals(wr.getPackageName())) continue;
            Rect tb = new Rect();
            target.getBoundsInScreen(tb);
            if (Rect.intersects(wb, tb)) throw new Exception("covered");
        }
        AccessibilityNodeInfo root = target.getRoot();
        if (root == null || root.getPackageName() == null || !pkg.contentEquals(root.getPackageName())) {
            throw new Exception("not_foreground");
        }
        Rect b = new Rect();
        target.getBoundsInScreen(b);
        if (b.width() <= 0 || b.height() <= 0) throw new Exception("not_foreground");
        View v = new View();
        v.session = sid; v.windowId = wid; v.bounds = b; v.root = root; v.title = target.getTitle();
        synchronized (lock) { v.gen = gen; }
        return v;
    }

    private static boolean same(View a, View b) {
        return a.session == b.session && a.windowId == b.windowId && a.gen == b.gen && a.bounds.equals(b.bounds);
    }

    private void checkScan(View v, int iw, int ih, boolean dump, StringBuilder out) throws Exception {
        GuidePolicy.Scan sc = GuidePolicy.scan(v.root, v.bounds, iw, ih, dump, v.title);
        if (sc.sensitive || sc.timeout) throw new Exception("sensitive");
        // 仅「输出行数截断」可接受（此时仍完整遍历）；节点/深度上限导致的未完整扫描一律拒绝
        boolean lineCutOnly = dump && sc.lines >= GuidePolicy.MAX_DUMP_LINES && sc.nodes < GuidePolicy.MAX_SCAN_NODES;
        if (sc.truncated && !lineCutOnly) throw new Exception("scan_incomplete");
        if (out != null) {
            out.append(sc.dump);
            if (sc.truncated) out.append("# 输出已截断\n");
        }
    }
    // ---- 截图 ----

    private Bitmap shoot(int windowId) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Bitmap> bmp = new AtomicReference<>();
        final AtomicReference<String> err = new AtomicReference<>("screenshot_failed");
        Executor direct = new Executor() { @Override public void execute(Runnable r) { r.run(); } };
        svc.takeScreenshotOfWindow(windowId, direct, new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult r) {
                HardwareBuffer hb = null;
                try {
                    hb = r.getHardwareBuffer();
                    ColorSpace cs = r.getColorSpace();
                    Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs);
                    if (hw != null) {
                        bmp.set(hw.copy(Bitmap.Config.ARGB_8888, false));
                        hw.recycle();
                    }
                } catch (Throwable t) {
                    err.set("screenshot_failed");
                } finally {
                    if (hb != null) hb.close();
                    done.countDown();
                }
            }
            @Override public void onFailure(int code) {
                if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) err.set("secure_window");
                else if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW) err.set("not_foreground");
                else if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) err.set("rate_limited");
                done.countDown();
            }
        });
        if (!done.await(SHOT_MS, TimeUnit.MILLISECONDS)) throw new Exception("timeout");
        Bitmap b = bmp.get();
        if (b == null) throw new Exception(err.get());
        return b;
    }

    private JSONObject screenshot(boolean original, boolean dump) throws Exception {
        View before = guard();
        checkScan(before, 1, 1, false, null); // 截图前先扫描敏感页面
        Bitmap raw = shoot(before.windowId);
        try {
            View after = guard();
            if (!same(before, after)) throw new Exception("page_changed");
            int rw = raw.getWidth(), rh = raw.getHeight();
            if (rw <= 0 || rh <= 0) throw new Exception("screenshot_failed");
            int w = rw, h = rh;
            if (!original || dump) {
                double s = Math.min(1.0, Math.min((double) MAX_W / rw, (double) MAX_H / rh));
                w = Math.max(1, (int) Math.round(rw * s));
                h = Math.max(1, (int) Math.round(rh * s));
            }
            byte[] png = null;
            if (!dump) {
                Bitmap sc = (w == rw && h == rh) ? raw : Bitmap.createScaledBitmap(raw, w, h, true);
                try { png = encode(sc); } finally { if (sc != raw) sc.recycle(); }
                if (png.length > MAX_PNG) throw new Exception("too_large");
            }
            raw.recycle(); // 已验证安全窗口；释放图像
            StringBuilder text = new StringBuilder();
            text.append("screenshot ").append(w).append('x').append(h).append(" px; coordinates use this image\n");
            checkScan(after, w, h, dump, dump ? text : null);
            View last = guard();
            if (!same(after, last)) throw new Exception("page_changed");
            synchronized (lock) {
                if (gen != after.gen) throw new Exception("page_changed");
                mapSession = after.session; mapWindow = after.windowId; mapGen = after.gen;
                mapW = w; mapH = h; mapBounds = new Rect(after.bounds);
            }
            JSONObject out = new JSONObject();
            out.put("text", text.toString());
            if (png != null) out.put("image", Base64.encodeToString(png, Base64.NO_WRAP));
            return out;
        } catch (Exception e) {
            invalidate();
            throw e;
        } finally {
            if (!raw.isRecycled()) raw.recycle();
        }
    }
    private static byte[] encode(Bitmap b) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
        if (!b.compress(Bitmap.CompressFormat.PNG, 100, bo)) throw new Exception("screenshot_failed");
        return bo.toByteArray();
    }

    // ---- 标注 ----

    private JSONObject annotate(JSONObject args) throws Exception {
        if (!svc.guiding()) throw new Exception("not_guiding");
        JSONArray items = args.optJSONArray("items");
        if (items == null) throw new Exception("bad_args");
        if (items.length() > MAX_ITEMS) throw new Exception("too_many_items");
        final GuideOverlay ov = svc.overlay();
        if (ov == null) throw new Exception("no_overlay");
        if (items.length() == 0) {
            runMain(new Runnable() { @Override public void run() { ov.clearInk(); } });
            JSONObject o = new JSONObject();
            o.put("text", "cleared");
            return o;
        }
        View v = guard();
        int iw, ih;
        Rect bounds;
        synchronized (lock) {
            if (mapBounds == null || mapSession != v.session || mapWindow != v.windowId
                    || mapGen != gen || v.gen != gen || !mapBounds.equals(v.bounds)) {
                throw new Exception("stale_image");
            }
            iw = mapW; ih = mapH; bounds = new Rect(mapBounds);
        }
        checkScan(v, iw, ih, false, null);
        View again = guard();
        if (!same(v, again)) throw new Exception("page_changed");

        JSONArray clean = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) throw new Exception("bad_args");
            String type = it.optString("type", "");
            JSONObject c = new JSONObject();
            c.put("type", type);
            double x = num(it, "x", iw), y = num(it, "y", ih);
            c.put("x", x);
            c.put("y", y);
            if ("circle".equals(type)) {
                double r = it.has("radius") ? it.optDouble("radius", Double.NaN) : 24;
                if (Double.isNaN(r) || Double.isInfinite(r) || r <= 0 || r > Math.max(iw, ih)) throw new Exception("bad_args");
                c.put("radius", r);
            } else if ("line".equals(type)) {
                c.put("x2", num(it, "x2", iw));
                c.put("y2", num(it, "y2", ih));
            } else if ("text".equals(type)) {
                String t = GuidePolicy.safeText(it.optString("text", ""), 60);
                if (t.isEmpty()) throw new Exception("bad_args");
                c.put("text", t);
            } else {
                throw new Exception("bad_args");
            }
            clean.put(c);
        }
        JSONObject draw = new JSONObject();
        draw.put("items", clean);
        final JSONObject fd = draw;
        final int fw = iw, fh = ih;
        final Rect fb = bounds;
        final AtomicBoolean ok = new AtomicBoolean();
        runMain(new Runnable() { @Override public void run() { ok.set(ov.draw(fd, fw, fh, fb)); } });
        if (!ok.get()) throw new Exception("draw_failed");
        JSONObject o = new JSONObject();
        o.put("text", "annotated " + clean.length());
        return o;
    }

    private static double num(JSONObject o, String k, int max) throws Exception {
        if (!o.has(k)) throw new Exception("bad_args");
        double d = o.optDouble(k, Double.NaN);
        if (Double.isNaN(d) || Double.isInfinite(d) || d < 0 || d > max) throw new Exception("bad_args");
        return d;
    }

    // ---- 授权询问（仅信息，永不授予任何控制权） ----

    private JSONObject approval(JSONObject args) throws Exception {
        if (!svc.guiding()) throw new Exception("not_guiding");
        String summary = GuidePolicy.safeText(args.optString("summary", ""), 160);
        if (summary.isEmpty()) throw new Exception("bad_args");
        final GuideOverlay ov = svc.overlay();
        if (ov == null) throw new Exception("no_overlay");
        final long sid = svc.sessionId();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean answered = new AtomicBoolean();
        final AtomicBoolean yes = new AtomicBoolean();
        final String s = summary;
        main.post(new Runnable() {
            @Override public void run() {
                ov.approval(s, new java.util.function.Consumer<Boolean>() {
                    @Override public void accept(Boolean v) {
                        if (answered.compareAndSet(false, true)) {
                            yes.set(Boolean.TRUE.equals(v));
                            done.countDown();
                        }
                    }
                });
            }
        });
        boolean got = done.await(APPROVAL_MS, TimeUnit.MILLISECONDS);
        if (!got) {
            // 超时视为拒绝；之后迟到的回调被忽略
            answered.set(true);
            throw new Exception("timeout");
        }
        if (svc.sessionId() != sid || !svc.active()) throw new Exception("not_active");
        JSONObject o = new JSONObject();
        o.put("text", (yes.get() ? "user_answer=yes" : "user_answer=no")
                + " (informational only; grants no screen control)");
        return o;
    }

    private JSONObject endVoice() throws Exception {
        if (!svc.active()) throw new Exception("not_active");
        final GuideConversation c = svc.conversation();
        if (c == null) throw new Exception("no_conversation");
        runMain(new Runnable() { @Override public void run() { c.endVoice(); } });
        JSONObject o = new JSONObject();
        o.put("text", "ok");
        return o;
    }

    private void runMain(final Runnable r) throws Exception {
        final CountDownLatch l = new CountDownLatch(1);
        final AtomicReference<Throwable> err = new AtomicReference<>();
        main.post(new Runnable() {
            @Override public void run() {
                try { r.run(); } catch (Throwable t) { err.set(t); } finally { l.countDown(); }
            }
        });
        if (!l.await(5, TimeUnit.SECONDS)) throw new Exception("timeout");
        if (err.get() != null) throw new Exception("ui_failed");
    }
}

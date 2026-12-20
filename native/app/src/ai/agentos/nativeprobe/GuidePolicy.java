package ai.agentos.nativeprobe;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.InputType;
import android.view.accessibility.AccessibilityNodeInfo;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Pattern;

/** 指导会话的固定策略：目标包准入、包身份快照、敏感页面识别、屏幕文本脱敏。未知即拒绝。 */
final class GuidePolicy {
    static final long SESSION_MS = 5L * 60L * 1000L;
    static final long LAUNCH_MS = 10_000L;
    static final int MAX_SCAN_NODES = 700;
    static final int MAX_DUMP_LINES = 300;
    private static final long SCAN_BUDGET_MS = 3_000L;
    private static final Pattern PACKAGE = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");

    private static final String[] DENY_PREFIX = {
            "android", "com.android.", "com.google.android.gms", "com.google.android.gsf",
            "com.google.android.permissioncontroller", "com.google.android.packageinstaller",
            "com.google.android.apps.restore", "com.samsung.android.", "com.miui.", "com.huawei.android.",
            "com.coloros.", "com.oplus.", "com.vivo.", "com.oneplus.", "org.lineageos.", "org.calyxos.",
            "moe.shizuku", "rikka.", "ai.agentos."};
    private static final String[] ALLOW_SYSTEM = {
            "com.android.chrome", "com.android.calculator2", "com.android.calendar",
            "com.android.deskclock", "com.android.gallery3d"};
    private static final String[] DENY_WORD = {
            "bank", "pay", "wallet", "finance", "fintech", "credit", "loan", "insurance", "broker", "stock",
            "trade", "crypto", "bitcoin", "binance", "coinbase", "auth", "otp", "password", "passwd", "vault",
            "keepass", "bitwarden", "lastpass", "dashlane", "nordpass", "keystore", "keychain", "credential",
            "biometric", "identity", "kyc", "login", "signin", "admin", "mdm", "installer",
            "permissioncontroller", "settings", "systemui", "inputmethod", "keyboard", "accessib", "vpn",
            "launcher", "securitycenter", "safecenter", "vending", "dialer", "telecom"};

    private static final String[] SENSITIVE_WORD = {
            "password", "passcode", "passwd", "密码", "口令", "验证码", "校验码", "动态码", "otp", "one-time",
            "one time", "cvv", "cvc", "card number", "银行卡", "卡号", "支付", "付款", "收银台", "sign in",
            "log in", "login", "登录", "登陆", "身份证", "pin code", "security code", "2fa", "two-factor",
            "biometric", "指纹", "face id", "人脸", "private key", "seed phrase", "助记词", "recovery phrase",
            "captcha", "checkout", "credential", "authenticat"};
    private static final String[] STRONG_WORD = {
            "password", "passcode", "密码", "口令", "验证码", "校验码", "otp", "cvv", "cvc", "card number",
            "银行卡", "卡号", "pin code", "security code", "private key", "seed phrase", "助记词",
            "recovery phrase", "身份证"};
    private static final String[] SENSITIVE_CLASS = {
            "password", "passcode", "login", "signin", "sign_in", "auth", "payment", "checkout", "cashier",
            "biometric", "credential", "verify", "verification", "otp", "captcha", "pincode", "pinentry", "wallet", "bank",
            "permission", "installer", "deviceadmin", "accessibility"};

    private GuidePolicy() {}

    static final class PackageId {
        final int uid;
        final String cert;
        final long updated;
        PackageId(int uid, String cert, long updated) { this.uid = uid; this.cert = cert; this.updated = updated; }
        boolean same(PackageId o) { return o != null && uid == o.uid && updated == o.updated && cert.equals(o.cert); }
    }

    static final class Scan {
        boolean sensitive;
        String reason = "";
        boolean truncated;
        boolean timeout;
        int nodes;
        final StringBuilder dump = new StringBuilder();
        int lines;
    }

    static boolean contains(String text, String[] words) {
        if (text == null || text.isEmpty()) return false;
        String low = text.toLowerCase(Locale.ROOT);
        for (String w : words) if (low.contains(w)) return true;
        return false;
    }

    static boolean sensitiveText(String text) { return contains(text, SENSITIVE_WORD); }
    static boolean sensitiveClass(String name) { return contains(name, SENSITIVE_CLASS); }

    /** 返回拒绝原因码；允许时返回 null。 */
    static String targetDenied(Context ctx, String pkg) {
        if (pkg == null || pkg.length() > 200 || !PACKAGE.matcher(pkg).matches()) return "blocked_target";
        if (pkg.equals(ctx.getPackageName())) return "blocked_target";
        String low = pkg.toLowerCase(Locale.ROOT);
        boolean allowedSystem = false;
        for (String a : ALLOW_SYSTEM) if (low.equals(a)) allowedSystem = true;
        if (!allowedSystem) {
            for (String p : DENY_PREFIX) if (low.startsWith(p)) return "blocked_target";
        }
        for (String w : DENY_WORD) if (low.contains(w)) return "blocked_target";
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm.getLaunchIntentForPackage(pkg) == null) return "blocked_target";
            if (!pm.getApplicationInfo(pkg, 0).enabled) return "blocked_target";
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : pm.queryIntentActivities(home, 0)) {
                if (ri.activityInfo != null && pkg.equals(ri.activityInfo.packageName)) return "blocked_target";
            }
        } catch (Exception e) {
            return "blocked_target";
        }
        return null;
    }

    static PackageId identity(Context ctx, String pkg) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        if (pi.signingInfo == null || pi.applicationInfo == null) throw new IllegalStateException();
        Signature[] sigs = pi.signingInfo.getApkContentsSigners();
        if (sigs == null || sigs.length == 0) throw new IllegalStateException();
        ArrayList<String> hashes = new ArrayList<String>();
        for (Signature s : sigs) hashes.add(hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
        Collections.sort(hashes);
        StringBuilder sb = new StringBuilder();
        for (String h : hashes) sb.append(h);
        return new PackageId(pi.applicationInfo.uid, sb.toString(), pi.lastUpdateTime);
    }

    private static String hex(byte[] b) {
        char[] d = "0123456789abcdef".toCharArray();
        char[] o = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) { o[i * 2] = d[(b[i] >> 4) & 15]; o[i * 2 + 1] = d[b[i] & 15]; }
        return new String(o);
    }

    static boolean passwordInput(int t) {
        int cls = t & InputType.TYPE_MASK_CLASS;
        int var = t & InputType.TYPE_MASK_VARIATION;
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return var == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || var == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || var == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
        }
        if (cls == InputType.TYPE_CLASS_NUMBER) return var == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
        return false;
    }

    /** 固定原因码到界面文字。 */
    static String reasonText(String code) {
        switch (code) {
            case "user": return "指导已结束";
            case "expired": return "指导已超过 5 分钟，已自动结束";
            case "screen_off": return "屏幕已关闭，指导已结束";
            case "locked": return "设备已锁定，指导已结束";
            case "foreground_lost": return "目标应用已离开前台，指导已结束";
            case "secure": return "当前页面受系统保护，指导已结束";
            case "sensitive": return "检测到敏感页面，指导已结束";
            case "package_changed": return "目标应用已变化，指导已结束";
            case "revoked": return "无障碍授权已撤销";
            case "replaced": return "指导已被新会话替换";
            case "launch_failed": return "无法进入目标应用";
            case "bridge_failed": return "指导通道启动失败";
            case "blocked_target": return "该应用不允许指导";
            default: return "指导已结束";
        }
    }

    static String normalizeReason(String r) {
        if (r == null) return "user";
        switch (r) {
            case "user": case "expired": case "screen_off": case "locked": case "foreground_lost": case "secure":
            case "sensitive": case "package_changed": case "revoked": case "replaced": case "launch_failed":
            case "bridge_failed": case "blocked_target":
                return r;
            default:
                return "user";
        }
    }

    /** 压缩空白、遮盖长数字串与邮箱，限长。 */
    static String safeText(CharSequence cs, int max) {
        if (cs == null) return "";
        String s = cs.toString();
        if (s.length() > max * 4) s = s.substring(0, max * 4);
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c) || c == '"') {
                if (!space && sb.length() > 0) sb.append(' ');
                space = true;
            } else { sb.append(c); space = false; }
        }
        String t = sb.toString().trim();
        StringBuilder out = new StringBuilder();
        int run = 0;
        for (String tok : t.split(" ")) {
            if (out.length() > 0) out.append(' ');
            out.append(tok.indexOf('@') >= 0 ? "[email]" : maskDigits(tok));
        }
        String r = out.toString();
        if (r.length() > max) r = r.substring(0, max) + "…";
        return r;
    }

    private static String maskDigits(String tok) {
        StringBuilder o = new StringBuilder();
        int i = 0;
        while (i < tok.length()) {
            char c = tok.charAt(i);
            if (Character.isDigit(c)) {
                int j = i;
                while (j < tok.length() && (Character.isDigit(tok.charAt(j)) || tok.charAt(j) == '-' || tok.charAt(j) == '.')) j++;
                int digits = 0;
                for (int k = i; k < j; k++) if (Character.isDigit(tok.charAt(k))) digits++;
                if (digits >= 6) o.append('#'); else o.append(tok, i, j);
                i = j;
            } else { o.append(c); i++; }
        }
        return o.toString();
    }

    /**
     * 遍历目标窗口的可见节点：识别密码、验证码等敏感输入；可选生成坐标为截图像素的紧凑文本。
     * 输入框的已输入内容永不输出。
     */
    static Scan scan(AccessibilityNodeInfo root, Rect win, int imgW, int imgH, boolean dump, CharSequence title) {
        Scan sc = new Scan();
        if (sensitiveText(title == null ? null : title.toString())) { sc.sensitive = true; sc.reason = "title"; return sc; }
        if (root == null || win.width() <= 0 || win.height() <= 0) { sc.truncated = true; return sc; }
        long end = SystemClock.elapsedRealtime() + SCAN_BUDGET_MS;
        boolean[] state = new boolean[2]; // 0: 有输入框 1: 出现强敏感词
        if (dump) sc.dump.append("# ui_dump ").append(imgW).append('x').append(imgH)
                .append(" 坐标=截图像素 标记:c点击 s滚动 e输入框 k选中 x禁用\n");
        walk(root, 0, win, imgW, imgH, dump, sc, state, end);
        if (!sc.sensitive && state[0] && state[1]) { sc.sensitive = true; sc.reason = "auth_form"; }
        return sc;
    }

    private static void walk(AccessibilityNodeInfo n, int depth, Rect win, int iw, int ih, boolean dump,
                             Scan sc, boolean[] st, long end) {
        if (n == null || sc.sensitive || sc.timeout) return;
        if (SystemClock.elapsedRealtime() > end) { sc.timeout = true; sc.sensitive = true; sc.reason = "scan_timeout"; return; }
        if (sc.nodes >= MAX_SCAN_NODES || depth > 40) { sc.truncated = true; return; }
        if (!n.isVisibleToUser()) return;
        sc.nodes++;
        boolean editable = n.isEditable();
        if (n.isPassword() || passwordInput(n.getInputType())) { sc.sensitive = true; sc.reason = "password"; return; }
        CharSequence cls = n.getClassName();
        String clsName = cls == null ? "" : cls.toString();
        if (clsName.toLowerCase(Locale.ROOT).contains("password")) { sc.sensitive = true; sc.reason = "password"; return; }
        CharSequence text = n.getText();
        CharSequence desc = n.getContentDescription();
        CharSequence hint = n.getHintText();
        if (editable || clsName.endsWith("EditText")) {
            st[0] = true;
            if (sensitiveText(str(hint)) || sensitiveText(str(desc)) || sensitiveText(str(n.getPaneTitle()))
                    || (n.isShowingHintText() && sensitiveText(str(text)))) {
                sc.sensitive = true; sc.reason = "sensitive_input"; return;
            }
        } else {
            if (contains(str(text), STRONG_WORD) || contains(str(desc), STRONG_WORD)) st[1] = true;
        }
        if (dump && sc.lines < MAX_DUMP_LINES) {
            boolean click = n.isClickable(), scroll = n.isScrollable(), chk = n.isCheckable() && n.isChecked();
            String label = editable ? safeText(hint, 40) : safeText(text != null && text.length() > 0 ? text : desc, 80);
            if (!label.isEmpty() || click || scroll || editable) {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.intersect(win)) {
                    int l = (r.left - win.left) * iw / win.width(), t = (r.top - win.top) * ih / win.height();
                    int rr = (r.right - win.left) * iw / win.width(), b = (r.bottom - win.top) * ih / win.height();
                    if (rr > l && b > t) {
                        int dot = clsName.lastIndexOf('.');
                        sc.dump.append(dot >= 0 ? clsName.substring(dot + 1) : clsName)
                                .append(' ').append(l).append(',').append(t).append(',').append(rr).append(',').append(b);
                        StringBuilder f = new StringBuilder();
                        if (click) f.append('c');
                        if (scroll) f.append('s');
                        if (editable) f.append('e');
                        if (chk) f.append('k');
                        if (!n.isEnabled()) f.append('x');
                        if (f.length() > 0) sc.dump.append(' ').append(f);
                        if (!label.isEmpty()) sc.dump.append(editable ? " hint=\"" : " \"").append(label).append('"');
                        sc.dump.append('\n');
                        sc.lines++;
                    }
                }
            }
        } else if (dump) sc.truncated = true;
        int count = n.getChildCount();
        for (int i = 0; i < count && !sc.sensitive && !sc.timeout; i++) {
            walk(n.getChild(i), depth + 1, win, iw, ih, dump, sc, st, end);
        }
    }

    private static String str(CharSequence c) { return c == null ? null : c.toString(); }
}

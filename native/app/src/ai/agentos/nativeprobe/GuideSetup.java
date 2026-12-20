package ai.agentos.nativeprobe;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Manual setup dialog for P0-B observation/guidance sessions.
 * Queries launcher activities only, strictly excludes risky/system/finance/settings/self
 * packages, shows explicit 5-minute scope and cloud-sharing notice, and keeps system
 * accessibility and optional microphone authorization strictly manual.
 */
final class GuideSetup {
    static final int REQ_MIC_PERMISSION = 201;

    private static final int INK = 0xff152641;
    private static final int BLUE = 0xff2054c4;
    private static final int MUTE = 0xff526581;
    private static final int BG = 0xfff0f4fa;
    private static final int GREEN = 0xff087055;
    private static final int RED = 0xffa13e28;
    private static final int WARN_BG = 0xfffff5e5;
    private static final int WARN_STROKE = 0xfff0c478;
    private static final int WARN_INK = 0xff7a4400;
    private static final int ACTIVE_BG = 0xffeef4ff;
    private static final int ACTIVE_STROKE = 0xffb9cef7;

    private static final Pattern VALID_PACKAGE =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");
    private static final Pattern DENIED_LABEL_EN = Pattern.compile(
            "\\b(bank|banking|wallet|payment|payments|paypal|alipay|unionpay|finance|financial|"
                    + "stock|stocks|broker|brokerage|crypto|bitcoin|coinbase|binance|okx|"
                    + "authenticator|password|passwords|keychain|bitwarden|1password|keepass|"
                    + "lastpass|settings|installer|permission|permissions|security|device admin|"
                    + "anydesk|teamviewer|rustdesk|scrcpy|shizuku|magisk|termux|terminal|"
                    + "vpn|wireguard|openvpn|clash|v2ray)\\b"
    );

    private static final String[] DENIED_PACKAGE_PREFIXES = new String[]{
            "android",
            "com.android.",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.packageinstaller",
            "com.google.android.permissioncontroller",
            "com.google.android.apps.wallet",
            "com.google.android.apps.authenticator",
            "com.google.android.apps.subscriptions",
            "ai.agentos.",
            "com.hexadecinull.vineos",
            "moe.shizuku.",
            "rikka.",
            "com.topjohnwu.magisk",
            "me.weishu.",
            "io.github.vvb2060.",
            "org.lsposed.",
            "com.termux",
            "com.eg.android.alipaygphone",
            "com.unionpay",
            "com.chinamworld.",
            "com.icbc",
            "cmb.pb",
            "com.bankcomm.",
            "com.ecitic.",
            "com.cib.",
            "com.pingan.",
            "cn.com.spdb.",
            "com.spdbccc.",
            "com.cebbank.",
            "com.hxb.",
            "com.yitong.mbank.",
            "cn.com.cmbc.",
            "com.cgbchina.",
            "com.paypal.",
            "com.venmo",
            "com.squareup.cash",
            "com.coinbase.",
            "com.binance.",
            "com.okinc.",
            "com.hexin.",
            "com.eastmoney.",
            "com.xueqiu.",
            "com.futunn.",
            "com.itiger.",
            "com.tencent.qqpimsecure",
            "com.qihoo360.mobilesafe",
            "com.lbe.security"
    };

    private static final Set<String> DENIED_SEGMENTS = new HashSet<>(Arrays.asList(
            "bank", "banking", "ebank", "ebanking", "mbank", "mobilebank", "netbank",
            "mybank", "webank", "fintech", "finance", "financial", "wallet", "alipay",
            "unionpay", "wechatpay", "tenpay", "jdpay", "paypal", "gpay", "spay", "kpay",
            "yunshanfu", "invest", "investment", "broker", "stock", "stocks", "fund",
            "loan", "credit", "insure", "insurance", "tax", "crypto", "bitcoin", "btc",
            "eth", "binance", "coinbase", "okx", "okex", "bybit", "metamask",
            "trustwallet", "futu", "xueqiu", "eastmoney", "tonghuashun", "pingan",
            "cmbchina", "icbc", "ccb", "boc", "hsbc", "citibank", "jpmorgan", "chase",
            "fidelity", "schwab", "robinhood",
            "auth", "authenticator", "totp", "otp", "mfa", "passkey", "keychain",
            "keyring", "password", "passwords", "bitwarden", "1password", "keepass",
            "lastpass", "enpass", "dashlane",
            "settings", "setting", "installer", "packageinstaller", "permission",
            "permissions", "permissioncontroller", "security", "mobilesafe", "antivirus",
            "deviceadmin", "mdm", "anydesk", "teamviewer", "rustdesk", "scrcpy", "vnc",
            "rdp", "shizuku", "magisk", "supersu", "superuser", "xposed", "lsposed",
            "edxposed", "termux", "terminal", "shell", "adb", "agentos", "vineos",
            "wayondroid", "vpn", "clash", "v2ray", "shadowsocks", "wireguard", "openvpn",
            "gov", "police", "irs"
    ));

    private static final String[] DENIED_LABEL_ZH = new String[]{
            "银行", "网银", "支付", "钱包", "金融", "理财", "证券", "基金", "股票",
            "贷款", "借贷", "信用卡", "保险", "税务", "个税", "医保", "社保", "政务",
            "数字人民币", "花呗", "借呗", "白条", "云闪付", "同花顺", "东方财富",
            "雪球", "富途", "老虎证券", "交易所", "加密货币", "比特币", "验证器",
            "动态口令", "密码管理器", "密码箱", "密钥", "系统设置", "设置", "安全中心",
            "权限管理", "应用安装", "安装器", "远程控制", "终端", "面具", "无障碍",
            "输入法"
    };

    private static final Set<String> DENIED_REQUESTED_PERMISSIONS = new HashSet<>(Arrays.asList(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.INSTALL_PACKAGES",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.DELETE_PACKAGES",
            "android.permission.BIND_DEVICE_ADMIN",
            "android.permission.BIND_ACCESSIBILITY_SERVICE"
    ));

    private static final Set<String> DENIED_SERVICE_PERMISSIONS = new HashSet<>(Arrays.asList(
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "android.permission.BIND_DEVICE_ADMIN",
            "android.permission.BIND_INPUT_METHOD",
            "android.permission.BIND_VPN_SERVICE"
    ));

    private static ActiveSetup activeSetup;

    private GuideSetup() {
    }

    static boolean isGuideActive() {
        GuideService service = GuideService.current();
        return service != null && service.active();
    }

    static boolean isAccessibilityServiceEnabled(Context context) {
        if (context == null) {
            return false;
        }
        AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
        if (manager == null) {
            return false;
        }
        String pkg = context.getPackageName();
        String cls = GuideService.class.getName();
        List<AccessibilityServiceInfo> enabled =
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
        if (enabled == null) {
            return false;
        }
        for (AccessibilityServiceInfo info : enabled) {
            if (info == null || info.getResolveInfo() == null || info.getResolveInfo().serviceInfo == null) {
                continue;
            }
            ServiceInfo svc = info.getResolveInfo().serviceInfo;
            if (pkg.equals(svc.packageName) && cls.equals(svc.name)) {
                return true;
            }
        }
        return false;
    }

    static boolean isTargetCurrentlyAllowed(Context context, String packageName) {
        if (context == null || packageName == null || packageName.isEmpty()) {
            return false;
        }
        if (packageName.equals(context.getPackageName())) {
            return false;
        }
        try {
            PackageManager pm = context.getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(packageName);
            List<ResolveInfo> resolved =
                    pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0));
            if (resolved == null || resolved.isEmpty()) {
                return false;
            }
            PackageInfo pkgInfo = pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(
                            PackageManager.GET_PERMISSIONS | PackageManager.GET_SERVICES
                    )
            );
            ApplicationInfo appInfo = pkgInfo.applicationInfo;
            if (appInfo == null) {
                return false;
            }
            CharSequence rawLabel = appInfo.loadLabel(pm);
            String label = rawLabel == null ? "" : rawLabel.toString();
            String[] servicePerms = extractServicePermissions(pkgInfo.services);
            return isAllowedTarget(
                    context.getPackageName(),
                    appInfo.flags,
                    appInfo.category,
                    packageName,
                    label,
                    pkgInfo.requestedPermissions,
                    servicePerms
            );
        } catch (Exception ignored) {
            return false;
        }
    }

    static boolean isAllowedTarget(
            String myPackage,
            int appFlags,
            int appCategory,
            String packageName,
            String label,
            String[] requestedPermissions,
            String[] servicePermissions
    ) {
        if (packageName == null || packageName.isEmpty() || packageName.equals(myPackage)) {
            return false;
        }
        if (!VALID_PACKAGE.matcher(packageName).matches()) {
            return false;
        }
        int systemMask = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
        if ((appFlags & systemMask) != 0) {
            return false;
        }
        if (appCategory == ApplicationInfo.CATEGORY_ACCESSIBILITY) {
            return false;
        }
        if (requestedPermissions != null) {
            for (String perm : requestedPermissions) {
                if (perm != null && DENIED_REQUESTED_PERMISSIONS.contains(perm)) {
                    return false;
                }
            }
        }
        if (servicePermissions != null) {
            for (String perm : servicePermissions) {
                if (perm != null && DENIED_SERVICE_PERMISSIONS.contains(perm)) {
                    return false;
                }
            }
        }

        String lowerPkg = packageName.toLowerCase(Locale.ROOT);
        for (String prefix : DENIED_PACKAGE_PREFIXES) {
            if (lowerPkg.equals(prefix) || lowerPkg.startsWith(prefix)) {
                return false;
            }
        }
        String[] segments = lowerPkg.split("[._-]");
        for (String seg : segments) {
            if (seg.isEmpty()) {
                continue;
            }
            if (DENIED_SEGMENTS.contains(seg)) {
                return false;
            }
            if (seg.equals("pay") || (seg.endsWith("pay") && seg.length() <= 16)
                    || seg.contains("bank") || seg.contains("wallet") || seg.contains("finance")
                    || seg.contains("fintech") || seg.contains("crypto") || seg.contains("alipay")
                    || seg.contains("unionpay") || seg.contains("paypal")
                    || seg.contains("authenticator") || seg.contains("bitwarden")
                    || seg.contains("keepass") || seg.contains("1password")
                    || seg.contains("lastpass") || seg.contains("shizuku")
                    || seg.contains("magisk")) {
                return false;
            }
        }

        if (label != null && !label.trim().isEmpty()) {
            String lowerLabel = label.toLowerCase(Locale.ROOT);
            for (String token : DENIED_LABEL_ZH) {
                if (lowerLabel.contains(token)) {
                    return false;
                }
            }
            if (DENIED_LABEL_EN.matcher(lowerLabel).find()) {
                return false;
            }
        }
        return true;
    }

    static void show(MainActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (activeSetup != null) {
            MainActivity existingActivity = activeSetup.activityRef.get();
            if (existingActivity == activity && activeSetup.dialog.isShowing()) {
                activeSetup.refresh();
                return;
            }
            dismissActiveQuietly();
        }
        ActiveSetup setup = new ActiveSetup(activity);
        activeSetup = setup;
        setup.show();
    }

    static void refreshIfShowing() {
        if (activeSetup != null) {
            activeSetup.refresh();
        }
    }

    static void onMicPermissionResult(MainActivity activity, boolean granted) {
        if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
            Toast.makeText(
                    activity,
                    granted ? R.string.guide_toast_mic_granted : R.string.guide_toast_mic_denied,
                    Toast.LENGTH_SHORT
            ).show();
        }
        refreshIfShowing();
    }

    private static void dismissActiveQuietly() {
        ActiveSetup current = activeSetup;
        activeSetup = null;
        if (current != null && current.dialog != null && current.dialog.isShowing()) {
            try {
                current.dialog.dismiss();
            } catch (Exception ignored) {
            }
        }
    }

    private static String[] extractServicePermissions(ServiceInfo[] services) {
        if (services == null || services.length == 0) {
            return null;
        }
        List<String> perms = new ArrayList<>(services.length);
        for (ServiceInfo svc : services) {
            if (svc != null && svc.permission != null && !svc.permission.isEmpty()) {
                perms.add(svc.permission);
            }
        }
        return perms.toArray(new String[0]);
    }

    private static List<AppCandidate> loadAllowedApps(Context context) {
        List<AppCandidate> results = new ArrayList<>();
        PackageManager pm = context.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved =
                pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0));
        if (resolved == null) {
            return results;
        }
        String myPackage = context.getPackageName();
        Set<String> seen = new HashSet<>();
        for (ResolveInfo info : resolved) {
            if (info == null || info.activityInfo == null || info.activityInfo.packageName == null) {
                continue;
            }
            String pkg = info.activityInfo.packageName;
            if (!seen.add(pkg)) {
                continue;
            }
            try {
                PackageInfo pkgInfo = pm.getPackageInfo(
                        pkg,
                        PackageManager.PackageInfoFlags.of(
                                PackageManager.GET_PERMISSIONS | PackageManager.GET_SERVICES
                        )
                );
                ApplicationInfo appInfo = pkgInfo.applicationInfo;
                if (appInfo == null) {
                    continue;
                }
                CharSequence rawLabel = appInfo.loadLabel(pm);
                String label = rawLabel == null ? "" : rawLabel.toString().trim();
                String displayLabel = label.isEmpty() ? pkg : label;
                String[] servicePerms = extractServicePermissions(pkgInfo.services);
                if (!isAllowedTarget(
                        myPackage,
                        appInfo.flags,
                        appInfo.category,
                        pkg,
                        displayLabel,
                        pkgInfo.requestedPermissions,
                        servicePerms
                )) {
                    continue;
                }
                Drawable icon = null;
                try {
                    icon = appInfo.loadIcon(pm);
                } catch (Exception ignored) {
                }
                results.add(new AppCandidate(pkg, displayLabel, icon));
            } catch (Exception ignored) {
                // Unknown package metadata is rejected (fail-closed).
            }
        }
        Collator collator = Collator.getInstance(Locale.CHINA);
        results.sort((a, b) -> {
            int byLabel = collator.compare(a.label, b.label);
            return byLabel != 0 ? byLabel : a.packageName.compareTo(b.packageName);
        });
        return results;
    }

    private static final class AppCandidate {
        final String packageName;
        final String label;
        final Drawable icon;

        AppCandidate(String packageName, String label, Drawable icon) {
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
        }
    }

    private static final class ActiveSetup {
        final WeakReference<MainActivity> activityRef;
        AlertDialog dialog;
        AlertDialog pickerDialog;

        LinearLayout activeBanner;
        TextView targetText;
        TextView targetPkgText;
        Button pickBtn;
        RadioGroup modeGroup;
        RadioButton observeRadio;
        RadioButton guideRadio;
        TextView a11yStatus;
        Button a11yBtn;
        TextView micObserveNote;
        TextView micStatus;
        Button micBtn;
        CheckBox confirmCheck;
        TextView errorText;
        Button startBtn;
        Button cancelBtn;

        String selectedPackage;
        String selectedLabel;
        boolean starting;

        ActiveSetup(MainActivity activity) {
            this.activityRef = new WeakReference<>(activity);
        }

        private int dp(Context ctx, int n) {
            return Math.round(n * ctx.getResources().getDisplayMetrics().density);
        }

        private GradientDrawable shape(Context ctx, int fill, int radiusDp, int strokeColor, int strokeDp) {
            GradientDrawable d = new GradientDrawable();
            d.setColor(fill);
            d.setCornerRadius(dp(ctx, radiusDp));
            if (strokeDp > 0) {
                d.setStroke(dp(ctx, strokeDp), strokeColor);
            }
            return d;
        }

        private LinearLayout card(Context ctx, LinearLayout parent, int fill, int strokeColor, int strokeDp) {
            LinearLayout v = new LinearLayout(ctx);
            v.setOrientation(LinearLayout.VERTICAL);
            v.setPadding(dp(ctx, 13), dp(ctx, 11), dp(ctx, 13), dp(ctx, 11));
            v.setBackground(shape(ctx, fill, 14, strokeColor, strokeDp));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = dp(ctx, 10);
            parent.addView(v, p);
            return v;
        }

        private TextView text(Context ctx, LinearLayout parent, String s, int sp, int color, boolean bold) {
            TextView tv = new TextView(ctx);
            tv.setText(s);
            tv.setTextSize(sp);
            tv.setTextColor(color);
            if (bold) {
                tv.setTypeface(Typeface.DEFAULT_BOLD);
            }
            tv.setLineSpacing(dp(ctx, 2), 1f);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = dp(ctx, 3);
            parent.addView(tv, p);
            return tv;
        }

        private Button button(Context ctx, String title, boolean primary) {
            Button b = new Button(ctx);
            b.setAllCaps(false);
            b.setText(title);
            b.setTextSize(14);
            b.setElevation(0);
            b.setTextColor(primary ? Color.WHITE : BLUE);
            b.setBackground(shape(ctx, primary ? BLUE : 0xffedf3ff, 11, 0, 0));
            b.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));
            return b;
        }

        private void applySecure(AlertDialog d) {
            Window w = d.getWindow();
            if (w != null) {
                w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        }

        void show() {
            MainActivity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                activeSetup = null;
                return;
            }

            ScrollView scroll = new ScrollView(activity);
            scroll.setBackgroundColor(BG);
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 16));
            scroll.addView(root, new ScrollView.LayoutParams(-1, -2));

            text(activity, root, activity.getString(R.string.guide_setup_title), 20, INK, true);
            text(activity, root, activity.getString(R.string.guide_setup_subtitle), 12, MUTE, false);

            activeBanner = card(activity, root, ACTIVE_BG, ACTIVE_STROKE, 1);
            text(activity, activeBanner, activity.getString(R.string.guide_setup_active_title), 14, BLUE, true);
            text(activity, activeBanner, activity.getString(R.string.guide_setup_active_hint), 12, MUTE, false);
            Button stopActiveBtn = button(activity, activity.getString(R.string.guide_card_stop_btn), false);
            stopActiveBtn.setTextColor(RED);
            stopActiveBtn.setBackground(shape(activity, 0xffffece8, 10, 0, 0));
            LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(-1, dp(activity, 42));
            stopLp.topMargin = dp(activity, 8);
            activeBanner.addView(stopActiveBtn, stopLp);
            stopActiveBtn.setOnClickListener(v -> {
                GuideService svc = GuideService.current();
                if (svc != null && svc.active()) {
                    svc.stopSession("user_stopped");
                    Toast.makeText(activity, R.string.guide_toast_stopped, Toast.LENGTH_SHORT).show();
                }
                refresh();
            });

            LinearLayout targetCard = card(activity, root, Color.WHITE, 0, 0);
            text(activity, targetCard, activity.getString(R.string.guide_setup_target_heading), 15, INK, true);
            targetText = text(activity, targetCard, activity.getString(R.string.guide_setup_target_none), 14, MUTE, true);
            targetPkgText = text(activity, targetCard, "", 12, MUTE, false);
            targetPkgText.setVisibility(View.GONE);
            text(activity, targetCard, activity.getString(R.string.guide_setup_target_rule), 12, MUTE, false);
            pickBtn = button(activity, activity.getString(R.string.guide_setup_pick_btn), false);
            LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(-1, dp(activity, 42));
            pickLp.topMargin = dp(activity, 8);
            targetCard.addView(pickBtn, pickLp);
            pickBtn.setOnClickListener(v -> openAppPicker());

            LinearLayout modeCard = card(activity, root, Color.WHITE, 0, 0);
            text(activity, modeCard, activity.getString(R.string.guide_setup_mode_heading), 15, INK, true);
            modeGroup = new RadioGroup(activity);
            modeGroup.setOrientation(RadioGroup.VERTICAL);
            observeRadio = new RadioButton(activity);
            observeRadio.setId(View.generateViewId());
            observeRadio.setText(activity.getString(R.string.guide_setup_mode_observe));
            observeRadio.setTextColor(INK);
            observeRadio.setTextSize(14);
            modeGroup.addView(observeRadio);
            text(activity, modeCard, activity.getString(R.string.guide_setup_mode_observe_desc), 12, MUTE, false);
            guideRadio = new RadioButton(activity);
            guideRadio.setId(View.generateViewId());
            guideRadio.setText(activity.getString(R.string.guide_setup_mode_guide));
            guideRadio.setTextColor(INK);
            guideRadio.setTextSize(14);
            LinearLayout.LayoutParams guideRadioLp = new LinearLayout.LayoutParams(-1, -2);
            guideRadioLp.topMargin = dp(activity, 8);
            modeGroup.addView(guideRadio, guideRadioLp);
            modeCard.addView(modeGroup);
            text(activity, modeCard, activity.getString(R.string.guide_setup_mode_guide_desc), 12, MUTE, false);
            // Default to least-privilege observation mode.
            modeGroup.check(observeRadio.getId());
            modeGroup.setOnCheckedChangeListener((group, checkedId) -> refresh());

            LinearLayout permCard = card(activity, root, Color.WHITE, 0, 0);
            text(activity, permCard, activity.getString(R.string.guide_setup_perm_heading), 15, INK, true);
            a11yStatus = text(activity, permCard, "", 13, MUTE, true);
            a11yBtn = button(activity, activity.getString(R.string.guide_setup_a11y_btn), false);
            LinearLayout.LayoutParams a11yLp = new LinearLayout.LayoutParams(-1, dp(activity, 40));
            a11yLp.topMargin = dp(activity, 6);
            permCard.addView(a11yBtn, a11yLp);
            a11yBtn.setOnClickListener(v -> openAccessibilitySettings());

            micObserveNote = text(activity, permCard, "仅观察模式不启用麦克风", 12, MUTE, false);
            LinearLayout.LayoutParams micNoteLp = (LinearLayout.LayoutParams) micObserveNote.getLayoutParams();
            micNoteLp.topMargin = dp(activity, 10);
            micStatus = text(activity, permCard, "", 13, MUTE, true);
            LinearLayout.LayoutParams micStatusLp = (LinearLayout.LayoutParams) micStatus.getLayoutParams();
            micStatusLp.topMargin = dp(activity, 10);
            micBtn = button(activity, activity.getString(R.string.guide_setup_mic_btn), false);
            LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(-1, dp(activity, 40));
            micLp.topMargin = dp(activity, 6);
            permCard.addView(micBtn, micLp);
            micBtn.setOnClickListener(v -> requestMicPermission());

            LinearLayout warnCard = card(activity, root, WARN_BG, WARN_STROKE, 1);
            text(activity, warnCard, activity.getString(R.string.guide_setup_warning_title), 14, WARN_INK, true);
            text(activity, warnCard, activity.getString(R.string.guide_setup_warning_body), 12, WARN_INK, false);

            confirmCheck = new CheckBox(activity);
            confirmCheck.setText(activity.getString(R.string.guide_setup_confirm_check));
            confirmCheck.setTextSize(13);
            confirmCheck.setTextColor(INK);
            confirmCheck.setChecked(false);
            LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(-1, -2);
            checkLp.topMargin = dp(activity, 10);
            root.addView(confirmCheck, checkLp);
            confirmCheck.setOnCheckedChangeListener((buttonView, isChecked) -> {
                clearError();
                refresh();
            });

            errorText = text(activity, root, "", 12, RED, true);
            errorText.setVisibility(View.GONE);

            LinearLayout footer = new LinearLayout(activity);
            footer.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(-1, -2);
            footerLp.topMargin = dp(activity, 12);
            root.addView(footer, footerLp);

            cancelBtn = button(activity, activity.getString(R.string.guide_setup_cancel_btn), false);
            LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, dp(activity, 46), 1f);
            cancelLp.rightMargin = dp(activity, 6);
            footer.addView(cancelBtn, cancelLp);

            startBtn = button(activity, activity.getString(R.string.guide_setup_start_btn), true);
            LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(0, dp(activity, 46), 1.4f);
            startLp.leftMargin = dp(activity, 6);
            footer.addView(startBtn, startLp);

            cancelBtn.setOnClickListener(v -> {
                if (starting) {
                    activity.cancelPendingGuideStart();
                    starting = false;
                }
                if (dialog != null) {
                    dialog.dismiss();
                }
            });
            startBtn.setOnClickListener(v -> attemptStart());

            dialog = new AlertDialog.Builder(activity)
                    .setView(scroll)
                    .setCancelable(true)
                    .create();
            dialog.setOnDismissListener(d -> {
                if (pickerDialog != null && pickerDialog.isShowing()) {
                    try {
                        pickerDialog.dismiss();
                    } catch (Exception ignored) {
                    }
                }
                pickerDialog = null;
                if (starting) {
                    MainActivity act = activityRef.get();
                    if (act != null) {
                        act.cancelPendingGuideStart();
                    }
                    starting = false;
                }
                if (activeSetup == this) {
                    activeSetup = null;
                }
            });
            dialog.show();
            applySecure(dialog);
            refresh();
        }

        private void openAccessibilitySettings() {
            MainActivity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            try {
                activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(activity, R.string.guide_setup_a11y_unavailable, Toast.LENGTH_LONG).show();
            }
        }

        private void requestMicPermission() {
            MainActivity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            if (modeGroup.getCheckedRadioButtonId() != guideRadio.getId()) {
                refresh();
                return;
            }
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                refresh();
                return;
            }
            activity.requestPermissions(
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    REQ_MIC_PERMISSION
            );
        }

        private void openAppPicker() {
            MainActivity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed() || starting) {
                return;
            }
            LinearLayout container = new LinearLayout(activity);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));

            EditText search = new EditText(activity);
            search.setHint(activity.getString(R.string.guide_setup_picker_search));
            search.setSingleLine(true);
            search.setSaveEnabled(false);
            search.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            container.addView(search, new LinearLayout.LayoutParams(-1, -2));

            TextView state = text(
                    activity,
                    container,
                    activity.getString(R.string.guide_setup_picker_loading),
                    13,
                    MUTE,
                    false
            );
            state.setPadding(dp(activity, 2), dp(activity, 10), dp(activity, 2), dp(activity, 6));

            ScrollView listScroll = new ScrollView(activity);
            LinearLayout list = new LinearLayout(activity);
            list.setOrientation(LinearLayout.VERTICAL);
            listScroll.addView(list, new ScrollView.LayoutParams(-1, -2));
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, dp(activity, 340));
            scrollLp.topMargin = dp(activity, 6);
            container.addView(listScroll, scrollLp);

            AlertDialog picker = new AlertDialog.Builder(activity)
                    .setTitle(activity.getString(R.string.guide_setup_picker_title))
                    .setView(container)
                    .setNegativeButton(activity.getString(R.string.guide_setup_cancel_btn), null)
                    .create();
            pickerDialog = picker;
            picker.setOnDismissListener(d -> {
                if (pickerDialog == picker) {
                    pickerDialog = null;
                }
            });
            picker.show();
            applySecure(picker);

            final List<AppCandidate> loaded = new ArrayList<>();
            final Runnable render = () -> {
                list.removeAllViews();
                if (loaded.isEmpty()) {
                    state.setText(activity.getString(R.string.guide_setup_picker_empty));
                    state.setVisibility(View.VISIBLE);
                    return;
                }
                String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
                int matches = 0;
                for (AppCandidate candidate : loaded) {
                    if (!query.isEmpty()
                            && !candidate.label.toLowerCase(Locale.ROOT).contains(query)
                            && !candidate.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                        continue;
                    }
                    matches++;
                    LinearLayout row = new LinearLayout(activity);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(activity, 8), dp(activity, 9), dp(activity, 8), dp(activity, 9));
                    boolean current = candidate.packageName.equals(selectedPackage);
                    row.setBackground(shape(activity, current ? ACTIVE_BG : Color.TRANSPARENT, 10, 0, 0));

                    ImageView iconView = new ImageView(activity);
                    if (candidate.icon != null) {
                        iconView.setImageDrawable(candidate.icon);
                    }
                    LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(activity, 34), dp(activity, 34));
                    iconLp.rightMargin = dp(activity, 10);
                    row.addView(iconView, iconLp);

                    LinearLayout info = new LinearLayout(activity);
                    info.setOrientation(LinearLayout.VERTICAL);
                    TextView nameTv = new TextView(activity);
                    nameTv.setText(candidate.label);
                    nameTv.setTextSize(14);
                    nameTv.setTextColor(INK);
                    nameTv.setTypeface(Typeface.DEFAULT_BOLD);
                    info.addView(nameTv, new LinearLayout.LayoutParams(-1, -2));

                    TextView pkgTv = new TextView(activity);
                    pkgTv.setText(candidate.packageName);
                    pkgTv.setTextSize(11);
                    pkgTv.setTextColor(MUTE);
                    info.addView(pkgTv, new LinearLayout.LayoutParams(-1, -2));
                    row.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

                    row.setOnClickListener(v -> {
                        selectedPackage = candidate.packageName;
                        selectedLabel = candidate.label;
                        confirmCheck.setChecked(false);
                        clearError();
                        picker.dismiss();
                        refresh();
                    });
                    list.addView(row, new LinearLayout.LayoutParams(-1, -2));
                }
                if (matches == 0) {
                    state.setText(activity.getString(R.string.guide_setup_picker_no_match));
                    state.setVisibility(View.VISIBLE);
                } else {
                    state.setVisibility(View.GONE);
                }
            };

            search.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (picker.isShowing()) {
                        render.run();
                    }
                }
            });

            Context appCtx = activity.getApplicationContext();
            Thread loader = new Thread(() -> {
                List<AppCandidate> apps = loadAllowedApps(appCtx);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed() || !picker.isShowing()) {
                        return;
                    }
                    loaded.clear();
                    loaded.addAll(apps);
                    render.run();
                });
            }, "guide-app-loader");
            loader.setDaemon(true);
            loader.start();
        }

        private void showError(String msg) {
            errorText.setText(msg);
            errorText.setVisibility(View.VISIBLE);
        }

        private void clearError() {
            errorText.setText("");
            errorText.setVisibility(View.GONE);
        }

        private void attemptStart() {
            MainActivity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed() || starting) {
                return;
            }
            clearError();
            GuideService svc = GuideService.current();
            if (svc == null) {
                showError(activity.getString(R.string.guide_err_a11y_required));
                refresh();
                return;
            }
            if (svc.active()) {
                showError(activity.getString(R.string.guide_err_already_active));
                refresh();
                return;
            }
            if (selectedPackage == null || !isTargetCurrentlyAllowed(activity, selectedPackage)) {
                selectedPackage = null;
                selectedLabel = null;
                showError(activity.getString(R.string.guide_err_target_invalid));
                refresh();
                return;
            }
            if (!confirmCheck.isChecked()) {
                showError(activity.getString(R.string.guide_err_confirm_required));
                refresh();
                return;
            }

            boolean guideMode = modeGroup.getCheckedRadioButtonId() == guideRadio.getId();
            starting = true;
            refresh();

            activity.requestStartGuide(selectedPackage, guideMode, (started, errMessage) -> {
                starting = false;
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (started) {
                    Toast.makeText(activity, R.string.guide_toast_started, Toast.LENGTH_SHORT).show();
                    if (dialog != null && dialog.isShowing()) {
                        dialog.dismiss();
                    }
                    return;
                }
                if (dialog != null && dialog.isShowing()) {
                    if (errMessage != null && !errMessage.isEmpty()) {
                        showError(errMessage);
                    }
                    refresh();
                }
            });
        }

        void refresh() {
            MainActivity activity = activityRef.get();
            if (activity == null || activity.isFinishing() || activity.isDestroyed() || dialog == null) {
                return;
            }
            GuideService svc = GuideService.current();
            boolean serviceConnected = svc != null;
            boolean serviceEnabled = isAccessibilityServiceEnabled(activity);
            boolean guideActive = svc != null && svc.active();
            boolean micGranted = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;

            activeBanner.setVisibility(guideActive ? View.VISIBLE : View.GONE);

            if (selectedPackage != null) {
                targetText.setText(selectedLabel);
                targetText.setTextColor(INK);
                targetPkgText.setText(selectedPackage);
                targetPkgText.setVisibility(View.VISIBLE);
                pickBtn.setText(activity.getString(R.string.guide_setup_change_btn));
            } else {
                targetText.setText(activity.getString(R.string.guide_setup_target_none));
                targetText.setTextColor(MUTE);
                targetPkgText.setText("");
                targetPkgText.setVisibility(View.GONE);
                pickBtn.setText(activity.getString(R.string.guide_setup_pick_btn));
            }

            if (serviceConnected) {
                a11yStatus.setText(activity.getString(R.string.guide_setup_a11y_connected));
                a11yStatus.setTextColor(GREEN);
            } else if (serviceEnabled) {
                a11yStatus.setText(activity.getString(R.string.guide_setup_a11y_enabled_waiting));
                a11yStatus.setTextColor(BLUE);
            } else {
                a11yStatus.setText(activity.getString(R.string.guide_setup_a11y_disabled));
                a11yStatus.setTextColor(RED);
            }

            boolean guideMode = modeGroup.getCheckedRadioButtonId() == guideRadio.getId();
            if (!guideMode) {
                micObserveNote.setVisibility(View.VISIBLE);
                micStatus.setVisibility(View.GONE);
                micBtn.setVisibility(View.GONE);
            } else {
                micObserveNote.setVisibility(View.GONE);
                micStatus.setVisibility(View.VISIBLE);
                if (micGranted) {
                    micStatus.setText(activity.getString(R.string.guide_setup_mic_granted));
                    micStatus.setTextColor(GREEN);
                    micBtn.setVisibility(View.GONE);
                } else {
                    micStatus.setText(activity.getString(R.string.guide_setup_mic_denied));
                    micStatus.setTextColor(MUTE);
                    micBtn.setVisibility(View.VISIBLE);
                    micBtn.setEnabled(!starting);
                }
            }

            boolean formEditable = !starting && !guideActive;
            pickBtn.setEnabled(formEditable);
            observeRadio.setEnabled(formEditable);
            guideRadio.setEnabled(formEditable);
            confirmCheck.setEnabled(formEditable);
            a11yBtn.setEnabled(!starting);

            boolean canStart = formEditable
                    && serviceConnected
                    && selectedPackage != null
                    && confirmCheck.isChecked();
            startBtn.setEnabled(canStart);
            startBtn.setAlpha(canStart ? 1f : 0.5f);
            startBtn.setText(activity.getString(
                    starting ? R.string.guide_setup_starting_btn : R.string.guide_setup_start_btn
            ));
            cancelBtn.setText(activity.getString(
                    guideActive ? R.string.guide_setup_close_btn : R.string.guide_setup_cancel_btn
            ));
        }
    }
}

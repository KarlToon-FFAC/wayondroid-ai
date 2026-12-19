package ai.agentos.console;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Date;

/**
 * Unified in-app Settings page inside AgentOS.
 * Consolidates conversation mode, voice & speech broadcast, interface language,
 * floating ball interaction, and required Android service/permission shortcuts.
 */
public final class SettingsActivity extends Activity {
    private static final int BACKGROUND = 0xfff7f9fe;
    private static final int PAPER = 0xffffffff;
    private static final int AZURE = 0xff1852c7;
    private static final int INK = 0xff101e38;
    private static final int MUTED = 0xff536783;
    private static final int TINT = 0xffeaf1ff;
    private static final int BORDER = 0xffdce6f5;
    private static final int DIVIDER = 0xffecf1f9;
    private static final int OK_BG = 0xffe7f6ec;
    private static final int OK_INK = 0xff176b3a;
    private static final int WARN_BG = 0xfffff2e5;
    private static final int WARN_INK = 0xff9a4b00;

    private static volatile boolean foreground;

    private AgentOsConfig.Snapshot config = AgentOsConfig.Snapshot.defaults();
    private ScrollView scroller;

    static boolean isForeground() {
        return foreground;
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.setStatusBarColor(BACKGROUND);
        window.setNavigationBarColor(BACKGROUND);
        window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        config = AgentOsConfig.load(this);
        buildUi(0);
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        int scrollY = scroller == null ? 0 : scroller.getScrollY();
        config = AgentOsConfig.load(this);
        buildUi(scrollY);
    }

    @Override protected void onPause() {
        foreground = false;
        super.onPause();
    }

    private void buildUi(int restoreScrollY) {
        LinearLayout root = column();
        root.setBackgroundColor(BACKGROUND);

        // Header bar
        LinearLayout header = row();
        header.setBackgroundColor(PAPER);
        header.setElevation(dp(2));
        header.setPadding(dp(10), dp(8), dp(14), dp(8));

        Button back = pillButton("←", Color.TRANSPARENT, INK);
        back.setTextSize(20);
        back.setMinWidth(0);
        back.setPadding(0, 0, 0, 0);
        back.setContentDescription(local("返回", "Back"));
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(dp(44), dp(44));
        backParams.rightMargin = dp(6);
        header.addView(back, backParams);

        TextView title = label(local("AgentOS 设置", "AgentOS Settings"), 20, INK, true);
        title.setLetterSpacing(-0.02f);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Scrollable content
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroller = scroll;

        LinearLayout content = column();
        content.setPadding(dp(14), dp(14), dp(14), dp(28));

        // Section 1: Conversation Mode
        addSectionHeader(content, local("对话模式", "Conversation Mode"), 0);
        LinearLayout modeCard = card();
        addRadioOption(
                modeCard,
                local("自由对话（常开麦）", "Free Talk (always-on mic)"),
                local("进入默认语音会话后持续收音，适合免提连续对话。",
                        "Keeps the microphone open continuously for hands-free voice chat."),
                config.defaultConversationMode == AgentOsConfig.ConversationMode.FREE_TALK,
                () -> {
                    config = AgentOsConfig.setDefaultConversationMode(this, AgentOsConfig.ConversationMode.FREE_TALK);
                    refreshPreservingScroll();
                    toast(local("默认对话模式：自由对话", "Default mode: Free Talk"));
                }
        );
        addDivider(modeCard);
        addRadioOption(
                modeCard,
                local("按住说话（Push-to-Talk）", "Push-to-Talk"),
                local("进入默认语音会话后默认静音，按住悬浮球开麦，松开立即静音。",
                        "Starts muted; hold the floating ball to open the mic and release to mute."),
                config.defaultConversationMode == AgentOsConfig.ConversationMode.PUSH_TO_TALK,
                () -> {
                    config = AgentOsConfig.setDefaultConversationMode(this, AgentOsConfig.ConversationMode.PUSH_TO_TALK);
                    refreshPreservingScroll();
                    toast(local("默认对话模式：按住说话", "Default mode: Push-to-Talk"));
                }
        );
        addDivider(modeCard);
        TextView pttNote = label(
                local("开启云端语音后，长按悬浮球直接用 ChatGPT 对话。松开即关麦，保留会话接收回复，再次按住继续说。",
                        "With cloud voice on, hold the ball to talk to ChatGPT. Release to close the mic while keeping the session open for replies."),
                12, MUTED, false);
        pttNote.setPadding(dp(16), dp(10), dp(16), dp(12));
        modeCard.addView(pttNote, new LinearLayout.LayoutParams(-1, -2));
        content.addView(modeCard, new LinearLayout.LayoutParams(-1, -2));

        // Section 2: Voice & Speech
        addSectionHeader(content, local("语音与播报", "Voice & Speech"), 18);
        LinearLayout voiceCard = card();
        addSwitchRow(
                voiceCard,
                local("ChatGPT 云端实时语音", "ChatGPT cloud realtime voice"),
                local("开启后语音会话将麦克风音频发送到 ChatGPT；关闭时若正在实时语音会话将立即结束。",
                        "Sends microphone audio to ChatGPT during voice sessions. Disabling ends any active realtime session."),
                config.cloudRealtimeVoice,
                (button, checked) -> {
                    if (!checked && WakeWordService.enabled(this)) WakeWordService.configure(this,false);
                    config = AgentOsConfig.setCloudRealtimeVoice(this, checked);
                    toast(checked
                            ? local("已开启 ChatGPT 云端实时语音", "Cloud realtime voice enabled")
                            : local("已关闭 ChatGPT 云端实时语音", "Cloud realtime voice disabled"));
                    refreshPreservingScroll();
                }
        );
        if (config.cloudRealtimeVoice) {
            addCallSummary(voiceCard);
            addDivider(voiceCard);
            addSwitchRow(voiceCard, local("后台唤醒 · 你好多多", "Wake word · 你好多多"),
                    local("开启后持续在内嵌系统本地监听，占用麦克风并显示通知。听到「你好多多」才发起云端通话，通话结束后恢复本地监听。",
                            "Listens locally with a microphone notification. Saying 你好多多 starts a cloud call. Local listening resumes after the call."),
                    WakeWordService.enabled(this),(button, checked) -> {
                        if (checked && !wakePermissions()) {
                            requestPermissions(android.os.Build.VERSION.SDK_INT >= 33
                                    ? new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                                    : new String[]{Manifest.permission.RECORD_AUDIO}, 702);
                        } else {
                            if (!WakeWordService.configure(this,checked)) toast(local("未能更改唤醒设置", "Could not update wake word"));
                            refreshPreservingScroll();
                        }
                    });
        }
        addDivider(voiceCard);

        TextView speechTitle = label(local("语音播报模式", "Speech broadcast mode"), 13, AZURE, true);
        speechTitle.setPadding(dp(16), dp(12), dp(16), dp(4));
        voiceCard.addView(speechTitle, new LinearLayout.LayoutParams(-1, -2));

        addRadioOption(
                voiceCard,
                local("关闭播报", "Off"),
                local("不自动朗读回复或操作进度。", "Do not automatically speak replies or actions."),
                config.speechMode == AgentOsConfig.SPEECH_OFF,
                () -> selectSpeechMode(AgentOsConfig.SPEECH_OFF, local("已关闭播报", "Broadcast: Off"))
        );
        addDivider(voiceCard);
        addRadioOption(
                voiceCard,
                local("只朗读回复", "Replies only"),
                local("任务完成时朗读最终回复（实时语音模式下同步开启云端回复播放）。",
                        "Speaks final replies when tasks finish (and enables cloud audio playback in realtime mode)."),
                config.speechMode == AgentOsConfig.SPEECH_REPLIES,
                () -> selectSpeechMode(AgentOsConfig.SPEECH_REPLIES, local("播报模式：只朗读回复", "Broadcast: Replies only"))
        );
        addDivider(voiceCard);
        addRadioOption(
                voiceCard,
                local("播报操作和回复", "Actions and replies"),
                local("执行过程中朗读进度与关键操作，并在结束时朗读回复。",
                        "Speaks progress, key actions during execution, and final replies."),
                config.speechMode == AgentOsConfig.SPEECH_ACTIONS_AND_REPLIES,
                () -> selectSpeechMode(AgentOsConfig.SPEECH_ACTIONS_AND_REPLIES,
                        local("播报模式：播报操作和回复", "Broadcast: Actions and replies"))
        );
        addDivider(voiceCard);

        LinearLayout previewWrap = row();
        previewWrap.setPadding(dp(16), dp(10), dp(16), dp(12));
        TextView previewLabel = label(local("本地语音合成试听", "Local TTS voice check"), 13, MUTED, false);
        previewWrap.addView(previewLabel, new LinearLayout.LayoutParams(0, -2, 1));
        Button previewBtn = pillButton(local("试听合成声音", "Preview AI voice"), TINT, AZURE);
        previewBtn.setPadding(dp(14), 0, dp(14), 0);
        previewBtn.setOnClickListener(v -> SpeechGuide.preview(this));
        previewWrap.addView(previewBtn, new LinearLayout.LayoutParams(-2, dp(38)));
        voiceCard.addView(previewWrap, new LinearLayout.LayoutParams(-1, -2));
        content.addView(voiceCard, new LinearLayout.LayoutParams(-1, -2));

        addSectionHeader(content, local("操作审批", "Action approvals"), 18);
        LinearLayout approvals = card();
        boolean system = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
        boolean background = checkSelfPermission("android.permission.START_ACTIVITIES_FROM_BACKGROUND")
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission("android.permission.START_FOREGROUND_SERVICES_FROM_BACKGROUND")
                == PackageManager.PERMISSION_GRANTED;
        String scope = !system ? local("普通应用", "Regular app")
                : background ? local("内嵌系统特权应用 · 已允许后台启动", "Guest system app · Background launch granted")
                : local("内嵌系统应用 · 后台权限不完整", "Guest system app · Background access limited");
        TextView access = label(scope, 13, AZURE, true);
        access.setPadding(dp(16), dp(12), dp(16), dp(12));
        approvals.addView(access, new LinearLayout.LayoutParams(-1, -2));
        addDivider(approvals);
        addSwitchRow(approvals, local("允许一切", "Allow all"),
                local("自动批准 AgentOS 的操作请求，包括发送、删除等敏感操作。仅在信任当前任务时开启。Android 系统授权仍需手动确认。",
                        "Automatically approve AgentOS requests, including sending or deleting data. Use only for trusted tasks. Android system permissions stay manual."),
                ApprovalPrompt.allowAll(this), (button, checked) -> {
                    ApprovalPrompt.configure(this, checked);
                    toast(checked ? local("已开启自动审批", "Automatic approvals on")
                            : local("已恢复逐次审批", "Manual approvals restored"));
                });
        content.addView(approvals, new LinearLayout.LayoutParams(-1, -2));

        // Section 3: Interface & Interaction
        addSectionHeader(content, local("界面与交互", "Interface & Interaction"), 18);
        LinearLayout uiCard = card();

        TextView langTitle = label(local("AgentOS 界面语言", "AgentOS interface language"), 13, AZURE, true);
        langTitle.setPadding(dp(16), dp(12), dp(16), dp(6));
        uiCard.addView(langTitle, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout langRow = row();
        langRow.setPadding(dp(16), dp(2), dp(16), dp(12));
        Button zhBtn = segmentButton("简体中文", !config.englishUi);
        zhBtn.setOnClickListener(v -> {
            if (config.englishUi) {
                config = AgentOsConfig.setEnglishUi(this, false);
                refreshPreservingScroll();
                toast("已切换为简体中文");
            }
        });
        LinearLayout.LayoutParams zhParams = new LinearLayout.LayoutParams(0, dp(40), 1);
        zhParams.rightMargin = dp(8);
        langRow.addView(zhBtn, zhParams);

        Button enBtn = segmentButton("English", config.englishUi);
        enBtn.setOnClickListener(v -> {
            if (!config.englishUi) {
                config = AgentOsConfig.setEnglishUi(this, true);
                refreshPreservingScroll();
                toast("Switched to English");
            }
        });
        langRow.addView(enBtn, new LinearLayout.LayoutParams(0, dp(40), 1));
        uiCard.addView(langRow, new LinearLayout.LayoutParams(-1, -2));

        addDivider(uiCard);
        addActionRow(
                uiCard,
                local("重置悬浮球位置", "Reset floating ball position"),
                local("将悬浮球恢复到屏幕右侧默认停靠位置。",
                        "Restore the floating ball to its default dock position."),
                null, 0, 0,
                () -> {
                    FloatingConsole.resetSavedPosition(this);
                    toast(local("悬浮球位置已重置", "Floating ball position reset"));
                }
        );

        addDivider(uiCard);
        boolean a11yEnabled = GuestAccessibilityService.isConnected();
        addActionRow(
                uiCard,
                local("无障碍服务", "Accessibility service"),
                local("用于读屏、悬浮球、语音字幕和审批提示。手势与文字由内嵌 Android 系统分发。",
                        "Provides screen reading, overlays, captions and approvals. Guest Android handles gestures and text."),
                a11yEnabled ? local("已开启", "Enabled") : local("未开启", "Disabled"),
                a11yEnabled ? OK_BG : WARN_BG,
                a11yEnabled ? OK_INK : WARN_INK,
                () -> launchExternal(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        );

        addDivider(uiCard);
        boolean micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        addActionRow(
                uiCard,
                local("麦克风与通知权限", "Microphone & notifications"),
                local("管理 AgentOS 的录音与前台通知权限。",
                        "Manage microphone and notification permissions for AgentOS."),
                micGranted ? local("已授权", "Granted") : local("未授权", "Not granted"),
                micGranted ? OK_BG : WARN_BG,
                micGranted ? OK_INK : WARN_INK,
                () -> launchExternal(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)))
        );
        content.addView(uiCard, new LinearLayout.LayoutParams(-1, -2));

        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        if (restoreScrollY > 0) {
            scroll.post(() -> scroll.scrollTo(0, restoreScrollY));
        }
    }

    private boolean wakePermissions() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
                && (android.os.Build.VERSION.SDK_INT<33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request,permissions,grants);
        if (request==702) {
            if (!wakePermissions() || !WakeWordService.configure(this,true))
                toast(local("后台唤醒需要麦克风和通知权限", "Wake word requires microphone and notifications"));
            refreshPreservingScroll();
        }
    }

    private void selectSpeechMode(int mode, String feedback) {
        if (config.speechMode == mode) return;
        config = AgentOsConfig.setSpeechMode(this, mode);
        refreshPreservingScroll();
        toast(feedback);
    }

    private void refreshPreservingScroll() {
        int scrollY = scroller == null ? 0 : scroller.getScrollY();
        buildUi(scrollY);
    }

    private void launchExternal(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            toast(local("无法打开系统设置页面", "Could not open system settings"));
        }
    }

    private void addSectionHeader(LinearLayout parent, String text, int topMarginDp) {
        TextView tv = label(text, 13, MUTED, true);
        tv.setPadding(dp(4), dp(topMarginDp), dp(4), dp(8));
        parent.addView(tv, new LinearLayout.LayoutParams(-1, -2));
    }

    private LinearLayout card() {
        LinearLayout box = column();
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(PAPER);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), BORDER);
        box.setBackground(bg);
        box.setElevation(dp(1));
        return box;
    }

    // A snapshot on opening Settings. Only render the numeric counters we
    // understand. No audio, transcript, account data or session IDs here.
    private void addCallSummary(LinearLayout parent) {
        File file = new File(getFilesDir(), "rt.timing");
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        try (InputStream input = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[512];
            int count = input.read(buffer);
            if (count <= 0) return;
            String[] lines = new String(buffer, 0, count, StandardCharsets.US_ASCII).split("\n");
            if (lines.length < 6) return;
            long start = metric(lines[0], "call_started_ms");
            long resumed = metric(lines[1], "thread_resumed");
            long items = metric(lines[2], "history_items");
            long starts = metric(lines[3], "remote_start_count");
            long recoveries = metric(lines[4], "ice_recovery_count");
            String time = android.text.format.DateFormat.format("MM-dd HH:mm", new Date(start)).toString();
            String title = local("最近通话 · ", "Latest call · ") + time;
            String history = resumed == 1 ? local("已续接原会话", "Resumed thread")
                    : items > 0 ? local("已恢复本地对话", "Restored local history") : local("新会话", "New conversation");
            String line = history + local("，带入 " + items + " 条消息", " · " + items + " prior messages")
                    + "\n" + local("云端启动 " + starts + " 次 · 网络恢复 " + recoveries + " 次",
                            "Cloud starts " + starts + " · Network recoveries " + recoveries);
            TextView summary = label(title + "\n" + line, 12, MUTED, false);
            summary.setPadding(dp(16), 0, dp(16), dp(12));
            parent.addView(summary, new LinearLayout.LayoutParams(-1, -2));
        } catch (IOException | IllegalArgumentException ignored) {
            // Older daemons do not publish this summary.
        }
    }

    private static long metric(String line, String key) {
        if (!line.startsWith(key + " ")) throw new IllegalArgumentException();
        long value = Long.parseLong(line.substring(key.length() + 1));
        if (value < 0) throw new IllegalArgumentException();
        return value;
    }

    private void addDivider(LinearLayout parent) {
        View line = new View(this);
        line.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Math.max(1, dp(1)));
        lp.leftMargin = dp(16);
        lp.rightMargin = dp(16);
        parent.addView(line, lp);
    }

    private void addRadioOption(LinearLayout parent, String titleText, String subtitleText,
                                boolean selected, Runnable onSelect) {
        LinearLayout item = row();
        item.setPadding(dp(16), dp(12), dp(16), dp(12));
        item.setBackground(ripple(selected ? 0xfff5f9ff : Color.TRANSPARENT));
        item.setClickable(true);
        item.setFocusable(true);
        item.setOnClickListener(v -> onSelect.run());

        // Radio indicator dot
        View indicator = new View(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(selected ? AZURE : Color.TRANSPARENT);
        ring.setStroke(dp(2), selected ? AZURE : 0xff9bb0cc);
        indicator.setBackground(ring);
        LinearLayout.LayoutParams indLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        indLp.rightMargin = dp(12);
        item.addView(indicator, indLp);

        LinearLayout texts = column();
        texts.addView(label(titleText, 15, selected ? AZURE : INK, selected));
        TextView sub = label(subtitleText, 12, MUTED, false);
        sub.setPadding(0, dp(2), 0, 0);
        texts.addView(sub);
        item.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));

        parent.addView(item, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addSwitchRow(LinearLayout parent, String titleText, String subtitleText,
                              boolean checked, android.widget.CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout item = row();
        item.setPadding(dp(16), dp(12), dp(16), dp(12));

        LinearLayout texts = column();
        texts.addView(label(titleText, 15, INK, true));
        TextView sub = label(subtitleText, 12, MUTED, false);
        sub.setPadding(0, dp(2), dp(12), 0);
        texts.addView(sub);
        item.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));

        Switch toggle = new Switch(this);
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener(listener);
        item.addView(toggle, new LinearLayout.LayoutParams(-2, -2));
        parent.addView(item, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addActionRow(LinearLayout parent, String titleText, String subtitleText,
                              String badgeText, int badgeBg, int badgeInk, Runnable onClick) {
        LinearLayout item = row();
        item.setPadding(dp(16), dp(12), dp(16), dp(12));
        item.setBackground(ripple(Color.TRANSPARENT));
        item.setClickable(true);
        item.setFocusable(true);
        item.setOnClickListener(v -> onClick.run());

        LinearLayout texts = column();
        texts.addView(label(titleText, 15, INK, false));
        TextView sub = label(subtitleText, 12, MUTED, false);
        sub.setPadding(0, dp(2), dp(10), 0);
        texts.addView(sub);
        item.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));

        if (badgeText != null && !badgeText.isEmpty()) {
            TextView badge = label(badgeText, 11, badgeInk, true);
            badge.setPadding(dp(8), dp(4), dp(8), dp(4));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(badgeBg);
            bg.setCornerRadius(dp(999));
            badge.setBackground(bg);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2);
            bp.rightMargin = dp(8);
            item.addView(badge, bp);
        }

        TextView chevron = label("›", 20, MUTED, false);
        item.addView(chevron, new LinearLayout.LayoutParams(-2, -2));
        parent.addView(item, new LinearLayout.LayoutParams(-1, -2));
    }

    private Button segmentButton(String text, boolean selected) {
        Button b = pillButton(text, selected ? AZURE : TINT, selected ? Color.WHITE : AZURE);
        b.setTextSize(14);
        return b;
    }

    private Button pillButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(textColor);
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(bgColor);
        shape.setCornerRadius(dp(12));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x281852c7), shape, null));
        b.setStateListAnimator(null);
        return b;
    }

    private RippleDrawable ripple(int baseColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(baseColor);
        return new RippleDrawable(ColorStateList.valueOf(0x201852c7), bg, null);
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private TextView label(String text, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private String local(String chinese, String englishText) {
        return config.englishUi ? englishText : chinese;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

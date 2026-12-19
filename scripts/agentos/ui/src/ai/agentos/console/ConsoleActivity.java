package ai.agentos.console;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ConsoleActivity extends Activity {
    private static final int BACKGROUND = 0xfff7f9fe;
    private static final int PAPER = 0xffffffff;
    private static final int AZURE = 0xff1852c7;
    private static final int INK = 0xff101e38;
    private static final int MUTED = 0xff536783;
    private static final int TINT = 0xffeaf1ff;
    private static final int SKY = 0xffdeeeff;
    private static final int ERROR = 0xff9a3829;
    private static final String DEVICE_URL = "https://auth.openai.com/codex/device";
    private static boolean foreground;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable poll = this::pollResponse;
    private AgentFiles agent;
    private AgentFiles.Snapshot snapshot = new AgentFiles.Snapshot(false, "", "");
    private File modelsFile;
    private File sessionsFile;
    private File weeklyFile;
    private SessionCatalog sessions = SessionCatalog.EMPTY;
    private WeeklyUsage weeklyUsage = WeeklyUsage.EMPTY;
    private SessionHistorySheet sessionHistory;
    private String switchingSession = "";
    private ModelCatalog modelCatalog = ModelCatalog.EMPTY;
    private final List<String> modelChoices = new ArrayList<>();
    private AlertDialog modelPicker;
    private ArrayAdapter<CharSequence> modelAdapter;
    private ConversationHistory history;
    private List<ConversationHistory.Entry> messages = Collections.emptyList();
    private final Set<String> expandedTimelines = new HashSet<>();
    private boolean english;
    private boolean visible;
    private boolean sending;
    private int touchVersion;
    private ScrollView chat;
    private LinearLayout transcript;
    private EditText prompt;
    private TextView status;
    private TextView account;
    private LinearLayout weeklyQuotaPanel;
    private TextView weeklyQuotaSummary;
    private TextView weeklyQuotaReset;
    private ProgressBar weeklyQuotaProgress;
    private LinearLayout devicePanel;
    private TextView deviceCode;
    private Button login;
    private Button modelChip, effortChip, speedChip;
    private Button newChat;
    private Button run;
    private Button stop;
    private Button voice, mute, speaker, endVoice;
    private boolean pressingVoice;
    private LinearLayout voiceControls;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Window window = getWindow();
        window.setStatusBarColor(BACKGROUND);
        window.setNavigationBarColor(BACKGROUND);
        window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        english = getPreferences(MODE_PRIVATE).getBoolean("english", false);
        agent = new AgentFiles(getFilesDir());
        modelsFile = new File(getFilesDir(), "models.json");
        sessionsFile = new File(getFilesDir(), "sessions.json");
        weeklyFile = new File(getFilesDir(), "weekly.json");
        history = new ConversationHistory(getFilesDir());
        build(state == null ? "" : state.getString("draft", ""));
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        main.post(poll);
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
    }

    @Override protected void onPause() {
        finishHold();
        foreground = false;
        super.onPause();
    }

    static boolean isForeground() {
        return foreground;
    }

    @Override protected void onStop() {
        visible = false;
        main.removeCallbacks(poll);
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (modelPicker != null) modelPicker.dismiss();
        if (sessionHistory != null) sessionHistory.dismiss();
        io.shutdown();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("draft", prompt.getText().toString());
        super.onSaveInstanceState(state);
    }

    private void build(String draft) {
        int previousOffset = chat == null ? 0 : chat.getScrollY();
        boolean follow = chat == null || nearBottom();

        LinearLayout page = column();
        page.setBackgroundColor(BACKGROUND);
        page.setFocusableInTouchMode(true);

        LinearLayout header = column();
        header.setPadding(dp(14), dp(6), dp(14), dp(8));
        header.setBackgroundColor(PAPER);
        header.setElevation(dp(2));
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout top = row();
        ImageButton conversations = new ImageButton(this);
        conversations.setImageDrawable(SessionHistorySheet.icon(AZURE, dp(21)));
        conversations.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        conversations.setBackground(new RippleDrawable(ColorStateList.valueOf(0x251852c7), shape(TINT, 13), null));
        conversations.setContentDescription(local("会话列表", "Conversations"));
        conversations.setOnClickListener(view -> showSessions());
        LinearLayout.LayoutParams historyBounds = new LinearLayout.LayoutParams(dp(44), dp(44));
        historyBounds.rightMargin = dp(8);
        top.addView(conversations, historyBounds);
        TextView title = label("AgentOS", 22, INK, true);
        title.setLetterSpacing(-0.035f);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        modelChip = button("", TINT, AZURE);
        modelChip.setSingleLine();
        modelChip.setEllipsize(TextUtils.TruncateAt.END);
        modelChip.setOnClickListener(view -> showModelPicker());
        int modelWidth = Math.min(dp(118), getResources().getDisplayMetrics().widthPixels * 3 / 10);
        modelChip.setMaxWidth(modelWidth);
        LinearLayout.LayoutParams modelParams = new LinearLayout.LayoutParams(-2, dp(44));
        modelParams.leftMargin = dp(5);
        modelParams.rightMargin = dp(6);
        top.addView(modelChip, modelParams);
        newChat = button("＋", TINT, AZURE);
        newChat.setContentDescription(local("新对话", "New chat"));
        newChat.setTextSize(23);
        newChat.setMinWidth(0);
        newChat.setOnClickListener(view -> submit("newchat", ""));
        LinearLayout.LayoutParams newChatParams = new LinearLayout.LayoutParams(dp(44), dp(44));
        newChatParams.rightMargin = dp(6);
        top.addView(newChat, newChatParams);
        Button menu = button("⋯", Color.TRANSPARENT, INK);
        menu.setTextSize(21);
        menu.setContentDescription(local("更多操作", "More actions"));
        menu.setOnClickListener(this::showActions);
        top.addView(menu, new LinearLayout.LayoutParams(dp(44), dp(44)));
        header.addView(top);

        LinearLayout statusRow = row();
        account = label("", 12, AZURE, true);
        account.setPadding(dp(9), dp(4), dp(9), dp(4));
        account.setSingleLine(true);
        account.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(account, new LinearLayout.LayoutParams(-2, -2));
        status = label("", 12, MUTED, false);
        status.setPadding(dp(8), 0, dp(4), 0);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        login = button(local("登录 Codex", "Sign in to Codex"), AZURE, Color.WHITE);
        login.setOnClickListener(view -> submit("login", ""));
        effortChip = button("", 0xffe4eeff, 0xff103a89);
        effortChip.setOnClickListener(view -> showEffortPicker());
        effortChip.setSingleLine();
        effortChip.setEllipsize(TextUtils.TruncateAt.END);
        effortChip.setMinWidth(0);
        int screenDp = Math.round(getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        effortChip.setMaxWidth(dp(Math.min(118, screenDp / 3)));
        statusRow.addView(effortChip, new LinearLayout.LayoutParams(-2, dp(40)));
        speedChip = button("", 0xffe4eeff, 0xff103a89);
        speedChip.setTextSize(11);
        speedChip.setOnClickListener(view -> showSpeedPicker());
        speedChip.setSingleLine();
        speedChip.setEllipsize(TextUtils.TruncateAt.END);
        speedChip.setMinWidth(0);
        speedChip.setMaxWidth(dp(Math.min(82, screenDp / 4)));
        speedChip.setPadding(dp(4), 0, dp(4), 0);
        speedChip.setContentDescription(local("模型速度", "Model speed"));
        LinearLayout.LayoutParams speedParams = new LinearLayout.LayoutParams(-2, dp(40));
        speedParams.leftMargin = dp(3);
        statusRow.addView(speedChip, speedParams);
        statusRow.addView(login, new LinearLayout.LayoutParams(-2, dp(44)));
        addTop(header, statusRow, 5);

        weeklyQuotaPanel = column();
        weeklyQuotaPanel.setPadding(dp(10), dp(5), dp(10), dp(6));
        weeklyQuotaPanel.setBackground(shape(0xfff0f5ff, 12));
        LinearLayout quotaHeading = row();
        TextView quotaLabel = label(local("每周用量", "Weekly usage"), 12, MUTED, true);
        quotaHeading.addView(quotaLabel, new LinearLayout.LayoutParams(-2, -2));
        weeklyQuotaSummary = label("", 12, INK, true);
        weeklyQuotaSummary.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        weeklyQuotaSummary.setSingleLine(true);
        weeklyQuotaSummary.setEllipsize(TextUtils.TruncateAt.END);
        quotaHeading.addView(weeklyQuotaSummary, new LinearLayout.LayoutParams(0, -2, 1));
        weeklyQuotaPanel.addView(quotaHeading, new LinearLayout.LayoutParams(-1, -2));
        weeklyQuotaProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        weeklyQuotaProgress.setMax(100);
        weeklyQuotaProgress.setProgressTintList(ColorStateList.valueOf(AZURE));
        weeklyQuotaProgress.setProgressBackgroundTintList(ColorStateList.valueOf(0xffd8e4f8));
        weeklyQuotaProgress.setMinimumHeight(dp(4));
        weeklyQuotaProgress.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams quotaProgressBounds = new LinearLayout.LayoutParams(-1, dp(4));
        quotaProgressBounds.topMargin = dp(4);
        quotaProgressBounds.bottomMargin = dp(3);
        weeklyQuotaPanel.addView(weeklyQuotaProgress, quotaProgressBounds);
        weeklyQuotaReset = label("", 11, MUTED, false);
        weeklyQuotaReset.setSingleLine(true);
        weeklyQuotaReset.setEllipsize(TextUtils.TruncateAt.END);
        weeklyQuotaPanel.addView(weeklyQuotaReset, new LinearLayout.LayoutParams(-1, -2));
        weeklyQuotaPanel.setVisibility(View.GONE);
        addTop(header, weeklyQuotaPanel, 4);

        devicePanel = column();
        devicePanel.setPadding(dp(10), dp(8), dp(10), dp(8));
        devicePanel.setBackground(shape(TINT, 13));
        addTop(header, devicePanel, 7);
        LinearLayout codeRow = row();
        codeRow.addView(label(local("设备验证码", "Device code"), 13, MUTED, true),
                new LinearLayout.LayoutParams(0, -2, 1));
        deviceCode = label("", 19, AZURE, true);
        deviceCode.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        deviceCode.setTextIsSelectable(true);
        codeRow.addView(deviceCode);
        devicePanel.addView(codeRow);
        Button copy = button(local("复制验证码", "Copy code"), AZURE, Color.WHITE);
        copy.setOnClickListener(view -> copyDeviceCode());
        Button browser = button(local("打开登录页", "Open sign-in page"), PAPER, AZURE);
        browser.setOnClickListener(view -> openDevicePage());
        buttons(devicePanel, copy, browser);

        chat = new ScrollView(this) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) touchVersion++;
                return super.dispatchTouchEvent(event);
            }
        };
        chat.setFillViewport(true);
        chat.setClipToPadding(false);
        chat.setVerticalScrollBarEnabled(false);
        transcript = column();
        transcript.setPadding(dp(14), dp(12), dp(14), dp(12));
        chat.addView(transcript, new ScrollView.LayoutParams(-1, -2));
        page.addView(chat, new LinearLayout.LayoutParams(-1, 0, 1));
        chat.addOnLayoutChangeListener((view, left, topEdge, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int before = oldBottom - oldTop;
            int after = bottom - topEdge;
            if (before > after && view == chat && transcript.getBottom() - before - chat.getScrollY() <= dp(72)) {
                chat.scrollTo(0, transcript.getBottom());
            }
        });

        LinearLayout composer = column();
        composer.setPadding(dp(12), dp(8), dp(12), dp(10));
        GradientDrawable composerPlate = shape(PAPER, 24);
        composerPlate.setStroke(dp(1), 0xffdae5f9);
        composer.setBackground(composerPlate);
        composer.setElevation(dp(4));
        LinearLayout.LayoutParams composeBounds = new LinearLayout.LayoutParams(-1, -2);
        composeBounds.setMargins(dp(10),dp(4),dp(10),dp(10));
        page.addView(composer, composeBounds);
        prompt = new EditText(this);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        prompt.setTextSize(15);
        prompt.setTextColor(INK);
        prompt.setHintTextColor(MUTED);
        prompt.setGravity(Gravity.TOP | Gravity.START);
        prompt.setPadding(dp(12), dp(10), dp(12), dp(8));
        prompt.setBackground(shape(TINT, 12));
        prompt.setMinLines(2);
        prompt.setMaxLines(5);
        prompt.setHint(local("给 Codex 发消息…", "Message Codex…"));
        prompt.setText(draft);
        prompt.setSelection(prompt.length());
        composer.addView(prompt, new LinearLayout.LayoutParams(-1, -2));

        run = button(local("发送", "Send"), AZURE, Color.WHITE);
        run.setOnClickListener(view -> {
            String taskText = prompt.getText().toString();
            if (taskText.trim().isEmpty()) {
                prompt.setError(local("请输入任务", "Enter a task"));
            } else {
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(prompt.getWindowToken(), 0);
                submit(snapshot.status.equals("RUNNING task") ? "steer" : "task", taskText);
            }
        });
        stop = button(local("停止", "Stop"), 0xfff5e7df, ERROR);
        stop.setOnClickListener(view -> {
            SpeechGuide.stopPlayback();
            VoiceSessionService.end(this);
            submit("stop", "");
        });
        stop.setContentDescription(local("停止任务并关闭麦克风", "Stop task and microphone"));
        voiceControls = row();
        mute = button("", 0xffe4eeff, 0xff103a89);
        mute.setOnClickListener(view -> VoiceSessionService.toggleMute(this));
        speaker = button("", 0xffe4eeff, 0xff103a89);
        speaker.setOnClickListener(view -> showSpeechSettings());
        endVoice = button(local("结束语音", "End voice"), 0xfffee7e4, ERROR);
        endVoice.setOnClickListener(view -> VoiceSessionService.end(this));
        for (Button control : new Button[]{mute, speaker, endVoice}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(42), 1);
            lp.setMargins(dp(2), 0, dp(2), 0);
            voiceControls.addView(control, lp);
        }
        addTop(composer, voiceControls, 5);
        LinearLayout sendRow = row();
        voice = button(local("语音会话", "Voice"), 0xffe4eeff, 0xff103a89);
        voice.setOnClickListener(view -> startActivity(new Intent(this, VoiceSessionActivity.class)));
        voice.setOnLongClickListener(view -> {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifyUser(local("请先轻点语音会话授权麦克风", "Tap Voice to allow microphone access first"));
            } else {
                pressingVoice = true;
                VoiceSessionService.beginHold(this);
            }
            return true;
        });
        voice.setOnTouchListener((view,event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                    action == MotionEvent.ACTION_POINTER_DOWN) finishHold();
            return false;
        });
        voice.setTooltipText(local("轻点持续会话，按住说话，松开关麦", "Tap to converse or hold to talk"));
        sendRow.addView(voice, new LinearLayout.LayoutParams(-2, dp(44)));
        sendRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        sendRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(dp(74), dp(44));
        stopParams.rightMargin = dp(7);
        sendRow.addView(stop, stopParams);
        sendRow.addView(run, new LinearLayout.LayoutParams(dp(96), dp(44)));
        addTop(composer, sendRow, 6);

        setContentView(page);
        page.requestFocus();
        render();
        renderConversation();
        restoreScroll(follow, previousOffset);
    }

    private void showModelPicker() {
        if (!modelControlsEnabled() || modelPicker != null) return;
        modelAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_single_choice);
        modelPicker = new AlertDialog.Builder(this)
                .setTitle(local("选择模型", "Choose a model"))
                .setSingleChoiceItems(modelAdapter, -1, (dialog, index) -> {
                    if (!modelControlsEnabled() || index >= modelChoices.size()) return;
                    String selected = modelChoices.get(index);
                    dialog.dismiss();
                    if (!selected.equals(modelCatalog.selected)) submit("model", selected);
                })
                .setNeutralButton(local("刷新列表", "Refresh models"), null)
                .setNegativeButton(local("关闭", "Close"), null)
                .create();
        modelPicker.setOnDismissListener(dialog -> {
            modelPicker = null;
            modelAdapter = null;
            modelChoices.clear();
        });
        modelPicker.show();
        modelPicker.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            if (modelControlsEnabled()) submit("models", "");
        });
        populateModelPicker();
        renderModelControls();
    }

    private void populateModelPicker() {
        if (modelPicker == null) return;
        modelChoices.clear();
        modelAdapter.setNotifyOnChange(false);
        modelAdapter.clear();
        ModelCatalog.Model defaultModel = modelCatalog.defaultModel();
        String automaticDescription = defaultModel == null
                ? local("使用 Codex 默认模型", "Use the Codex default model")
                : local("Codex 默认模型 · ", "Codex default model · ") + defaultModel.name;
        addModelChoice(ModelCatalog.AUTO, local("自动", "Auto"), automaticDescription);
        for (ModelCatalog.Model model : modelCatalog.models) {
            addModelChoice(model.id, model.name, model.description);
        }
        if (!modelChoices.contains(modelCatalog.selected)) {
            addModelChoice(modelCatalog.selected, modelCatalog.selected, local("当前模型", "Current model"));
        }
        modelAdapter.notifyDataSetChanged();
        modelPicker.getListView().clearChoices();
        modelPicker.getListView().setItemChecked(modelChoices.indexOf(modelCatalog.selected), true);
    }

    private void addModelChoice(String id, String name, String description) {
        modelChoices.add(id);
        if (description.isEmpty()) {
            modelAdapter.add(name);
            return;
        }
        SpannableString item = new SpannableString(name + "\n" + description);
        int start = name.length() + 1;
        item.setSpan(new RelativeSizeSpan(0.82f), start, item.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        item.setSpan(new ForegroundColorSpan(MUTED), start, item.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        modelAdapter.add(item);
    }

    private boolean modelControlsEnabled() {
        return !sending && !snapshot.pending && !active();
    }

    private String effortName(String id) {
        switch (id) {
            case "auto": return local("自动", "Auto");
            case "none": return local("关闭", "None");
            case "minimal": return local("极低", "Minimal");
            case "low": return local("低", "Low");
            case "medium": return local("中", "Medium");
            case "high": return local("高", "High");
            case "xhigh": return local("极高", "Extra high");
            case "max": return local("最大", "Max");
            case "ultra": return local("超强", "Ultra");
            case "persistent": return local("持续", "Persistent");
            default: return id;
        }
    }

    private String speedLabel(String id) {
        if ("priority".equals(id)) return local("快速", "Fast");
        if ("ultrafast".equals(id)) return local("极速", "Ultrafast");
        return local("标准", "Standard");
    }

    private void showSpeedPicker() {
        if (!modelControlsEnabled()) return;
        ModelCatalog.Model current = modelCatalog.selectedModel();
        if (current == null) current = modelCatalog.defaultModel();
        if (current == null) return;
        final ModelCatalog catalog = modelCatalog;
        final List<String> choices = current.speeds;
        String[] labels = new String[choices.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = speedLabel(choices.get(i));
        new AlertDialog.Builder(this)
            .setTitle(local("模型速度 · 加速可能消耗更多额度", "Speed · Faster modes may use more quota"))
            .setSingleChoiceItems(labels, Math.max(0, choices.indexOf(catalog.speed)), (dialog, which) -> {
                dialog.dismiss();
                if (modelControlsEnabled() && catalog.equals(modelCatalog) && !choices.get(which).equals(catalog.speed))
                    submit("speed", choices.get(which));
            }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void showEffortPicker() {
        if (!modelControlsEnabled()) return;
        ModelCatalog.Model current = modelCatalog.selectedModel();
        if (current == null) current = modelCatalog.defaultModel();
        if (current == null || current.efforts.isEmpty()) return;
        List<String> values = new ArrayList<>();
        values.add("auto");
        values.addAll(current.efforts);
        String[] labels = new String[values.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = effortName(values.get(i));
        if (!current.defaultEffort.isEmpty()) labels[0] += " · " + effortName(current.defaultEffort);
        final ModelCatalog snapshotCatalog = modelCatalog;
        new AlertDialog.Builder(this)
            .setTitle(local("思考强度", "Reasoning effort") + " · " + current.name)
            .setSingleChoiceItems(labels, Math.max(0, values.indexOf(modelCatalog.selectedEffort)), (dialog, which) -> {
                dialog.dismiss();
                if (modelControlsEnabled() && snapshotCatalog.equals(modelCatalog)
                        && !values.get(which).equals(modelCatalog.selectedEffort)) submit("effort", values.get(which));
            })
            .setNegativeButton(local("取消", "Cancel"), null).show();
    }

    private void renderModelControls() {
        ModelCatalog.Model model = modelCatalog.selectedModel();
        String name = modelCatalog.selected.equals(ModelCatalog.AUTO) ? local("自动", "Auto")
                : model == null ? modelCatalog.selected : model.name;
        setText(modelChip, "▾ " + name);
        modelChip.setContentDescription(local("选择模型，当前：", "Choose model, current: ") + name);
        boolean enabled = modelControlsEnabled();
        modelChip.setEnabled(enabled);
        ModelCatalog.Model resolved = model == null ? modelCatalog.defaultModel() : model;
        boolean supported = resolved != null && !resolved.efforts.isEmpty();
        boolean speedSupported = resolved != null && resolved.speeds.size() > 1;
        effortChip.setVisibility(supported && "signed_in".equals(snapshot.account) ? View.VISIBLE : View.GONE);
        effortChip.setEnabled(enabled && supported);
        setText(effortChip, local("思考 · ", "Effort · ") + effortName(modelCatalog.selectedEffort) + " ▾");
        speedChip.setVisibility(speedSupported && "signed_in".equals(snapshot.account) ? View.VISIBLE : View.GONE);
        speedChip.setEnabled(enabled && speedSupported);
        String speed = modelCatalog.speed;
        String speedName = speedLabel(speed);
        String speedGlyph = "priority".equals(speed) || "ultrafast".equals(speed) ? "⚡ " : "";
        String shortSpeed = "priority".equals(speed) ? local("快速", "Fast")
                : "ultrafast".equals(speed) ? local("极速", "Ultra") : local("标准", "Std");
        setText(speedChip, speedGlyph + shortSpeed + " ▾");
        speedChip.setContentDescription(local("模型速度：", "Model speed: ") + speedName);
        if (modelPicker != null) {
            modelPicker.getListView().setEnabled(enabled);
            modelPicker.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(enabled);
        }
    }

    private void finishHold() {
        if (!pressingVoice) return;
        pressingVoice = false;
        VoiceSessionService.releaseHold(this);
    }

    private void showSpeechSettings() {
        AgentOsConfig.syncIfChanged(this);
        String[] modes = {local("关闭播报", "Off"), local("只朗读回复", "Replies only"),
                local("播报操作和回复", "Actions and replies")};
        LinearLayout realtimeSection = new LinearLayout(this);
        realtimeSection.setOrientation(LinearLayout.VERTICAL);
        realtimeSection.setPadding(dp(24), dp(8), dp(24), dp(4));

        Switch pttDefault = new Switch(this);
        pttDefault.setText(local("默认对话模式：按住悬浮球说话", "Default mode: Push-to-Talk"));
        pttDefault.setChecked(AgentOsConfig.defaultConversationMode(this) == AgentOsConfig.ConversationMode.PUSH_TO_TALK);
        realtimeSection.addView(pttDefault, new LinearLayout.LayoutParams(-1, dp(42)));
        TextView pttHint = new TextView(this);
        pttHint.setText(local("开启后，默认语音会话进入按住说话模式（默认静音，按住悬浮球开麦，松开静音）；关闭则为自由对话（常开麦）。长按悬浮球始终直接进入按住说话模式。",
                "When enabled, default voice sessions start in Push-to-Talk mode (muted until holding the floating ball). Long-pressing the floating ball always enters Push-to-Talk mode."));
        realtimeSection.addView(pttHint, new LinearLayout.LayoutParams(-1, -2));

        Switch realtime = new Switch(this);
        realtime.setText(local("ChatGPT 云端实时语音", "ChatGPT cloud realtime voice"));
        realtime.setChecked(RealtimeAudio.enabled(this));
        realtimeSection.addView(realtime, new LinearLayout.LayoutParams(-1, dp(42)));
        TextView disclosure = new TextView(this);
        disclosure.setText(local("开启后，语音会话会将麦克风音频发送到 ChatGPT。云端回复是否播放由下方的播报选项控制。",
                "When enabled, voice sessions send microphone audio to ChatGPT. The options below control whether cloud replies play."));
        realtimeSection.addView(disclosure, new LinearLayout.LayoutParams(-1, -2));

        pttDefault.setOnCheckedChangeListener((button, enabled) -> {
            AgentOsConfig.saveFromGuest(
                    this,
                    enabled ? AgentOsConfig.ConversationMode.PUSH_TO_TALK : AgentOsConfig.ConversationMode.FREE_TALK,
                    realtime.isChecked(),
                    SpeechGuide.mode(this),
                    english
            );
            notifyUser(enabled ? local("默认对话模式：按住说话", "Default mode: Push-to-Talk")
                    : local("默认对话模式：自由对话", "Default mode: Free Talk"));
        });
        realtime.setOnCheckedChangeListener((button, enabled) -> {
            AgentOsConfig.saveFromGuest(
                    this,
                    pttDefault.isChecked() ? AgentOsConfig.ConversationMode.PUSH_TO_TALK : AgentOsConfig.ConversationMode.FREE_TALK,
                    enabled,
                    SpeechGuide.mode(this),
                    english
            );
        });
        new AlertDialog.Builder(this)
            .setTitle(local("语音与对话配置", "Voice & conversation settings"))
            .setView(realtimeSection)
            .setSingleChoiceItems(modes, SpeechGuide.mode(this), (dialog, index) -> {
                AgentOsConfig.saveFromGuest(
                        this,
                        pttDefault.isChecked() ? AgentOsConfig.ConversationMode.PUSH_TO_TALK : AgentOsConfig.ConversationMode.FREE_TALK,
                        realtime.isChecked(),
                        index,
                        english
                );
                dialog.dismiss();
                notifyUser(modes[index]);
            })
            .setNeutralButton(local("试听合成声音", "Preview AI voice"), (dialog, which) -> SpeechGuide.preview(this))
            .setNegativeButton(local("关闭", "Close"), null).show();
    }

    private void showActions(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, local("刷新账户状态", "Refresh account status"))
                .setEnabled(!sending && !snapshot.pending && !active());
        menu.getMenu().add(0, 2, 1, local("无障碍设置", "Accessibility settings"));
        menu.getMenu().add(0, 3, 2, local("English", "中文"));
        menu.getMenu().add(0, 8, 3, local("语音设置", "Voice settings"));
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 8: showSpeechSettings(); return true;
                case 1:
                    submit("status", "");
                    return true;
                case 2:
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    return true;
                case 3:
                    english = !english;
                    getPreferences(MODE_PRIVATE).edit().putBoolean("english", english).apply();
                    build(prompt.getText().toString());
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void showSessions() {
        if (sessionHistory != null) return;
        sessionHistory = new SessionHistorySheet(this, english, this::refreshSessions, this::switchSession, () -> {
            sessionHistory = null;
            switchingSession = "";
        });
        sessionHistory.show();
        renderSessions();
        refreshSessions();
    }

    private void refreshSessions() {
        if (modelControlsEnabled()) submit("sessions", "");
    }

    private void switchSession(String id) {
        if (!modelControlsEnabled() || id.equals(sessions.current)) return;
        switchingSession = id;
        submit("session", id);
    }

    private void renderSessions() {
        if (sessionHistory == null) return;
        if (!switchingSession.isEmpty() && switchingSession.equals(sessions.current)) {
            sessionHistory.dismiss();
            return;
        }
        boolean ready = modelControlsEnabled();
        String feedback = "";
        if (!switchingSession.isEmpty() && !ready) feedback = local("正在切换会话…", "Switching conversation…");
        else if (!switchingSession.isEmpty() && snapshot.status.equals("ERROR")) {
            feedback = local("无法切换会话，请刷新后重试。", "Could not switch conversations. Refresh and try again.");
        } else if (active()) feedback = local("任务运行期间可以查看历史。", "History is available while the task runs.");
        else if (sending || snapshot.pending) feedback = local("正在请求会话列表…", "Requesting conversations…");
        sessionHistory.update(sessions, ready, feedback);
    }

    private boolean nearBottom() {
        return transcript.getBottom() - chat.getScrollY() - chat.getHeight() <= dp(72);
    }

    private void restoreScroll(boolean follow, int offset) {
        ScrollView target = chat;
        int scheduledTouch = touchVersion;
        target.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                target.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                if (target == chat && scheduledTouch == touchVersion) {
                    target.scrollTo(0, follow ? transcript.getBottom() : offset);
                }
            }
        });
    }

    private void updateConversation(List<ConversationHistory.Entry> next) {
        if (next.equals(messages)) return;
        boolean follow = nearBottom();
        messages = next;
        renderConversation();
        if (follow) restoreScroll(true, 0);
    }

    private void renderConversation() {
        if (messages.isEmpty()) {
            transcript.removeAllViews();
            expandedTimelines.clear();
            transcript.setGravity(Gravity.CENTER);
            TextView empty = label(local("开始与 Codex 对话", "Start a chat with Codex"), 20, AZURE, true);
            empty.setGravity(Gravity.CENTER);
            transcript.addView(empty, new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        transcript.setGravity(Gravity.TOP);
        List<List<ConversationHistory.Entry>> blocks = new ArrayList<>();
        List<ConversationHistory.Entry> activity = null;
        Set<String> currentTimelines = new HashSet<>();
        for (ConversationHistory.Entry message : messages) {
            if (message.isActivity()) {
                if (activity == null) {
                    activity = new ArrayList<>();
                    blocks.add(activity);
                    currentTimelines.add(message.key);
                }
                activity.add(message);
            } else {
                activity = null;
                blocks.add(Collections.singletonList(message));
            }
        }
        expandedTimelines.retainAll(currentTimelines);
        for (int index = 0; index < blocks.size(); index++) {
            List<ConversationHistory.Entry> block = blocks.get(index);
            if (index < transcript.getChildCount()) {
                if (block.equals(transcript.getChildAt(index).getTag())) continue;
                transcript.removeViewAt(index);
            }
            ConversationHistory.Entry first = block.get(0);
            View row = first.isActivity() ? timeline(block) : bubble(first);
            row.setTag(block);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.bottomMargin = dp(10);
            transcript.addView(row, index, params);
        }
        int extra = transcript.getChildCount() - blocks.size();
        if (extra > 0) transcript.removeViews(blocks.size(), extra);
    }

    private View bubble(ConversationHistory.Entry entry) {
        boolean user = entry.role.equals("user");
        boolean failed = entry.role.equals("error");
        LinearLayout slot = column();
        slot.setGravity(user ? Gravity.END : Gravity.START);
        TextView sender = label(user ? local("你", "You") : failed ? local("错误", "Error") : "Codex",
                12, failed ? ERROR : MUTED, true);
        sender.setPadding(dp(6), 0, dp(6), dp(3));
        if (!user) {
            sender.setTextColor(failed ? ERROR : AZURE);
            sender.setText(failed ? local("错误", "Error") : "✦  Codex");
            slot.addView(sender, new LinearLayout.LayoutParams(-2, -2));
        }
        TextView body = label(entry.text, 15, user ? Color.WHITE : failed ? ERROR : INK, false);
        body.setPadding(dp(12), dp(9), dp(12), dp(9));
        body.setMaxWidth(getResources().getDisplayMetrics().widthPixels - dp(62));
        body.setLineSpacing(dp(3), 1f);
        body.setTextIsSelectable(true);
        if (user) {
            GradientDrawable outgoing = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{0xff246bee, 0xff154ac0});
            float r = dp(20);
            outgoing.setCornerRadii(new float[]{r,r,r,r,dp(5),dp(5),r,r});
            body.setBackground(outgoing);
        } else if (failed) {
            body.setBackground(shape(0xffffedef, 16));
        } else {
            body.setPadding(dp(6), dp(3), dp(6), dp(6));
            body.setMaxWidth(getResources().getDisplayMetrics().widthPixels - dp(36));
            body.setTextSize(16);
        }
        slot.addView(body, new LinearLayout.LayoutParams(-2, -2));
        return slot;
    }

    private View timeline(List<ConversationHistory.Entry> entries) {
        ConversationHistory.Entry latest = entries.get(entries.size() - 1);
        String key = entries.get(0).key;
        LinearLayout panel = column();
        panel.setPadding(dp(8), dp(3), dp(8), dp(7));
        panel.setBackground(shape(0xffedf3ff, 17));
        Button toggle = button("", TINT, AZURE);
        toggle.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        panel.addView(toggle, new LinearLayout.LayoutParams(-1, dp(46)));

        TextView preview = label(latest.text, 13, MUTED, false);
        preview.setPadding(dp(6), 0, dp(6), dp(5));
        preview.setMaxLines(2);
        preview.setEllipsize(TextUtils.TruncateAt.END);
        panel.addView(preview, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout details = column();
        details.setPadding(dp(6), 0, dp(6), 0);
        panel.addView(details, new LinearLayout.LayoutParams(-1, -2));
        for (ConversationHistory.Entry entry : entries) {
            String state = timelineState(entry.status);
            if (!state.isEmpty()) addTop(details, label(state, 12, MUTED, true), 5);
            TextView detail = label(entry.text, 14, INK, false);
            detail.setTextIsSelectable(true);
            addTop(details, detail, state.isEmpty() ? 5 : 2);
        }

        Runnable update = () -> {
            boolean expanded = expandedTimelines.contains(key);
            String state = timelineState(latest.status);
            String name = local("活动记录", "Activity") + " · " + entries.size();
            toggle.setText((expanded ? "▾  " : "▸  ") + name + (state.isEmpty() ? "" : " · " + state));
            toggle.setContentDescription((expanded ? local("收起", "Collapse ") : local("展开", "Expand ")) + name);
            preview.setVisibility(expanded ? View.GONE : View.VISIBLE);
            details.setVisibility(expanded ? View.VISIBLE : View.GONE);
        };
        toggle.setOnClickListener(view -> {
            if (!expandedTimelines.remove(key)) expandedTimelines.add(key);
            update.run();
        });
        update.run();
        return panel;
    }

    private String timelineState(String value) {
        switch (value) {
            case "queued":
            case "pending": return local("等待中", "Waiting");
            case "started":
            case "in_progress":
            case "running": return local("进行中", "In progress");
            case "done":
            case "success":
            case "completed": return local("已完成", "Complete");
            case "error":
            case "failed": return local("失败", "Failed");
            case "cancelled":
            case "stopped": return local("已停止", "Stopped");
            default: return "";
        }
    }

    private void pollResponse() {
        if (!visible) return;
        io.execute(() -> {
            try {
                AgentFiles.Snapshot next = agent.read();
                main.post(() -> {
                    if (!visible) return;
                    if (!next.sameAs(snapshot)) {
                        snapshot = next;
                        render();
                    }
                });
            } catch (IOException ignored) {
                // The daemon can publish a fresh response before the next poll.
            }
            try {
                ModelCatalog next = ModelCatalog.read(modelsFile);
                main.post(() -> {
                    if (!visible || next.equals(modelCatalog)) return;
                    modelCatalog = next;
                    populateModelPicker();
                    renderModelControls();
                });
            } catch (IOException ignored) {
                // Keep the last usable catalog until a valid replacement is available.
            }
            try {
                SessionCatalog next = SessionCatalog.read(sessionsFile);
                main.post(() -> {
                    if (!visible || next.equals(sessions)) return;
                    sessions = next;
                    renderSessions();
                });
            } catch (IOException ignored) {
                // A partial or unavailable history snapshot does not clear the current list.
            }
            WeeklyUsage nextWeeklyUsage = WeeklyUsage.read(weeklyFile);
            main.post(() -> {
                if (!visible || nextWeeklyUsage.equals(weeklyUsage)) return;
                weeklyUsage = nextWeeklyUsage;
                renderWeeklyQuota();
            });
            try {
                List<ConversationHistory.Entry> next = history.read();
                main.post(() -> {
                    if (visible) updateConversation(next);
                });
            } catch (IOException ignored) {
                // Preserve the visible conversation until the next complete snapshot.
            } finally {
                main.post(() -> {
                    if (visible) {
                        main.removeCallbacks(poll);
                        main.postDelayed(poll, 650);
                    }
                });
            }
        });
    }

    private void submit(String command, String text) {
        if (sending) return;
        sending = true;
        render();
        io.execute(() -> {
            try {
                boolean accepted = agent.submit(command, text);
                AgentFiles.Snapshot next = agent.read();
                main.post(() -> {
                    if (isDestroyed()) return;
                    sending = false;
                    snapshot = next;
                    if (!accepted && command.equals("session")) switchingSession = "";
                    if (accepted && (command.equals("task") || command.equals("steer")) && prompt.getText().toString().equals(text)) {
                        prompt.setText("");
                    }
                    render();
                    if (!accepted) notifyUser(local("上一条请求仍在等待", "The previous request is waiting"));
                });
            } catch (IOException error) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    sending = false;
                    if (command.equals("session")) switchingSession = "";
                    render();
                    notifyUser(local("无法写入请求", "Could not write the request"));
                });
            }
        });
    }

    private void render() {
        boolean pending = sending || snapshot.pending;
        boolean failed = snapshot.status.equals("ERROR");
        boolean signedIn = snapshot.account.equals("signed_in");
        setText(account, signedIn ? local("Codex 已登录", "Codex signed in")
                : snapshot.account.equals("signed_out") ? local("Codex 未登录", "Codex signed out")
                : local("账户状态未知", "Account status unknown"));
        account.setBackground(shape(signedIn ? SKY : TINT, 20));
        renderWeeklyQuota();
        setText(status, pending ? local("等待响应", "Waiting") : statusLabel(snapshot.status));
        status.setTextColor(failed && !pending ? ERROR : MUTED);
        String code = signedIn ? "" : snapshot.deviceCode;
        int deviceVisibility = code.isEmpty() ? View.GONE : View.VISIBLE;
        if (devicePanel.getVisibility() != deviceVisibility) devicePanel.setVisibility(deviceVisibility);
        setText(deviceCode, code);
        login.setVisibility(signedIn ? View.GONE : View.VISIBLE);
        boolean active = active();
        login.setEnabled(!pending && !active);
        newChat.setEnabled(!pending && !active);
        boolean steering = snapshot.status.equals("RUNNING task");
        stop.setVisibility(active ? View.VISIBLE : View.GONE);
        run.setEnabled(!pending && (!active || steering));
        setText(run, steering ? local("更新任务", "Update") : local("发送", "Send"));
        boolean listening = VoiceSessionService.isRunning();
        voice.setEnabled(pressingVoice || (signedIn && !listening && (!active || steering)));
        voiceControls.setVisibility(listening && !VoiceSessionService.isHoldToTalk() ? View.VISIBLE : View.GONE);
        boolean realtime = VoiceSessionService.isRealtimeActive();
        setText(voice, VoiceSessionService.isHoldToTalk() ? local("本地收音", "Local voice")
                : listening ? (VoiceSessionService.isMuted() ? local("已静音", "Muted")
                    : realtime ? local("云端语音", "Cloud voice") : local("收音中", "Listening"))
                : local("语音会话", "Voice"));
        if (listening) {
            setText(mute, VoiceSessionService.isMuted() ? local("恢复收音", "Unmute") : local("静音", "Mute"));
            setText(speaker, realtime ? local("语音设置", "Voice settings")
                    : VoiceSessionService.speakerEnabled() ? local("关闭播报", "Voice off") : local("开启播报", "Voice on"));
        }
        stop.setEnabled(!pending && (snapshot.status.equals("RUNNING task") || snapshot.status.equals("RUNNING login")));
        renderModelControls();
        renderSessions();
    }

    private void renderWeeklyQuota() {
        if (weeklyQuotaPanel == null) return;
        boolean show = snapshot.account.equals("signed_in") && weeklyUsage.available;
        weeklyQuotaPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        int used = weeklyUsage.usedForDisplay();
        int remaining = weeklyUsage.remainingForDisplay();
        String summary = english
                ? used + "% used · " + remaining + "% left"
                : "已用 " + used + "% · 剩余 " + remaining + "%";
        setText(weeklyQuotaSummary, summary);
        weeklyQuotaProgress.setProgress(used);
        setText(weeklyQuotaReset, local("重置于 ", "Resets ") + weeklyUsage.resetDate(english)
                + local(" (上海时间)", " (Shanghai time)"));
    }

    private boolean active() {
        return snapshot.status.startsWith("RUNNING ") || snapshot.status.equals("STOPPING");
    }

    private String statusLabel(String value) {
        switch (value) {
            case "READY": return local("待命", "Ready");
            case "RUNNING login": return local("等待登录", "Signing in");
            case "RUNNING status": return local("正在检查", "Checking");
            case "RUNNING task": return local("任务执行中", "Running task");
            case "RUNNING model": return local("切换模型中", "Changing model");
            case "RUNNING models": return local("正在刷新列表", "Refreshing models");
            case "RUNNING session": return local("正在切换会话", "Switching conversation");
            case "RUNNING sessions": return local("正在读取会话", "Reading conversations");
            case "STOPPING": return local("正在停止", "Stopping");
            case "STOPPED": return local("已停止", "Stopped");
            case "DONE login": return local("登录操作完成", "Sign-in finished");
            case "DONE status": return local("状态已刷新", "Status refreshed");
            case "DONE task": return local("任务完成", "Task complete");
            case "DONE newchat": return local("新对话已开启", "New chat ready");
            case "DONE speed": return local("模型速度已更新", "Model speed updated");
            case "DONE effort": return local("思考强度已更新", "Effort updated");
            case "DONE model": return local("模型已更新", "Model updated");
            case "DONE models": return local("已请求刷新列表", "Model refresh requested");
            case "DONE session": return local("会话已切换", "Conversation switched");
            case "DONE sessions": return local("已请求会话列表", "Conversations requested");
            case "ERROR": return local("执行出错", "Error");
            case "": return local("等待服务", "Awaiting agent");
            default: return local("服务运行中", "Agent online");
        }
    }

    private void copyDeviceCode() {
        if (deviceCode.length() == 0) return;
        ClipData data = ClipData.newPlainText("ChatGPT device code", deviceCode.getText());
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        ClipDescription description = data.getDescription();
        description.setExtras(extras);
        getSystemService(ClipboardManager.class).setPrimaryClip(data);
        notifyUser(local("已复制验证码", "Device code copied"));
    }

    private void openDevicePage() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(DEVICE_URL)));
        } catch (ActivityNotFoundException error) {
            notifyUser(local("内嵌系统中没有可打开链接的浏览器", "No browser can open the link in the Guest"));
        }
    }

    private void buttons(LinearLayout parent, Button first, Button second) {
        LinearLayout actions = row();
        LinearLayout.LayoutParams start = new LinearLayout.LayoutParams(0, dp(46), 1);
        start.rightMargin = dp(8);
        actions.addView(first, start);
        actions.addView(second, new LinearLayout.LayoutParams(0, dp(46), 1));
        addTop(parent, actions, 8);
    }

    private void addTop(LinearLayout parent, View content, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(content, params);
    }

    private Button button(String text, int background, int foreground) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(13);
        button.setTextColor(new ColorStateList(new int[][] {
                {-android.R.attr.state_enabled}, {}
        }, new int[] {foreground & 0x00ffffff | 0x66000000, foreground}));
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22808080),
                shape(background, 12), null));
        button.setPadding(dp(5), 0, dp(5), 0);
        return button;
    }

    private TextView label(String text, int size, int color, boolean strong) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(color);
        if (strong) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private void setText(TextView target, String value) {
        if (!target.getText().toString().equals(value)) target.setText(value);
    }

    private String local(String chinese, String translation) {
        return english ? translation : chinese;
    }

    private void notifyUser(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int amount) {
        return Math.round(amount * getResources().getDisplayMetrics().density);
    }
}

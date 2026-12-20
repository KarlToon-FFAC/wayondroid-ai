package ai.agentos.nativeprobe;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.system.Os;
import android.system.OsConstants;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.*;

public final class MainActivity extends Activity {
    interface GuideStartCallback { void done(boolean started, String errorMessage); }
    private static final int INK=0xff152641, BLUE=0xff2054c4, MUTE=0xff526581, BG=0xfff0f4fa;
    private static final int GREEN=0xff087055, RED=0xffa13e28;
    private static final int REQ_CHAT_MIC_PERMISSION = 202;
    private static final int REQ_CALL_MIC_PERMISSION = 203;
    private static final long GUIDE_STOP_TIMEOUT_MS = 10_000L;
    private static final long DICTATE_TIMEOUT_MS = 25_000L;
    private static final String VOICE_IDLE_HINT = "单次语音转写后发送 · 持续通话独立开启（无屏幕能力）";
    private static final String[] OPS={"selftest","version","android","network","server","mcp","registry","account","models"};
    private static final String[] NAMES={"运行环境","Codex 版本","系统网络","运行时 HTTPS","App Server","MCP 工具","工具注册","账户状态","模型列表"};
    private final Map<String,Button> buttons=new HashMap<>();
    private final Map<String,String> titles=new HashMap<>();
    private final ArrayDeque<String> queue=new ArrayDeque<>();
    private final ArrayDeque<String> log=new ArrayDeque<>();
    private enum AccountState {
        UNKNOWN, CHECKING, AUTHENTICATED, LOGIN_REQUIRED, LOGGING_IN, LOGIN_FAILED, ACCOUNT_ERROR, STOPPED
    }
    private enum AutoStartup {
        NONE, WAIT_ACCOUNT, WAIT_RESUME, WAIT_STOP
    }
    private enum VoiceState {
        IDLE, RECORDING, TRANSCRIBING
    }
    private RuntimeHost runtime;
    private TextView status, output, secret, steps, progress, accountStatus, heroAccount, loginHint, guideDesc, voiceStatus, lastTranscript;
    private LinearLayout loginActions, refreshRow, guideActiveActions, diagContent;
    private EditText prompt;
    private Button orbBtn;
    private void toggleOrb(){
        if(DesktopService.isRunning()){
            DesktopService.stop(this);
            orbBtn.setText("开启悬浮球");
            return;
        }
        if(!DesktopService.canStart(this)){
            pendingOrbStart=true;
            try{startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:"+getPackageName())));}
            catch(RuntimeException e){pendingOrbStart=false;}
            return;
        }
        beginOrbStart();
    }
    private static final int REQ_ORB_MIC_PERMISSION = 204;
    private boolean pendingOrbStart, awaitingOrbMic, orbStopPending;
    private final Runnable orbStopTimeout=()->{
        if(!orbStopPending)return;
        orbStopPending=false;
        DesktopService.mainRuntimeStopped(false);
    };
    /** Optional mic consent is separate from the orb itself: text-only works without it. */
    private void beginOrbStart(){
        if(isFinishing()||isDestroyed()||DesktopService.isRunning())return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("开启悬浮球")
                .setMessage("悬浮球可仅用文字，也可在你手动点击时使用麦克风语音。启用语音后，你手动点击麦克风时，音频会通过你已登录的 ChatGPT 上传到云端转写或通话，不使用本地识别。是否同时授权麦克风？")
                .setPositiveButton("启用语音",(d,w)->{
                    if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){
                        startOrb(true);
                    }else{
                        awaitingOrbMic=true;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQ_ORB_MIC_PERMISSION);
                    }
                })
                .setNegativeButton("仅文字",(d,w)->startOrb(false))
                .show();
    }
    private void startOrb(boolean mic){
        if(DesktopService.start(this,mic)){
            if(orbBtn!=null)orbBtn.setText("关闭悬浮球");
            if(!mic)toast("悬浮球为仅文字模式");
        }else toast("未能开启悬浮球");
    }
    /** Called when the orb needs Main's daemon released. */
    private void stopRuntimeForOrb(){
        if(runtime==null||isDestroyed()){DesktopService.mainRuntimeStopped(true);return;}
        orbStopPending=true;
        mainHandler.removeCallbacks(orbStopTimeout);
        mainHandler.postDelayed(orbStopTimeout,8000);
        runtime.start("stop","");
    }
    private boolean mainBusyForOrb(){
        return !current.isEmpty()||dictateInFlight||callActive()||voiceState!=VoiceState.IDLE||pendingGuideStart||batch;
    }
    private boolean guardOrbChatIdle(){
        if(DesktopService.chatBusy()){
            toast("悬浮球任务进行中，请先在悬浮球中停止");
            return false;
        }
        return true;
    }
    private Button browser, run, loginBtn, refreshAccount, guideOpenBtn, guideViewBtn, guideStopBtn, voiceBtn, callBtn, diagToggleBtn;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean diagExpanded;
    private boolean activityResumed;
    private boolean mainStarted;
    private ClipRecorder clipRecorder;
    private MainVoiceCall voiceCall;
    private AlertDialog voiceConsentDialog;
    private AlertDialog callConsentDialog;
    private VoiceState voiceState = VoiceState.IDLE;
    private boolean callEnding;
    private int voiceGeneration;
    private int activeDictateGen;
    private boolean dictateInFlight;
    private boolean voiceConsentGranted;
    private boolean callConsentGranted;
    private boolean awaitingMicPermission;
    private boolean awaitingCallMicPermission;
    private boolean startVoiceOnResume;
    private boolean startCallOnResume;
    private final Runnable dictateTimeout = this::onDictateTimeout;
    private boolean pendingGuideStart;
    private String pendingGuidePackage = "";
    private boolean pendingGuideMode;
    private GuideStartCallback pendingGuideCallback;
    private boolean showingGuideStatus;
    private final Runnable guideStopTimeout = this::onGuideStopTimeout;
    private AccountState accountState = AccountState.UNKNOWN;
    private String accountCode = "";
    private boolean hasDeviceCode;
    private boolean autoAccountChecked;
    private AutoStartup autoStartup = AutoStartup.NONE;
    private boolean autoResumeTried;
    private String autoFinalStatus = "";
    private String autoFinalProgress = "";
    private String current="";
    private long began;
    private boolean batch;
    private int count;
    private int errors;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private GradientDrawable bg(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    private LinearLayout column(LinearLayout parent){
        LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);
        if(parent!=null){
            v.setPadding(dp(14),dp(12),dp(14),dp(12));v.setBackground(bg(Color.WHITE,19));
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(14);parent.addView(v,p);
        }
        return v;
    }
    private LinearLayout row(LinearLayout parent){
        LinearLayout r=new LinearLayout(this);parent.addView(r,-1,-2);return r;
    }
    private TextView label(LinearLayout parent,String s,int size,int color,boolean bold){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(color);
        if(bold)t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(3),dp(4),dp(3),dp(5));t.setLineSpacing(dp(2),1);parent.addView(t,-1,-2);return t;
    }
    private Button action(LinearLayout row,String title,Runnable listener,boolean primary){
        Button b=new Button(this);b.setAllCaps(false);b.setText(title);b.setTextSize(14);
        b.setPadding(4,0,4,0);b.setMinWidth(0);b.setTextColor(primary?Color.WHITE:BLUE);
        b.setBackground(bg(primary?BLUE:0xffedf3ff,12));b.setElevation(0);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,dp(46),1);
        p.setMargins(dp(3),dp(4),dp(3),dp(4));row.addView(b,p);b.setOnClickListener(v->listener.run());return b;
    }

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setDecorFitsSystemWindows(false);
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(BG);scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((v,insets)->{
            Insets i=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(i.left,i.top,i.right,i.bottom);return insets;
        });
        LinearLayout page=column(null);page.setPadding(dp(15),dp(10),dp(15),dp(24));
        page.setFocusableInTouchMode(true);page.requestFocus();scroll.addView(page);

        LinearLayout hero=new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout heroLeft=new LinearLayout(this);
        heroLeft.setOrientation(LinearLayout.VERTICAL);
        TextView appTitle=new TextView(this);
        appTitle.setText("AgentOS");
        appTitle.setTextSize(26);
        appTitle.setTextColor(INK);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        heroLeft.addView(appTitle,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout heroMeta=new LinearLayout(this);
        heroMeta.setOrientation(LinearLayout.HORIZONTAL);
        heroMeta.setGravity(Gravity.CENTER_VERTICAL);
        heroAccount=new TextView(this);
        heroAccount.setText("待确认");
        heroAccount.setTextSize(12);
        heroAccount.setTextColor(MUTE);
        heroAccount.setTypeface(Typeface.DEFAULT_BOLD);
        heroMeta.addView(heroAccount,new LinearLayout.LayoutParams(-2,-2));
        TextView sep=new TextView(this);
        sep.setText("  ·  ");
        sep.setTextSize(12);
        sep.setTextColor(MUTE);
        heroMeta.addView(sep,new LinearLayout.LayoutParams(-2,-2));
        status=new TextView(this);
        status.setText("待命");
        status.setTextSize(12);
        status.setTextColor(MUTE);
        status.setSingleLine(true);
        heroMeta.addView(status,new LinearLayout.LayoutParams(-2,-2));
        LinearLayout.LayoutParams metaLp=new LinearLayout.LayoutParams(-1,-2);
        metaLp.topMargin=dp(2);
        heroLeft.addView(heroMeta,metaLp);
        hero.addView(heroLeft,new LinearLayout.LayoutParams(0,-2,1));
        Button stopBtn=new Button(this);
        stopBtn.setAllCaps(false);
        stopBtn.setText("停止");
        stopBtn.setContentDescription("停止所有进程");
        stopBtn.setTextSize(14);
        stopBtn.setTextColor(RED);
        stopBtn.setBackground(bg(0xffffece8,12));
        stopBtn.setElevation(0);
        stopBtn.setMinWidth(0);
        stopBtn.setPadding(dp(14),0,dp(14),0);
        stopBtn.setOnClickListener(v->stop());
        hero.addView(stopBtn,new LinearLayout.LayoutParams(-2,dp(38)));
        page.addView(hero,new LinearLayout.LayoutParams(-1,-2));

        LinearLayout chat=column(page);
        output=label(chat,"",14,INK,false);output.setMaxLines(14);output.setVerticalScrollBarEnabled(true);
        output.setMovementMethod(new android.text.method.ScrollingMovementMethod());
        prompt=new EditText(this);prompt.setHint("输入消息");prompt.setTextSize(15);prompt.setTextColor(INK);
        prompt.setMaxLines(4);prompt.setSaveEnabled(false);prompt.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);chat.addView(prompt,-1,-2);
        LinearLayout ops=row(chat);
        action(ops,"发送",()->submit("chat"),true);action(ops,"追加",()->submit("steer"),false);
        action(ops,"中断",()->{if(guardVoiceAndGuideIdle())runtime.start("interrupt","");},false);action(ops,"恢复",()->single("resume"),false);
        LinearLayout voiceRow=row(chat);
        voiceBtn=action(voiceRow,"单次语音",this::onVoiceButtonTap,true);
        callBtn=action(voiceRow,"持续通话",this::onCallButtonTap,true);
        callBtn.setBackground(bg(GREEN,12));
        voiceStatus=label(chat,VOICE_IDLE_HINT,12,MUTE,false);
        lastTranscript=label(chat,"",13,INK,false);
        lastTranscript.setSaveEnabled(false);
        lastTranscript.setVisibility(View.GONE);

        LinearLayout guideCard=column(page);
        guideCard.setBackground(bg(0xffeef4ff,19));
        label(guideCard,getString(R.string.guide_card_eyebrow),11,BLUE,true);
        label(guideCard,getString(R.string.guide_card_title),19,INK,true);
        guideDesc=label(guideCard,getString(R.string.guide_card_desc_idle),13,MUTE,false);
        guideOpenBtn=action(row(guideCard),getString(R.string.guide_card_open_btn),this::openGuideSetup,true);
        guideActiveActions=row(guideCard);
        guideViewBtn=action(guideActiveActions,getString(R.string.guide_card_view_btn),()->GuideSetup.show(this),false);
        guideStopBtn=action(guideActiveActions,getString(R.string.guide_card_stop_btn),this::stopActiveGuide,false);
        guideStopBtn.setTextColor(RED);
        guideStopBtn.setBackground(bg(0xffffece8,12));
        orbBtn=action(row(guideCard),"开启悬浮球",this::toggleOrb,false);
        label(guideCard,"开启后回到桌面即可看到悬浮球",12,MUTE,false);

        LinearLayout login=column(page);
        label(login,"ChatGPT 账户",17,INK,true);
        accountStatus=label(login,"状态待确认",14,MUTE,true);
        loginHint=label(login,"尚未确认当前账户状态，请点击刷新状态查询。",13,MUTE,false);
        loginActions=row(login);
        loginBtn=action(loginActions,"获取设备码",()->single("login"),true);
        browser=action(loginActions,"打开授权页",()->{
            try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse("https://auth.openai.com/codex/device")));}
            catch(Exception e){toast("请用浏览器打开 auth.openai.com/codex/device");}
        },false);
        refreshRow=row(login);
        refreshAccount=action(refreshRow,"刷新状态",()->single("account"),false);
        secret=label(login,"",17,BLUE,true);secret.setVisibility(View.GONE);
        secret.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        LinearLayout diagCard=column(page);
        label(diagCard,"开发者诊断",17,INK,true);
        label(diagCard,"自检会访问官方服务，不登录、不发起模型对话。仅记录步骤、状态码和耗时。",12,MUTE,false);
        diagToggleBtn=action(row(diagCard),"展开开发者诊断 ▾",this::toggleDiagnostics,false);
        diagContent=new LinearLayout(this);
        diagContent.setOrientation(LinearLayout.VERTICAL);
        diagContent.setVisibility(View.GONE);
        diagCard.addView(diagContent,new LinearLayout.LayoutParams(-1,-2));
        label(diagContent,"P0-B  ·  ARM64  ·  Android "+Build.VERSION.RELEASE+"  ·  "+(Os.sysconf(OsConstants._SC_PAGESIZE)/1024)+" KiB 页  ·  普通应用权限",12,MUTE,false);
        label(diagContent,"GPT‑6.1 Terra / 标准 · 仅开放本机状态查询，指定模型不可用时停止。",12,MUTE,false);
        progress=label(diagContent,"",12,MUTE,false);
        action(row(diagContent),"验证对话 · 发送一次短消息",()->{
            if(free()){output.setText("");start("chat","请只回答：原生验证成功");}
        },false);
        LinearLayout diagActions=row(diagContent);
        run=action(diagActions,"开始基础自检",this::suite,true);
        action(diagActions,"导出脱敏结果",this::export,false);
        label(diagContent,"分项验证",15,INK,true);
        for(int i=0;i<OPS.length;i+=2){
            LinearLayout row=row(diagContent);
            for(int j=i;j<Math.min(OPS.length,i+2);j++){
                final String op=OPS[j];titles.put(op,NAMES[j]);
                buttons.put(op,action(row,NAMES[j],()->single(op),false));
            }
        }
        label(diagContent,"本次诊断",15,INK,true);
        label(diagContent,"仅记录步骤、状态码和耗时。对话、语音内容、账号及设备码不导出。",12,MUTE,false);
        steps=label(diagContent,"还没有测试记录",12,MUTE,false);steps.setTypeface(Typeface.MONOSPACE);

        setContentView(scroll);
        WindowInsetsController bars=getWindow().getInsetsController();
        if(bars!=null)bars.setSystemBarsAppearance(WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        runtime=new RuntimeHost(this,(op,stateName,code,text)->runOnUiThread(()->accept(op,stateName,code,text)));
        DesktopService.setMainStopper(this::stopRuntimeForOrb);
        voiceCall=new MainVoiceCall(
                this,
                runtime,
                msg->{
                    String shown=formatCallStatus(msg);
                    int color=(shown.startsWith("通话未启动")||shown.startsWith("通话已中断")||shown.startsWith("通话未能"))
                            ?RED:(callActive()?BLUE:MUTE);
                    setVoiceStatus(shown,color);
                },
                this::onVoiceCallDone
        );
        renderAccount();
        renderGuideCard();
        renderVoiceUi();
        if(!autoAccountChecked&&!isGuideBusy()){
            autoAccountChecked=true;
            autoStartup=AutoStartup.WAIT_ACCOUNT;
            start("account","");
        }else if(isGuideBusy()){
            autoAccountChecked=true;
            showingGuideStatus=true;
            status.setText(getString(R.string.guide_card_title)+" · 进行中");
            progress.setText(getString(R.string.guide_toast_busy_active));
        }
    }
    @Override protected void onResume(){
        super.onResume();
        if(orbBtn!=null) orbBtn.setText(DesktopService.isRunning()?"关闭悬浮球":"开启悬浮球");
        activityResumed=true;
        if(pendingOrbStart){
            pendingOrbStart=false;
            if(DesktopService.canStart(this))beginOrbStart();
        }
        renderAccount();
        renderGuideCard();
        renderVoiceUi();
        GuideSetup.refreshIfShowing();
        if(startVoiceOnResume){
            startVoiceOnResume=false;
            beginVoiceCapture();
        }else if(startCallOnResume){
            startCallOnResume=false;
            beginVoiceCall();
        }
    }
    @Override protected void onStart(){
        super.onStart();
        mainStarted=true;
        DesktopService.mainState(true,mainBusyForOrb());
    }
    @Override protected void onStop(){
        mainStarted=false;
        DesktopService.mainState(false,mainBusyForOrb());
        super.onStop();
    }
    @Override protected void onPause(){
        activityResumed=false;
        revokeVoice(voiceState==VoiceState.IDLE?"":"已离开页面，已取消单次语音",!awaitingMicPermission);
        revokeCall(callActive()?"已离开页面，通话已结束":"",!awaitingCallMicPermission);
        super.onPause();
    }
    private boolean callActive(){
        return voiceCall!=null&&voiceCall.active();
    }
    private boolean guardVoiceAndGuideIdle(){
        if(!guardGuideIdle())return false;
        if(callActive()){
            toast("持续通话进行中，请先结束通话");
            return false;
        }
        return true;
    }
    private void openGuideSetup(){
        if(voiceState!=VoiceState.IDLE){
            toast("单次语音进行中，请先结束或取消");
            return;
        }
        if(dictateInFlight){
            toast("上一条语音仍在结束，请稍候（或点停止所有进程）");
            return;
        }
        if(callActive()){
            toast("持续通话进行中，请先结束通话");
            return;
        }
        GuideSetup.show(this);
    }
    private void onVoiceCallDone(){
        callEnding=false;
        renderVoiceUi();
    }
    private void toggleDiagnostics(){
        diagExpanded=!diagExpanded;
        if(diagContent!=null)diagContent.setVisibility(diagExpanded?View.VISIBLE:View.GONE);
        if(diagToggleBtn!=null)diagToggleBtn.setText(diagExpanded?"收起开发者诊断 ▴":"展开开发者诊断 ▾");
    }
    private void setVoiceStatus(String msg,int color){
        if(voiceStatus!=null){
            voiceStatus.setText(msg);
            voiceStatus.setTextColor(color);
        }
    }
    private void setLastTranscript(String transcript){
        if(lastTranscript==null)return;
        if(transcript==null||transcript.isEmpty()){
            lastTranscript.setText("");
            lastTranscript.setVisibility(View.GONE);
        }else{
            lastTranscript.setText("你  "+transcript);
            lastTranscript.setVisibility(View.VISIBLE);
        }
    }
    private void clearLastTranscript(){
        setLastTranscript("");
    }
    private void clearDrainingNoticeIfIdle(){
        if(!dictateInFlight&&voiceState==VoiceState.IDLE&&!callActive()&&voiceStatus!=null){
            String s=voiceStatus.getText()==null?"":voiceStatus.getText().toString();
            if(s.contains("正在等待上一条语音结束")||s.contains("仍在结束")){
                setVoiceStatus(VOICE_IDLE_HINT,MUTE);
            }
        }
    }
    private String formatCallStatus(String msg){
        if(msg==null||msg.isEmpty())return "";
        if(!msg.startsWith("通话失败："))return msg;
        String code=msg.substring("通话失败：".length());
        switch(code){
            case "login_required":
            case "non_chatgpt_auth_rejected":
            case "account_unavailable":
                return "通话未启动，请先登录 ChatGPT 账户。";
            case "terra_unavailable":
            case "terra_standard_not_confirmed":
                return "通话未启动，当前账户暂不支持指定模型。";
            case "runtime_busy":
                return "通话未启动，请等待当前任务完成后重试。";
            case "runtime_io_failure":
            case "runtime_setup_failed":
            case "pipe_closed":
                return "通话已中断，运行环境异常，请重试。";
            case "invalid_installed_elf":
                return "通话已中断，应用运行组件异常。";
            case "stop_failed":
                return "通话未能正常结束，请点击「停止所有进程」重试。";
            default:
                if(code.startsWith("exit_"))return "通话已中断，后台进程已退出，请重试。";
                return "通话未能完成，请检查网络或账户登录后重试。";
        }
    }
    private void renderVoiceUi(){
        if(voiceBtn==null||callBtn==null||voiceStatus==null)return;
        boolean guideBusy=isGuideBusy();
        boolean calling=callActive();
        boolean draining=dictateInFlight&&voiceState==VoiceState.IDLE;
        switch(voiceState){
            case RECORDING:
                voiceBtn.setText("结束录音");
                voiceBtn.setTextColor(Color.WHITE);
                voiceBtn.setBackground(bg(RED,12));
                voiceBtn.setEnabled(true);
                voiceBtn.setAlpha(1f);
                break;
            case TRANSCRIBING:
                voiceBtn.setText("取消转写");
                voiceBtn.setTextColor(RED);
                voiceBtn.setBackground(bg(0xffffece8,12));
                voiceBtn.setEnabled(true);
                voiceBtn.setAlpha(1f);
                break;
            default:
                boolean voiceEnabled=!guideBusy&&!calling&&!draining;
                voiceBtn.setText("单次语音");
                voiceBtn.setTextColor(Color.WHITE);
                voiceBtn.setBackground(bg(BLUE,12));
                voiceBtn.setEnabled(voiceEnabled);
                voiceBtn.setAlpha(voiceEnabled?1f:0.55f);
                break;
        }
        if(calling){
            if(callEnding){
                callBtn.setText("正在结束通话…");
                callBtn.setTextColor(MUTE);
                callBtn.setBackground(bg(0xffedf3ff,12));
                callBtn.setEnabled(false);
                callBtn.setAlpha(0.7f);
            }else{
                callBtn.setText("结束通话");
                callBtn.setTextColor(Color.WHITE);
                callBtn.setBackground(bg(RED,12));
                callBtn.setEnabled(true);
                callBtn.setAlpha(1f);
            }
        }else{
            boolean callEnabled=!guideBusy&&voiceState==VoiceState.IDLE&&!draining;
            callBtn.setText("持续通话");
            callBtn.setTextColor(Color.WHITE);
            callBtn.setBackground(bg(GREEN,12));
            callBtn.setEnabled(callEnabled);
            callBtn.setAlpha(callEnabled?1f:0.55f);
        }
    }
    private void onCallButtonTap(){
        if(callActive()){
            if(callEnding)return;
            callEnding=true;
            setVoiceStatus("正在结束通话…",MUTE);
            renderVoiceUi();
            voiceCall.stop();
            return;
        }
        if(!guardGuideIdle())return;
        if(voiceState!=VoiceState.IDLE){
            toast("单次语音进行中，请先结束或取消");
            return;
        }
        if(dictateInFlight){
            toast("上一条语音仍在结束，请稍候（或点停止所有进程）");
            return;
        }
        if(batch||!current.isEmpty()){
            toast("请等待当前步骤完成，或点击停止所有进程");
            return;
        }
        if(!callConsentGranted){
            showCallConsentDialog();
            return;
        }
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            awaitingCallMicPermission=true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQ_CALL_MIC_PERMISSION);
            return;
        }
        beginVoiceCall();
    }
    private void showCallConsentDialog(){
        if(isFinishing()||isDestroyed())return;
        if(callConsentDialog!=null&&callConsentDialog.isShowing())return;
        AlertDialog dialog=new AlertDialog.Builder(this)
                .setTitle("开启持续通话")
                .setMessage("持续通话会与 ChatGPT 建立独立实时双向语音连接，连接就绪后才打开麦克风。普通对话模式下不开启无障碍，也无任何截图或屏幕操作能力。\n\n与单次语音相互独立，不会自动切换。离开页面、点击停止或结束通话会立即关闭音频。")
                .setNegativeButton("取消",null)
                .setPositiveButton("同意并开始通话",(d,w)->{
                    if(isFinishing()||isDestroyed()||!guardGuideIdle())return;
                    if(voiceState!=VoiceState.IDLE){
                        toast("单次语音进行中，请先结束或取消");
                        return;
                    }
                    if(dictateInFlight){
                        toast("上一条语音仍在结束，请稍候（或点停止所有进程）");
                        return;
                    }
                    if(batch||!current.isEmpty()){
                        toast("请等待当前步骤完成，或点击停止所有进程");
                        return;
                    }
                    callConsentGranted=true;
                    if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
                        awaitingCallMicPermission=true;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQ_CALL_MIC_PERMISSION);
                        return;
                    }
                    if(activityResumed)beginVoiceCall();
                    else startCallOnResume=true;
                })
                .create();
        callConsentDialog=dialog;
        dialog.setOnDismissListener(d->{if(callConsentDialog==dialog)callConsentDialog=null;});
        dialog.show();
        Window window=dialog.getWindow();
        if(window!=null)window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private void beginVoiceCall(){
        if(isFinishing()||isDestroyed()||!activityResumed||isGuideBusy()||!callConsentGranted)return;
        if(!guardOrbChatIdle())return;
        if(voiceCall==null||callActive()||voiceState!=VoiceState.IDLE||dictateInFlight)return;
        if(batch||!current.isEmpty()){
            setVoiceStatus("当前正在执行其他步骤，暂不能开始通话。",MUTE);
            return;
        }
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            setVoiceStatus("未授予麦克风权限，仍可直接输入文字。",MUTE);
            return;
        }
        callEnding=false;
        voiceCall.start();
        renderVoiceUi();
    }
    private void revokeCall(String statusMsg,boolean revokeConsent){
        callEnding=false;
        if(voiceCall!=null&&voiceCall.active()){
            voiceCall.close();
        }
        if(revokeConsent){
            callConsentGranted=false;
            awaitingCallMicPermission=false;
            startCallOnResume=false;
            if(callConsentDialog!=null&&callConsentDialog.isShowing()){
                try{callConsentDialog.dismiss();}catch(Exception ignored){}
            }
        }
        if(statusMsg!=null&&!statusMsg.isEmpty()){
            setVoiceStatus(statusMsg,MUTE);
        }
        renderVoiceUi();
    }
    private void onVoiceButtonTap(){
        if(voiceState==VoiceState.RECORDING){
            ClipRecorder r=clipRecorder;
            if(r!=null){
                voiceBtn.setText("正在结束录音…");
                voiceBtn.setEnabled(false);
                voiceBtn.setAlpha(0.7f);
                r.finish();
            }
            return;
        }
        if(voiceState==VoiceState.TRANSCRIBING){
            revokeVoice("已取消语音转写",false);
            return;
        }
        if(!guardVoiceAndGuideIdle())return;
        if(dictateInFlight){
            toast("上一条语音仍在结束，请稍候（或点停止所有进程）");
            return;
        }
        if(batch||(!current.isEmpty()&&!"chat".equals(current))){
            toast("请等待当前步骤完成，或点击停止所有进程");
            return;
        }
        if(!voiceConsentGranted){
            showVoiceConsentDialog();
            return;
        }
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            awaitingMicPermission=true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQ_CHAT_MIC_PERMISSION);
            return;
        }
        beginVoiceCapture();
    }
    private void showVoiceConsentDialog(){
        if(isFinishing()||isDestroyed())return;
        if(voiceConsentDialog!=null&&voiceConsentDialog.isShowing())return;
        AlertDialog dialog=new AlertDialog.Builder(this)
                .setTitle("开启单次语音输入")
                .setMessage("单次语音将录音（最长 30 秒，24 kHz 单声道）提交至 ChatGPT 云端转写，转写完成后自动作为消息发送；若当前正在回复，则作为追加指令发送。不会清空输入框里的手动草稿。\n\n与持续通话相互独立，不会自动切换。继续前需要麦克风权限，仅在你点击后录音，离开页面或点击停止会立即取消。")
                .setNegativeButton("取消",null)
                .setPositiveButton("同意并开始录音",(d,w)->{
                    if(isFinishing()||isDestroyed()||!guardVoiceAndGuideIdle())return;
                    if(dictateInFlight){
                        toast("上一条语音仍在结束，请稍候（或点停止所有进程）");
                        return;
                    }
                    voiceConsentGranted=true;
                    if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
                        awaitingMicPermission=true;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},REQ_CHAT_MIC_PERMISSION);
                        return;
                    }
                    if(activityResumed)beginVoiceCapture();
                    else startVoiceOnResume=true;
                })
                .create();
        voiceConsentDialog=dialog;
        dialog.setOnDismissListener(d->{if(voiceConsentDialog==dialog)voiceConsentDialog=null;});
        dialog.show();
        Window window=dialog.getWindow();
        if(window!=null)window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private void beginVoiceCapture(){
        if(isFinishing()||isDestroyed()||!activityResumed||isGuideBusy()||!voiceConsentGranted)return;
        if(!guardOrbChatIdle())return;
        if(voiceState!=VoiceState.IDLE||callActive()||dictateInFlight)return;
        if(batch||(!current.isEmpty()&&!"chat".equals(current))){
            setVoiceStatus("当前正在执行其他步骤，暂不能开始录音。",MUTE);
            return;
        }
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            setVoiceStatus("未授予麦克风权限，仍可直接输入文字。",MUTE);
            return;
        }
        if(clipRecorder!=null){
            clipRecorder.cancel();
            clipRecorder=null;
        }
        final int gen=++voiceGeneration;
        activeDictateGen=0;
        voiceState=VoiceState.RECORDING;
        setVoiceStatus("正在录音 · 停顿自动结束，或点击「结束录音」",BLUE);
        renderVoiceUi();
        ClipRecorder recorder=new ClipRecorder(
                this,
                base64Pcm->onVoiceClipReady(gen,base64Pcm),
                errMsg->onVoiceClipError(gen,errMsg)
        );
        clipRecorder=recorder;
        recorder.start();
    }
    private void onVoiceClipReady(int gen,String base64Pcm){
        if(gen!=voiceGeneration||voiceState!=VoiceState.RECORDING)return;
        clipRecorder=null;
        if(!activityResumed||isFinishing()||isDestroyed()||isGuideBusy()||!voiceConsentGranted||callActive()){
            voiceState=VoiceState.IDLE;
            voiceGeneration++;
            setVoiceStatus("已取消录音，未提交转写。",MUTE);
            renderVoiceUi();
            return;
        }
        if(base64Pcm==null||base64Pcm.isEmpty()||base64Pcm.length()>RuntimeHost.MAX_DICTATE_CHARS){
            voiceState=VoiceState.IDLE;
            voiceGeneration++;
            setVoiceStatus("录音数据无效，请重试或直接输入文字。",RED);
            renderVoiceUi();
            return;
        }
        if(batch||(!current.isEmpty()&&!"chat".equals(current))){
            voiceState=VoiceState.IDLE;
            voiceGeneration++;
            clearLastTranscript();
            setVoiceStatus("当前正在执行其他步骤，未提交录音。",MUTE);
            renderVoiceUi();
            return;
        }
        if(dictateInFlight){
            voiceState=VoiceState.IDLE;
            voiceGeneration++;
            clearLastTranscript();
            setVoiceStatus("上一条语音仍在结束，请稍候，或点击「停止所有进程」。",MUTE);
            renderVoiceUi();
            return;
        }
        voiceState=VoiceState.TRANSCRIBING;
        activeDictateGen=gen;
        dictateInFlight=true;
        clearLastTranscript();
        setVoiceStatus("正在提交至 ChatGPT 云端转写…",BLUE);
        renderVoiceUi();
        mainHandler.removeCallbacks(dictateTimeout);
        mainHandler.postDelayed(dictateTimeout,DICTATE_TIMEOUT_MS);
        runtime.start("dictate",base64Pcm);
    }
    private void onVoiceClipError(int gen,String errMsg){
        if(gen!=voiceGeneration||voiceState!=VoiceState.RECORDING)return;
        clipRecorder=null;
        voiceState=VoiceState.IDLE;
        voiceGeneration++;
        clearLastTranscript();
        String msg=(errMsg==null||errMsg.trim().isEmpty())?"录音失败，请重试或直接输入文字":errMsg.trim();
        setVoiceStatus(msg,RED);
        renderVoiceUi();
    }
    private void onDictateTimeout(){
        if(voiceState!=VoiceState.TRANSCRIBING||activeDictateGen==0)return;
        revokeVoice("语音转写超时，正在等待上一条语音结束，或点击「停止所有进程」。",false);
    }
    private void revokeVoice(String statusMsg,boolean revokeConsent){
        boolean wasTranscribing=voiceState==VoiceState.TRANSCRIBING||activeDictateGen!=0;
        mainHandler.removeCallbacks(dictateTimeout);
        voiceGeneration++;
        activeDictateGen=0;
        // Intentionally do NOT reset dictateInFlight here; only terminal dictate, stop ok, or runtime failure drains it.
        ClipRecorder r=clipRecorder;
        clipRecorder=null;
        if(r!=null)r.cancel();
        voiceState=VoiceState.IDLE;
        clearLastTranscript();
        if(wasTranscribing&&dictateInFlight&&runtime!=null){
            runtime.start("dictate_stop","");
        }
        if(revokeConsent){
            voiceConsentGranted=false;
            awaitingMicPermission=false;
            startVoiceOnResume=false;
            if(voiceConsentDialog!=null&&voiceConsentDialog.isShowing()){
                try{voiceConsentDialog.dismiss();}catch(Exception ignored){}
            }
        }
        if(statusMsg!=null&&!statusMsg.isEmpty()){
            String shown=(dictateInFlight&&!statusMsg.contains("仍在结束")&&!statusMsg.contains("正在等待上一条语音结束"))
                    ?statusMsg+"（正在等待上一条语音结束，或点「停止所有进程」）"
                    :statusMsg;
            setVoiceStatus(shown,MUTE);
        }
        renderVoiceUi();
    }
    private void handleDictateEvent(String state,String code,String text){
        boolean terminal="ok".equals(state)||"error".equals(state)||"busy".equals(state)||"done".equals(state);
        if(!terminal)return;
        // Drain in-flight flag for ANY terminal dictate reply, even if previously cancelled or timed out.
        dictateInFlight=false;
        if(voiceState!=VoiceState.TRANSCRIBING||activeDictateGen==0||activeDictateGen!=voiceGeneration){
            clearDrainingNoticeIfIdle();
            renderVoiceUi();
            return;
        }
        mainHandler.removeCallbacks(dictateTimeout);
        activeDictateGen=0;
        voiceGeneration++;
        voiceState=VoiceState.IDLE;
        renderVoiceUi();
        if(!activityResumed||isFinishing()||isDestroyed()||isGuideBusy()||!voiceConsentGranted||callActive()){
            clearLastTranscript();
            setVoiceStatus("已取消语音转写，未发送。",MUTE);
            return;
        }
        if("ok".equals(state)&&"transcript_ready".equals(code)){
            String transcript=text==null?"":text.trim();
            if(transcript.isEmpty()||transcript.getBytes(StandardCharsets.UTF_8).length>8192){
                clearLastTranscript();
                setVoiceStatus("未识别到有效语音，请重试或直接输入文字。",RED);
                return;
            }
            if(batch){
                clearLastTranscript();
                setVoiceStatus("当前正在执行自检，未自动发送语音内容。",MUTE);
                return;
            }
            if("chat".equals(current)){
                setLastTranscript(transcript);
                runtime.start("steer",transcript);
                setVoiceStatus("已转写并追加至当前对话。",GREEN);
            }else if(current.isEmpty()){
                setLastTranscript(transcript);
                output.setText("");
                start("chat",transcript);
                setVoiceStatus("已转写并自动发送。",GREEN);
            }else{
                clearLastTranscript();
                setVoiceStatus("当前正在执行其他步骤，未自动发送语音内容。",MUTE);
            }
            return;
        }
        clearLastTranscript();
        setVoiceStatus(dictateErrorMessage(code),RED);
    }
    private String dictateErrorMessage(String code){
        if(code==null)return "语音转写失败，请重试或直接输入文字。";
        switch(code){
            case "dictation_login_required":
                setAccountState(AccountState.LOGIN_REQUIRED,"login_required");
                return "请先登录 ChatGPT 账户后再使用单次语音。";
            case "dictation_unauthorized":
                return "账户授权已失效，请刷新状态或重新登录。";
            case "dictation_empty":
                return "未识别到有效语音，请重试。";
            case "dictation_rate_limited":
                return "请求过于频繁，请稍后重试。";
            case "dictation_timeout":
                return "语音转写超时，请重试。";
            case "dictate_busy":
                return "上一条语音仍在转写，请稍候。";
            case "dictation_connect_failed":
            case "dictation_certificate_failed":
                return "连接转写服务失败，请检查网络。";
            case "dictation_service_unavailable":
                return "转写服务暂时不可用，请稍后重试。";
            case "dictation_audio_invalid":
            case "invalid_text":
            case "payload_too_large":
                return "录音格式无效，请重试或直接输入文字。";
            default:
                return "语音转写失败，请重试或直接输入文字。";
        }
    }
    private boolean isGuideBusy(){
        return pendingGuideStart||GuideSetup.isGuideActive();
    }
    private boolean guardGuideIdle(){
        if(!guardOrbChatIdle())return false;
        if(pendingGuideStart){
            toast(getString(R.string.guide_toast_busy_starting));
            return false;
        }
        if(GuideSetup.isGuideActive()){
            toast(getString(R.string.guide_toast_busy_active));
            return false;
        }
        return true;
    }
    private void stopActiveGuide(){
        GuideService svc=GuideService.current();
        if(svc!=null&&svc.active()){
            svc.stopSession("user_stopped");
            toast(getString(R.string.guide_toast_stopped));
        }
        renderGuideCard();
        GuideSetup.refreshIfShowing();
    }
    private void renderGuideCard(){
        if(guideDesc==null||guideOpenBtn==null||guideActiveActions==null)return;
        GuideService svc=GuideService.current();
        boolean active=svc!=null&&svc.active();
        if(pendingGuideStart){
            guideDesc.setText(getString(R.string.guide_card_desc_starting));
            guideDesc.setTextColor(BLUE);
            guideOpenBtn.setVisibility(View.VISIBLE);
            guideOpenBtn.setEnabled(false);
            guideOpenBtn.setAlpha(0.6f);
            guideActiveActions.setVisibility(View.GONE);
        }else if(active){
            guideDesc.setText(getString(svc.guiding()
                    ?R.string.guide_card_desc_active_guide
                    :R.string.guide_card_desc_active_observe));
            guideDesc.setTextColor(GREEN);
            guideOpenBtn.setVisibility(View.GONE);
            guideActiveActions.setVisibility(View.VISIBLE);
        }else{
            guideDesc.setText(getString(R.string.guide_card_desc_idle));
            guideDesc.setTextColor(MUTE);
            guideOpenBtn.setVisibility(View.VISIBLE);
            guideOpenBtn.setEnabled(true);
            guideOpenBtn.setAlpha(1f);
            guideActiveActions.setVisibility(View.GONE);
            if(showingGuideStatus){
                showingGuideStatus=false;
                if(current.isEmpty()){
                    status.setText("待命");
                    progress.setText("");
                }
            }
        }
        renderVoiceUi();
    }
    void requestStartGuide(String targetPackage,boolean guideMode,GuideStartCallback callback){
        if(isFinishing()||isDestroyed()){
            if(callback!=null)callback.done(false,getString(R.string.guide_err_cancelled));
            return;
        }
        if(DesktopService.chatBusy()){
            if(callback!=null)callback.done(false,"悬浮球任务进行中，请先在悬浮球中停止");
            return;
        }
        if(pendingGuideStart){
            if(callback!=null)callback.done(false,getString(R.string.guide_toast_busy_starting));
            return;
        }
        GuideService svc=GuideService.current();
        if(svc==null){
            if(callback!=null)callback.done(false,getString(R.string.guide_err_a11y_required));
            return;
        }
        if(svc.active()){
            if(callback!=null)callback.done(false,getString(R.string.guide_err_already_active));
            return;
        }
        if(!GuideSetup.isTargetCurrentlyAllowed(this,targetPackage)){
            if(callback!=null)callback.done(false,getString(R.string.guide_err_target_invalid));
            return;
        }
        boolean stopAlreadyInFlight=autoStartup==AutoStartup.WAIT_STOP&&"stop".equals(current);
        revokeVoice("已停止常规语音，准备同屏指导。",true);
        revokeCall("已停止常规通话，准备同屏指导。",true);
        String interrupted=current;
        clearAutoStartup();
        queue.clear();batch=false;clearSecret();
        if("login".equals(interrupted)||accountState==AccountState.LOGGING_IN){
            setAccountState(AccountState.STOPPED,"device_login_stopped");
        }else if("account".equals(interrupted)||accountState==AccountState.CHECKING){
            setAccountState(AccountState.STOPPED,"account_check_stopped");
        }
        pendingGuideStart=true;
        pendingGuidePackage=targetPackage;
        pendingGuideMode=guideMode;
        pendingGuideCallback=callback;
        current="stop";
        began=SystemClock.elapsedRealtime();
        status.setText("正在停止常规进程");
        progress.setText(getString(R.string.guide_card_desc_starting));
        renderGuideCard();
        mainHandler.removeCallbacks(guideStopTimeout);
        mainHandler.postDelayed(guideStopTimeout,GUIDE_STOP_TIMEOUT_MS);
        if(!stopAlreadyInFlight)runtime.start("stop","");
    }
    void cancelPendingGuideStart(){
        cancelPendingGuideStartInternal(true);
    }
    private void cancelPendingGuideStartInternal(boolean notify){
        if(!pendingGuideStart)return;
        GuideStartCallback cb=pendingGuideCallback;
        clearPendingGuide();
        renderGuideCard();
        if(notify&&cb!=null)cb.done(false,getString(R.string.guide_err_cancelled));
    }
    private void onGuideStopTimeout(){
        if(!pendingGuideStart)return;
        GuideStartCallback cb=pendingGuideCallback;
        clearPendingGuide();
        current="";
        status.setText("停止超时");
        progress.setText(getString(R.string.guide_err_stop_timeout));
        renderGuideCard();
        if(cb!=null)cb.done(false,getString(R.string.guide_err_stop_timeout));
    }
    private void clearPendingGuide(){
        mainHandler.removeCallbacks(guideStopTimeout);
        pendingGuideStart=false;
        pendingGuidePackage="";
        pendingGuideMode=false;
        pendingGuideCallback=null;
    }
    @Override public void onRequestPermissionsResult(int requestCode,String[] permissions,int[] grantResults){
        super.onRequestPermissionsResult(requestCode,permissions,grantResults);
        boolean granted=grantResults!=null&&grantResults.length>0
                &&grantResults[0]==PackageManager.PERMISSION_GRANTED;
        if(requestCode==REQ_ORB_MIC_PERMISSION){
            boolean want=awaitingOrbMic;
            awaitingOrbMic=false;
            if(want&&!isFinishing()&&!isDestroyed())startOrb(granted);
        }else if(requestCode==GuideSetup.REQ_MIC_PERMISSION){
            GuideSetup.onMicPermissionResult(this,granted);
        }else if(requestCode==REQ_CHAT_MIC_PERMISSION){
            boolean wantStart=awaitingMicPermission&&voiceConsentGranted;
            awaitingMicPermission=false;
            if(!granted){
                voiceConsentGranted=false;
                startVoiceOnResume=false;
                setVoiceStatus("未授予麦克风权限，仍可直接输入文字。",MUTE);
                return;
            }
            if(wantStart&&!isFinishing()&&!isDestroyed()&&!isGuideBusy()&&!callActive()&&!dictateInFlight){
                if(activityResumed)beginVoiceCapture();
                else startVoiceOnResume=true;
            }
        }else if(requestCode==REQ_CALL_MIC_PERMISSION){
            boolean wantStart=awaitingCallMicPermission&&callConsentGranted;
            awaitingCallMicPermission=false;
            if(!granted){
                callConsentGranted=false;
                startCallOnResume=false;
                setVoiceStatus("未授予麦克风权限，仍可直接输入文字。",MUTE);
                return;
            }
            if(wantStart&&!isFinishing()&&!isDestroyed()&&!isGuideBusy()&&voiceState==VoiceState.IDLE&&!dictateInFlight){
                if(activityResumed)beginVoiceCall();
                else startCallOnResume=true;
            }
        }
    }
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    private boolean free(){
        if(!guardVoiceAndGuideIdle())return false;
        if(voiceState!=VoiceState.IDLE){
            toast("单次语音进行中，请先结束或取消");return false;
        }
        if(dictateInFlight){
            toast("上一条语音仍在结束，请稍候（或点停止所有进程）");return false;
        }
        if(current.isEmpty())return true;
        toast("请等待当前步骤完成，或点击停止所有进程");return false;
    }
    private void suite(){
        if(!free())return;
        queue.clear();queue.addAll(Arrays.asList(OPS));batch=true;count=errors=0;
        for(String op:OPS){
            if("account".equals(op))continue;
            buttons.get(op).setText(titles.get(op));buttons.get(op).setTextColor(BLUE);
        }
        next();
    }
    private void single(String op){if(free())start(op,"");}
    private void next(){
        if(isGuideBusy()){queue.clear();batch=false;run.setText("开始基础自检");return;}
        if(!queue.isEmpty()){start(queue.removeFirst(),"");return;}
        batch=false;
        status.setText(errors==0?"自检完成":"自检完成 · "+errors+" 项需检查");
        String hint=accountState==AccountState.AUTHENTICATED?"账户已登录，可直接验证真实对话。"
                :accountState==AccountState.LOGIN_REQUIRED?"请在下方单独授权，验证真实对话。"
                :"请先在下方确认账户状态，再验证真实对话。";
        progress.setText("已完成 "+count+" 项。"+hint);
        run.setText("重新自检");
    }
    private void submit(String op){
        if(!guardVoiceAndGuideIdle())return;
        String s=prompt.getText().toString().trim();
        if(s.isEmpty()||s.getBytes(StandardCharsets.UTF_8).length>8192){toast("请输入 1 至 8192 字节的文本");return;}
        if(op.equals("steer")){
            if(!current.equals("chat")){toast("没有进行中的对话");return;}
            runtime.start(op,s);
        }else if(free()){output.setText("");start(op,s);}else return;
        prompt.setText("");
    }
    private void start(String op,String text){
        if(!"stop".equals(op)&&!guardOrbChatIdle())return;
        if(isGuideBusy()&&!"stop".equals(op)){guardGuideIdle();return;}
        if(callActive()&&!"stop".equals(op)){toast("持续通话进行中，请先结束通话");return;}
        if(voiceState!=VoiceState.IDLE&&!"chat".equals(op)&&!"stop".equals(op)){
            toast("单次语音进行中，请先结束或取消");return;
        }
        current=op;began=SystemClock.elapsedRealtime();
        status.setText("正在验证 · "+title(op));
        if(batch)run.setText("自检中   "+(count+1)+" / "+OPS.length);
        if("account".equals(op)){
            setAccountState(AccountState.CHECKING,"");
            if(!batch)progress.setText("正在检查本机 ChatGPT 登录状态，不发起登录或模型对话。");
        }else if("login".equals(op)){
            clearSecret();
            setAccountState(AccountState.LOGGING_IN,"");
            progress.setText("正在请求设备码，等待浏览器授权。");
        }
        runtime.start(op,text);
    }
    private String title(String op){
        if(titles.containsKey(op))return titles.get(op);
        switch(op){case "chat":return "模型对话";case "login":return "设备登录";case "resume":return "会话恢复";case "stop":return "停止";default:return "运行环境";}
    }
    private void clearAutoStartup(){
        autoStartup=AutoStartup.NONE;
        autoFinalStatus="";
        autoFinalProgress="";
    }
    private boolean hasSavedThreadFile(){
        try{
            return Files.isRegularFile(
                    new File(new File(getFilesDir(),"native"),"thread-id").toPath(),
                    LinkOption.NOFOLLOW_LINKS);
        }catch(Exception ignored){
            return false;
        }
    }
    private void startAutoStop(boolean dispatch){
        autoStartup=AutoStartup.WAIT_STOP;
        current="stop";
        began=SystemClock.elapsedRealtime();
        status.setText("正在验证 · 停止");
        progress.setText(autoFinalProgress);
        if(dispatch)runtime.start("stop","");
    }
    private void stop(){
        DesktopService.stopChat();
        revokeVoice("已停止，已取消单次语音。",true);
        revokeCall("已停止，通话已结束。",true);
        boolean pendingStopInFlight=pendingGuideStart&&"stop".equals(current);
        if(pendingGuideStart){
            cancelPendingGuideStartInternal(true);
        }else if(GuideSetup.isGuideActive()){
            stopActiveGuide();
            return;
        }
        String interrupted=current;
        boolean autoStopPending=autoStartup==AutoStartup.WAIT_STOP&&"stop".equals(interrupted);
        clearAutoStartup();
        queue.clear();batch=false;current="stop";began=SystemClock.elapsedRealtime();clearSecret();
        if("login".equals(interrupted)||accountState==AccountState.LOGGING_IN){
            setAccountState(AccountState.STOPPED,"device_login_stopped");
        }else if("account".equals(interrupted)||accountState==AccountState.CHECKING){
            setAccountState(AccountState.STOPPED,"account_check_stopped");
        }else{
            renderAccount();
        }
        if(!autoStopPending&&!pendingStopInFlight)runtime.start("stop","");
    }
    private void clearSecret(){
        hasDeviceCode=false;
        if(secret!=null){secret.setText("");secret.setVisibility(View.GONE);}
    }
    private void setAccountState(AccountState state,String code){
        accountState=state;
        accountCode=code==null?"":code;
        if(state!=AccountState.LOGGING_IN)clearSecret();
        renderAccount();
    }
    private void renderAccount(){
        if(accountStatus==null||loginHint==null||loginActions==null||refreshRow==null
                ||loginBtn==null||browser==null||refreshAccount==null||secret==null)return;
        boolean showLoginBtn=false,loginBtnEnabled=true,showBrowser=false;
        boolean showRefresh=false,refreshEnabled=true,showHint=true;
        String loginText="获取设备码",refreshText="刷新状态",stateText,hintText="",buttonText="账户状态";
        int stateColor=MUTE,buttonColor=BLUE;
        switch(accountState){
            case AUTHENTICATED:
                stateText="已登录 · ChatGPT 账户";
                stateColor=0xff087055;
                showHint=false;
                showRefresh=true;
                buttonText="账户状态 · 已登录";
                buttonColor=0xff087055;
                break;
            case CHECKING:
                stateText="正在查询账户状态…";
                stateColor=BLUE;
                hintText="正在检查本机 ChatGPT 登录状态，请稍候。";
                showRefresh=true;
                refreshEnabled=false;
                refreshText="正在查询…";
                buttonText="账户状态 · 查询中";
                buttonColor=BLUE;
                break;
            case LOGIN_REQUIRED:
                stateText="未登录";
                stateColor=INK;
                hintText="请为此应用单独授权。设备码只在这里显示，不要转发。";
                showLoginBtn=true;
                showBrowser=true;
                showRefresh=true;
                buttonText="账户状态 · 未登录";
                buttonColor=MUTE;
                break;
            case LOGGING_IN:
                stateColor=BLUE;
                if(hasDeviceCode){
                    stateText="登录中 · 等待浏览器授权";
                    hintText="请点击打开授权页并输入下方设备码。设备码只在这里显示，不要转发。";
                    showBrowser=true;
                }else{
                    stateText="登录中 · 正在获取设备码";
                    hintText="正在向官方服务请求设备码。设备码只在这里显示，不要转发。";
                    showLoginBtn=true;
                    loginBtnEnabled=false;
                    loginText="正在获取…";
                }
                buttonText="账户状态 · 登录中";
                buttonColor=BLUE;
                break;
            case LOGIN_FAILED:{
                boolean rejected="non_chatgpt_auth_rejected".equals(accountCode);
                stateText=rejected?"非 ChatGPT 授权已拒绝":"登录未完成";
                stateColor=0xffa13e28;
                String detail=accountCode.isEmpty()?"":"（"+accountCode+"）";
                hintText=rejected?"检测到非 ChatGPT 授权"+detail+"，已拒绝。请检查后点击刷新状态。"
                        :"设备授权未完成"+detail+"，请查看本次诊断后重试或刷新状态。";
                showLoginBtn=!rejected;
                loginText="重新获取设备码";
                showRefresh=true;
                buttonText="账户状态 · 登录失败";
                buttonColor=0xffa13e28;
                break;
            }
            case ACCOUNT_ERROR:{
                boolean rejected="non_chatgpt_auth_rejected".equals(accountCode);
                stateText=rejected?"非 ChatGPT 授权已拒绝":"账户状态查询失败";
                stateColor=0xffa13e28;
                String detail=accountCode.isEmpty()?"":"（"+accountCode+"）";
                hintText=rejected?"检测到非 ChatGPT 授权"+detail+"，已拒绝。请检查后点击刷新状态。"
                        :"暂时无法读取账户状态"+detail+"，请点击刷新状态重试。";
                showRefresh=true;
                buttonText="账户状态 · 失败";
                buttonColor=0xffa13e28;
                break;
            }
            case STOPPED:
                if("device_login_stopped".equals(accountCode)){
                    stateText="登录已停止";
                    hintText="已停止设备登录，尚未确认完成授权。可重新获取设备码或刷新状态。";
                    showLoginBtn=true;
                    buttonText="账户状态 · 已停止";
                }else{
                    stateText="状态待确认";
                    hintText="已停止账户查询，请点击刷新状态重新确认。";
                    buttonText="账户状态 · 待确认";
                }
                stateColor=MUTE;
                showRefresh=true;
                buttonColor=MUTE;
                break;
            default:
                stateText="状态待确认";
                stateColor=MUTE;
                hintText="尚未确认当前账户状态，请点击刷新状态查询。";
                showRefresh=true;
                buttonText="账户状态";
                buttonColor=BLUE;
                break;
        }
        accountStatus.setText(stateText);
        accountStatus.setTextColor(stateColor);
        if(heroAccount!=null){
            String shortState=accountState==AccountState.AUTHENTICATED?"已登录"
                    :accountState==AccountState.CHECKING?"查询中…"
                    :accountState==AccountState.LOGIN_REQUIRED?"未登录"
                    :accountState==AccountState.LOGGING_IN?"登录中…"
                    :accountState==AccountState.LOGIN_FAILED?"登录失败"
                    :accountState==AccountState.ACCOUNT_ERROR?"账户异常"
                    :accountState==AccountState.STOPPED?"待确认"
                    :"待确认";
            heroAccount.setText(shortState);
            heroAccount.setTextColor(stateColor);
        }
        loginHint.setText(hintText);
        loginHint.setVisibility(showHint?View.VISIBLE:View.GONE);
        loginBtn.setText(loginText);
        loginBtn.setEnabled(loginBtnEnabled);
        loginBtn.setAlpha(loginBtnEnabled?1f:0.6f);
        loginBtn.setVisibility(showLoginBtn?View.VISIBLE:View.GONE);
        browser.setVisibility(showBrowser?View.VISIBLE:View.GONE);
        loginActions.setVisibility((showLoginBtn||showBrowser)?View.VISIBLE:View.GONE);
        refreshAccount.setText(refreshText);
        refreshAccount.setEnabled(refreshEnabled);
        refreshAccount.setAlpha(refreshEnabled?1f:0.6f);
        refreshAccount.setVisibility(showRefresh?View.VISIBLE:View.GONE);
        refreshRow.setVisibility(showRefresh?View.VISIBLE:View.GONE);
        if(accountState!=AccountState.LOGGING_IN||!hasDeviceCode)clearSecret();
        else secret.setVisibility(View.VISIBLE);
        Button accountButton=buttons.get("account");
        if(accountButton!=null){
            accountButton.setText(buttonText);
            accountButton.setTextColor(buttonColor);
        }
    }
    private void accept(String op,String state,String code,String text){
        if(orbStopPending&&"stop".equals(op)&&("ok".equals(state)||"error".equals(state))){
            orbStopPending=false;
            mainHandler.removeCallbacks(orbStopTimeout);
            DesktopService.mainRuntimeStopped("ok".equals(state));
        }
        acceptEvent(op,state,code,text);
        if(!mainStarted)DesktopService.mainState(false,mainBusyForOrb());
    }
    private void acceptEvent(String op,String state,String code,String text){
        if(isDestroyed()||isFinishing())return;
        if("private".equals(state)){
            if(current.equals("login")&&accountState==AccountState.LOGGING_IN
                    &&code.equals("device_login_code")&&!text.isEmpty()){
                hasDeviceCode=true;
                secret.setText("设备码   "+text);
                secret.setVisibility(View.VISIBLE);
                renderAccount();
                toast("请点击打开授权页，在浏览器完成登录");
            }
            return;
        }
        if("dictate".equals(op)){handleDictateEvent(state,code,text);return;}
        if("dictate_stop".equals(op))return;
        if(op.startsWith("call_")){
            if(voiceCall!=null)voiceCall.event(op,state,code,text);
            return;
        }
        if(state.equals("delta")){output.append(text);return;}
        if(op.equals("chat")&&code.equals("token_usage"))progress.setText(text);
        if(op.equals("chat")&&!text.isEmpty()&&!state.equals("info"))output.setText(text);
        if((op.equals("models")||op.equals("resume"))&&!text.isEmpty())output.setText(text);
        long ms=Math.max(0,SystemClock.elapsedRealtime()-began);
        if(!op.matches("[a-z_]{1,20}")||!state.matches("ok|error|busy|done|info")||!code.matches("[a-z0-9_]{1,86}"))return;
        String line=op+" "+state+" "+code+" "+ms+"ms";
        log.addFirst(line);if(log.size()>100)log.removeLast();
        steps.setText(android.text.TextUtils.join("\n",log));
        if(state.equals("info")){
            if("chat".equals(op)&&op.equals(current)&&"turn_started".equals(code)
                    &&accountState!=AccountState.AUTHENTICATED){
                setAccountState(AccountState.AUTHENTICATED,"chatgpt_authenticated");
            }
            return;
        }
        boolean failed=state.equals("error")||state.equals("busy");
        if(op.equals("runtime")&&failed){
            dictateInFlight=false;
            clearLastTranscript();
            if(callActive())voiceCall.event(op,state,code,text);
            if(voiceState==VoiceState.TRANSCRIBING){
                revokeVoice("运行环境异常，已取消语音转写，请重试。",false);
            }else{
                clearDrainingNoticeIfIdle();
                renderVoiceUi();
            }
            if(pendingGuideStart){
                return;
            }
            String interrupted=current;
            clearAutoStartup();
            queue.clear();batch=false;current="";clearSecret();
            if("login".equals(interrupted)||accountState==AccountState.LOGGING_IN){
                setAccountState(AccountState.LOGIN_FAILED,code);
            }else if("account".equals(interrupted)||accountState==AccountState.CHECKING){
                setAccountState(AccountState.ACCOUNT_ERROR,code);
            }else{
                renderAccount();
            }
            status.setText("运行时中止");progress.setText(code);run.setText("重新自检");return;
        }
        if("stop".equals(op)&&"ok".equals(state)){
            dictateInFlight=false;
            clearDrainingNoticeIfIdle();
            renderVoiceUi();
        }
        if("stop".equals(op)&&callActive()){
            voiceCall.event(op,state,code,text);
        }
        if(!op.equals(current))return;
        if(pendingGuideStart&&"stop".equals(op)){
            String targetPkg=pendingGuidePackage;
            boolean guideMode=pendingGuideMode;
            GuideStartCallback cb=pendingGuideCallback;
            clearPendingGuide();
            current="";
            if(failed){
                status.setText("停止失败");
                progress.setText(getString(R.string.guide_err_stop_failed));
                renderGuideCard();
                if(cb!=null)cb.done(false,getString(R.string.guide_err_stop_failed));
                return;
            }
            GuideService svc=GuideService.current();
            if(svc==null){
                renderGuideCard();
                if(cb!=null)cb.done(false,getString(R.string.guide_err_a11y_required));
                return;
            }
            if(svc.active()){
                renderGuideCard();
                if(cb!=null)cb.done(false,getString(R.string.guide_err_already_active));
                return;
            }
            if(!GuideSetup.isTargetCurrentlyAllowed(this,targetPkg)){
                renderGuideCard();
                if(cb!=null)cb.done(false,getString(R.string.guide_err_target_invalid));
                return;
            }
            boolean started=svc.begin(targetPkg,guideMode);
            if(started){
                showingGuideStatus=true;
                status.setText(getString(R.string.guide_card_title)+" · 进行中");
                progress.setText(getString(guideMode
                        ?R.string.guide_card_desc_active_guide
                        :R.string.guide_card_desc_active_observe));
            }else{
                status.setText("待命");
                progress.setText(getString(R.string.guide_err_begin_failed));
            }
            renderGuideCard();
            if(cb!=null)cb.done(started,started?"":getString(R.string.guide_err_begin_failed));
            return;
        }
        if(op.equals("login")){
            clearSecret();
            if(!failed&&"chatgpt_authenticated".equals(code)){
                setAccountState(AccountState.AUTHENTICATED,code);
            }else if("login_required".equals(code)){
                setAccountState(AccountState.LOGIN_REQUIRED,code);
            }else if(failed){
                setAccountState(AccountState.LOGIN_FAILED,code);
                toast("设备授权没有完成，请查看本次诊断");
            }else{
                setAccountState(AccountState.ACCOUNT_ERROR,code);
            }
        }else if(op.equals("account")){
            if(!failed&&"chatgpt_authenticated".equals(code)){
                setAccountState(AccountState.AUTHENTICATED,code);
            }else if("login_required".equals(code)){
                setAccountState(AccountState.LOGIN_REQUIRED,code);
            }else{
                setAccountState(AccountState.ACCOUNT_ERROR,code);
            }
        }else if(op.equals("chat")&&failed){
            if("login_required".equals(code)){
                setAccountState(AccountState.LOGIN_REQUIRED,code);
            }else if("non_chatgpt_auth_rejected".equals(code)||code.startsWith("account_")){
                setAccountState(AccountState.ACCOUNT_ERROR,code);
            }
        }
        boolean opFailed=failed||(("account".equals(op)||"login".equals(op))
                &&!"chatgpt_authenticated".equals(code)&&!"login_required".equals(code));
        String desc=opFailed&&!"login_required".equals(code)?"失败"
                :"chatgpt_authenticated".equals(code)?"已登录"
                :"login_required".equals(code)?"未登录"
                :"完成";
        if(buttons.containsKey(op)&&!"account".equals(op)){
            Button b=buttons.get(op);
            b.setText(titles.get(op)+" · "+desc);
            b.setTextColor(opFailed?0xffa13e28:"login_required".equals(code)?MUTE:0xff087055);
        }
        status.setText(title(op)+" · "+desc);
        progress.setText((op.equals("version")&&!opFailed?"Codex 0.179.0":code)+"  ·  "+ms+" ms");
        current="";
        if(autoStartup==AutoStartup.WAIT_ACCOUNT&&"account".equals(op)){
            autoFinalStatus=title(op)+" · "+desc;
            autoFinalProgress=code+"  ·  "+ms+" ms";
            if(!isGuideBusy()&&accountState==AccountState.AUTHENTICATED&&!autoResumeTried&&hasSavedThreadFile()){
                autoResumeTried=true;
                autoStartup=AutoStartup.WAIT_RESUME;
                start("resume","");
                return;
            }
            boolean hostStopping=failed&&("runtime_io_failure".equals(code)||"runtime_setup_failed".equals(code));
            startAutoStop(!hostStopping);
            return;
        }
        if(autoStartup==AutoStartup.WAIT_RESUME&&"resume".equals(op)){
            autoFinalStatus=opFailed?"已登录 · 历史恢复失败":"已登录 · 历史恢复完成";
            autoFinalProgress="chatgpt_authenticated  ·  "+code+"  ·  "+ms+" ms";
            boolean hostStopping=failed&&("runtime_io_failure".equals(code)||"runtime_setup_failed".equals(code));
            startAutoStop(!hostStopping);
            return;
        }
        if(autoStartup==AutoStartup.WAIT_STOP&&"stop".equals(op)){
            String finalStatus=failed?autoFinalStatus+" · 停止失败":autoFinalStatus;
            String finalProgress=failed?autoFinalProgress+"  ·  "+code:autoFinalProgress;
            clearAutoStartup();
            status.setText(finalStatus);
            progress.setText(finalProgress);
            renderAccount();
            run.setText("开始基础自检");
            return;
        }
        if(batch){count++;if(opFailed)errors++;next();}
        else run.setText("开始基础自检");
    }
    private void export(){
        if(log.isEmpty()){toast("请先运行测试");return;}
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE,"AgentOS-Native-diagnostics.txt"),101);
    }
    @Override public void dump(String prefix,FileDescriptor fd,PrintWriter writer,String[] args){
        // Only the same anonymous diagnostic counters as the local export.
        // Do not dump the view tree, account login panel or conversation.
        for(String line:log)writer.println(prefix+"NativeProbe "+line);
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=101||result!=RESULT_OK||data==null||data.getData()==null)return;
        try(OutputStream out=getContentResolver().openOutputStream(data.getData(),"wt")){
            String header="AgentOS Native P0-B  API "+Build.VERSION.SDK_INT+"  page "+Os.sysconf(OsConstants._SC_PAGESIZE)+"\n";
            out.write((header+android.text.TextUtils.join("\n",log)+"\n").getBytes(StandardCharsets.UTF_8));toast("诊断已导出");
        }catch(Exception ignored){toast("未能导出");}
    }
    @Override protected void onDestroy(){
        // Never kill an active GuideService session when the activity is destroyed.
        revokeVoice("",true);
        revokeCall("",true);
        cancelPendingGuideStartInternal(false);
        mainHandler.removeCallbacks(orbStopTimeout);
        clearAutoStartup();if(runtime!=null)runtime.close();clearSecret();
        DesktopService.mainGone();
        super.onDestroy();
    }
}

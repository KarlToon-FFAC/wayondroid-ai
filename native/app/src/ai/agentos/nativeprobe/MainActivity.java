package ai.agentos.nativeprobe;

import android.app.Activity;
import android.content.Intent;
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
    private static final int INK=0xff152641, BLUE=0xff2054c4, MUTE=0xff526581, BG=0xfff0f4fa;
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
    private RuntimeHost runtime;
    private TextView status, output, secret, steps, progress, accountStatus, loginHint;
    private LinearLayout loginActions, refreshRow;
    private EditText prompt;
    private Button browser, run, loginBtn, refreshAccount;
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
        LinearLayout page=column(null);page.setPadding(dp(15),dp(15),dp(15),dp(24));
        page.setFocusableInTouchMode(true);page.requestFocus();scroll.addView(page);
        label(page,"NATIVE   /   P0-A     ·     ARM64",12,BLUE,true);
        label(page,"AgentOS 运行验证",26,INK,true);
        label(page,"Android "+Build.VERSION.RELEASE+"    ·    "+(Os.sysconf(OsConstants._SC_PAGESIZE)/1024)+" KiB 页    ·    普通应用权限",13,MUTE,false);
        LinearLayout head=column(page);
        status=label(head,"待命",19,INK,true);
        progress=label(head,"自检会访问官方服务，不登录、不发起模型对话。",13,MUTE,false);
        run=action(row(head),"开始基础自检",this::suite,true);
        LinearLayout actions=row(head);
        action(actions,"停止所有进程",this::stop,false);
        action(actions,"导出脱敏结果",this::export,false);

        LinearLayout panel=column(page);
        label(panel,"分项验证",17,INK,true);
        for(int i=0;i<OPS.length;i+=2){
            LinearLayout row=row(panel);
            for(int j=i;j<Math.min(OPS.length,i+2);j++){
                final String op=OPS[j];titles.put(op,NAMES[j]);
                buttons.put(op,action(row,NAMES[j],()->single(op),false));
            }
        }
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
        LinearLayout chat=column(page);
        label(chat,"GPT‑6.1 Terra   /   标准",17,INK,true);
        label(chat,"发送会使用 ChatGPT 额度。仅开放本机状态查询。指定模型不可用时停止。",13,MUTE,false);
        action(row(chat),"验证对话 · 发送一次短消息",()->{
            if(free()){output.setText("");start("chat","请只回答：原生验证成功");}
        },false);
        output=label(chat,"",14,INK,false);output.setMaxLines(18);output.setVerticalScrollBarEnabled(true);
        output.setMovementMethod(new android.text.method.ScrollingMovementMethod());
        prompt=new EditText(this);prompt.setHint("输入测试问题或追加指令");prompt.setTextSize(15);prompt.setTextColor(INK);
        prompt.setMaxLines(4);prompt.setSaveEnabled(false);prompt.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);chat.addView(prompt,-1,-2);
        LinearLayout ops=row(chat);
        action(ops,"发送",()->submit("chat"),true);action(ops,"追加",()->submit("steer"),false);
        action(ops,"中断",()->runtime.start("interrupt",""),false);action(ops,"恢复",()->single("resume"),false);
        LinearLayout journal=column(page);
        label(journal,"本次诊断",17,INK,true);
        label(journal,"仅记录步骤、状态码和耗时。对话、账号及设备码不导出。",13,MUTE,false);
        steps=label(journal,"还没有测试记录",12,MUTE,false);steps.setTypeface(Typeface.MONOSPACE);
        setContentView(scroll);
        WindowInsetsController bars=getWindow().getInsetsController();
        if(bars!=null)bars.setSystemBarsAppearance(WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        runtime=new RuntimeHost(this,(op,stateName,code,text)->runOnUiThread(()->accept(op,stateName,code,text)));
        renderAccount();
        if(!autoAccountChecked){
            autoAccountChecked=true;
            autoStartup=AutoStartup.WAIT_ACCOUNT;
            start("account","");
        }
    }
    @Override protected void onResume(){
        super.onResume();
        renderAccount();
    }
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    private boolean free(){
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
        String s=prompt.getText().toString().trim();
        if(s.isEmpty()||s.getBytes(StandardCharsets.UTF_8).length>8192){toast("请输入 1 至 8192 字节的文本");return;}
        if(op.equals("steer")){
            if(!current.equals("chat")){toast("没有进行中的对话");return;}
            runtime.start(op,s);
        }else if(free()){output.setText("");start(op,s);}else return;
        prompt.setText("");
    }
    private void start(String op,String text){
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
        if(!autoStopPending)runtime.start("stop","");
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
        if(!op.equals(current))return;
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
            if(accountState==AccountState.AUTHENTICATED&&!autoResumeTried&&hasSavedThreadFile()){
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
            String header="AgentOS Native P0-A  API "+Build.VERSION.SDK_INT+"  page "+Os.sysconf(OsConstants._SC_PAGESIZE)+"\n";
            out.write((header+android.text.TextUtils.join("\n",log)+"\n").getBytes(StandardCharsets.UTF_8));toast("诊断已导出");
        }catch(Exception ignored){toast("未能导出");}
    }
    @Override protected void onDestroy(){
        clearAutoStartup();if(runtime!=null)runtime.close();clearSecret();super.onDestroy();
    }
}

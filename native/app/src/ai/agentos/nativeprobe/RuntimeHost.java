package ai.agentos.nativeprobe;

import android.content.Context;
import android.net.*;
import android.os.Process;
import android.util.Base64;
import org.json.JSONObject;
import java.io.*;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;

/** One sandboxed daemon per probe, with JSON lines over private pipes. */
final class RuntimeHost {
    interface Listener { void event(String op,String state,String code,String text); }
    private final Context context;
    private final Listener listener;
    private final ExecutorService control = Executors.newSingleThreadExecutor();
    private final ExecutorService probes = Executors.newSingleThreadExecutor();
    private volatile java.lang.Process daemon;
    private Tunnel tunnel;
    private volatile boolean closed;
    private final File root;
    private final boolean guide;
    static final int MAX_DICTATE_CHARS=2_100_000;  // 30 s PCM16 24 kHz = 1.44 MB -> 1.92 MB base64
    static final int MAX_CALL_CHARS=20_000;        // <=200 ms chunk = 12.8 KB base64
    static final int MAX_TEXT_CHARS=Integer.MAX_VALUE; // other ops unchanged
    private static final Set<String> GUIDE_OPS=new HashSet<>(Arrays.asList(
            "guide","interrupt","steer","dictate","dictate_stop","call_start","call_audio","call_stop"));
    RuntimeHost(Context c,Listener l){ this(c,l,false); }
    /** Guide-only host: daemon gets --guide and keeps an ephemeral thread apart from saved chat. */
    RuntimeHost(Context c,Listener l,boolean guideOnly){
        context=c.getApplicationContext(); listener=l; guide=guideOnly;
        root=new File(context.getFilesDir(),"native");
    }
    void start(String op,String value) {
        if(closed)return;
        control.execute(() -> {
            if(closed)return;
            try {
                if("stop".equals(op)){stopAll();return;}
                if(guide&&!GUIDE_OPS.contains(op)){event(op,"error","guide_op_denied");return;}
                if(value.length()>("dictate".equals(op)?MAX_DICTATE_CHARS:"call_audio".equals(op)?MAX_CALL_CHARS:MAX_TEXT_CHARS)){event(op,"error","payload_too_large");return;}
                if(("call_audio".equals(op)||"call_stop".equals(op)||"dictate_stop".equals(op))&&(daemon==null||!daemon.isAlive()))return;
                if(!guide&&op.equals("guide")){event(op,"error","guide_op_denied");return;}
                if("android".equals(op)){ probes.execute(this::connectivity);return; }
                if(daemon==null || !daemon.isAlive()){
                    if("interrupt".equals(op)||"steer".equals(op)){event(op,"error","no_turn");return;}
                    launch();
                }
                write(op,value);
            } catch(Exception e) {
                event(op,"error",e instanceof IOException?"runtime_io_failure":"runtime_setup_failed");
                stopAll();
            }
        });
    }

    private void launch() throws Exception {
        if(Process.myUid()%100000<10000)throw new SecurityException();
        File dir = new File(context.getApplicationInfo().nativeLibraryDir);
        for(String name:new String[]{"libagentosd.so","libcodex.so","libagentosmcp.so"}){
            File f=new File(dir,name);
            if(!f.isFile()||!f.canExecute()||f.canWrite()) {
                event("runtime","error","invalid_installed_elf");throw new IOException();
            }
        }
        File ca=new File(root,"ca.pem");
        ArrayList<String> argv=new ArrayList<>(Arrays.asList(new File(dir,"libagentosd.so").getAbsolutePath(),
                "--native-dir",dir.getAbsolutePath()));
        if(guide)argv.add("--guide");
        ProcessBuilder builder=new ProcessBuilder(argv);
        Map<String,String> env=builder.environment();
        env.clear();
        env.put("ANDROID_ROOT","/system");env.put("ANDROID_DATA","/data");
        env.put("PATH","/system/bin");env.put("SHELL","/system/bin/sh");
        for(String key:new String[]{"HOME","TMPDIR","CODEX_HOME"}){
            File file=new File(root,key.toLowerCase(Locale.ROOT));
            if(!file.mkdirs()&&!file.isDirectory())throw new IOException();
            env.put(key,file.getCanonicalPath());
        }
        // Use system roots only. No certificate bypass, user CA or raw key export.
        KeyStore store=KeyStore.getInstance("AndroidCAStore");
        store.load(null);
        File tmp=File.createTempFile("roots",".tmp",root);
        int count=0;
        try {
            try(OutputStream out=new BufferedOutputStream(new FileOutputStream(tmp))){
                for(String alias:Collections.list(store.aliases())){
                    if(!alias.startsWith("system:"))continue;
                    java.security.cert.Certificate crt=store.getCertificate(alias);
                    if(crt==null) continue;
                    String pem="-----BEGIN CERTIFICATE-----\n"+Base64.encodeToString(crt.getEncoded(),Base64.DEFAULT)
                            +"-----END CERTIFICATE-----\n";
                    out.write(pem.getBytes(StandardCharsets.US_ASCII)); count++;
                }
            }
            if(count==0){event("runtime","error","empty_system_ca");throw new IOException();}
            Files.move(tmp.toPath(),ca.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally {tmp.delete();}
        env.put("SSL_CERT_FILE",ca.getCanonicalPath());
        if(tunnel!=null)tunnel.close();
        tunnel=new Tunnel();
        for(String k:new String[]{"HTTPS_PROXY","HTTP_PROXY","ALL_PROXY"})env.put(k,tunnel.url());
        builder.directory(root);
        builder.redirectError(new File("/dev/null"));
        java.lang.Process child=builder.start();
        daemon=child;
        event("runtime","info","child_started");
        new Thread(()->read(child),"native-events").start();
    }

    private void write(String op,String value)throws Exception{
        JSONObject data=new JSONObject().put("op",op);
        if(!value.isEmpty())data.put("text",value);
        OutputStream stream=daemon.getOutputStream();
        stream.write((data.toString()+"\n").getBytes(StandardCharsets.UTF_8));
        stream.flush();
    }

    private void read(java.lang.Process child) {
        try(BufferedReader in=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))){
            String line;
            while((line=in.readLine())!=null && daemon==child && !closed){
                JSONObject json=new JSONObject(line);
                String op=json.getString("op");
                if("stop".equals(op))continue;
                listener.event(op,json.getString("state"),json.getString("code"),json.optString("text",""));
            }
        } catch(Exception ignored){}
        if(!closed && daemon==child){
            try {control.execute(()->{
                if(daemon!=child)return;
                if(child.isAlive()) child.destroy();
                event("runtime","error",child.isAlive()?"pipe_closed":"exit_"+child.exitValue());
                stopAll();
            });}catch(RejectedExecutionException ignored){}
        }
    }

    private void event(String op,String state,String code){
        if(!closed)listener.event(op,state,code,"");
    }

    private void connectivity() {
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
        String transport=caps==null?"unknown":caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)?"vpn":
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)?"wifi":caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)?"cellular":"other";
        event("android","info",transport);
        try{
            boolean v4=false,v6=false;
            for(InetAddress a:InetAddress.getAllByName("auth.openai.com")){
                if(a.getAddress().length==4)v4=true;else v6=true;
            }
            event("android","info",v4&&v6?"dns_dual":v4?"dns_v4":"dns_v6");
        }catch(Exception e){ event("android","error","android_dns_failed");return; }
        try{
            HttpsURLConnection con=(HttpsURLConnection)new URL("https://auth.openai.com/").openConnection();
            con.setRequestMethod("HEAD");con.setInstanceFollowRedirects(false);
            con.setConnectTimeout(7000);con.setReadTimeout(8000);
            try{
                int result=con.getResponseCode();
                event("android",result>=100?"ok":"error","tls_http_"+result);
            }finally{con.disconnect();}
        }catch(Exception e){event("android","error","android_https_failed");}
    }

    private void stopAll(){
        java.lang.Process p=daemon;
        daemon=null;
        if(p!=null){
            try{
                p.getOutputStream().write("{\"op\":\"stop\"}\n".getBytes(StandardCharsets.UTF_8));
                p.getOutputStream().close();
            }catch(IOException ignored){}
            try{
                if(!p.waitFor(6,TimeUnit.SECONDS)){
                    p.destroy();
                    if(!p.waitFor(2,TimeUnit.SECONDS))p.destroyForcibly();
                }
            }catch(InterruptedException e){p.destroyForcibly();Thread.currentThread().interrupt();}
        }
        if(tunnel!=null){
            tunnel.close();
            event("network","info","tunnels_"+tunnel.connected+"_denied_"+tunnel.denied+"_failed_"+tunnel.failed);
            tunnel=null;
        }
        boolean alive=p!=null&&p.isAlive();
        event("stop",alive?"error":"ok",alive?"stop_failed":"stopped");
    }
    void close(){
        closed=true;control.execute(this::stopAll);control.shutdown();probes.shutdownNow();
    }
}

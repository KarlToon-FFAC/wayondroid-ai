package ai.agentos.nativeprobe;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

// musl does not use Bionic's Android resolver. Tunnel the TLS stream untouched.
// Random per-launch credentials keep other apps on localhost out.
final class Tunnel implements Closeable {
    private final ServerSocket listener;
    private final String password;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final ExecutorService io = Executors.newCachedThreadPool();
    private final Semaphore slots = new Semaphore(12);
    final AtomicInteger connected = new AtomicInteger(), denied = new AtomicInteger(), failed = new AtomicInteger();

    Tunnel() throws IOException {
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        password = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        io.execute(() -> {
            while (!listener.isClosed()) {
                try {
                    Socket local = listener.accept();
                    if (!slots.tryAcquire()) { local.close(); continue; }
                    sockets.add(local);
                    io.execute(() -> forward(local));
                } catch (IOException | RejectedExecutionException e) { break; }
            }
        });
    }

    String url() { return "http://native:" + password + "@127.0.0.1:" + listener.getLocalPort(); }

    static String destination(String request, String password) {
        String[] lines = request.split("\r\n");
        if (lines.length < 2 || !lines[0].matches("CONNECT (auth\\.openai\\.com|api\\.openai\\.com|chatgpt\\.com|ws\\.chatgpt\\.com|ab\\.chatgpt\\.com):443 HTTP/1\\.[01]")) return null;
        String basic = "Basic " + Base64.getEncoder().encodeToString(("native:"+password).getBytes(StandardCharsets.US_ASCII));
        for (String line : lines) {
            int separator = line.indexOf(':');
            if (separator > 0 && "Proxy-Authorization".equalsIgnoreCase(line.substring(0,separator))
                    && basic.equals(line.substring(separator+1).trim())) return lines[0].substring(8,lines[0].indexOf(':'));
        }
        return null;
    }

    private void forward(Socket local) {
        try (Socket client = local) {
            if (listener.isClosed()) return;
            client.setSoTimeout(4000);
            BufferedInputStream input = new BufferedInputStream(client.getInputStream());
            StringBuilder header = new StringBuilder();
            while (header.length() < 8192) {
                int b = input.read();
                if (b < 0) return;
                header.append((char)b);
                int n = header.length();
                if (n>=4 && b==10 && header.substring(n-4).equals("\r\n\r\n")) break;
            }
            String host = destination(header.toString(),password);
            if (host == null || header.length() >= 8192) {
                denied.incrementAndGet();
                client.getOutputStream().write("HTTP/1.1 403 Forbidden\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            // A VPN or a network transition can leave one family unusable.
            // Re-resolve each new connection, trying other addresses on failure.
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (listener.isClosed()) return;
                Socket remote = new Socket();
                sockets.add(remote);
                try (Socket server = remote) {
                    try {server.connect(new InetSocketAddress(address,443),3500);}
                    catch(IOException unavailable){continue;}
                    connected.incrementAndGet();
                    client.setSoTimeout(0);
                    client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    io.execute(() -> {
                        try { copy(input,server.getOutputStream());server.shutdownOutput(); }
                        catch(IOException e) { closeSocket(server); }
                    });
                    copy(server.getInputStream(),client.getOutputStream());
                    return;
                } finally { sockets.remove(remote); }
            }
            failed.incrementAndGet();
        } catch (IOException | RejectedExecutionException ignored) {
            if (!listener.isClosed()) failed.incrementAndGet();
        } finally { sockets.remove(local);slots.release(); }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[16384];
        for(int n;(n=in.read(buf))>=0;) out.write(buf,0,n);
    }
    private static void closeSocket(Socket s){try{s.close();}catch(IOException ignored){}}
    public void close() {
        try { listener.close(); } catch(IOException ignored) {}
        for (Socket s:sockets) closeSocket(s);
        io.shutdownNow();
    }
}

package ai.agentos.nativeprobe;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * Private per-session loopback IPC bridge between the guide MCP subprocess and GuideService.
 * Accepts one newline-delimited JSON request per connection, authenticates with a random
 * 256-bit hex token stored atomically at mode 0600, validates tool schemas strictly, and
 * forwards only allowed P0-B observation/guidance tools. Never logs tokens or payloads.
 */
final class GuideBridge implements Closeable {
    static final int MAX_REQUEST_BYTES = 65536;
    static final int MAX_IMAGE_BINARY_BYTES = 6 * 1024 * 1024;
    static final int MAX_IMAGE_BASE64_CHARS = ((MAX_IMAGE_BINARY_BYTES + 2) / 3) * 4;
    static final int MAX_RESPONSE_TEXT_BYTES = 256 * 1024;
    static final int MAX_ANNOTATE_ITEMS = 16;
    static final int MAX_ANNOTATE_TEXT_CHARS = 256;
    static final int MAX_APPROVAL_SUMMARY_CHARS = 512;
    static final int MAX_APPROVAL_SUMMARY_BYTES = 1024;
    static final long REQUEST_TIMEOUT_MS = 35_000L;
    private static final int READ_TIMEOUT_MS = 5_000;
    private static final int MAX_CONCURRENT = 4;
    private static final double MAX_COORD_ABS = 32768.0;
    private static final double MAX_RADIUS = 16384.0;
    private static final byte[] LOOPBACK_IPV4 = new byte[]{127, 0, 0, 1};
    private static final byte[] PNG_SIGNATURE = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final Pattern ERROR_CODE = Pattern.compile("^[a-z0-9_]{1,64}$");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final GuideService service;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ExecutorService ioPool = newBoundedPool("guide-bridge-io");
    private final ExecutorService dispatchPool = newBoundedPool("guide-bridge-dispatch");

    private volatile ServerSocket server;
    private volatile String token;
    private volatile byte[] tokenBytes;
    private volatile File endpointFile;
    private volatile boolean endpointOwned;
    private volatile long endpointDev;
    private volatile long endpointIno;
    private volatile Thread acceptThread;

    GuideBridge(GuideService service) {
        if (service == null) {
            throw new IllegalArgumentException("service_required");
        }
        this.service = service;
    }

    private static ExecutorService newBoundedPool(final String prefix) {
        final AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        return new ThreadPoolExecutor(
                0,
                MAX_CONCURRENT,
                30L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                factory
        );
    }

    synchronized boolean start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return false;
        }
        if (!isSessionActive()) {
            close();
            return false;
        }
        try {
            File nativeDir = prepareNativeDir(new File(service.getFilesDir(), "native"));
            byte[] rawToken = new byte[32];
            new SecureRandom().nextBytes(rawToken);
            String hexToken = toHex(rawToken);
            token = hexToken;
            tokenBytes = hexToken.getBytes(StandardCharsets.US_ASCII);

            InetAddress loopback = InetAddress.getByAddress(LOOPBACK_IPV4);
            ServerSocket bound = new ServerSocket();
            bound.bind(new InetSocketAddress(loopback, 0), 8);
            server = bound;
            int port = bound.getLocalPort();
            if (port < 1 || port > 65535) {
                throw new IOException("invalid_port");
            }

            File target = new File(nativeDir, "guide.endpoint");
            JSONObject payload = new JSONObject()
                    .put("port", port)
                    .put("token", hexToken);
            long[] identity = writeEndpointAtomic(
                    nativeDir,
                    target,
                    (payload.toString() + "\n").getBytes(StandardCharsets.UTF_8)
            );
            endpointFile = target;
            endpointDev = identity[0];
            endpointIno = identity[1];
            endpointOwned = true;

            if (!isSessionActive()) {
                close();
                return false;
            }

            Thread thread = new Thread(() -> acceptLoop(bound), "guide-bridge-accept");
            thread.setDaemon(true);
            acceptThread = thread;
            thread.start();
            return true;
        } catch (Exception ignored) {
            close();
            return false;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ServerSocket s = server;
        server = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        Thread thread = acceptThread;
        acceptThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
        sockets.clear();
        deleteOwnedEndpoint();
        ioPool.shutdownNow();
        dispatchPool.shutdownNow();
        token = null;
        tokenBytes = null;
    }

    private void acceptLoop(ServerSocket listener) {
        while (!closed.get() && !listener.isClosed()) {
            Socket accepted;
            try {
                accepted = listener.accept();
            } catch (IOException ignored) {
                break;
            }
            if (closed.get() || !isLoopbackIpv4(accepted.getInetAddress())) {
                closeQuietly(accepted);
                continue;
            }
            if (!slots.tryAcquire()) {
                closeQuietly(accepted);
                continue;
            }
            sockets.add(accepted);
            try {
                ioPool.execute(() -> handleConnection(accepted));
            } catch (RejectedExecutionException ignored) {
                sockets.remove(accepted);
                slots.release();
                closeQuietly(accepted);
            }
        }
    }

    private void handleConnection(Socket socket) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
        try (Socket client = socket) {
            if (closed.get() || !isSessionActive()) {
                writeError(client, "session_inactive");
                return;
            }
            client.setTcpNoDelay(true);
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs <= 0L) {
                writeError(client, "timeout");
                return;
            }
            long readDeadlineNanos = Math.min(
                    deadlineNanos,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(READ_TIMEOUT_MS)
            );
            String line;
            try {
                line = readBoundedLine(client, MAX_REQUEST_BYTES, readDeadlineNanos);
            } catch (LineTooLongException e) {
                writeError(client, "request_too_large");
                return;
            } catch (SocketTimeoutException e) {
                writeError(client, "timeout");
                return;
            } catch (CharacterCodingException e) {
                writeError(client, "invalid_request");
                return;
            }
            if (line == null) {
                writeError(client, "invalid_request");
                return;
            }

            JSONObject request;
            try {
                request = parseSingleObject(line);
            } catch (JSONException e) {
                writeError(client, "invalid_request");
                return;
            }

            if (!hasOnlyKeys(request, "token", "name", "arguments")) {
                writeError(client, "invalid_request");
                return;
            }

            Object tokenObj = request.opt("token");
            byte[] expected = tokenBytes;
            if (!(tokenObj instanceof String) || expected == null) {
                writeError(client, "unauthorized");
                return;
            }
            byte[] provided = ((String) tokenObj).getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(expected, provided)) {
                writeError(client, "unauthorized");
                return;
            }

            if (!isSessionActive()) {
                writeError(client, "session_inactive");
                return;
            }

            Object nameObj = request.opt("name");
            if (!(nameObj instanceof String)) {
                writeError(client, "invalid_request");
                return;
            }
            String toolName = (String) nameObj;

            JSONObject rawArgs;
            if (!request.has("arguments")) {
                rawArgs = new JSONObject();
            } else {
                Object argsObj = request.opt("arguments");
                if (!(argsObj instanceof JSONObject)) {
                    writeError(client, "invalid_arguments");
                    return;
                }
                rawArgs = (JSONObject) argsObj;
            }

            JSONObject cleanArgs;
            try {
                cleanArgs = validateAndSanitizeArgs(toolName, rawArgs);
            } catch (UnsupportedOperationException e) {
                writeError(client, "unsupported_tool");
                return;
            } catch (IllegalArgumentException | JSONException e) {
                writeError(client, "invalid_arguments");
                return;
            }

            if (!isSessionActive()) {
                writeError(client, "session_inactive");
                return;
            }

            if ("native_status".equals(toolName)) {
                JSONObject statusText = new JSONObject()
                        .put("backend", "native")
                        .put("mode", service.guiding() ? "guide" : "observe")
                        .put("control", false)
                        .put("shell", false);
                JSONObject ok = new JSONObject()
                        .put("ok", true)
                        .put("text", statusText.toString());
                writeJson(client, ok);
                return;
            }

            remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs <= 0L) {
                writeError(client, "timeout");
                return;
            }

            Future<JSONObject> future;
            try {
                future = dispatchPool.submit(() -> service.dispatch(toolName, cleanArgs));
            } catch (RejectedExecutionException e) {
                writeError(client, "busy");
                return;
            }

            JSONObject dispatched;
            try {
                dispatched = future.get(remainingMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                writeError(client, "timeout");
                return;
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                writeError(client, "cancelled");
                return;
            } catch (ExecutionException e) {
                writeError(client, mapDispatchException(e.getCause()));
                return;
            }

            if (!isSessionActive()) {
                writeError(client, "session_inactive");
                return;
            }

            JSONObject response = shapeResponse(toolName, dispatched);
            writeJson(client, response);
        } catch (IOException | JSONException ignored) {
        } finally {
            sockets.remove(socket);
            slots.release();
        }
    }

    private boolean isSessionActive() {
        return !closed.get() && service.active() && GuideService.current() == service;
    }

    private static boolean isLoopbackIpv4(InetAddress address) {
        if (address == null) {
            return false;
        }
        return Arrays.equals(address.getAddress(), LOOPBACK_IPV4);
    }

    private static long remainingMillis(long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        return TimeUnit.NANOSECONDS.toMillis(remainingNanos);
    }

    static String readBoundedLine(Socket client, int maxBytes, long deadlineNanos)
            throws IOException, LineTooLongException {
        InputStream input = new BufferedInputStream(client.getInputStream(), 4096);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(1024, maxBytes));
        byte[] single = new byte[1];
        boolean foundNewline = false;
        int lastTimeoutMs = 0;
        while (true) {
            long remainingMs = remainingMillis(deadlineNanos);
            if (remainingMs <= 0L) {
                throw new SocketTimeoutException("read_deadline_exceeded");
            }
            int nextTimeoutMs = (int) Math.min(READ_TIMEOUT_MS, remainingMs);
            if (lastTimeoutMs == 0 || nextTimeoutMs < lastTimeoutMs - 250) {
                client.setSoTimeout(nextTimeoutMs);
                lastTimeoutMs = nextTimeoutMs;
            }
            int n = input.read(single, 0, 1);
            if (n < 0) {
                break;
            }
            if (n == 0) {
                continue;
            }
            byte b = single[0];
            if (b == '\n') {
                foundNewline = true;
                break;
            }
            if (out.size() >= maxBytes) {
                // Allow a single trailing CR immediately preceding LF within line bound.
                if (out.size() == maxBytes && b == '\r') {
                    remainingMs = remainingMillis(deadlineNanos);
                    if (remainingMs <= 0L) {
                        throw new SocketTimeoutException("read_deadline_exceeded");
                    }
                    client.setSoTimeout((int) Math.min(READ_TIMEOUT_MS, remainingMs));
                    int next = input.read(single, 0, 1);
                    if (next == 1 && single[0] == '\n') {
                        foundNewline = true;
                        break;
                    }
                }
                throw new LineTooLongException();
            }
            out.write(b);
        }
        if (!foundNewline || out.size() == 0) {
            return null;
        }
        byte[] bytes = out.toByteArray();
        int len = bytes.length;
        if (len > 0 && bytes[len - 1] == '\r') {
            len--;
        }
        if (len == 0) {
            return null;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(bytes, 0, len)).toString();
    }

    static JSONObject parseSingleObject(String line) throws JSONException {
        JSONTokener tokener = new JSONTokener(line);
        Object value = tokener.nextValue();
        if (!(value instanceof JSONObject)) {
            throw new JSONException("expected_object");
        }
        if (tokener.nextClean() != 0) {
            throw new JSONException("trailing_data");
        }
        return (JSONObject) value;
    }

    static JSONObject validateAndSanitizeArgs(String toolName, JSONObject raw)
            throws JSONException {
        switch (toolName) {
            case "native_status":
            case "ui_dump":
            case "end_voice_session":
                if (raw.length() != 0) {
                    throw new IllegalArgumentException("unexpected_arguments");
                }
                return new JSONObject();
            case "screenshot": {
                if (!hasOnlyKeys(raw, "original")) {
                    throw new IllegalArgumentException("unexpected_arguments");
                }
                JSONObject clean = new JSONObject();
                if (raw.has("original")) {
                    Object original = raw.opt("original");
                    if (!(original instanceof Boolean)) {
                        throw new IllegalArgumentException("invalid_original");
                    }
                    clean.put("original", original);
                }
                return clean;
            }
            case "annotate_screen":
                return validateAnnotateArgs(raw);
            case "request_approval": {
                if (!hasOnlyKeys(raw, "summary") || !raw.has("summary")) {
                    throw new IllegalArgumentException("unexpected_arguments");
                }
                Object summaryObj = raw.opt("summary");
                if (!(summaryObj instanceof String)) {
                    throw new IllegalArgumentException("invalid_summary");
                }
                String summary = ((String) summaryObj).trim();
                if (summary.isEmpty()
                        || summary.length() > MAX_APPROVAL_SUMMARY_CHARS
                        || summary.getBytes(StandardCharsets.UTF_8).length > MAX_APPROVAL_SUMMARY_BYTES
                        || hasDisallowedControlChars(summary, true)) {
                    throw new IllegalArgumentException("invalid_summary");
                }
                return new JSONObject().put("summary", summary);
            }
            default:
                throw new UnsupportedOperationException("unsupported_tool");
        }
    }

    private static JSONObject validateAnnotateArgs(JSONObject raw) throws JSONException {
        if (!hasOnlyKeys(raw, "items") || !raw.has("items")) {
            throw new IllegalArgumentException("unexpected_arguments");
        }
        Object itemsObj = raw.opt("items");
        if (!(itemsObj instanceof JSONArray)) {
            throw new IllegalArgumentException("invalid_items");
        }
        JSONArray items = (JSONArray) itemsObj;
        if (items.length() > MAX_ANNOTATE_ITEMS) {
            throw new IllegalArgumentException("too_many_items");
        }
        JSONArray cleanItems = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            Object entry = items.opt(i);
            if (!(entry instanceof JSONObject)) {
                throw new IllegalArgumentException("invalid_item");
            }
            JSONObject item = (JSONObject) entry;
            Object typeObj = item.opt("type");
            if (!(typeObj instanceof String)) {
                throw new IllegalArgumentException("invalid_item_type");
            }
            String type = (String) typeObj;
            double x = requireFiniteNumber(item, "x", MAX_COORD_ABS);
            double y = requireFiniteNumber(item, "y", MAX_COORD_ABS);
            JSONObject clean = new JSONObject()
                    .put("type", type)
                    .put("x", x)
                    .put("y", y);
            switch (type) {
                case "circle":
                    if (!hasOnlyKeys(item, "type", "x", "y", "radius")) {
                        throw new IllegalArgumentException("unexpected_item_key");
                    }
                    if (item.has("radius")) {
                        double radius = requireFiniteNumber(item, "radius", MAX_RADIUS);
                        if (radius <= 0.0) {
                            throw new IllegalArgumentException("invalid_radius");
                        }
                        clean.put("radius", radius);
                    }
                    break;
                case "line":
                    if (!hasOnlyKeys(item, "type", "x", "y", "x2", "y2")) {
                        throw new IllegalArgumentException("unexpected_item_key");
                    }
                    double x2 = requireFiniteNumber(item, "x2", MAX_COORD_ABS);
                    double y2 = requireFiniteNumber(item, "y2", MAX_COORD_ABS);
                    clean.put("x2", x2).put("y2", y2);
                    break;
                case "text": {
                    if (!hasOnlyKeys(item, "type", "x", "y", "text") || !item.has("text")) {
                        throw new IllegalArgumentException("unexpected_item_key");
                    }
                    Object textObj = item.opt("text");
                    if (!(textObj instanceof String)) {
                        throw new IllegalArgumentException("invalid_item_text");
                    }
                    String text = ((String) textObj).trim();
                    if (text.isEmpty()
                            || text.length() > MAX_ANNOTATE_TEXT_CHARS
                            || hasDisallowedControlChars(text, false)) {
                        throw new IllegalArgumentException("invalid_item_text");
                    }
                    clean.put("text", text);
                    break;
                }
                default:
                    throw new IllegalArgumentException("invalid_item_type");
            }
            cleanItems.put(clean);
        }
        return new JSONObject().put("items", cleanItems);
    }

    private static double requireFiniteNumber(JSONObject obj, String key, double maxAbs) {
        if (!obj.has(key)) {
            throw new IllegalArgumentException("missing_" + key);
        }
        Object value = obj.opt(key);
        if (!(value instanceof Number)) {
            throw new IllegalArgumentException("invalid_" + key);
        }
        double d = ((Number) value).doubleValue();
        if (!Double.isFinite(d) || Math.abs(d) > maxAbs) {
            throw new IllegalArgumentException("out_of_bounds_" + key);
        }
        return d;
    }

    private static boolean hasOnlyKeys(JSONObject obj, String... allowed) {
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean match = false;
            for (String candidate : allowed) {
                if (candidate.equals(key)) {
                    match = true;
                    break;
                }
            }
            if (!match) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasDisallowedControlChars(String s, boolean allowNewline) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (allowNewline && c == '\n') {
                continue;
            }
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    static JSONObject shapeResponse(String toolName, JSONObject dispatched) throws JSONException {
        if (dispatched == null) {
            return errorObject("dispatch_failed");
        }
        Object okObj = dispatched.opt("ok");
        if (!(okObj instanceof Boolean)) {
            return errorObject("invalid_response");
        }
        if (!((Boolean) okObj)) {
            Object errObj = dispatched.opt("error");
            String code = (errObj instanceof String && ERROR_CODE.matcher((String) errObj).matches())
                    ? (String) errObj
                    : "dispatch_failed";
            return errorObject(code);
        }

        String text = "";
        if (dispatched.has("text") && !dispatched.isNull("text")) {
            Object textObj = dispatched.opt("text");
            if (!(textObj instanceof String)) {
                return errorObject("invalid_response");
            }
            text = (String) textObj;
            if (text.getBytes(StandardCharsets.UTF_8).length > MAX_RESPONSE_TEXT_BYTES) {
                return errorObject("invalid_response");
            }
        }

        JSONObject result = new JSONObject()
                .put("ok", true)
                .put("text", text);

        if (dispatched.has("image") && !dispatched.isNull("image")) {
            if (!"screenshot".equals(toolName)) {
                return errorObject("invalid_response");
            }
            Object imgObj = dispatched.opt("image");
            if (!(imgObj instanceof String)) {
                return errorObject("invalid_image");
            }
            String image = (String) imgObj;
            if (!isValidPngBase64(image)) {
                return errorObject("invalid_image");
            }
            result.put("image", image);
        }
        return result;
    }

    static boolean isValidPngBase64(String b64) {
        if (b64 == null || b64.isEmpty() || b64.length() > MAX_IMAGE_BASE64_CHARS) {
            return false;
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (decoded.length < PNG_SIGNATURE.length || decoded.length > MAX_IMAGE_BINARY_BYTES) {
            return false;
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (decoded[i] != PNG_SIGNATURE[i]) {
                return false;
            }
        }
        return true;
    }

    private static String mapDispatchException(Throwable cause) {
        if (cause instanceof SecurityException) {
            return "permission_denied";
        }
        if (cause instanceof IllegalArgumentException) {
            return "invalid_arguments";
        }
        if (cause instanceof UnsupportedOperationException) {
            return "unsupported_tool";
        }
        if (cause instanceof TimeoutException) {
            return "timeout";
        }
        if (cause instanceof InterruptedException) {
            return "cancelled";
        }
        return "dispatch_failed";
    }

    private static JSONObject errorObject(String code) throws JSONException {
        return new JSONObject().put("ok", false).put("error", code);
    }

    private static void writeError(Socket client, String code) throws IOException, JSONException {
        writeJson(client, errorObject(code));
    }

    private static void writeJson(Socket client, JSONObject json) throws IOException {
        OutputStream out = client.getOutputStream();
        out.write((json.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static File prepareNativeDir(File nativeDir) throws IOException, ErrnoException {
        if (!nativeDir.exists() && !nativeDir.mkdirs()) {
            throw new IOException("native_dir_failed");
        }
        StructStat stat = Os.lstat(nativeDir.getAbsolutePath());
        if (!OsConstants.S_ISDIR(stat.st_mode)) {
            throw new IOException("native_dir_invalid");
        }
        Os.chmod(nativeDir.getAbsolutePath(), 0700);
        return nativeDir;
    }

    private static long[] writeEndpointAtomic(File dir, File target, byte[] data)
            throws IOException, ErrnoException {
        byte[] suffix = new byte[8];
        new SecureRandom().nextBytes(suffix);
        File temp = new File(dir, ".guide-endpoint-" + toHex(suffix) + ".tmp");
        String tempPath = temp.getAbsolutePath();
        FileDescriptor fd = null;
        boolean moved = false;
        try {
            fd = Os.open(
                    tempPath,
                    OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW,
                    0600
            );
            Os.chmod(tempPath, 0600);
            int offset = 0;
            while (offset < data.length) {
                int written = Os.write(fd, data, offset, data.length - offset);
                if (written <= 0) {
                    throw new IOException("short_write");
                }
                offset += written;
            }
            StructStat stat = Os.fstat(fd);
            Os.fsync(fd);
            Os.close(fd);
            fd = null;
            Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
            );
            moved = true;
            fsyncDirectoryQuietly(dir);
            return new long[]{stat.st_dev, stat.st_ino};
        } finally {
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (ErrnoException ignored) {
                }
            }
            if (!moved) {
                temp.delete();
            }
        }
    }

    private static void fsyncDirectoryQuietly(File dir) {
        FileDescriptor dirFd = null;
        try {
            dirFd = Os.open(dir.getAbsolutePath(), OsConstants.O_RDONLY, 0);
            Os.fsync(dirFd);
        } catch (ErrnoException ignored) {
        } finally {
            if (dirFd != null) {
                try {
                    Os.close(dirFd);
                } catch (ErrnoException ignored) {
                }
            }
        }
    }

    private void deleteOwnedEndpoint() {
        File target = endpointFile;
        boolean owned = endpointOwned;
        endpointFile = null;
        endpointOwned = false;
        if (!owned || target == null) {
            return;
        }
        try {
            StructStat stat = Os.lstat(target.getAbsolutePath());
            if (stat.st_dev == endpointDev && stat.st_ino == endpointIno) {
                target.delete();
            }
        } catch (ErrnoException ignored) {
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static final class LineTooLongException extends Exception {
    }
}

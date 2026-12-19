package ai.agentos.console;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AgentFiles {
    private static final Object REQUEST_SLOT = new Object();
    private static final Pattern DEVICE_CODE = Pattern.compile("\\b[A-Z0-9]{4,6}-[A-Z0-9]{4,6}\\b");
    private final File request;
    private final File response;
    private final File account;

    AgentFiles(File directory) {
        request = new File(directory, "request");
        response = new File(directory, "response");
        account = new File(directory, "account");
    }

    boolean submit(String command, String prompt) throws IOException {
        synchronized (REQUEST_SLOT) {
            if (request.exists()) return false;
            byte[] data = (command + "\n" + prompt).getBytes(StandardCharsets.UTF_8);
            publish(request, data);
            return true;
        }
    }

    static void publish(File target, byte[] data) throws IOException {
        File temporary = File.createTempFile(target.getName() + "-", ".tmp", target.getParentFile());
        try {
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                out.write(data);
                out.getFD().sync();
            }
            if (!temporary.renameTo(target)) throw new IOException("Unable to publish " + target.getName());
        } finally {
            temporary.delete();
        }
    }

    Snapshot read() throws IOException {
        return new Snapshot(request.exists(), readIfAvailable(response), readIfAvailable(account));
    }

    private String readIfAvailable(File file) throws IOException {
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (FileNotFoundException | java.nio.file.NoSuchFileException ignored) {
            return "";
        }
    }

    static final class Snapshot {
        final boolean pending;
        final String status;
        final String account;
        final String deviceCode;

        Snapshot(boolean pending, String text, String account) {
            this.pending = pending;
            int line = text.indexOf('\n');
            status = (line < 0 ? text : text.substring(0, line)).trim();
            String accountStatus = account.trim();
            this.account = accountStatus.equals("signed_in") || accountStatus.equals("signed_out")
                    ? accountStatus : "unknown";
            Matcher code = DEVICE_CODE.matcher(line >= 0 && status.equals("RUNNING login")
                    ? text.substring(line + 1) : "");
            deviceCode = code.find() ? code.group() : "";
        }

        boolean sameAs(Snapshot other) {
            return pending == other.pending && status.equals(other.status) && account.equals(other.account)
                    && deviceCode.equals(other.deviceCode);
        }
    }
}

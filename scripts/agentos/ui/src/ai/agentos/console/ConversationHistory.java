package ai.agentos.console;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class ConversationHistory {
    private final File file;
    private BasicFileAttributes stamp;
    private List<Entry> history = Collections.emptyList();

    ConversationHistory(File directory) {
        file = new File(directory, "chat.jsonl");
    }

    List<Entry> read() throws IOException {
        try {
            BasicFileAttributes current = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            if (stamp != null && current.size() == stamp.size()
                    && current.lastModifiedTime().equals(stamp.lastModifiedTime())
                    && Objects.equals(current.fileKey(), stamp.fileKey())) return history;

            Map<String, Entry> entries = new LinkedHashMap<>();
            try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
                String line;
                for (int number = 1; (line = reader.readLine()) != null; number++) {
                    Entry entry = parse(line, number);
                    if (entry != null) entries.put(entry.key, entry);
                }
            }
            List<Entry> next = new ArrayList<>(entries.values());
            if (!next.equals(history)) history = Collections.unmodifiableList(next);
            stamp = current;
        } catch (NoSuchFileException ignored) {
            stamp = null;
            history = Collections.emptyList();
        }
        return history;
    }

    private Entry parse(String line, int number) {
        try {
            JSONObject entry = new JSONObject(line);
            String role = string(entry, "role");
            Object text = entry.opt("text");
            if (!(text instanceof String) || !(role.equals("user") || role.equals("assistant")
                    || role.equals("tool") || role.equals("progress") || role.equals("error"))) return null;

            String id = string(entry, "id");
            String key = id.isEmpty() ? "line:" + number : "id:" + id;
            return new Entry(key, role, (String) text, string(entry, "status"));
        } catch (JSONException ignored) {
            return null;
        }
    }

    private String string(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String ? (String) value : "";
    }

    static final class Entry {
        final String key;
        final String role;
        final String text;
        final String status;

        Entry(String key, String role, String text, String status) {
            this.key = key;
            this.role = role;
            this.text = text;
            this.status = status;
        }

        boolean isActivity() {
            return role.equals("tool") || role.equals("progress");
        }

        @Override public boolean equals(Object value) {
            if (!(value instanceof Entry)) return false;
            Entry other = (Entry) value;
            return key.equals(other.key) && role.equals(other.role) && text.equals(other.text)
                    && status.equals(other.status);
        }

        @Override public int hashCode() {
            return Objects.hash(key, role, text, status);
        }
    }
}

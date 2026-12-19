package ai.agentos.console;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class SessionCatalog {
    static final SessionCatalog EMPTY = new SessionCatalog("", Collections.emptyList());
    final String current;
    final List<Session> sessions;

    private SessionCatalog(String current, List<Session> sessions) {
        this.current = current;
        this.sessions = Collections.unmodifiableList(sessions);
    }

    static SessionCatalog read(File file) throws IOException {
        try {
            String contents = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject document = new JSONObject(contents);
            JSONArray entries = document.getJSONArray("sessions");
            Map<String, Session> latest = new LinkedHashMap<>();
            for (int index = 0; index < entries.length(); index++) {
                JSONObject item = entries.optJSONObject(index);
                if (item == null) continue;
                String id = identifier(item, "id");
                if (id.isEmpty()) continue;
                String title = string(item, "title").replaceAll("\\s+", " ");
                long updatedAt = Math.max(0L, item.optLong("updatedAt", 0));
                Session previous = latest.get(id);
                if (previous == null || previous.updatedAt < updatedAt) latest.put(id, new Session(id, title, updatedAt));
            }
            List<Session> ordered = new ArrayList<>(latest.values());
            ordered.sort(Comparator.comparingLong((Session item) -> item.updatedAt).reversed());
            return new SessionCatalog(identifier(document, "current"), ordered);
        } catch (NoSuchFileException absent) {
            return EMPTY;
        } catch (JSONException invalid) {
            throw new IOException("Invalid session list", invalid);
        }
    }

    private static String identifier(JSONObject object, String key) {
        String value = string(object, key);
        return value.indexOf('\n') < 0 && value.indexOf('\r') < 0 ? value : "";
    }

    private static String string(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String ? ((String) value).trim() : "";
    }

    @Override public boolean equals(Object value) {
        if (!(value instanceof SessionCatalog)) return false;
        SessionCatalog other = (SessionCatalog) value;
        return current.equals(other.current) && sessions.equals(other.sessions);
    }

    @Override public int hashCode() {
        return Objects.hash(current, sessions);
    }

    static final class Session {
        final String id;
        final String title;
        final long updatedAt;

        Session(String id, String title, long updatedAt) {
            this.id = id;
            this.title = title;
            this.updatedAt = updatedAt;
        }

        @Override public boolean equals(Object value) {
            if (!(value instanceof Session)) return false;
            Session other = (Session) value;
            return id.equals(other.id) && title.equals(other.title) && updatedAt == other.updatedAt;
        }

        @Override public int hashCode() {
            return Objects.hash(id, title, updatedAt);
        }
    }
}

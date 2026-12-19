package ai.agentos.console;

import android.util.JsonReader;
import android.util.JsonToken;
import android.util.JsonWriter;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

final class GuestClipboardRequest {
    static final int MAX_WIRE_BYTES = 400 * 1024;
    private static final int MAX_TEXT_BYTES = 64 * 1024;
    private static final long REQUEST_LIFETIME_MS = 7_000;
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    final String id;
    private final String instance;
    final boolean push;
    final String text;
    private final long expires;

    private GuestClipboardRequest(String id, String instance, boolean push, String text, long expires) {
        this.id = id;
        this.instance = instance;
        this.push = push;
        this.text = text;
        this.expires = expires;
    }

    static GuestClipboardRequest decode(byte[] bytes, long now) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_WIRE_BYTES) return null;
        String json = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            String version = null;
            String id = null;
            String instance = null;
            String operation = null;
            String text = null;
            long expires = 0;
            Set<String> fields = new HashSet<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String field = reader.nextName();
                if (!fields.add(field)) return null;
                switch (field) {
                    case "v": version = next(reader, JsonToken.NUMBER); break;
                    case "id": id = next(reader, JsonToken.STRING); break;
                    case "instance": instance = next(reader, JsonToken.STRING); break;
                    case "op": operation = next(reader, JsonToken.STRING); break;
                    case "text": text = next(reader, JsonToken.STRING); break;
                    case "expires": expires = Long.parseLong(next(reader, JsonToken.NUMBER)); break;
                    default: return null;
                }
            }
            reader.endObject();
            boolean push = "push".equals(operation);
            if (reader.peek() != JsonToken.END_DOCUMENT || !"1".equals(version) || !validId(id)
                    || !validId(instance) || (!push && (!"pull".equals(operation) || fields.contains("text")))
                    || expires <= now || expires > now + REQUEST_LIFETIME_MS) return null;
            return new GuestClipboardRequest(id, instance, push, text, expires);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return null;
        }
    }

    private static String next(JsonReader reader, JsonToken expected) throws IOException {
        if (reader.peek() != expected) throw new IllegalStateException();
        return reader.nextString();
    }

    static boolean validId(String id) {
        return id != null && UUID.matcher(id).matches();
    }

    boolean matches(GuestClipboardRequest other) {
        return other != null && id.equals(other.id) && instance.equals(other.instance)
                && push == other.push && Objects.equals(text, other.text) && expires == other.expires;
    }

    static String textStatus(CharSequence text) {
        if (text == null || text.length() == 0) return "empty";
        if (text.length() > MAX_TEXT_BYTES) return "large";
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (++i >= text.length() || !Character.isLowSurrogate(text.charAt(i))) return "unsupported";
                bytes += 4;
            } else if (ch == 0 || Character.isLowSurrogate(ch)) {
                return "unsupported";
            } else {
                bytes += ch <= 0x7f ? 1 : ch <= 0x7ff ? 2 : 3;
            }
            if (bytes > MAX_TEXT_BYTES) return "large";
        }
        return "ok";
    }

    byte[] reply(String status, String payload) throws IOException {
        StringWriter output = new StringWriter();
        try (JsonWriter writer = new JsonWriter(output)) {
            writer.beginObject().name("v").value(1).name("id").value(id).name("instance").value(instance)
                    .name("status").value(status);
            if (!push && "ok".equals(status)) writer.name("text").value(payload);
            writer.endObject();
        }
        return output.toString().getBytes(StandardCharsets.UTF_8);
    }
}

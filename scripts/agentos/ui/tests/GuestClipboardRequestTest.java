package ai.agentos.console;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.Intent;
import android.net.Uri;
import android.os.PersistableBundle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Standalone test using the Android framework's JsonReader and JsonWriter. */
public final class GuestClipboardRequestTest {
    private static final String ID = "56eb4b19-2159-41bd-b35b-79e6575db711";
    private static final String INSTANCE = "727439c1-6428-43d0-93eb-b9d335fb5a56";
    private static final long NOW = 1_750_000_000_000L;

    public static void main(String[] args) throws Exception {
        String rawText = " 中文\r\n\t😀 \"quoted\" ";
        String pushJson = request("push", NOW + 7_000, ",\"text\":\" 中文\\r\\n\\t😀 \\\"quoted\\\" \"");
        GuestClipboardRequest push = decode(pushJson);
        check(push != null && push.push && rawText.equals(push.text), "push did not preserve text");
        check(push.matches(decode(pushJson)), "the same request did not match");
        check(!push.matches(decode(pushJson.replace("quoted", "changed"))), "modified payload matched");
        check(!push.matches(decode(pushJson.replace(INSTANCE, ID))), "modified instance matched");
        check(!push.matches(decode(pushJson.replace(Long.toString(NOW + 7_000), Long.toString(NOW + 6_000)))),
                "modified deadline matched");
        check(push.matches(decode(pushJson + "\n")), "trailing whitespace broke decoding");

        String pullJson = request("pull", NOW + 1, "");
        GuestClipboardRequest pull = decode(pullJson);
        check(pull != null && !pull.push && pull.text == null, "valid pull rejected");
        check(!push.matches(pull), "same ID with different operations matched");
        check(decode(request("pull", NOW, "")) == null, "expired request accepted");
        check(decode(request("push", NOW + 7_001, "")) == null, "overlong lifetime accepted");
        check(decode(request("pull", NOW + 1, ",\"text\":\"\"")) == null, "unexpected pull payload accepted");
        check(decode(pullJson.replace(ID, "/" + ID)) == null, "a path was accepted as an ID");
        check(decode(pullJson.replace(INSTANCE, INSTANCE.toUpperCase(java.util.Locale.ROOT))) == null,
                "uppercase instance accepted");
        check(decode(request("pull", NOW + 1, ",\"op\":\"push\"")) == null, "duplicate field accepted");
        check(decode(pullJson.replace("\"v\":1", "\"v\":1.0")) == null, "non-integer protocol marker accepted");
        check(decode(pullJson.replace("\"v\":1", "\"v\":\"1\"")) == null, "string protocol marker accepted");
        check(decode(pullJson.replace("\"v\":1", "\"v\":2")) == null, "unknown protocol version accepted");
        check(decode(pullJson + "{}") == null, "trailing JSON object accepted");
        check(GuestClipboardRequest.decode(new byte[GuestClipboardRequest.MAX_WIRE_BYTES + 1], NOW) == null,
                "oversized wire request accepted");
        try {
            check(GuestClipboardRequest.decode(new byte[] {(byte) 0xc3, 0x28}, NOW) == null,
                    "malformed UTF-8 accepted");
        } catch (IOException expected) {
            // The mailbox maps malformed UTF-8 to an ignored request.
        }

        checkStatus("ok", repeat('a', 65_536));
        checkStatus("large", repeat('a', 65_537));
        checkStatus("ok", repeat('中', 21_845) + 'a');
        checkStatus("large", repeat('中', 21_846));
        checkStatus("ok", "😀" + repeat('a', 65_532));
        checkStatus("large", "😀" + repeat('a', 65_533));
        checkStatus("ok", rawText);
        checkStatus("empty", "");
        checkStatus("empty", null);
        checkStatus("unsupported", "a\0b");
        checkStatus("unsupported", "\ud83d");
        checkStatus("unsupported", "\ude00");

        String replyFields = "{\"v\":1,\"id\":\"" + ID + "\",\"instance\":\"" + INSTANCE + "\",\"status\":";
        check(reply(push, "ok", rawText).equals(replyFields + "\"ok\"}"), "push echoed private text");
        check(reply(pull, "sensitive", rawText).equals(replyFields + "\"sensitive\"}"), "failure carried private text");
        check(reply(pull, "ok", rawText).equals(replyFields + "\"ok\",\"text\":\" 中文\\r\\n\\t😀 \\\"quoted\\\" \"}"),
                "successful pull did not preserve text");
        String escaped = repeat('\u0001', 65_536);
        check(pull.reply("ok", escaped).length <= GuestClipboardRequest.MAX_WIRE_BYTES,
                "escaped 64 KiB payload exceeded the mailbox limit");
        checkClipSelection();
        System.out.println("PASS: clipboard request validation, replay checks, clip selection, and reply payloads");
    }

    private static void checkClipSelection() {
        String link = "https://example.com/路?q=x%20y";
        ClipData rich = ClipData.newHtmlText("rich", "plain 中文", "<b>rich text</b>");
        check("ok".equals(GuestClipboard.descriptionStatus(rich.getDescription())), "rich plain fallback rejected");
        check("plain 中文".contentEquals(GuestClipboard.extractText(rich)), "rich clip did not use plain fallback");

        ClipData web = ClipData.newRawUri("web", Uri.parse(link));
        check("ok".equals(GuestClipboard.descriptionStatus(web.getDescription())), "web URI description rejected");
        check(link.contentEquals(GuestClipboard.extractText(web)), "web link was not preserved");
        check(GuestClipboard.extractText(ClipData.newRawUri("local", Uri.parse("file:///sdcard/item"))) == null,
                "file URI accepted");
        check(GuestClipboard.extractText(ClipData.newRawUri("provider", Uri.parse("content://provider/item"))) == null,
                "content URI accepted");
        check(GuestClipboard.extractText(ClipData.newRawUri("custom", Uri.parse("custom://host/item"))) == null,
                "custom URI accepted");
        check(GuestClipboard.extractText(ClipData.newRawUri("hostless", Uri.parse("https:///item"))) == null,
                "hostless URL accepted");
        check(GuestClipboard.extractText(ClipData.newIntent("intent", new Intent("test"))) == null,
                "intent accepted");
        rich.addItem(new ClipData.Item("second"));
        check(GuestClipboard.extractText(rich) == null, "multiple items accepted");

        ClipData sensitive = ClipData.newPlainText("sensitive", "marker");
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
        sensitive.getDescription().setExtras(extras);
        check("sensitive".equals(GuestClipboard.descriptionStatus(sensitive.getDescription())),
                "sensitive clipboard marker ignored");
        check("empty".equals(GuestClipboard.descriptionStatus(null)), "missing clip description was not empty");
    }

    private static String request(String op, long expires, String extra) {
        return "{\"v\":1,\"id\":\"" + ID + "\",\"instance\":\"" + INSTANCE + "\",\"op\":\"" + op
                + "\",\"expires\":" + expires + extra + "}";
    }

    private static GuestClipboardRequest decode(String json) {
        try {
            return GuestClipboardRequest.decode(json.getBytes(StandardCharsets.UTF_8), NOW);
        } catch (IOException error) {
            return null;
        }
    }

    private static String reply(GuestClipboardRequest request, String status, String text) throws IOException {
        return new String(request.reply(status, text), StandardCharsets.UTF_8);
    }

    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private static void checkStatus(String expected, String text) {
        check(expected.equals(GuestClipboardRequest.textStatus(text)), "wrong text status, expected " + expected);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

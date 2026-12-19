package ai.agentos.console;

import android.text.InputType;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

public final class SystemEditorTextTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final long NOW = 1_800_000_000_000L;

    public static void main(String[] args) throws CharacterCodingException {
        readsOneBoundedRequest();
        restrictsEditorMetadata();
        verifiesWholeFieldReplacement();
        verifiesLegacyEditor();
    }

    private static void readsOneBoundedRequest() throws CharacterCodingException {
        String text = "你好👋\nAgentOS\t测试";
        SystemEditorText.Request request = SystemEditorText.parse(wire(NOW + 8_000, text), NOW);
        check(request.id.equals(ID) && request.packageName.equals("com.tencent.mm"), "request target");
        check(request.text.equals(text) && request.remainingMs == 8_000, "exact UTF-8 payload and lifetime");
        rejects(wire(NOW, text));
        rejects(wire(NOW + 8_001, text));
        rejects(wire(NOW + 8_000, ""));
        rejects(wire(NOW + 8_000, "\u0000"));
        String[] badUtf8 = wire(NOW + 8_000, text);
        badUtf8[3] = "ww==";
        rejects(badUtf8);
        String[] wrongPackage = wire(NOW + 8_000, text);
        wrongPackage[2] = "com.tencent.mm/.Activity";
        rejects(wrongPackage);
    }

    private static void restrictsEditorMetadata() {
        int plain = InputType.TYPE_CLASS_TEXT;
        check(SystemEditorText.allowsEditor(plain, "输入消息"), "ordinary message editor");
        check(SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE),
                "short-message type");
        check(!SystemEditorText.allowsEditor(InputType.TYPE_NULL), "unknown input type");
        check(SystemEditorText.allowsEditor(InputType.TYPE_CLASS_NUMBER, "Apartment number"), "ordinary number field");
        check(!SystemEditorText.allowsEditor(InputType.TYPE_CLASS_NUMBER, "Bank card number"), "card number field");
        check(!SystemEditorText.allowsEditor(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD),
                "numeric password");
        check(!SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD),
                "visible password");
        check(!SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD),
                "web password");
        check(SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS),
                "email address input type");
        check(SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS),
                "web email address input type");
        check(SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_FILTER), "search input type");
        check(SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_URI), "URL input type");
        check(SystemEditorText.allowsEditor(plain | InputType.TYPE_TEXT_VARIATION_PERSON_NAME), "person name input type");
        check(!SystemEditorText.allowsEditor(plain, "Enter credit card number"), "card hint");
        check(!SystemEditorText.allowsEditor(plain, null, "请输入验证码"), "verification hint");
        check(!SystemEditorText.allowsEditor(plain, "recovery_code"), "recovery field name");
        check(!SystemEditorText.protectedPackage("com.android.settings"), "settings search package");
        check(!SystemEditorText.protectedPackage("com.android.chrome"), "browser package");
        check(SystemEditorText.protectedPackage("com.android.systemui"), "system UI package");
        check(SystemEditorText.protectedPackage("com.google.android.permissioncontroller"), "permissions package");
        check(!SystemEditorText.protectedPackage("com.tencent.mm"), "messaging package");
    }

    private static void verifiesWholeFieldReplacement() {
        FakeEditor editor = new FakeEditor("旧文字😀", 2, 2, 0);
        SystemEditorText.Snapshot before = editor.read();
        check(before.usableBeforeSelect(-1, -1), "ordinary original snapshot");
        editor.select(0, 1);
        check(!editor.read().selectedAllOf(before), "partially selected text");
        editor.select(0, before.text.length());
        check(editor.read().selectedAllOf(before), "whole UTF-16 range selected");
        editor.commit("新文字👋");
        check(editor.read().matchesCommit("新文字👋"), "whole-field Unicode replacement");
        check(!editor.read().matchesCommit("新文字"), "filtered or truncated replacement");

        check(SystemEditorText.Snapshot.whole("partial", 0, 7, 2) == null, "nonzero window offset");
        check(SystemEditorText.Snapshot.whole("abc", 0, 4, 0) == null, "invalid selection");
        String atLimit = new String(new char[SystemEditorText.READ_LENGTH]);
        check(SystemEditorText.Snapshot.whole(atLimit, 0, 0, 0) == null, "bounded surrounding text");
        SystemEditorText.Snapshot beforeChange = editor.read();
        editor.text = "同样长度👋";
        editor.select(0, editor.text.length());
        check(!editor.read().selectedAllOf(beforeChange), "selection changed the text or captured a different field");
    }

    private static void verifiesLegacyEditor() {
        FakeEditor empty = new FakeEditor("", 0, 0, -1);
        SystemEditorText.Snapshot original = empty.read();
        check(original.usableBeforeSelect(0, 0), "empty legacy field with initial cursor at zero");
        check(!original.usableBeforeSelect(3, 3), "empty legacy response with impossible initial cursor");
        check(empty.read().selectedAllOf(original), "empty range is the whole field");
        empty.commit("新内容");
        check(empty.read().matchesCommit("新内容"), "legacy empty field now contains exact text");
        empty.select(1, 1);
        check(!empty.read().matchesCommit("新内容"), "unanchored legacy cursor after commit");

        FakeEditor populated = new FakeEditor("旧内容", 1, 1, -1);
        SystemEditorText.Snapshot before = populated.read();
        check(before.usableBeforeSelect(-1, -1), "legacy nonempty candidate");
        populated.select(0, before.text.length());
        check(populated.read().selectedAllOf(before), "exact legacy whole field selected");
        populated.commit("新内容😀");
        check(populated.read().matchesCommit("新内容😀"), "legacy replacement checked after commit");
    }

    private static String[] wire(long expires, String text) {
        return new String[] {ID, Long.toString(expires), "com.tencent.mm",
                Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)), ""};
    }

    private static void rejects(String[] wire) {
        try {
            SystemEditorText.parse(wire, NOW);
            throw new AssertionError("Accepted malformed or expired request");
        } catch (IllegalArgumentException | CharacterCodingException expected) {
            // Rejected before editor interaction.
        }
    }

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }

    private static final class FakeEditor {
        String text;
        int start;
        int end;
        final int offset;

        FakeEditor(String text, int start, int end, int offset) {
            this.text = text;
            this.start = start;
            this.end = end;
            this.offset = offset;
        }

        void select(int start, int end) {
            this.start = start;
            this.end = end;
        }

        void commit(String replacement) {
            text = text.substring(0, start) + replacement + text.substring(end);
            select(start + replacement.length(), start + replacement.length());
        }

        SystemEditorText.Snapshot read() {
            return SystemEditorText.Snapshot.whole(text, start, end, offset);
        }
    }
}

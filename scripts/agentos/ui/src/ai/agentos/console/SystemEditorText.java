package ai.agentos.console;

import android.text.InputType;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

final class SystemEditorText {
    static final int MAX_TEXT_BYTES = 64 * 1024;
    static final int READ_LENGTH = MAX_TEXT_BYTES + 1;
    static final int MAX_REQUEST_BYTES = 128 * 1024;
    static final long MAX_LIFETIME_MS = 8_000;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+");
    private static final Pattern SENSITIVE = Pattern.compile(
            "password|passcode|passphrase|secret|paypin|newpin|oldpin|confirmpin|passwd|securitycode|verificationcode|"
            + "onetimecode|bankcard|cardnumber|creditcard|debitcard|payment|recoverycode|"
            + "recoveryphrase|seedphrase|credential|login|username|signin|autofill|"
            + "(?:^|[^a-z])(?:pin|otp|2fa|mfa|cvv|cvc|iban|totp)(?:[^a-z]|$)|"
            + "密码|口令|验证码|核验码|校验码|安全码|登录|支付|付款|银行卡|信用卡|卡号|助记词|恢复码|"
            + "密碼|驗證碼|驗證代碼|帳號登入|銀行卡|卡號|助記詞|復原碼");

    private SystemEditorText() {}

    static boolean validId(String value) {
        return ID.matcher(value).matches();
    }

    static Request parse(String[] lines, long now) throws CharacterCodingException {
        if (lines.length != 5 || !lines[4].isEmpty() || !validId(lines[0])
                || !lines[1].matches("[0-9]{1,16}") || !PACKAGE.matcher(lines[2]).matches()) {
            throw new IllegalArgumentException("Invalid system editor request");
        }
        long expiresAt = Long.parseLong(lines[1]);
        if (expiresAt <= now || expiresAt - now > MAX_LIFETIME_MS) {
            throw new IllegalArgumentException("System editor request expired");
        }
        if (lines[3].length() > ((MAX_TEXT_BYTES + 2) / 3) * 4) {
            throw new IllegalArgumentException("Text exceeds 64 KiB");
        }
        byte[] bytes = Base64.getDecoder().decode(lines[3]);
        if (bytes.length == 0 || bytes.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("Text must be between 1 byte and 64 KiB");
        }
        String text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            if (Character.isISOControl(codePoint) && codePoint != '\n' && codePoint != '\r' && codePoint != '\t') {
                throw new IllegalArgumentException("Text contains an unsupported control character");
            }
            offset += Character.charCount(codePoint);
        }
        return new Request(lines[0], lines[2], text, expiresAt, expiresAt - now);
    }

    static boolean protectedPackage(String packageName) {
        if (packageName == null) return true;
        switch (packageName) {
            case "android":
            case "ai.agentos.console":
            case "com.android.systemui":
            case "com.android.permissioncontroller":
            case "com.android.packageinstaller":
            case "com.android.credentialmanager":
            case "com.google.android.systemui":
            case "com.google.android.permissioncontroller":
            case "com.google.android.packageinstaller":
            case "com.google.android.credentialmanager":
            case "com.google.android.gms":
            case "com.google.android.gsf.login":
                return true;
            default:
                return false;
        }
    }

    static boolean allowsEditor(int inputType, CharSequence... metadata) {
        if (!ordinaryInputType(inputType)) return false;
        for (CharSequence value : metadata) {
            if (value == null) continue;
            String label = value.toString().toLowerCase(Locale.ROOT);
            if (SENSITIVE.matcher(label).find()
                    || SENSITIVE.matcher(label.replaceAll("[\\s_.-]+", "")).find()) return false;
        }
        return true;
    }

    private static boolean ordinaryInputType(int inputType) {
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        switch (inputType & InputType.TYPE_MASK_CLASS) {
            case InputType.TYPE_CLASS_NUMBER:
                return variation == InputType.TYPE_NUMBER_VARIATION_NORMAL;
            case InputType.TYPE_CLASS_PHONE:
                return variation == 0;
            case InputType.TYPE_CLASS_DATETIME:
                return variation == InputType.TYPE_DATETIME_VARIATION_NORMAL
                        || variation == InputType.TYPE_DATETIME_VARIATION_DATE
                        || variation == InputType.TYPE_DATETIME_VARIATION_TIME;
            case InputType.TYPE_CLASS_TEXT:
                switch (variation) {
                    case InputType.TYPE_TEXT_VARIATION_NORMAL:
                    case InputType.TYPE_TEXT_VARIATION_URI:
                    case InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS:
                    case InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT:
                    case InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE:
                    case InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE:
                    case InputType.TYPE_TEXT_VARIATION_PERSON_NAME:
                    case InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS:
                    case InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT:
                    case InputType.TYPE_TEXT_VARIATION_FILTER:
                    case InputType.TYPE_TEXT_VARIATION_PHONETIC:
                    case InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS:
                        return true;
                    default:
                        return false;
                }
            default:
                return false;
        }
    }

    static final class Request {
        final String id;
        final String packageName;
        final String text;
        final long expiresAt;
        final long remainingMs;

        Request(String id, String packageName, String text, long expiresAt, long remainingMs) {
            this.id = id;
            this.packageName = packageName;
            this.text = text;
            this.expiresAt = expiresAt;
            this.remainingMs = remainingMs;
        }
    }

    static final class Snapshot {
        final String text;
        final int start;
        final int end;
        final int offset;

        private Snapshot(String text, int start, int end, int offset) {
            this.text = text;
            this.start = Math.min(start, end);
            this.end = Math.max(start, end);
            this.offset = offset;
        }

        static Snapshot whole(CharSequence value, int start, int end, int offset) {
            if (value == null || value.length() >= READ_LENGTH || (offset != 0 && offset != -1)
                    || start < 0 || end < 0 || start > value.length() || end > value.length()) return null;
            return new Snapshot(value.toString(), start, end, offset);
        }

        boolean usableBeforeSelect(int initialStart, int initialEnd) {
            // A legacy editor reports no absolute position. Its empty snapshot is usable only
            // when the editor also started with a selection at the beginning of the field.
            return offset == 0 || !text.isEmpty() || (initialStart == 0 && initialEnd == 0);
        }

        boolean selectedAllOf(Snapshot initial) {
            return start == 0 && end == text.length() && text.equals(initial.text);
        }

        boolean matchesCommit(String expected) {
            return text.equals(expected) && (offset == 0 || (start == end && end == text.length()));
        }
    }
}

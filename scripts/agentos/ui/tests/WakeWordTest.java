package ai.agentos.console;

public final class WakeWordTest {
    public static void main(String[] args) {
        for (String text : new String[]{"你好多多", "你好 多多", "你 好 多 多", "你好，多多！"}) {
            if (!WakeWordService.matches(text)) throw new AssertionError(text);
        }
        for (String text : new String[]{"", "[unk] 多多", "你好", "拼多多", "你好多人", "结束会话", "你好多多 [unk]"}) {
            if (WakeWordService.matches(text)) throw new AssertionError(text);
        }
        System.out.println("PASS: local Mandarin wake phrase and non-wake inputs");
    }
}

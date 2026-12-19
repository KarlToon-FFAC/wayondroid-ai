package ai.agentos.console;

import java.util.ArrayList;

import ai.agentos.console.RealtimeCaptionPriority.Caption;

public final class RealtimeCaptionWireTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        RealtimeCaptionWire wire = new RealtimeCaptionWire("test");
        ArrayList<Caption> events = new ArrayList<>();
        wire.read("other\nv2\n1\nstale\n2\nold\n", events::add);
        wire.read("test\nv2\n1\ntruncated\n2\n", events::add);
        check(events.isEmpty());
        String first = "test\nv2\n1\n你\n2\n我来\n";
        wire.read(first, events::add);
        wire.read(first, events::add);
        check(events.size() == 2 && events.get(0).user && !events.get(1).user);
        RealtimeCaptionPriority priority = new RealtimeCaptionPriority();
        for (Caption event : events) priority.offer(0, event, 0);
        check(priority.visible().text.equals("你"));
        wire.read("test\nv2\n1\n你好\n2\n我来\n", c -> priority.offer(0,c,100));
        check(priority.visible().text.equals("你好"));
        priority.advance(250);
        check(priority.visible().text.equals("我来"));
        wire.read("test\nv2\n1\n你好。\n2\n我来处理\n", c -> priority.offer(0,c,260));
        check(priority.visible().text.equals("我来处理"));
        wire.read("test\nv2\n3\n先等等\n2\n我来处理。\n", c -> priority.offer(0,c,280));
        priority.advance(5000);
        check(priority.visible().text.equals("先等等"));
        wire.read(first, c -> { throw new AssertionError("stale snapshot"); });
        check(wire.speechOnset("test\n1\n") == -1);
        check(wire.speechOnset("other\n1\nspeech\n") == -1);
        check(wire.speechOnset("test\n1\nspeech\n") == 1);
        check(wire.boundary("test\n1\nspeech\n").startBytes == -1);
        RealtimeCaptionWire.Boundary start = wire.boundary("test\n2\nspeech\n1000\n-1\n");
        check(start.counter == 2 && start.startBytes == 1000 && start.endBytes == -1);
        RealtimeCaptionWire.Boundary end = wire.boundary("test\n2\nspeech\n1000\n1960\n");
        check(end.counter == 2 && end.startBytes == start.startBytes && end.endBytes == 1960);
        check(wire.boundary("stale\n2\nspeech\n1000\n1960\n") == null);
        check(wire.boundary("test\nv3\n") == null);
        for (String bad : new String[]{"-1\n-1", "1001\n-1", "1000\n999", "1000\n998",
                "1000\n-2", "1000\n1001", "10\n9999999999", "bad\n20", "1000\n", "1\n-1\nx"}) {
            check(wire.boundary("test\n2\nspeech\n" + bad + "\n") == null);
        }

        RealtimeCaptionWire slow = new RealtimeCaptionWire("slow");
        slow.read("slow\nv2\n0\n\n2\n答复\n", events::add);
        slow.read("slow\nv2\n1\n迟到\n2\n答复\n", events::add);
        check(events.size() == 3 && events.get(2).text.equals("答复"));
        slow.read("slow\nuser\n旧版\n", events::add);
        check(events.get(3).utterance == 0);
        System.out.println("PASS: paired captions, coalescing, late ASR, legacy and VAD markers");
    }
}

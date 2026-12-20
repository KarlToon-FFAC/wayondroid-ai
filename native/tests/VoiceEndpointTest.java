package ai.agentos.nativeprobe;

import java.util.Random;

/** Offline JVM test. Run: javac -d out ../app/src/ai/agentos/nativeprobe/VoiceEndpoint.java VoiceEndpointTest.java && java -cp out ai.agentos.nativeprobe.VoiceEndpointTest */
public final class VoiceEndpointTest {
    static int failures;
    static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }
    /** rms levels per 100 ms frame with small deterministic jitter. */
    static VoiceEndpoint.Result run(VoiceEndpoint e, double[] levels, int[] framesOut) {
        Random r = new Random(1);
        VoiceEndpoint.Result res = VoiceEndpoint.Result.CONTINUE;
        int n = 0;
        for (double l : levels) {
            n++;
            res = e.accept(l * (0.95 + 0.1 * r.nextDouble()));
            if (res != VoiceEndpoint.Result.CONTINUE) break;
        }
        framesOut[0] = n;
        return res;
    }
    static double[] seq(double[]... parts) {
        int n = 0; for (double[] p : parts) n += p.length;
        double[] o = new double[n]; int i = 0;
        for (double[] p : parts) for (double v : p) o[i++] = v;
        return o;
    }
    static double[] fill(int n, double v) { double[] a = new double[n]; java.util.Arrays.fill(a, v); return a; }

    public static void main(String[] a) {
        int[] f = new int[1];
        VoiceEndpoint e;

        e = new VoiceEndpoint();
        check(run(e, seq(fill(10, 3000), fill(40, 20)), f) == VoiceEndpoint.Result.SILENCE && e.hasSpeech() && f[0] == 22,
                "immediate loud speech at t=0 then silence uploads, ends after 1.2 s");

        e = new VoiceEndpoint();
        check(run(e, seq(fill(10, 300), fill(40, 10)), f) == VoiceEndpoint.Result.SILENCE && e.hasSpeech(),
                "quiet headset (rms 300) from t=0 is kept");

        e = new VoiceEndpoint();
        check(run(e, seq(fill(5, 30), fill(8, 1500), fill(40, 30)), f) == VoiceEndpoint.Result.SILENCE && e.hasSpeech(),
                "speech after noise floor learned");

        e = new VoiceEndpoint();
        check(run(e, fill(200, 20), f) == VoiceEndpoint.Result.NOSPEECH && f[0] == 80 && !e.hasSpeech(),
                "8 s of silence -> NOSPEECH, nothing to upload");

        e = new VoiceEndpoint();
        check(run(e, seq(fill(5, 20), fill(1, 8000), fill(200, 20)), f) == VoiceEndpoint.Result.NOSPEECH && !e.hasSpeech(),
                "single-frame click rejected");

        e = new VoiceEndpoint();
        check(run(e, seq(fill(2, 20), new double[]{8000, 20, 8000, 20, 8000, 20}, fill(200, 20)), f) == VoiceEndpoint.Result.NOSPEECH && !e.hasSpeech(),
                "repeated isolated clicks rejected");

        e = new VoiceEndpoint();
        check(run(e, fill(500, 3000), f) == VoiceEndpoint.Result.MAX && f[0] == 300 && e.hasSpeech(),
                "continuous speech stops at 30 s maximum");

        e = new VoiceEndpoint();
        check(run(e, fill(500, 100), f) == VoiceEndpoint.Result.NOSPEECH && !e.hasSpeech(),
                "very quiet noise below absolute minimum is not speech");

        e = new VoiceEndpoint();
        run(e, fill(30, 3000), f);
        check(e.threshold() <= 240, "threshold bounded (" + e.threshold() + ")");

        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        if (failures != 0) System.exit(1);
    }
}

package ai.agentos.nativeprobe;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Handler;
import android.os.Looper;
import java.io.ByteArrayOutputStream;

/**
 * Explicitly started microphone capture (24 kHz mono PCM16LE). The mic is released before
 * done() is delivered. Dictation mode ends by local amplitude silence, manual finish or 30 s.
 * Streaming mode (call) delivers ~200 ms chunks until cancelled. Callbacks run on main.
 */
final class GuideRecorder {
    static final int RATE = 24000;
    static final int MAX_DICTATION_SAMPLES = RATE * 30;
    interface Sink {
        void chunk(byte[] pcm);
        void done(byte[] pcm, String reason); // reason: silence, manual, max, nospeech, error
    }
    private final boolean streaming;
    private final Sink sink;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean finishing, cancelled;
    private AudioRecord record;
    private AcousticEchoCanceler aec;

    GuideRecorder(boolean streaming, Sink sink) { this.streaming = streaming; this.sink = sink; }

    /** Caller must already hold RECORD_AUDIO. Returns false if the mic cannot be opened. */
    boolean start() {
        final int frame = streaming ? RATE / 5 : RATE / 10; // 200 ms / 100 ms
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) return false;
            int bytes = Math.max(min, frame * 2 * 4);
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes);
            if (record.getState() != AudioRecord.STATE_INITIALIZED) { release(); return false; }
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(record.getAudioSessionId());
                    if (aec != null) aec.setEnabled(true);
                }
            } catch (RuntimeException ignored) {}
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { release(); return false; }
        } catch (RuntimeException e) { release(); return false; }
        Thread t = new Thread(() -> loop(frame), "guide-mic");
        t.start();
        return true;
    }

    /** Dictation: stop capturing now and deliver what was heard. */
    void finish() { finishing = true; }
    /** Stop capturing and deliver nothing. */
    void cancel() { cancelled = true; }

    private void release() {
        AudioRecord r = record; record = null;
        AcousticEchoCanceler a = aec; aec = null;
        if (a != null) try { a.release(); } catch (RuntimeException ignored) {}
        if (r != null) {
            try { r.stop(); } catch (RuntimeException ignored) {}
            try { r.release(); } catch (RuntimeException ignored) {}
        }
    }

    private void loop(int frame) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        short[] buf = new short[frame];
        String reason = "error";
        VoiceEndpoint endpoint = new VoiceEndpoint();
        try {
            while (true) {
                if (cancelled) { release(); return; }
                if (finishing) { reason = "manual"; break; }
                int got = 0;
                AudioRecord r = record;
                if (r == null) break;
                while (got < frame && !cancelled && !finishing) {
                    int n = r.read(buf, got, frame - got);
                    if (n <= 0) { reason = "error"; got = -1; break; }
                    got += n;
                }
                if (got < 0) break;
                if (got < frame) continue; // cancelled/finishing flags handled at top
                byte[] pcm = new byte[frame * 2];
                double sum = 0;
                for (int i = 0; i < frame; i++) {
                    pcm[2 * i] = (byte) buf[i];
                    pcm[2 * i + 1] = (byte) (buf[i] >> 8);
                    sum += (double) buf[i] * buf[i];
                }
                if (streaming) {
                    final byte[] out = pcm;
                    main.post(() -> { if (!cancelled) sink.chunk(out); });
                    continue;
                }
                all.write(pcm, 0, pcm.length);
                VoiceEndpoint.Result res = endpoint.accept(Math.sqrt(sum / frame));
                if (res == VoiceEndpoint.Result.SILENCE) { reason = "silence"; break; }
                if (res == VoiceEndpoint.Result.NOSPEECH) { reason = "nospeech"; break; }
                if (res == VoiceEndpoint.Result.MAX) { reason = "max"; break; }
            }
        } catch (RuntimeException e) { reason = "error"; }
        release();
        if (cancelled) return;
        byte[] data = all.toByteArray();
        if (!streaming && !"error".equals(reason) && !endpoint.hasSpeech()) { reason = "nospeech"; data = new byte[0]; } // never upload silence
        final String why = reason; final byte[] result = data;
        main.post(() -> { if (!cancelled) sink.done(result, why); });
    }
}

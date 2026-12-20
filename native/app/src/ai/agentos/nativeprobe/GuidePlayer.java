package ai.agentos.nativeprobe;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** Streaming playback of raw PCM16LE 24 kHz mono for calls. stop() is immediate and final. */
final class GuidePlayer {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile boolean stopped;
    private volatile AudioTrack track;

    void write(byte[] pcm) {
        if (stopped || pcm == null || pcm.length == 0) return;
        try {
            io.execute(() -> {
                if (stopped) return;
                try {
                    AudioTrack t = track;
                    if (t == null) {
                        int min = AudioTrack.getMinBufferSize(GuideRecorder.RATE, AudioFormat.CHANNEL_OUT_MONO,
                                AudioFormat.ENCODING_PCM_16BIT);
                        if (min <= 0) return;
                        t = new AudioTrack.Builder()
                                .setAudioAttributes(new AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                                .setAudioFormat(new AudioFormat.Builder()
                                        .setSampleRate(GuideRecorder.RATE)
                                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                                .setBufferSizeInBytes(Math.max(min, GuideRecorder.RATE))
                                .setTransferMode(AudioTrack.MODE_STREAM).build();
                        track = t;
                        if (stopped) { release(); return; }
                        t.play();
                    }
                    t.write(pcm, 0, pcm.length);
                } catch (RuntimeException ignored) {}
            });
        } catch (RejectedExecutionException ignored) {}
    }

    void stop() {
        stopped = true;
        io.shutdownNow();
        release();
    }

    private void release() {
        AudioTrack t = track; track = null;
        if (t == null) return;
        try { t.pause(); } catch (RuntimeException ignored) {}
        try { t.flush(); } catch (RuntimeException ignored) {}
        try { t.release(); } catch (RuntimeException ignored) {}
    }
}

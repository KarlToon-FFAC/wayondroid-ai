package ai.agentos.console;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** App-private raw PCM transport used only by explicitly enabled live sessions. */
final class RealtimeAudio {
    interface Listener {
        void onRealtimeState(RealtimeAudio audio, String state, String detail);
        void onRealtimeCaption(RealtimeAudio audio, long generation, RealtimeCaptionPriority.Caption caption);
        void onRealtimeCaptionInterrupted(RealtimeAudio audio, long generation);
        void onRealtimeCaptionBoundary(RealtimeAudio audio, long generation);
        void onRealtimeReplyStarted(RealtimeAudio audio, long generation);
    }

    private static final class PlaybackSetting {
        final boolean enabled;

        PlaybackSetting(boolean enabled) { this.enabled = enabled; }
    }

    private static final String PREFERENCES = "realtime_voice";
    private static final int OUTPUT_RATE = 24_000;
    // About 70 minutes of PCM at 16 kHz input and 24 kHz output respectively.
    static final int MAX_INPUT = 128 * 1024 * 1024;
    static final int MAX_OUTPUT = 192 * 1024 * 1024;
    private static final long CONNECT_MS = 30_000;
    private static final long STOP_MS = 2_000;
    private static final long SPEAKER_TAIL_MS = 250;
    private static final long BARGE_QUIET_MS = 650;
    private static final long CONFIRMED_QUIET_MS = 160;
    private static final int AUDIBLE_RMS = 180;
    private static final int MAX_CAPTION_CHARS = 2_048;
    private static final ScheduledExecutorService WIRE = Executors.newSingleThreadScheduledExecutor();
    private static RealtimeAudio owner;
    private static volatile long replyAudibleUntil;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final File start;
    private final File pcm;
    private final File stop;
    private final File status;
    private final File output;
    private final File audioRequest;
    private final File captions;
    private final File interrupt;
    private final String id = UUID.randomUUID().toString();
    private final byte[] signal = (id + "\n").getBytes(StandardCharsets.US_ASCII);
    private final Object captureLock = new Object();
    private final byte[] captureBytes = new byte[2560];
    private final byte[] playbackBytes = new byte[3840];
    private final RealtimeEchoProcessor echoProcessor = new RealtimeEchoProcessor();
    private final AtomicBoolean bargeRequested = new AtomicBoolean();
    private final WireWake wake = new WireWake();
    private final AtomicLong captionGeneration = new AtomicLong();
    private volatile boolean prepared;
    private volatile boolean heartbeatPresent;
    private volatile boolean started;
    private volatile boolean stopped;
    private volatile boolean muted;
    private volatile long microphoneGeneration;
    private volatile PlaybackSetting requestedPlayback;
    private volatile boolean holdingReply;
    private volatile long replyInterruptibleUntil;
    private PlaybackSetting appliedPlayback;
    private FileOutputStream capture;
    private int sentBytes;
    private String inputFailure;
    private boolean ready;
    private boolean stopPublished;
    private boolean finished;
    private ScheduledFuture<?> scheduledPoll;
    private long deadline = SystemClock.elapsedRealtime() + CONNECT_MS;
    private long stopDeadline;
    private long nextStatusRead;
    private RandomAccessFile reply;
    private AudioTrack speaker;
    private long framesWritten;
    private int buffered;
    private int playedBytes;
    private long lastInterrupt = -1;
    private long heldReplyLastAudio;
    private boolean acknowledgedBarge;
    private final RealtimeCaptionWire captionWire = new RealtimeCaptionWire(id);
    private final RealtimeEndReason.StatusWatch statusWatch = new RealtimeEndReason.StatusWatch();

    static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean("enabled", false);
    }

    static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply();
    }

    static boolean outputAudible() { return SystemClock.elapsedRealtime() < replyAudibleUntil; }

    static synchronized RealtimeAudio begin(File directory, boolean playbackEnabled, Listener listener) {
        if (owner != null) return null;
        RealtimeAudio audio = new RealtimeAudio(directory, playbackEnabled, listener);
        owner = audio;
        WIRE.execute(audio::poll);
        return audio;
    }

    private RealtimeAudio(File directory, boolean playbackEnabled, Listener listener) {
        this.listener = listener;
        requestedPlayback = new PlaybackSetting(playbackEnabled);
        start = new File(directory, "rt.start");
        pcm = new File(directory, "rt.pcm");
        stop = new File(directory, "rt.stop");
        status = new File(directory, "rt.status");
        output = new File(directory, "rt.out");
        audioRequest = new File(directory, "rt.audio");
        captions = new File(directory, "rt.caption");
        interrupt = new File(directory, "rt.interrupt");
    }

    boolean wantsHeartbeat() { return prepared && !stopped; }

    void heartbeatPresent() {
        if (heartbeatPresent) return;
        heartbeatPresent = true;
        wakeWire();
    }

    void stop() {
        stopped = true;
        wakeWire();
    }

    void setPlaybackEnabled(boolean enabled) {
        if (requestedPlayback.enabled == enabled) return;
        requestedPlayback = new PlaybackSetting(enabled);
        wakeWire();
    }

    boolean expectsPlayback() { return requestedPlayback.enabled; }

    boolean playingReply() {
        return !stopped && expectsPlayback() && !holdingReply && !bargeRequested.get()
                && SystemClock.elapsedRealtime() < replyInterruptibleUntil;
    }

    void interruptReply() {
        if (!stopped && expectsPlayback()) requestLocalBarge();
    }

    long captionGeneration() { return captionGeneration.get(); }

    private void requestLocalBarge() {
        if (!bargeRequested.compareAndSet(false, true)) return;
        long generation = captionGeneration.incrementAndGet();
        main.post(() -> listener.onRealtimeCaptionInterrupted(this, generation));
        wakeWire();
    }

    void setMuted(boolean value) {
        synchronized (captureLock) {
            if (muted != value) microphoneGeneration++;
            muted = value;
        }
    }

    long microphoneGeneration() { return microphoneGeneration; }

    void accept(short[] samples, int count, long firstTimeNs, boolean platformEchoCancellation, long generation) {
        if (!stopped && !muted && generation == microphoneGeneration) {
            boolean interruptible = expectsPlayback() && !holdingReply && !bargeRequested.get()
                    && SystemClock.elapsedRealtime() < replyInterruptibleUntil;
            if (echoProcessor.process(samples, count, firstTimeNs, outputAudible(), interruptible,
                    !platformEchoCancellation) && !muted && generation == microphoneGeneration) requestLocalBarge();
        }
        synchronized (captureLock) {
            if (stopped || muted || generation != microphoneGeneration || capture == null || inputFailure != null) return;
            int bytes = count * 2;
            if (bytes > captureBytes.length) {
                inputFailure = "capture_io";
                return;
            }
            if (bytes > MAX_INPUT - sentBytes) {
                inputFailure = "capture_limit";
                return;
            }
            for (int i = 0; i < count; i++) {
                captureBytes[i * 2] = (byte) samples[i];
                captureBytes[i * 2 + 1] = (byte) (samples[i] >> 8);
            }
            try {
                capture.write(captureBytes, 0, bytes);
                sentBytes += bytes;
            } catch (IOException failure) {
                inputFailure = "capture_io";
            }
        }
    }

    private void poll() {
        if (finished) return;
        long now = SystemClock.elapsedRealtime();
        try {
            boolean checkCaption = false;
            if (stopped && !started) {
                finish("CLOSED", "");
                return;
            }
            if (!started) {
                if (!openTransport()) {
                    if (now >= deadline) finish("ERROR", "上一次云端语音仍在结束，请稍后再试");
                    else schedule(120);
                    return;
                }
                deadline = now + CONNECT_MS;
            }
            if (now >= nextStatusRead || requestedPlayback != appliedPlayback) {
                nextStatusRead = now + 100;
                String[] line = readStatus();
                boolean current = false;
                if (line.length >= 2 && id.equals(line[0])) {
                    String code = line.length == 3 ? line[2] : "";
                    switch (line[1]) {
                        case "READY":
                            current = true;
                            if (!ready && !stopped) {
                                ready = true;
                                notifyState("READY", "");
                            }
                            break;
                        case "ERROR":
                            stopPublished = true;
                            if (stopped) finish("CLOSED", "");
                            else finishError(code);
                            return;
                        case "CLOSED":
                            stopPublished = true;
                            if (stopped || "stopped".equals(code) || "cancelled".equals(code)) {
                                finish("CLOSED", "");
                            } else {
                                finishError(code.isEmpty() ? "remote_closed" : code);
                            }
                            return;
                        default:
                            break;
                    }
                }
                if (!stopped && statusWatch.lost(now, current)) {
                    // The daemon clears rt.status when it restarts. There is no
                    // active transport left to consume a fresh rt.stop marker.
                    stopPublished = true;
                    finishError("status_lost");
                    return;
                }
                checkCaption = ready && !stopped;
            }
            String captureError;
            synchronized (captureLock) {
                captureError = inputFailure;
            }
            if (!stopped && captureError != null) {
                finishError(captureError);
                return;
            }
            if (stopped) {
                if (!stopPublished) {
                    stopPlayback();
                    publishStop();
                    stopDeadline = now + STOP_MS;
                }
                if (now >= stopDeadline) {
                    finish("CLOSED", "");
                    return;
                }
            } else {
                applyPlaybackSetting();
                if (ready && expectsPlayback()) {
                    try {
                        readReplyEvents(now, checkCaption);
                        if (holdingReply) dropHeldReply(now);
                        else playReply(now);
                    } catch (IOException | RuntimeException failure) {
                        finishError("playback_io");
                        return;
                    }
                } else if (!ready && now >= deadline) {
                    finishError("startup_timeout");
                    return;
                } else if (checkCaption) {
                    readCaption();
                }
            }
            if (!finished) schedule(ready && expectsPlayback() && !stopped ? 20 : 75);
        } catch (IOException | RuntimeException failure) {
            finishError(ready ? "" : "setup_failed");
        }
    }

    private boolean openTransport() throws IOException {
        if (!prepared) {
            String[] line = readStatus();
            if (start.exists() || pcm.exists() || stop.exists()
                    || line.length >= 2 && ("READY".equals(line[1]) || "CONNECTING".equals(line[1]))) {
                return false;
            }
            // The app holds this descriptor for the entire capture. The daemon
            // can unlink the pathname after opening its own reader.
            Files.deleteIfExists(output.toPath());
            Files.deleteIfExists(audioRequest.toPath());
            // Advertise paired captions before rt.start. A legacy daemon
            // simply replaces this file with a single caption.
            AgentFiles.publish(captions, signal);
            Files.deleteIfExists(interrupt.toPath());
            if (!pcm.createNewFile()) return false;
            try {
                synchronized (captureLock) { capture = new FileOutputStream(pcm, true); }
            } catch (IOException failure) {
                pcm.delete();
                throw failure;
            }
            prepared = true;
            notifyState("PREPARE", "");
        }
        // The daemon checks voice.active as soon as it consumes rt.start.
        if (!heartbeatPresent || stopped) return false;
        applyPlaybackSetting();
        if (stopped) return false;
        AgentFiles.publish(start, signal);
        started = true;
        return true;
    }

    private void applyPlaybackSetting() throws IOException {
        PlaybackSetting desired = requestedPlayback;
        if (appliedPlayback == desired) return;
        bargeRequested.set(false);
        holdingReply = false;
        discardPlayback(desired.enabled);
        if (desired.enabled) {
            lastInterrupt = Math.max(lastInterrupt, readInterruptCounter());
            // The daemon checks the marker during the same session. Seek first
            // so playback cannot resume audio queued before the switch.
            AgentFiles.publish(audioRequest, signal);
        } else {
            Files.deleteIfExists(audioRequest.toPath());
        }
        appliedPlayback = desired;
    }

    private String[] readStatus() throws IOException {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                Files.newInputStream(status.toPath()), StandardCharsets.US_ASCII))) {
            StringBuilder line = new StringBuilder(64);
            for (int ch; line.length() < 128 && (ch = in.read()) != -1 && ch != '\n'; ) line.append((char) ch);
            return line.toString().trim().split("\\s+", 3);
        } catch (java.nio.file.NoSuchFileException absent) {
            return new String[0];
        }
    }

    private void readReplyEvents(long now, boolean checkCaption) throws IOException {
        handleLocalBarge(now);
        handleServerInterrupt(now);
        if (checkCaption) readCaption();
    }

    private void readCaption() {
        long generation = captionGeneration();
        if (!Files.isRegularFile(captions.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        try {
            captionWire.read(readText(captions, StandardCharsets.UTF_8, MAX_CAPTION_CHARS * 2), caption -> {
                if (holdingReply && caption.user) acknowledgedBarge = true;
                if (holdingReply && acknowledgedBarge && !caption.user) holdingReply = false;
                main.post(() -> listener.onRealtimeCaption(this, generation, caption));
            });
        } catch (IOException ignored) { }
    }

    private void handleServerInterrupt(long now) throws IOException {
        long counter = readInterruptCounter();
        if (counter <= lastInterrupt) return;
        lastInterrupt = counter;
        if (!holdingReply) {
            if (!playingReply()) return;
            captionGeneration.incrementAndGet();
            holdingReply = true;
            heldReplyLastAudio = now;
            discardPlayback(true);
        }
        acknowledgedBarge = true;
        long generation = captionGeneration();
        main.post(() -> listener.onRealtimeCaptionBoundary(this, generation));
    }

    private void handleLocalBarge(long now) throws IOException {
        if (!bargeRequested.getAndSet(false)) return;
        holdingReply = true;
        acknowledgedBarge = false;
        heldReplyLastAudio = now;
        discardPlayback(true);
    }

    private void dropHeldReply(long now) throws IOException {
        if (reply == null) reply = openReply();
        if (reply != null) {
            long end = reply.length() & ~1L;
            long backlog = end - reply.getFilePointer();
            if (backlog > 0) {
                int bytes = (int) Math.min(backlog, playbackBytes.length);
                // Discard all backlog, using only its newest window to decide
                // if the server is still sending audible reply speech.
                reply.seek(end - bytes);
                reply.readFully(playbackBytes, 0, bytes);
                if (isAudible(playbackBytes, 0, bytes)) heldReplyLastAudio = now;
            }
        }
        // After a confirmed onset, release at the first clear break in
        // the old audio. A fast new reply can precede its transcript.
        if (now - heldReplyLastAudio >= (acknowledgedBarge ? CONFIRMED_QUIET_MS : BARGE_QUIET_MS)) {
            holdingReply = false;
        }
    }

    private long readInterruptCounter() {
        if (!Files.isRegularFile(interrupt.toPath(), LinkOption.NOFOLLOW_LINKS)) return -1;
        try {
            return captionWire.speechOnset(readText(interrupt, StandardCharsets.US_ASCII, 128));
        } catch (IOException ignored) {
        }
        return -1;
    }

    private void discardPlayback(boolean skipExistingAudio) throws IOException {
        stopPlayback();
        buffered = 0;
        playedBytes = 0;
        framesWritten = 0;
        if (skipExistingAudio) {
            reply = openReply();
            if (reply != null) reply.seek((reply.length() + 1) & ~1L);
        }
    }

    private RandomAccessFile openReply() throws IOException {
        if (!Files.isRegularFile(output.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
        try {
            return new RandomAccessFile(output, "r");
        } catch (FileNotFoundException failure) {
            // Terminal cleanup may unlink PCM just before publishing its status.
            if (Files.notExists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
            throw failure;
        }
    }

    private static String readText(File file, Charset charset, int limit) throws IOException {
        char[] content = new char[limit];
        try (BufferedReader in = new BufferedReader(new InputStreamReader(Files.newInputStream(file.toPath()), charset))) {
            int length = 0;
            while (length < content.length) {
                int count = in.read(content, length, content.length - length);
                if (count < 0) break;
                length += count;
            }
            return new String(content, 0, length);
        }
    }

    private void schedule(long delay) {
        scheduledPoll = WIRE.schedule(() -> {
            scheduledPoll = null;
            poll();
        }, delay, TimeUnit.MILLISECONDS);
    }

    // Coalesce file bursts and control changes per session. Drain before doing
    // I/O so a rename during a read schedules another pass over the latest file.
    static final class WireWake {
        static final int CONTROL = 1, STATUS = 2, CAPTION = 4;
        private final AtomicInteger pending = new AtomicInteger();

        static int file(String path) {
            if ("rt.status".equals(path)) return STATUS;
            if ("rt.caption".equals(path) || "rt.interrupt".equals(path)) return CAPTION;
            return 0;
        }

        boolean enqueue(int flags) {
            return flags != 0 && pending.getAndUpdate(bits -> bits | flags) == 0;
        }

        int drain() { return pending.getAndSet(0); }
    }

    void onTransportFile(String path) {
        if (started && !stopped) wakeWire(WireWake.file(path));
    }

    private void wakeWire() { wakeWire(WireWake.CONTROL); }

    private void wakeWire(int flags) {
        if (!wake.enqueue(flags)) return;
        WIRE.execute(() -> {
            int changes = wake.drain();
            if (finished) return;
            if (changes == WireWake.CAPTION && ready && !stopped && requestedPlayback == appliedPlayback) {
                // Don't move the playback timer or drain PCM on each text delta.
                // A user transcript may arrive with a server interruption.
                try {
                    if (expectsPlayback()) readReplyEvents(SystemClock.elapsedRealtime(), true);
                    else readCaption();
                } catch (IOException | RuntimeException failure) {
                    finishError("playback_io");
                }
                return;
            }
            if ((changes & (WireWake.STATUS | WireWake.CAPTION)) != 0) nextStatusRead = 0;
            if (scheduledPoll != null) {
                scheduledPoll.cancel(false);
                scheduledPoll = null;
            }
            poll();
        });
    }

    private void playReply(long now) throws IOException {
        if (reply == null) {
            reply = openReply();
            if (reply == null) return;
        }
        if (buffered == playedBytes) {
            long length = reply.length();
            if (length > MAX_OUTPUT) {
                finishError("playback_limit");
                return;
            }
            int count = (int) Math.min(playbackBytes.length, Math.max(0, length - reply.getFilePointer())) & ~1;
            if (count > 0) {
                reply.readFully(playbackBytes, 0, count);
                playedBytes = 0;
                buffered = count;
            }
        }
        if (playedBytes < buffered) {
            if (stopped || bargeRequested.get() || !expectsPlayback() || appliedPlayback != requestedPlayback) return;
            if (speaker == null) speaker = openSpeaker();
            if (stopped || bargeRequested.get() || !expectsPlayback() || appliedPlayback != requestedPlayback) return;
            long alreadyPlayed = Integer.toUnsignedLong(speaker.getPlaybackHeadPosition());
            long pendingFrames = Math.max(0, framesWritten - alreadyPlayed);
            long expectedFirstFrame = System.nanoTime() + pendingFrames * 1_000_000_000L / OUTPUT_RATE;
            int written = speaker.write(playbackBytes, playedBytes, buffered - playedBytes, AudioTrack.WRITE_NON_BLOCKING);
            if (written < 0 || (written & 1) != 0) {
                finishError("playback_io");
                return;
            }
            if (written > 0) {
                echoProcessor.addPlayback(playbackBytes, playedBytes, written, expectedFirstFrame, pendingFrames > 0);
                if (isAudible(playbackBytes, playedBytes, written)) {
                    long queueDelay = Math.min(750, (pendingFrames + written / 2) * 1_000 / OUTPUT_RATE);
                    boolean onset = now >= replyAudibleUntil;
                    replyInterruptibleUntil = Math.max(replyInterruptibleUntil, now + queueDelay + 65);
                    replyAudibleUntil = Math.max(replyAudibleUntil, now + queueDelay + SPEAKER_TAIL_MS);
                    if (onset) {
                        long generation = captionGeneration();
                        PlaybackSetting setting = appliedPlayback;
                        main.postDelayed(() -> {
                            if (!stopped && requestedPlayback == setting && generation == captionGeneration()
                                    && !bargeRequested.get() && !holdingReply) {
                                listener.onRealtimeReplyStarted(this, generation);
                            }
                        }, Math.min(750, pendingFrames * 1_000 / OUTPUT_RATE));
                    }
                }
            }
            playedBytes += written;
            framesWritten += written / 2;
        }
    }

    private static boolean isAudible(byte[] samples, int offset, int length) {
        long squared = 0;
        for (int index = offset; index < offset + length; index += 2) {
            int sample = (short) ((samples[index] & 0xff) | (samples[index + 1] << 8));
            squared += (long) sample * sample;
        }
        return squared >= (long) AUDIBLE_RMS * AUDIBLE_RMS * (length / 2);
    }

    private AudioTrack openSpeaker() throws IOException {
        int minimum = AudioTrack.getMinBufferSize(OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("24 kHz PCM output unavailable");
        AudioTrack result = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(minimum, 4_800))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                int threshold = Math.min(result.getBufferCapacityInFrames(), OUTPUT_RATE / 25);
                try {
                    if (threshold > 0) result.setStartThresholdInFrames(threshold);
                } catch (IllegalArgumentException | IllegalStateException ignored) { }
            }
            result.play();
            return result;
        } catch (IllegalStateException failure) {
            result.release();
            throw new IOException("AudioTrack could not start", failure);
        }
    }

    private void publishStop() throws IOException {
        closeCapture();
        if (!started || stopPublished) return;
        AgentFiles.publish(stop, signal);
        stopPublished = true;
    }

    private void closeCapture() {
        synchronized (captureLock) {
            if (capture == null) return;
            try { capture.close(); } catch (IOException ignored) { }
            capture = null;
        }
    }

    private void stopPlayback() {
        replyInterruptibleUntil = 0;
        if (speaker != null) {
            try {
                speaker.pause();
                speaker.flush();
            } catch (IllegalStateException ignored) { }
            speaker.release();
            speaker = null;
            if (outputAudible()) replyAudibleUntil = SystemClock.elapsedRealtime() + SPEAKER_TAIL_MS;
        }
        if (reply != null) {
            try { reply.close(); } catch (IOException ignored) { }
            reply = null;
        }
    }

    private void finishError(String code) {
        finish("ERROR", RealtimeEndReason.message(code, ready));
    }

    private void finish(String state, String detail) {
        finished = true;
        if (scheduledPoll != null) {
            scheduledPoll.cancel(false);
            scheduledPoll = null;
        }
        stopped = true;
        stopPlayback();
        closeCapture();
        if (prepared && !started) {
            pcm.delete();
            audioRequest.delete();
            captions.delete();
        }
        if (started && "ERROR".equals(state) && !stopPublished) {
            try { publishStop(); } catch (IOException ignored) { }
        }
        synchronized (RealtimeAudio.class) {
            if (owner == this) owner = null;
        }
        notifyState(state, detail);
    }

    private void notifyState(String state, String detail) {
        main.post(() -> listener.onRealtimeState(this, state, detail));
    }
}

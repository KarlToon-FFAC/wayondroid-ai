package ai.agentos.console;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.SpeechRecognizer;
import android.util.Log;
import org.json.JSONObject;
import java.io.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Microphone capture for local Mandarin recognition or an opted-in raw PCM session. */
final class MandarinStream {
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final ExecutorService RAW_WORK = Executors.newSingleThreadExecutor();
    private static final ReentrantLock MICROPHONE = new ReentrantLock();
    private static long model;
    private static final String DIR = "vosk-model-small-cn-0.22";
    private final Context context;
    private final FloatingVoice.Listener sink;
    private final RealtimeAudio realtime;
    private final boolean wakeOnly;
    private final long microphoneGeneration;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object audioLock = new Object();
    private AudioRecord recording;
    private volatile boolean closed;
    private volatile Consumer<String> finalSink;

    private static native long load(String path);
    private static native long open(long model);
    private static native long openWake(long model);
    private static native String decode(long handle, short[] pcm, int count);
    private static native void release(long handle);

    MandarinStream(Context context, FloatingVoice.Listener sink, RealtimeAudio realtime) {
        this(context, sink, realtime, false);
    }

    static MandarinStream forWakeWord(Context context, FloatingVoice.Listener sink) {
        return new MandarinStream(context, sink, null, true);
    }

    private MandarinStream(Context context, FloatingVoice.Listener sink, RealtimeAudio realtime, boolean wakeOnly) {
        this.context = context.getApplicationContext();
        this.sink = sink;
        this.realtime = realtime;
        this.wakeOnly = wakeOnly;
        microphoneGeneration = realtime == null ? 0 : realtime.microphoneGeneration();
    }

    void start() { (realtime == null ? WORK : RAW_WORK).execute(this::capture); }
    void close() {
        closed = true;
        synchronized (audioLock) {
            stopRecording();
        }
    }

    void finish(Consumer<String> completed) {
        synchronized (audioLock) {
            if (recording == null) {
                closed = true;
                main.post(() -> completed.accept(""));
            } else {
                finalSink = completed;
                stopRecording();
            }
        }
    }

    private void stopRecording() {
        if (recording != null && recording.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            try {
                recording.stop();
            } catch (IllegalStateException ignored) { }
        }
    }
    private void post(Runnable event) { main.post(() -> { if (!closed) event.run(); }); }

    private void prepare() throws IOException {
        if (model != 0) return;
        System.loadLibrary("mandarin");
        File root = context.getNoBackupFilesDir();
        File folder = new File(root, DIR);
        File ready = new File(folder, ".installed");
        if (!ready.isFile()) {
            String prefix = folder.getCanonicalPath() + "/";
            try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(
                    context.getAssets().open("voice-model.zip"), 131072))) {
                ZipEntry entry;
                byte[] buf = new byte[65536];
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    File file = new File(root, entry.getName());
                    if (!file.getCanonicalPath().startsWith(prefix)) throw new IOException("Invalid model path");
                    file.getParentFile().mkdirs();
                    try (FileOutputStream out = new FileOutputStream(file)) {
                        int n;
                        while ((n = zip.read(buf)) != -1) out.write(buf, 0, n);
                    }
                }
            }
            if (!new File(folder, "am/final.mdl").isFile()) throw new IOException("Missing decoder model");
            ready.createNewFile();
        }
        model = load(folder.getAbsolutePath());
        if (model == 0) throw new IOException("Model initialization failed");
    }

    private void capture() {
        AudioRecord audio = null;
        AcousticEchoCanceler echoCanceler = null;
        long decoder = 0;
        boolean failed = false;
        boolean microphoneHeld = false;
        try {
            if (closed) return;
            if (realtime == null) {
                prepare();
                if (closed) return;
                if (wakeOnly) {
                    try { decoder = openWake(model); }
                    catch (UnsatisfiedLinkError oldSpeechBundle) { decoder = 0; }
                }
                if (decoder == 0) decoder = open(model);
                if (decoder == 0) throw new IOException("No recognizer");
            }
            MICROPHONE.lockInterruptibly();
            microphoneHeld = true;
            if (closed) return;
            int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufferSize = Math.max(min, 32000);
            // Cloud playback can be enabled without restarting this recorder.
            boolean duplexPlayback = realtime != null;
            if (duplexPlayback) audio = openCommunicationRecorder(bufferSize);
            if (audio == null) {
                audio = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize);
            }
            if (duplexPlayback && audio.getState() == AudioRecord.STATE_INITIALIZED) {
                echoCanceler = enableEchoCanceler(audio);
            }
            synchronized (audioLock) {
                if (closed) return;
                recording = audio;
                audio.startRecording();
                if (audio.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("No input");
            }
            if (realtime == null) Log.i("AgentOSSpeech", "Local recognizer ready");
            post(sink::onListening);
            short[] samples = new short[realtime == null ? 1280 : 320];
            String previous = "";
            boolean started = false;
            int above = 0;
            while (!closed && finalSink == null) {
                int n = audio.read(samples, 0, samples.length);
                if (closed || (n <= 0 && finalSink != null)) break;
                if (n < 0) throw new IOException("Audio input stopped");
                if (n == 0) {
                    SystemClock.sleep(20);
                    continue;
                }
                long capturedAt = System.nanoTime();
                if (wakeOnly) {
                    String data = decode(decoder, samples, n);
                    if (data == null) throw new IOException("Audio decode failed");
                    String text = new JSONObject(data).optString("text", "");
                    if (!text.isEmpty() && WakeWordService.matches(text)) {
                        post(() -> sink.onResult(WakeWordService.PHRASE));
                    }
                    continue;
                }
                double sum = 0;
                for (int i = 0; i < n; ++i) sum += (double) samples[i] * samples[i];
                double rms = Math.sqrt(sum / n);
                float volume = (float) Math.max(-2, Math.min(12, 4 * Math.log10(Math.max(1, rms) / 12.0)));
                boolean signal = sum > 0;
                // Measure the recorder before software echo cancellation can change the same buffer.
                if (realtime != null) {
                    long firstTime = capturedAt - (long) n * 1_000_000_000L / 16_000;
                    realtime.accept(samples, n, firstTime, echoCanceler != null, microphoneGeneration);
                }
                post(() -> sink.onPcmLevel(volume, signal));
                if (decoder == 0) continue;
                if (!started) {
                    above = rms > 270 ? above + 1 : 0;
                    if (above >= 2) { started = true; post(sink::onSpeechDetected); }
                }
                String data = decode(decoder, samples, n);
                if (data == null) throw new IOException("Audio decode failed");
                JSONObject result = new JSONObject(data);
                boolean end = result.has("text");
                String text = cleanText(result.optString(end ? "text" : "partial", ""));
                if (end) {
                    if (!text.isEmpty()) post(() -> sink.onResult(text));
                    previous = "";
                    started = false;
                    above = 0;
                } else if (!text.isEmpty() && !previous.equals(text)) {
                    if (!started) { started = true; post(sink::onSpeechDetected); }
                    previous = text;
                    post(() -> sink.onPartialTranscript(text));
                }
            }
        } catch (Exception | LinkageError error) {
            if (!closed && finalSink == null) {
                Log.w("AgentOSSpeech", "Voice capture unavailable: " + error.getClass().getSimpleName());
                failed = true;
            }
        } finally {
            try {
                synchronized (audioLock) {
                    recording = null;
                    if (echoCanceler != null) echoCanceler.release();
                    if (audio != null) audio.release();
                }
            } finally {
                if (microphoneHeld) MICROPHONE.unlock();
            }
            if (decoder != 0) {
                try {
                    Consumer<String> completed = finalSink;
                    if (completed != null && !closed) {
                        String data = decode(decoder, null, 0);
                        String text = data == null ? "" : cleanText(new JSONObject(data).optString("text", ""));
                        post(() -> completed.accept(text));
                    }
                } catch (Exception | LinkageError error) {
                    Consumer<String> completed = finalSink;
                    if (completed != null) post(() -> completed.accept(""));
                } finally {
                    release(decoder);
                }
            }
        }
        if (failed) post(() -> sink.onFailure(SpeechRecognizer.ERROR_AUDIO));
    }

    private static AudioRecord openCommunicationRecorder(int bufferSize) {
        try {
            AudioRecord audio = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize);
            if (audio.getState() == AudioRecord.STATE_INITIALIZED) return audio;
            audio.release();
        } catch (IllegalArgumentException | UnsupportedOperationException ignored) { }
        return null;
    }

    private static AcousticEchoCanceler enableEchoCanceler(AudioRecord audio) {
        AcousticEchoCanceler effect = null;
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                effect = AcousticEchoCanceler.create(audio.getAudioSessionId());
                if (effect != null && effect.setEnabled(true) == AcousticEchoCanceler.SUCCESS && effect.getEnabled()) {
                    return effect;
                }
            }
        } catch (RuntimeException ignored) { }
        if (effect != null) effect.release();
        return null;
    }

    private static String cleanText(String text) {
        return text.trim().replaceAll("(?<=[\\p{IsHan}]) +(?=[\\p{IsHan}])", "");
    }
}

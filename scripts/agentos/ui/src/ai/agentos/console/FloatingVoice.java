package ai.agentos.console;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

final class FloatingVoice implements RecognitionListener {
    interface Listener {
        void onListening();
        default void onSpeechDetected() { }
        default void onAudioLevel(float rms) { }
        default void onPcmLevel(float rms, boolean signal) { onAudioLevel(rms); }
        default void onPartialTranscript(String text) { }
        void onTranscribing();
        void onResult(String text);
        void onFailure(int error);
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> fail(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
    private SpeechRecognizer recognizer;
    private boolean active;
    private boolean wakeHeld;

    FloatingVoice(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    void start() {
        active = true;
        try {
            boolean local = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context);
            if (!local) {
                fail(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE);
                return;
            }
            if (!wakeHeld) {
                WakeWordService.beginDictation();
                wakeHeld = true;
            }
            recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
            recognizer.setRecognitionListener(this);
            Intent request = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            request.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            request.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            request.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            recognizer.startListening(request);
            main.postDelayed(timeout, 30_000);
        } catch (SecurityException error) {
            fail(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
        } catch (IllegalStateException error) {
            fail(SpeechRecognizer.ERROR_CLIENT);
        }
    }

    void stopListening() {
        if (!active || recognizer == null) return;
        listener.onTranscribing();
        try {
            recognizer.stopListening();
        } catch (IllegalStateException error) {
            fail(SpeechRecognizer.ERROR_CLIENT);
        }
    }

    void close() {
        active = false;
        main.removeCallbacks(timeout);
        try {
            if (recognizer != null) {
                recognizer.destroy();
                recognizer = null;
            }
        } finally {
            if (wakeHeld) {
                wakeHeld = false;
                WakeWordService.endDictation();
            }
        }
    }

    @Override public void onReadyForSpeech(Bundle params) {
        if (active) listener.onListening();
    }

    @Override public void onEndOfSpeech() {
        if (active) listener.onTranscribing();
    }

    @Override public void onResults(Bundle data) {
        if (!active) return;
        ArrayList<String> results = data.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (results == null || results.isEmpty() || results.get(0).trim().isEmpty()) {
            fail(SpeechRecognizer.ERROR_NO_MATCH);
            return;
        }
        String text = results.get(0);
        close();
        listener.onResult(text);
    }

    @Override public void onError(int error) { fail(error); }
    @Override public void onBeginningOfSpeech() {
        if (active) listener.onSpeechDetected();
    }
    @Override public void onRmsChanged(float rms) {
        if (active && Float.isFinite(rms)) listener.onAudioLevel(rms);
    }
    @Override public void onBufferReceived(byte[] buffer) { }
    @Override public void onPartialResults(Bundle data) {
        if (!active || data == null) return;
        ArrayList<String> values = data.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (values != null && !values.isEmpty() && values.get(0) != null && !values.get(0).trim().isEmpty()) {
            listener.onPartialTranscript(values.get(0));
        }
    }
    @Override public void onEvent(int type, Bundle data) { }

    private void fail(int error) {
        if (!active) return;
        close();
        listener.onFailure(error);
    }
}

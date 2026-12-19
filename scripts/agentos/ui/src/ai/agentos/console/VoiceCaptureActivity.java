package ai.agentos.console;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;

public final class VoiceCaptureActivity extends Activity implements RecognitionListener {
    static final String RECEIVER_EXTRA = "voice_result";
    static final String TEXT_EXTRA = "text";
    static final String ENGLISH_EXTRA = "english";
    static final int CANCELLED = 0;
    static final int RECOGNIZED = 1;
    static final int FAILED = 2;
    private static final int MICROPHONE_PERMISSION = 1;

    private ResultReceiver receiver;
    private SpeechRecognizer recognizer;
    private TextView status;
    private boolean english;
    private boolean reported;
    private boolean wakeHeld;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        receiver = getIntent().getParcelableExtra(RECEIVER_EXTRA);
        english = getIntent().getBooleanExtra(ENGLISH_EXTRA, false);
        if (receiver == null) {
            finish();
            return;
        }
        setTitle(local("语音输入", "Voice input"));
        setFinishOnTouchOutside(false);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(18 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        status.setText(local("准备识别普通话…", "Preparing Mandarin recognition…"));
        status.setTextSize(16);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);
        Button cancel = new Button(this);
        cancel.setText(local("取消", "Cancel"));
        cancel.setOnClickListener(view -> complete(CANCELLED, ""));
        content.addView(cancel);
        setContentView(content);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startRecognition();
        } else {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, MICROPHONE_PERMISSION);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != MICROPHONE_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            startRecognition();
        } else {
            complete(FAILED, local("麦克风权限未开启", "Microphone permission was denied"));
        }
    }

    private void startRecognition() {
        boolean onDevice = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this);
        if (!onDevice) {
            complete(FAILED, local("内嵌系统没有可用的语音识别服务", "The Guest has no speech recognition service"));
            return;
        }
        try {
            if (!wakeHeld) {
                WakeWordService.beginDictation();
                wakeHeld = true;
            }
            recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
            recognizer.setRecognitionListener(this);
            Intent request = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            request.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            request.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            recognizer.startListening(request);
        } catch (IllegalStateException | SecurityException error) {
            complete(FAILED, local("无法启动语音识别", "Speech recognition could not start"));
        }
    }

    @Override public void onReadyForSpeech(Bundle params) {
        status.setText(local("正在聆听，请说话。", "Listening. Speak now."));
    }

    @Override public void onEndOfSpeech() {
        status.setText(local("正在转换为文字…", "Transcribing…"));
    }

    @Override public void onResults(Bundle data) {
        ArrayList<String> results = data.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (results != null && !results.isEmpty() && !results.get(0).trim().isEmpty()) {
            complete(RECOGNIZED, results.get(0));
        } else {
            complete(FAILED, local("没有识别到语音", "No speech was recognized"));
        }
    }

    @Override public void onError(int error) {
        String message;
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                message = local("没有识别到语音", "No speech was recognized");
                break;
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                message = local("普通话语音识别不可用", "Mandarin speech recognition is unavailable");
                break;
            default:
                message = local("语音识别失败，请重试", "Speech recognition failed. Try again.");
        }
        complete(FAILED, message);
    }

    @Override public void onBeginningOfSpeech() { }
    @Override public void onRmsChanged(float rms) { }
    @Override public void onBufferReceived(byte[] buffer) { }
    @Override public void onPartialResults(Bundle results) { }
    @Override public void onEvent(int type, Bundle params) { }

    @Override protected void onStop() {
        if (recognizer != null && !reported) complete(CANCELLED, "");
        super.onStop();
    }

    @Override protected void onDestroy() {
        closeRecognizer();
        if (!reported && receiver != null) sendResult(CANCELLED, "");
        super.onDestroy();
    }

    private void complete(int outcome, String text) {
        if (reported) return;
        closeRecognizer();
        sendResult(outcome, text);
        finish();
    }

    private void closeRecognizer() {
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

    private void sendResult(int outcome, String text) {
        reported = true;
        Bundle result = new Bundle();
        result.putString(TEXT_EXTRA, text);
        receiver.send(outcome, result);
    }

    private String local(String chinese, String translation) {
        return english ? translation : chinese;
    }
}

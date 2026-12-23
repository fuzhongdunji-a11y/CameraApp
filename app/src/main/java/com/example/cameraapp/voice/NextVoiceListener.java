package com.example.cameraapp.voice;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import java.util.List;

/**
 * Android の SpeechRecognizer で聞き続け、「次へ」と聞こえたら onNext を呼ぶ。
 * SpeechRecognizer は 1 回の発話ごとに止まるので、結果やエラーのたびに聞き直す。
 * RECORD_AUDIO の許可は呼び出し側で取っておくこと。メインスレッドから使う。
 */
public class NextVoiceListener {

    private static final String TAG = "NextVoiceListener";
    /** 同じ発話の途中結果と最終結果で 2 回進まないようにする間隔 */
    private static final long DEBOUNCE_MS = 1500;
    private static final long RESTART_DELAY_MS = 300;
    private static final long BUSY_RETRY_MS = 1000;

    public interface Callback {
        /** 「次へ」と聞こえた。heard は認識した文字列 */
        void onNext(String heard);
        /** 聞き取り中かどうかが変わった、またはエラーなど。画面表示用 */
        default void onStatus(String message) {}
    }

    private final Context context;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SpeechRecognizer recognizer;
    private boolean active = false;
    private long lastFiredAt = 0;
    private int consecutiveErrors = 0;

    public NextVoiceListener(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
    }

    public static boolean isAvailable(Context context) {
        return SpeechRecognizer.isRecognitionAvailable(context);
    }

    public boolean isActive() {
        return active;
    }

    public void start() {
        if (active) return;
        if (!isAvailable(context)) {
            callback.onStatus("この端末では音声認識が使えません");
            return;
        }
        active = true;
        consecutiveErrors = 0;
        callback.onStatus("待ち受け中（「次へ」で次の区画）");
        listen();
    }

    public void stop() {
        active = false;
        main.removeCallbacksAndMessages(null);
        if (recognizer != null) {
            recognizer.cancel();
            recognizer.destroy();
            recognizer = null;
        }
        callback.onStatus("停止");
    }

    private void listen() {
        if (!active) return;
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context);
            recognizer.setRecognitionListener(listener);
        }
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP");
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
        // 圃場は電波が弱いことがあるので、端末内の認識を優先する（無ければオンライン）
        intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
        try {
            recognizer.startListening(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "startListening 失敗", e);
            restart(BUSY_RETRY_MS, true);
        }
    }

    private void restart(long delayMs, boolean recreate) {
        if (!active) return;
        if (recreate && recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
        main.postDelayed(this::listen, delayMs);
    }

    private void check(Bundle results) {
        if (results == null) return;
        List<String> texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (texts == null || !VoiceCommandMatcher.isNext(texts)) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastFiredAt < DEBOUNCE_MS) return;
        lastFiredAt = now;
        String heard = texts.isEmpty() ? "" : texts.get(0);
        Log.i(TAG, "次へ: " + texts);
        callback.onNext(heard);
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle params) { consecutiveErrors = 0; }
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}

        @Override
        public void onPartialResults(Bundle partialResults) {
            check(partialResults); // 最後まで待たずに反応する
        }

        @Override
        public void onResults(Bundle results) {
            check(results);
            restart(RESTART_DELAY_MS, false);
        }

        @Override
        public void onError(int error) {
            if (!active) return;
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    // 何も話していないだけ。すぐ聞き直す
                    restart(RESTART_DELAY_MS, false);
                    return;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    active = false;
                    callback.onStatus("マイクの許可がありません");
                    return;
                default:
                    consecutiveErrors++;
                    Log.w(TAG, "認識エラー " + error);
                    if (consecutiveErrors >= 5) callback.onStatus("音声認識のエラーが続いています（" + error + "）");
                    // 忙しい・クライアントエラーなどは作り直してから少し待って聞き直す
                    restart(Math.min(BUSY_RETRY_MS * consecutiveErrors, 5000), true);
            }
        }
    };
}

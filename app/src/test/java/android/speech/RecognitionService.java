package android.speech;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** JVM stub for local unit tests: just enough surface for Session.onResults. */
public abstract class RecognitionService extends Context {

    public abstract class Callback {
        public void readyForSpeech(Bundle params) {
        }

        public void beginningOfSpeech() {
        }

        public void rmsChanged(float rmsdB) {
        }

        public void endOfSpeech() {
        }

        public abstract void results(Bundle results);

        public abstract void error(int error);
    }

    public void onCreate() {
    }

    public void onDestroy() {
    }

    protected void onStartListening(Intent recognizerIntent, Callback callback) {
    }

    protected void onStopListening(Callback callback) {
    }

    protected void onCancel(Callback callback) {
    }
}

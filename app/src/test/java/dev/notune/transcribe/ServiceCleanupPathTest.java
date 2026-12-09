package dev.notune.transcribe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

import dev.notune.transcribe.cleanup.CleanupModelStore;
import dev.notune.transcribe.cleanup.CleanupNative;

import org.junit.Before;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exercises the path the system microphone service actually uses:
 * VoiceRecognitionService.Session.onResults -> CleanupPipeline.cleanAsync.
 * The native call is a JVM stub whose answer carries a marker the deterministic
 * collapse can never produce, so a pass proves the model output was used.
 */
public class ServiceCleanupPathTest {

    private static final String RAW =
            "eh, yo, yo no estoy de acuerdo, o sea, porque el texto está mal";
    private static final String BASIS =
            "yo no estoy de acuerdo, porque el texto está mal";
    private static final String MARKER = "CORREGIDO-POR-MODELO";

    private VoiceRecognitionService service;

    @Before
    public void setUp() {
        service = new VoiceRecognitionService();
        CleanupNative.CALLS = 0;
        CleanupNative.LAST_TEXT = null;
        CleanupNative.NEXT = "";
    }

    @Test
    public void onResults_deliversModelOutputInSameLanguage() throws Exception {
        enableCleanup();
        CleanupNative.NEXT = BASIS + ". " + MARKER;

        Result result = callOnResults(RAW);

        assertTrue("callback was not delivered", result.delivered);
        assertEquals("the model must be invoked exactly once", 1, CleanupNative.CALLS);
        assertEquals("fillers and repeats collapse before the model", BASIS,
                CleanupNative.LAST_TEXT);
        assertNotNull(result.text);
        assertTrue("model output was ignored: " + result.text, result.text.contains(MARKER));
        assertFalse("filler survived: " + result.text, result.text.contains("o sea"));
        assertTrue("Spanish was not preserved: " + result.text,
                result.text.contains("porque") && result.text.contains("el texto"));
    }

    @Test
    public void onResults_withoutEnabledModel_keepsOriginalContract() throws Exception {
        // No cleanup_enabled marker and no cleanup.gguf: cleanup is off by
        // default, so the service must still deliver the deterministic text.
        CleanupNative.NEXT = BASIS + ". " + MARKER;

        Result result = callOnResults(RAW);

        assertTrue("callback was not delivered", result.delivered);
        assertEquals("no model call is allowed while cleanup is off", 0,
                CleanupNative.CALLS);
        assertEquals(BASIS, result.text);
    }

    @Test
    public void onResults_rejectsModelOutputInAnotherLanguage() throws Exception {
        enableCleanup();
        CleanupNative.NEXT = "Я не согласен, потому что этот текст плохой.";

        Result result = callOnResults(RAW);

        assertTrue("callback was not delivered", result.delivered);
        assertEquals("the model was still called", 1, CleanupNative.CALLS);
        assertEquals("language guard must fall back to the deterministic text",
                BASIS, result.text);
    }

    private void enableCleanup() throws Exception {
        Files.write(CleanupModelStore.file(service).toPath(),
                "GGUF\u0003mock".getBytes(StandardCharsets.UTF_8));
        CleanupModelStore.setEnabled(service, true);
        assertTrue("test setup failed: cleanup gates not open",
                CleanupModelStore.isEnabled(service));
    }

    private Result callOnResults(String raw) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Result result = new Result();
        RecognitionService.Callback callback = service.new Callback() {
            @Override
            public void results(Bundle bundle) {
                result.text = bundle.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION).get(0);
                result.delivered = true;
                latch.countDown();
            }

            @Override
            public void error(int error) {
                result.error = error;
                latch.countDown();
            }
        };
        VoiceRecognitionService.Session session = service.new Session(callback);
        session.onResults(raw);
        assertTrue("service callback timed out (error=" + result.error + ")",
                latch.await(10, TimeUnit.SECONDS));
        return result;
    }

    private static final class Result {
        volatile boolean delivered;
        volatile String text;
        volatile int error;
    }
}

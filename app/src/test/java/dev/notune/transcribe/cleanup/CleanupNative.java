package dev.notune.transcribe.cleanup;

/**
 * JVM stub for the stage-2 model. NEXT is a distinguishable marker the
 * deterministic collapse can never produce, so the tests prove the model
 * output was actually used (not just that fillers disappeared).
 */
public final class CleanupNative {
    public static volatile String NEXT = "";
    public static volatile int CALLS = 0;
    public static volatile String LAST_TEXT = null;

    private CleanupNative() {
    }

    public static String nativeClean(String text, String modelPath, String systemPrompt) {
        CALLS++;
        LAST_TEXT = text;
        return NEXT;
    }
}

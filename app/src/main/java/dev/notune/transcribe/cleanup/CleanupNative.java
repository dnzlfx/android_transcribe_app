package dev.notune.transcribe.cleanup;

/**
 * JNI bridge to {@code libllmclean.so}: the stage-2 cleanup model (a small
 * local llama.cpp model that removes filler words and fixes punctuation in the
 * text the speech engine just produced).
 *
 * <p>Blocking: loads the model and runs one inference per call. Callers run it
 * off the main thread and own the timeout/sanitising of the result.
 */
public final class CleanupNative {
    static {
        System.loadLibrary("llmclean");
    }

    private CleanupNative() {}

    /**
     * Corrects {@code text} with the GGUF model at {@code modelPath}.
     *
     * @param systemPrompt system message to use verbatim (the caller composes it
     *                     from its base meta-prompt plus the active mode); when
     *                     {@code null} or empty the native fallback is used.
     * @return the corrected text, or an empty string if the model is missing,
     *         cannot be loaded, or fails to generate: this never throws and
     *         never aborts the process.
     */
    public static native String nativeClean(String text, String modelPath, String systemPrompt);
}

package dev.notune.transcribe.cleanup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** JVM stub for the native cleanup call: controllable result, delay and error. */
public final class CleanupNative {
    public static final List<String> CALLS =
            Collections.synchronizedList(new ArrayList<String>());
    public static volatile String RET = "";
    public static volatile long SLEEP_MS = 0;
    public static volatile boolean LINK_ERROR = false;
    public static volatile String LAST_PROMPT = null;
    public static volatile int MAX_IN_FLIGHT = 0;

    private static final AtomicInteger IN_FLIGHT = new AtomicInteger();

    private CleanupNative() {
    }

    public static String nativeClean(String text, String modelPath, String systemPrompt) {
        CALLS.add(text);
        LAST_PROMPT = systemPrompt;
        int current = IN_FLIGHT.incrementAndGet();
        if (current > MAX_IN_FLIGHT) MAX_IN_FLIGHT = current;
        try {
            if (LINK_ERROR) throw new UnsatisfiedLinkError("stubbed missing library");
            if (SLEEP_MS > 0) Thread.sleep(SLEEP_MS);
            return RET;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } finally {
            IN_FLIGHT.decrementAndGet();
        }
    }

    public static void reset() {
        CALLS.clear();
        RET = "";
        SLEEP_MS = 0;
        LINK_ERROR = false;
        LAST_PROMPT = null;
        MAX_IN_FLIGHT = 0;
    }
}

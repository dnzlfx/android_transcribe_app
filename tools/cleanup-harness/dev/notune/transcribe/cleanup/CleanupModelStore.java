package dev.notune.transcribe.cleanup;

import android.content.Context;

/** JVM stub: flip ENABLED/EXISTS to exercise the disabled path. */
public final class CleanupModelStore {
    public static volatile boolean ENABLED = true;
    public static volatile boolean EXISTS = true;

    private CleanupModelStore() {
    }

    public static boolean isEnabled(Context ctx) {
        return ENABLED;
    }

    public static boolean exists(Context ctx) {
        return EXISTS;
    }

    public static String path(Context ctx) {
        return "/tmp/cleanup-harness-stub.gguf";
    }
}

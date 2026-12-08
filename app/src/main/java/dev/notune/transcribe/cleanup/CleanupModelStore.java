package dev.notune.transcribe.cleanup;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import dev.notune.transcribe.ModelStore;

/**
 * The optional GGUF model for the text-cleanup stage. It lives next to the
 * speech models in {@code filesDir/models} but is never listed as one (see
 * {@link ModelStore#importedModels}). Settings use the same marker files in
 * filesDir as the rest of the app:
 *   - {@code cleanup_model_path}: absolute path of the imported file.
 *   - {@code cleanup_enabled}: "1" when on, absent/empty = off.
 */
public final class CleanupModelStore {
    private static final String TAG = "CleanupModelStore";
    private static final String PATH_FILE = "cleanup_model_path";
    private static final String ENABLED_FILE = "cleanup_enabled";
    /** GGUF files start with this magic, directly followed by the version. */
    private static final byte[] GGUF_MAGIC = {'G', 'G', 'U', 'F'};

    private CleanupModelStore() {}

    public static File file(Context ctx) {
        return new File(ModelStore.modelsDir(ctx), ModelStore.CLEANUP_MODEL_FILE);
    }

    public static String path(Context ctx) {
        return file(ctx).getAbsolutePath();
    }

    /** True when a non-empty model file is present. */
    public static boolean exists(Context ctx) {
        File f = file(ctx);
        return f.isFile() && f.length() > GGUF_MAGIC.length;
    }

    /** The effective state: enabled only while a model file is present. */
    public static boolean isEnabled(Context ctx) {
        return exists(ctx) && !read(ctx, ENABLED_FILE).isEmpty();
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        write(ctx, ENABLED_FILE, enabled && exists(ctx) ? "1" : "");
    }

    public static void delete(Context ctx) {
        setEnabled(ctx, false);
        file(ctx).delete();
        write(ctx, PATH_FILE, "");
    }

    /**
     * Copies a document picked through SAF to {@code filesDir/models/cleanup.gguf},
     * checking the GGUF magic before writing anything. The copy goes to a
     * {@code .tmp} sibling and is renamed into place, so a failed import never
     * replaces a previously imported model. Blocking: call off the UI thread.
     * Returns false for a non-GGUF file or a failed copy.
     */
    public static boolean importFrom(Context ctx, Uri uri) {
        File dest = file(ctx);
        File tmp = new File(dest.getPath() + ".tmp");
        boolean ok = false;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return false;

            byte[] head = new byte[GGUF_MAGIC.length];
            int read = 0;
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n == -1) break;
                read += n;
            }
            if (read < head.length || !Arrays.equals(head, GGUF_MAGIC)) return false;

            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(head);
                byte[] buf = new byte[1024 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            ok = tmp.renameTo(dest);
        } catch (IOException e) {
            Log.e(TAG, "Cleanup model import failed", e);
        }
        if (!ok) {
            tmp.delete();
            return false;
        }
        write(ctx, PATH_FILE, dest.getAbsolutePath());
        return true;
    }

    // Same marker-file mechanism as ModelsActivity.readConfig/writeConfig.
    // Package-private so CleanupModeStore reuses them instead of duplicating.
    static String read(Context ctx, String name) {
        File f = new File(ctx.getFilesDir(), name);
        if (!f.exists()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    static void write(Context ctx, String name, String value) {
        File f = new File(ctx.getFilesDir(), name);
        if (value == null || value.isEmpty()) {
            f.delete();
            return;
        }
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + name, e);
        }
    }
}

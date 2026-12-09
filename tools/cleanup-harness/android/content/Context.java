package android.content;

import java.io.File;
import java.nio.file.Files;

/** JVM stub: enough of Context for CleanupPipeline's file reads. */
public class Context {
    private final File filesDir;

    public Context() {
        try {
            filesDir = Files.createTempDirectory("cleanup-harness-").toFile();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public Context getApplicationContext() {
        return this;
    }

    public File getFilesDir() {
        return filesDir;
    }
}

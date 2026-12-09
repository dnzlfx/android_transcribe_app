package android.content;

import java.io.File;
import java.nio.file.Files;

/** JVM stub for local unit tests: a private filesDir and an inline application context. */
public class Context {
    private final File filesDir;

    public Context() {
        try {
            filesDir = Files.createTempDirectory("service-cleanup-test-").toFile();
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

    public int checkSelfPermission(String permission) {
        return 0;
    }
}

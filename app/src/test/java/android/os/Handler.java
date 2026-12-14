package android.os;

/** JVM stub for local unit tests: post runs inline, like the repo harness. */
public class Handler {
    public Handler() {
    }

    public Handler(Looper looper) {
    }

    public boolean post(Runnable r) {
        r.run();
        return true;
    }

    public boolean postDelayed(Runnable r, long delayMillis) {
        r.run();
        return true;
    }

    public void removeCallbacks(Runnable r) {
    }
}

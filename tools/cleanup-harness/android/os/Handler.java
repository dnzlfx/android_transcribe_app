package android.os;

/** JVM stub: post runs on the calling thread, as in this repo's harness pattern. */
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

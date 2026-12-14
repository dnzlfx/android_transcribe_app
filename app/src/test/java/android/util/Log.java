package android.util;

/** JVM stub for local unit tests: route the route-decision log to stdout. */
public final class Log {
    private Log() {
    }

    public static int d(String tag, String msg) {
        return print("D", tag, msg, null);
    }

    public static int i(String tag, String msg) {
        return print("I", tag, msg, null);
    }

    public static int w(String tag, String msg) {
        return print("W", tag, msg, null);
    }

    public static int w(String tag, String msg, Throwable t) {
        return print("W", tag, msg, t);
    }

    public static int e(String tag, String msg) {
        return print("E", tag, msg, null);
    }

    public static int e(String tag, String msg, Throwable t) {
        return print("E", tag, msg, t);
    }

    private static int print(String level, String tag, String msg, Throwable t) {
        System.out.println("LOG " + level + "/" + tag + ": " + msg
                + (t == null ? "" : " [" + t + "]"));
        return 0;
    }
}

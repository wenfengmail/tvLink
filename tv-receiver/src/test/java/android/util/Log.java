package android.util;
/** Local JVM platform boundary: no Android logger is available to these session tests. */
public final class Log {
    public static int i(String tag, String message) { return 0; }
}

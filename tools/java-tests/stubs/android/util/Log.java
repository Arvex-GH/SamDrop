package android.util;

/**
 * JVM stub for android.util.Log, used only by tools/interop-test.sh so that the production
 * protocol classes (Logs, AirDropServer, AirDropEndpoint) can run on a desktop JVM.
 */
public final class Log {
    public static int v(String tag, String msg) { return 0; }
    public static int d(String tag, String msg) { return 0; }
    public static int i(String tag, String msg) { return 0; }
    public static int w(String tag, String msg) { return 0; }
    public static int e(String tag, String msg) { return 0; }
    public static int e(String tag, String msg, Throwable t) { return 0; }
}

package android.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** JVM stand-in for the android.jar stub: returns what the stub returns and keeps each message as "tag: msg". */
public final class Log {
    public static final int VERBOSE = 2;
    public static final int DEBUG = 3;
    public static final int INFO = 4;
    public static final int WARN = 5;
    public static final int ERROR = 6;
    public static final int ASSERT = 7;

    public static final List<String> messages = Collections.synchronizedList(new ArrayList<>());

    private Log() {}

    private static int keep(String tag, String msg) {
        messages.add(tag + ": " + msg);
        return 0;
    }

    public static int v(String tag, String msg) { return keep(tag, msg); }
    public static int v(String tag, String msg, Throwable tr) { return keep(tag, msg); }
    public static int d(String tag, String msg) { return keep(tag, msg); }
    public static int d(String tag, String msg, Throwable tr) { return keep(tag, msg); }
    public static int i(String tag, String msg) { return keep(tag, msg); }
    public static int i(String tag, String msg, Throwable tr) { return keep(tag, msg); }
    public static int w(String tag, String msg) { return keep(tag, msg); }
    public static int w(String tag, String msg, Throwable tr) { return keep(tag, msg); }
    public static int w(String tag, Throwable tr) { return keep(tag, null); }
    public static int e(String tag, String msg) { return keep(tag, msg); }
    public static int e(String tag, String msg, Throwable tr) { return keep(tag, msg); }
    public static int wtf(String tag, String msg) { return keep(tag, msg); }
    public static int wtf(String tag, String msg, Throwable tr) { return keep(tag, msg); }
    public static int wtf(String tag, Throwable tr) { return keep(tag, null); }
    public static int println(int priority, String tag, String msg) { return keep(tag, msg); }
    public static boolean isLoggable(String tag, int level) { return false; }
    public static String getStackTraceString(Throwable tr) { return null; }
}

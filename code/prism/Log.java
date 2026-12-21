package prism;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;

// Single logging facility for the whole prism payload. One file, leveled, with a
// millisecond timestamp and the calling thread -- so render-thread vs background
// raster vs scan lines are distinguishable. Every write flushes (Files.writeString
// opens/closes), which is the key property for diagnosing NATIVE crashes: the last
// line in the file is the last thing that executed before the process died, so
// breadcrumb() calls around suspect native calls pinpoint the fault.
//
// Levels: ERROR/WARN/INFO/DEBUG/TRACE. Set minLevel to filter. Spammy per-frame /
// per-scan output goes at TRACE so it can be silenced without losing signal.
public final class Log {
    public static final int ERROR = 0, WARN = 1, INFO = 2, DEBUG = 3, TRACE = 4;
    public static volatile int minLevel = DEBUG;

    static final Path FILE = Path.of("C:\\Users\\user\\prism\\prism.log");
    private static final String[] TAG = {"ERR", "WRN", "INF", "DBG", "TRC"};
    private static final long T0 = System.nanoTime();
    private static final AtomicLong seq = new AtomicLong();

    private Log() {}

    public static void error(String s) { write(ERROR, s, null); }
    public static void error(String s, Throwable t) { write(ERROR, s, t); }
    public static void warn(String s)  { write(WARN, s, null); }
    public static void info(String s)  { write(INFO, s, null); }
    public static void debug(String s) { write(DEBUG, s, null); }
    public static void trace(String s) { write(TRACE, s, null); }

    // breadcrumb: forced (ignores minLevel), for bracketing suspect native calls.
    // The marker survives in the file even if the very next instruction hard-crashes.
    public static void crumb(String s) { write0(-1, "<<", s, null); }

    private static void write(int level, String s, Throwable t) {
        if (level > minLevel) return;
        write0(level, TAG[level], s, t);
    }

    private static void write0(int level, String tag, String s, Throwable t) {
        try {
            double ms = (System.nanoTime() - T0) / 1_000_000.0;
            String thread = Thread.currentThread().getName();
            StringBuilder sb = new StringBuilder()
                .append(String.format("%10.1f ", ms))
                .append('#').append(seq.getAndIncrement()).append(' ')
                .append(tag).append(" [").append(thread).append("] ").append(s);
            if (t != null) {
                sb.append("  ").append(t);
                for (StackTraceElement e : t.getStackTrace())
                    sb.append("\n    at ").append(e);
            }
            sb.append(System.lineSeparator());
            Files.writeString(FILE, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignore) {}
    }

    // Truncate at startup so each session's log is fresh.
    public static void reset() {
        try { Files.writeString(FILE, "", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING); }
        catch (Throwable ignore) {}
    }
}

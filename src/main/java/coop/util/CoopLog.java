package coop.util;

import com.fs.starfarer.api.Global;
import org.apache.log4j.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * The mod's log seam, plus (R8.4) a small in-memory ring of the most recent lines it wrote.
 *
 * <p>The ring exists because the Coop Session page's "copy report" has to show the player's own last
 * lines and the script sandbox forbids reading {@code starsector.log} back (no {@code java.io}, no
 * {@code java.nio.file}) — so the only way to put log content in a report is to keep it as it is
 * written. {@link #RECENT_CAPACITY} lines is enough for a report's tail and small enough to be free.
 *
 * <p><b>What is captured and what is not.</b> Only INFO and above: DEBUG lines are not written to
 * the game's log at the shipped level, so a report built from them would quote lines the player
 * cannot find in the file they are being asked to send. {@link #logReportLine} deliberately does not
 * capture — the report is written into the log through it, and a report that re-entered the ring
 * would push out the very lines it is reporting on.
 */
public final class CoopLog {

    /** Lines kept for a report's log tail. Larger than the 80 a report shows, so several fit. */
    public static final int RECENT_CAPACITY = 200;

    /** A single captured line is cut here: a stack-trace-shaped message must not fill the ring. */
    private static final int MAX_LINE_CHARS = 400;

    private static final Object RECENT_LOCK = new Object();
    private static final ArrayDeque<RecentLine> RECENT = new ArrayDeque<>(RECENT_CAPACITY + 1);

    private CoopLog() {
    }

    /** One captured line: when it was written, at what level, and the text. */
    public record RecentLine(long atMillis, String level, String message) {
        public RecentLine {
            level = level == null ? "INFO" : level;
            message = message == null ? "" : message;
        }
    }

    public static Logger getLogger(Class<?> source) {
        try {
            return Global.getLogger(source);
        } catch (RuntimeException | LinkageError ex) {
            return Logger.getLogger(source);
        }
    }

    public static void debug(Class<?> source, String message) {
        // Deliberately not captured: DEBUG is suppressed at the shipped log level, and a report that
        // quotes lines the player cannot find in the file wastes their time.
        getLogger(source).debug(message);
    }

    public static void info(Class<?> source, String message) {
        getLogger(source).info(message);
        record("INFO", message);
    }

    public static void warn(Class<?> source, String message) {
        getLogger(source).warn(message);
        record("WARN", message);
    }

    public static void warn(Class<?> source, String message, Throwable throwable) {
        getLogger(source).warn(message, throwable);
        record("WARN", withThrowable(message, throwable));
    }

    public static void error(Class<?> source, String message) {
        getLogger(source).error(message);
        record("ERROR", message);
    }

    public static void error(Class<?> source, String message, Throwable throwable) {
        getLogger(source).error(message, throwable);
        record("ERROR", withThrowable(message, throwable));
    }

    /**
     * Writes one line of the R8.4 report into the game log <b>without</b> capturing it, so the report
     * cannot displace the log tail it is quoting. The player sends {@code starsector.log} and the
     * whole report is greppable between its {@code COOP-REPORT-BEGIN} / {@code COOP-REPORT-END}
     * markers.
     */
    public static void logReportLine(Class<?> source, String line) {
        try {
            getLogger(source).info(line == null ? "" : line);
        } catch (RuntimeException | LinkageError ignored) {
            // A report that cannot be logged is still on screen; nothing here may throw.
        }
    }

    // ---- the ring --------------------------------------------------------------------------------

    /**
     * The last {@code limit} captured lines, oldest first, formatted as
     * {@code HH:mm:ss LEVEL  message} — the shape of a log line, so a report's tail reads like the
     * file it is standing in for.
     */
    public static List<String> recentLines(int limit) {
        List<RecentLine> lines = recent(limit);
        List<String> formatted = new ArrayList<>(lines.size());
        for (RecentLine line : lines) {
            formatted.add(clockText(line.atMillis()) + " " + line.level() + "  " + line.message());
        }
        return formatted;
    }

    /** The last {@code limit} captured lines, oldest first. Never null; a limit below 1 returns none. */
    public static List<RecentLine> recent(int limit) {
        if (limit < 1) {
            return List.of();
        }
        synchronized (RECENT_LOCK) {
            int size = RECENT.size();
            int skip = Math.max(0, size - limit);
            List<RecentLine> out = new ArrayList<>(Math.min(size, limit));
            int index = 0;
            for (RecentLine line : RECENT) {
                if (index++ >= skip) {
                    out.add(line);
                }
            }
            return out;
        }
    }

    /** Empties the ring. Tests only — a live session never wants its tail dropped. */
    public static void clearRecent() {
        synchronized (RECENT_LOCK) {
            RECENT.clear();
        }
    }

    /**
     * R11.2: raises or restores one logger's level for the sandbox's verbose session switch.
     *
     * <p>The shipped log4j level is INFO, so the mod's DEBUG lines are written but filtered out;
     * a sandbox test that needs the per-second stream detail asks for it here instead of shipping a
     * verbose build. {@code null} hands the logger back to its inherited level, which is what the
     * arena does when it ends, so a verbose session cannot outlive the battle that asked for it.
     */
    public static void setDebugLevel(Class<?> source, boolean debug) {
        try {
            getLogger(source).setLevel(debug ? org.apache.log4j.Level.DEBUG : null);
        } catch (RuntimeException | LinkageError ignored) {
            // A logger that refuses its level only costs log detail; the arena continues.
        }
    }

    private static void record(String level, String message) {
        try {
            String text = message == null ? "" : message;
            if (text.length() > MAX_LINE_CHARS) {
                text = text.substring(0, MAX_LINE_CHARS) + "...";
            }
            RecentLine line = new RecentLine(System.currentTimeMillis(), level, text);
            synchronized (RECENT_LOCK) {
                RECENT.addLast(line);
                while (RECENT.size() > RECENT_CAPACITY) {
                    RECENT.removeFirst();
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Telemetry for a diagnostics page: it may never cost a log call.
        }
    }

    private static String withThrowable(String message, Throwable throwable) {
        String text = message == null ? "" : message;
        if (throwable == null) {
            return text;
        }
        String name = throwable.getClass().getName();
        return text + " [" + (name == null ? "throwable" : name) + "]";
    }

    /** {@code HH:mm:ss} in the machine's own zone, like the game's own log lines. */
    static String clockText(long atMillis) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(atMillis);
        return pad2(calendar.get(Calendar.HOUR_OF_DAY)) + ":"
                + pad2(calendar.get(Calendar.MINUTE)) + ":"
                + pad2(calendar.get(Calendar.SECOND));
    }

    private static String pad2(int value) {
        return value < 10 ? "0" + value : String.valueOf(value);
    }
}

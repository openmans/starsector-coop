package coop.colony;

import coop.ui.CoopFeed;
import coop.ui.CoopSessionIntelFeed;
import coop.util.CoopLog;

import java.awt.Color;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * R10.3: the colony event log — one line in the campaign feed and one record in the Coop Session
 * page, with the author and the time.
 *
 * <p><b>Why a log and not just the feed.</b> A feed line scrolls away; the question "who tore down my
 * heavy industry, and when" is asked minutes later, from the intel screen. The same record is
 * therefore written to both surfaces, and the page's own event list already renders a relative age —
 * so the record carries the wall clock and the line carries the author.
 *
 * <p><b>Session scoped, bounded.</b> Sixty-four entries in a ring, cleared at session teardown, like
 * every other coop ledger. A colony edit is rare enough that the ring never wraps in a normal
 * session, and a pathological one must not grow a static list without a bound.
 *
 * <p><b>Engine-free.</b> Publishing to the two surfaces is guarded and skippable, so the formatting
 * and the ring are unit-tested with no game running.
 */
public final class CoopColonyLog {

    /** How many entries the ring keeps. */
    public static final int MAX_ENTRIES = 64;

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    private static final Deque<Entry> entries = new ArrayDeque<>();

    private CoopColonyLog() {
    }

    /**
     * One recorded event.
     *
     * @param kind       {@code founded}, {@code abandoned}, {@code build}, {@code station},
     *                   {@code industry}, {@code governor} — the page groups on this
     * @param marketName the colony's display name, so a line reads without an id lookup
     * @param detail     what happened, already phrased
     * @param author     the player who did it, by display name
     */
    public record Entry(long atMillis, String kind, String marketName, String detail,
                        String author) {

        public Entry {
            kind = kind == null ? "" : kind.trim();
            marketName = marketName == null ? "" : marketName.trim();
            detail = detail == null ? "" : detail.trim();
            author = author == null ? "" : author.trim();
        }

        /** The campaign-feed line: author first, because "who" is what a player asks first. */
        public String line() {
            String who = author.isEmpty() ? "" : author + ": ";
            String where = marketName.isEmpty() ? "" : marketName + " — ";
            return who + where + detail;
        }

        /** Wall-clock {@code HH:mm} in the local zone; used by the page's own record list. */
        public String clockText() {
            try {
                return CLOCK.format(Instant.ofEpochMilli(atMillis).atZone(ZoneId.systemDefault()));
            } catch (RuntimeException ex) {
                return "";
            }
        }
    }

    /**
     * Records one event and publishes it.
     *
     * @param severity feed severity; {@link CoopFeed.Severity#IMPORTANT} for ordinary colony news
     * @return the entry, or {@code null} for a blank detail
     */
    public static Entry post(String kind, String marketName, String detail, String author,
                             long atMillis, CoopFeed.Severity severity) {
        return post(kind, marketName, detail, author, atMillis, severity, null);
    }

    /**
     * As above, with an explicit colour for the feed line. A null colour lets the feed pick its own.
     */
    public static synchronized Entry post(String kind, String marketName, String detail,
                                          String author, long atMillis,
                                          CoopFeed.Severity severity, Color color) {
        if (detail == null || detail.trim().isEmpty()) {
            return null;
        }
        Entry entry = new Entry(atMillis, kind, marketName, detail, author);
        entries.addLast(entry);
        while (entries.size() > MAX_ENTRIES) {
            entries.removeFirst();
        }
        publish(entry, severity, color);
        return entry;
    }

    private static void publish(Entry entry, CoopFeed.Severity severity, Color color) {
        try {
            CoopFeed.post(entry.line(), color, severity == null ? CoopFeed.Severity.IMPORTANT : severity);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyLog.class, "Could not post a colony line to the feed", ex);
        }
        try {
            CoopSessionIntelFeed feed = CoopSessionIntelFeed.active();
            if (feed != null) {
                feed.noteEvent("colony", entry.clockText() + " " + entry.line(), color);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopColonyLog.class, "Could not record a colony event in the session intel", ex);
        }
    }

    /** The newest {@code limit} entries, oldest first. */
    public static synchronized List<Entry> recent(int limit) {
        if (limit < 1) {
            return List.of();
        }
        List<Entry> all = new ArrayList<>(entries);
        return List.copyOf(all.subList(Math.max(0, all.size() - limit), all.size()));
    }

    /** Newest first, for a page that reads top-down. */
    public static synchronized List<Entry> recentNewestFirst(int limit) {
        List<Entry> oldestFirst = recent(limit);
        List<Entry> reversed = new ArrayList<>(oldestFirst.size());
        for (int i = oldestFirst.size() - 1; i >= 0; i--) {
            reversed.add(oldestFirst.get(i));
        }
        return List.copyOf(reversed);
    }

    public static synchronized int size() {
        return entries.size();
    }

    /** Session teardown. */
    public static synchronized void clear() {
        entries.clear();
    }
}

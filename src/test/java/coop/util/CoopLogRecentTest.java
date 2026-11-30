package coop.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.4: the ring the Coop Session report quotes.
 *
 * <p>Three properties matter and each one has a reason: the ring is bounded (a session runs for hours
 * and a diagnostics feature must not grow with it), it keeps the newest lines (a report shows the
 * minute before the bug), and the report's own log lines never enter it (otherwise the first report
 * evicts the very tail the second one is about).
 */
class CoopLogRecentTest {

    @BeforeEach
    void emptyRing() {
        CoopLog.clearRecent();
    }

    @AfterEach
    void clearRing() {
        CoopLog.clearRecent();
    }

    @Test
    void theRingKeepsTheNewestLinesInOrder() {
        CoopLog.info(CoopLogRecentTest.class, "first");
        CoopLog.info(CoopLogRecentTest.class, "second");
        CoopLog.info(CoopLogRecentTest.class, "third");

        List<String> lines = CoopLog.recentLines(2);

        assertEquals(2, lines.size());
        assertTrue(lines.get(0).endsWith("INFO  second"), lines.toString());
        assertTrue(lines.get(1).endsWith("INFO  third"), lines.toString());
        assertEquals(3, CoopLog.recent(10).size());
        assertTrue(CoopLog.recent(0).isEmpty(), "a limit below one returns nothing");
    }

    @Test
    void debugLinesAreNotCaptured() {
        CoopLog.debug(CoopLogRecentTest.class, "quiet");
        CoopLog.info(CoopLogRecentTest.class, "loud");

        List<String> lines = CoopLog.recentLines(10);

        assertEquals(1, lines.size(), "DEBUG is not in the log the player is asked to send");
        assertTrue(lines.get(0).endsWith("loud"));
    }

    @Test
    void aThrowableIsRecordedByItsTypeNotItsStackTrace() {
        CoopLog.warn(CoopLogRecentTest.class, "save failed",
                new IllegalStateException("boom"));

        List<String> lines = CoopLog.recentLines(10);

        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("WARN"), lines.get(0));
        assertTrue(lines.get(0).contains("save failed"), lines.get(0));
        assertTrue(lines.get(0).contains("java.lang.IllegalStateException"), lines.get(0));
    }

    @Test
    void theRingIsBoundedAndDropsTheOldest() {
        for (int i = 0; i < CoopLog.RECENT_CAPACITY + 25; i++) {
            CoopLog.info(CoopLogRecentTest.class, "line-" + i);
        }

        List<CoopLog.RecentLine> all = CoopLog.recent(CoopLog.RECENT_CAPACITY * 2);

        assertEquals(CoopLog.RECENT_CAPACITY, all.size());
        assertEquals("line-25", all.get(0).message());
        assertEquals("line-" + (CoopLog.RECENT_CAPACITY + 24), all.get(all.size() - 1).message());
    }

    @Test
    void reportLinesDoNotEnterTheRing() {
        CoopLog.info(CoopLogRecentTest.class, "before the report");
        CoopLog.logReportLine(CoopLogRecentTest.class, "COOP-REPORT-BEGIN");

        List<String> lines = CoopLog.recentLines(10);

        assertEquals(1, lines.size(), lines.toString());
        assertFalse(lines.get(0).contains("COOP-REPORT-BEGIN"));
    }

    @Test
    void aVeryLongLineIsCutSoOneMessageCannotFillTheRing() {
        CoopLog.info(CoopLogRecentTest.class, "x".repeat(2_000));

        List<CoopLog.RecentLine> lines = CoopLog.recent(1);

        assertEquals(1, lines.size());
        assertTrue(lines.get(0).message().length() < 500,
                "captured length: " + lines.get(0).message().length());
        assertTrue(lines.get(0).message().endsWith("..."));
    }

    @Test
    void theClockTextIsAStableSixCharacterStamp() {
        String stamp = CoopLog.clockText(0L);
        assertEquals(8, stamp.length(), stamp);
        assertEquals(":", stamp.substring(2, 3));
        assertEquals(":", stamp.substring(5, 6));
    }
}

package coop.ui;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.4: the report's format, its truncation rules and the one property that matters most — nothing
 * that looks like a credential leaves the machine inside it.
 */
class CoopReportTest {

    private static CoopReport.Data data(List<String> log) {
        return new CoopReport.Data(
                "0.2.52", "8a886e05b4d7", "0.98a-RC9",
                List.of(new CoopReport.ModLine("coop", "Starsector Coop", "0.2.52"),
                        new CoopReport.ModLine("lw_lazylib", "LazyLib", "2.8")),
                new CoopReport.Session("HOST", "session active", "Артур", 1, false, ""),
                log);
    }

    @Test
    void theReportCarriesEveryFactSupportAsksFor() {
        String report = CoopReport.build(data(List.of(
                "12:00:01 INFO  Coop handshake rejected [COOP-MODS]")));

        assertTrue(report.startsWith(CoopReport.BEGIN), report);
        assertTrue(report.endsWith(CoopReport.END), report);
        assertTrue(report.contains("mod: coop 0.2.52 (git 8a886e05b4d7)"), report);
        assertTrue(report.contains("game: 0.98a-RC9"), report);
        assertTrue(report.contains("session: role=HOST"), report);
        assertTrue(report.contains("partner=Артур"), report);
        assertTrue(report.contains("peers=1"), report);
        assertTrue(report.contains("paused=false"), report);
        assertTrue(report.contains("== mods (2) =="), report);
        assertTrue(report.contains("  coop 0.2.52"), report);
        assertTrue(report.contains("  lw_lazylib 2.8"), report);
        assertTrue(report.contains("== COOP codes (1) =="), report);
        assertTrue(report.contains("  COOP-MODS"), report);
        assertTrue(report.contains("== co-op log (last 1 of 1 lines) =="), report);
        assertTrue(report.contains("12:00:01 INFO  Coop handshake rejected"), report);
    }

    @Test
    void theLogTailIsTheLastEightyLinesOldestFirst() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            lines.add("line-" + i);
        }

        String report = CoopReport.build(data(lines));

        assertTrue(report.contains("== co-op log (last " + CoopReport.LOG_TAIL_LINES + " of 200 lines) =="),
                report);
        assertTrue(report.contains("line-120"), "the tail starts at 200 - 80");
        assertTrue(report.contains("line-199"));
        assertFalse(report.contains("line-119"), "the cut line must not be in the report");
        assertFalse(report.contains("line-0\n"), "the first line is long gone");
    }

    @Test
    void tailKeepsShortListsWholeAndRefusesNonPositiveLimits() {
        assertEquals(List.of("a", "b"), CoopReport.tail(List.of("a", "b"), 80));
        assertEquals(List.of("c"), CoopReport.tail(List.of("a", "b", "c"), 1));
        assertEquals(List.of(), CoopReport.tail(List.of("a"), 0));
        assertEquals(List.of(), CoopReport.tail(null, 10));
    }

    @Test
    void secretsNeverReachTheReport() {
        String report = CoopReport.build(data(List.of(
                "12:00:01 INFO  Coop launcher handed coop.password=hunter2 to the game",
                "12:00:02 INFO  Coop relay token: \"password\":\"s3cret-token\"",
                "12:00:03 INFO  Coop api_key=ABC123 and COOP-GAME mismatch",
                "12:00:04 INFO  Coop encryption key=0123456789abcdef")));

        assertFalse(report.contains("hunter2"), report);
        assertFalse(report.contains("s3cret-token"), report);
        assertFalse(report.contains("ABC123"), report);
        assertFalse(report.contains("0123456789abcdef"), report);
        assertTrue(report.contains("<redacted>"), report);
        assertTrue(report.contains("COOP-GAME"),
                "scrubbing a value must not eat the support code on the same line: " + report);
        assertTrue(report.contains("coop.password"),
                "the key stays, so a reader knows what was withheld");

        // The format itself: no line in the block may still carry a `key=value` credential. The `=`
        // form is what this mod and the launcher write; the quoted JSON form is covered by the
        // literals above plus CoopReport.scrub's own test.
        java.util.regex.Pattern leftover = java.util.regex.Pattern.compile(
                "(?i)\\b(password|passwd|secret|token|api[_-]?key|key)=([^<]\\S*)");
        for (String line : CoopReport.lines(report)) {
            java.util.regex.Matcher matcher = leftover.matcher(line);
            assertFalse(matcher.find(), "unredacted secret in: " + line);
        }
    }

    @Test
    void scrubLeavesOrdinaryLinesAlone() {
        assertEquals("Coop handshake rejected [COOP-MODS]",
                CoopReport.scrub("Coop handshake rejected [COOP-MODS]"));
        assertEquals("", CoopReport.scrub(null));
        assertEquals("Coop save checkpoint 3 received (host save)",
                CoopReport.scrub("Coop save checkpoint 3 received (host save)"));
    }

    @Test
    void noAbsolutePathIsCarriedByTheModList() {
        String report = CoopReport.build(new CoopReport.Data(
                "0.2.52", "abc", "0.98a-RC9",
                List.of(new CoopReport.ModLine("coop", "Starsector Coop", "0.2.52")),
                new CoopReport.Session("GUEST", "session active", "Host", 1, false, ""),
                List.of()));

        assertFalse(report.contains("C:\\"), report);
        assertFalse(report.toLowerCase().contains("users"), report);
    }

    @Test
    void codesAreFoldedAndCapped() {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            lines.add("code COOP-CODE" + i);
        }
        lines.add("again COOP-CODE0 and COOP-SEED");

        List<String> codes = CoopReport.extractCodes(lines);

        assertEquals(CoopReport.MAX_CODES, codes.size());
        assertEquals("COOP-CODE0", codes.get(0), "first appearance, not alphabetical");
        assertFalse(codes.contains("COOP-CODE59"), "the cap keeps the oldest codes in the tail");
        assertTrue(CoopReport.extractCodes(List.of("no codes here")).isEmpty());
        assertTrue(CoopReport.extractCodes(null).isEmpty());
    }

    @Test
    void aReportWithoutSourcesSaysSoInsteadOfLosingSections() {
        String report = CoopReport.build(new CoopReport.Data("", "", "", null, null, null));

        assertTrue(report.contains("mod: coop unknown"), report);
        assertTrue(report.contains("game: unknown"), report);
        assertTrue(report.contains("role=NONE"), report);
        assertTrue(report.contains("(the mod list could not be read)"), report);
        assertTrue(report.contains("(none in the last 0 lines)"), report);
        assertTrue(report.contains("(no coop log lines captured yet)"), report);
    }

    @Test
    void aPausedSessionNamesThePause() {
        String report = CoopReport.build(new CoopReport.Data("0.2.52", "abc", "0.98a-RC9",
                List.of(), new CoopReport.Session("HOST", "session active", "Артур", 1, true,
                "Пауза · клиент Артур · экран флота"), List.of()));

        assertTrue(report.contains("paused=true"), report);
        assertTrue(report.contains("pause: Пауза"), report);
    }

    @Test
    void lineCountAndSplitAgree() {
        String report = CoopReport.build(data(List.of("one")));
        assertEquals(CoopReport.lines(report).size(), CoopReport.lineCount(report));
        assertEquals(0, CoopReport.lineCount(""));
        assertTrue(CoopReport.lines("").isEmpty());
        assertTrue(CoopReport.lineCount(report) > 10, "a report is a block, not a sentence");
    }
}

package coop.sandbox;

import coop.ui.CoopReport;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the sandbox section and its insertion into the R8.4 report. */
class CoopSandboxReportTest {

    private static CoopSandboxArena arena() {
        CoopSandboxArena arena = new CoopSandboxArena("arena-1", "host", "guest");
        arena.add("wolf", "", "Wolf #1", 0, true, "host", 1_000L);
        arena.add("hound", "", "Hound", 1, false, "guest", 2_000L);
        return arena;
    }

    @Test
    void theSectionNamesTheArenaItsCountersAndItsEvents() {
        String section = CoopSandboxReport.section(arena());
        assertTrue(section.contains("== sandbox =="));
        assertTrue(section.contains("arena: arena-1"));
        assertTrue(section.contains("ships: 2"));
        assertTrue(section.contains("spawned: 2"));
        assertTrue(section.contains("spawned by:"));
        assertTrue(section.contains("host=1"));
        assertTrue(section.contains("guest=1"));
        assertTrue(section.contains("Wolf #1"));
        assertTrue(section.contains("== end sandbox =="));
    }

    @Test
    void theSectionIsInsertedBeforeTheReportEndMarker() {
        String base = "COOP-REPORT-BEGIN\ncoop report\nCOOP-REPORT-END";
        String combined = CoopSandboxReport.append(base, "== sandbox ==\nx\n== end sandbox ==");
        assertTrue(combined.startsWith("COOP-REPORT-BEGIN"));
        assertTrue(combined.indexOf("== sandbox ==") < combined.indexOf(CoopReport.END));
        assertTrue(combined.trim().endsWith(CoopReport.END));
    }

    @Test
    void anEmptySectionLeavesTheReportByteForByte() {
        assertEquals("base", CoopSandboxReport.append("base", ""));
        assertEquals("base", CoopSandboxReport.append("base", null));
        assertEquals("", CoopSandboxReport.append(null, ""));
    }

    @Test
    void anEmptyReportProducesTheSectionAlone() {
        String combined = CoopSandboxReport.append("", "== sandbox ==\nx");
        assertEquals("== sandbox ==\nx", combined);
    }

    @Test
    void aCredentialInAnEventLineIsRedacted() {
        CoopSandboxArena arena = new CoopSandboxArena("a", "host", "guest");
        arena.note(CoopSandboxArena.EventKind.ARENA, "host", "",
                "password=hunter2 leaked", 1L);
        String section = CoopSandboxReport.section(arena);
        assertFalse(section.contains("hunter2"));
        assertTrue(section.contains("<redacted>"));
    }

    @Test
    void theEventTailIsCapped() {
        CoopSandboxArena arena = new CoopSandboxArena("a", "host", "guest");
        for (int i = 0; i < CoopSandboxReport.MAX_EVENT_LINES + 20; i++) {
            arena.add("wolf", "", "Wolf " + i, 0, true, "host", i);
        }
        String section = CoopSandboxReport.section(arena);
        assertTrue(section.contains("events (last " + CoopSandboxReport.MAX_EVENT_LINES + ")"));
        assertFalse(section.contains("Wolf 0 "));
    }

    @Test
    void aNullArenaProducesNoSection() {
        assertEquals("", CoopSandboxReport.section(null));
        assertTrue(CoopSandboxReport.section(new CoopSandboxArena("", "", "")).contains("ships: 0"));
    }

    @Test
    void aReportWithoutAnEndMarkerStillGetsTheSection() {
        String combined = CoopSandboxReport.append("no end", "== sandbox ==");
        assertTrue(combined.startsWith("no end"));
        assertTrue(combined.contains("== sandbox =="));
    }

    @Test
    void theSectionDoesNotCarryTheRawIdsUnscrubbed() {
        CoopSandboxArena arena = new CoopSandboxArena("arena-token=abc", "host", "guest");
        String section = CoopSandboxReport.section(arena);
        assertFalse(section.contains("token=abc"));
    }

    @Test
    void theEmptyArenaStillReportsItsArenaLine() {
        String section = CoopSandboxReport.section(new CoopSandboxArena("arena-9", "host", "guest"));
        assertTrue(section.contains("arena: arena-9"));
        assertTrue(section.contains("events (last 0)"));
    }

    @Test
    void theSectionIsOneBlockOfLines() {
        List<String> lines = List.of(CoopSandboxReport.section(arena()).split("\n"));
        assertTrue(lines.size() > 4);
        assertEquals("== sandbox ==", lines.get(0));
        assertEquals("== end sandbox ==", lines.get(lines.size() - 1));
    }
}

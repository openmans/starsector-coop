package coop.ui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ally economy panel's wording, its staleness rule and the box geometry — all pure, no GL and no
 * engine, which is the point: every string and every rectangle the HUD draws for the partner's fleet
 * is decided here and asserted here.
 */
class CoopAllyEconomyTest {

    private static final long NOW = 100_000L;

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    /** Start every case from the test default (English), whatever the previous class left behind. */
    @org.junit.jupiter.api.BeforeEach
    void resetLanguageBefore() {
        CoopUiLang.resetForTests();
    }

    private static CoopAllyEconomy sample(long receivedAt) {
        return new CoopAllyEconomy("Artur", true,
                1234f, -12.5f, 890f, 2000f, 3.2f, 145f, 300f, receivedAt);
    }

    // ---- the panel's text ---------------------------------------------------------------------

    @Test
    void noPartnerDrawsNothing() {
        assertTrue(CoopAllyEconomy.format(null, NOW).isEmpty(),
                "no partner is not an empty panel, it is no panel");
    }

    @Test
    void englishPanelMatchesTheDocumentedShape() {
        List<String> lines = CoopAllyEconomy.format(sample(NOW), NOW);

        assertEquals(List.of(
                "PARTNER ARTUR",
                "supplies 1 234 · -12.5/day",
                "fuel 890/2000 · 3.2/ly",
                "cargo 145/300 (48%)"), lines);
    }

    @Test
    void russianPanelMatchesTheDocumentedShape() {
        CoopUiLang.setRussian(true);

        List<String> lines = CoopAllyEconomy.format(sample(NOW), NOW);

        assertEquals(List.of(
                "НАПАРНИК ARTUR",
                "supplies 1 234 · -12.5/сут",
                "fuel 890/2000 · 3.2/св.год",
                "cargo 145/300 (48%)"), lines);
    }

    /** A Cyrillic partner name is upper-cased the same way; the panel is the only place it is shown. */
    @Test
    void aCyrillicNameIsUpperCased() {
        CoopUiLang.setRussian(true);
        CoopAllyEconomy named = new CoopAllyEconomy("Артур", true,
                1f, 0f, 1f, 1f, 1f, 1f, 1f, NOW);

        assertEquals("НАПАРНИК АРТУР", CoopAllyEconomy.format(named, NOW).get(0));
    }

    @Test
    void aNamelessPartnerDrawsTheHeadingAlone() {
        CoopAllyEconomy unnamed = new CoopAllyEconomy("  ", true,
                1f, 0f, 1f, 1f, 1f, 1f, 1f, NOW);

        assertEquals("PARTNER", CoopAllyEconomy.format(unnamed, NOW).get(0));
    }

    @Test
    void pipeSeparatorIsHonoured() {
        List<String> lines = CoopAllyEconomy.format(sample(NOW), NOW, CoopHudState.SEPARATOR_PIPE);

        assertTrue(lines.get(1).contains("|"), lines.get(1));
        assertFalse(lines.get(1).contains("·"), lines.get(1));
    }

    @Test
    void zeroesAreShownNotHidden() {
        CoopAllyEconomy empty = new CoopAllyEconomy("Artur", true,
                0f, 0f, 0f, 0f, 0f, 0f, 0f, NOW);

        List<String> lines = CoopAllyEconomy.format(empty, NOW);

        assertEquals("supplies 0 · 0.0/day", lines.get(1));
        assertEquals("fuel 0/0 · 0.0/ly", lines.get(2));
        // No capacity to divide by: the count, and no invented percentage.
        assertEquals("cargo 0", lines.get(3));
    }

    @Test
    void largeNumbersAreGroupedAndRounded() {
        CoopAllyEconomy rich = new CoopAllyEconomy("Artur", true,
                1_234_567.7f, -1234.56f, 12345f, 99999f, 12.34f, 999_999f, 1_000_000f, NOW);

        List<String> lines = CoopAllyEconomy.format(rich, NOW);

        assertEquals("supplies 1 234 568 · -1234.6/day", lines.get(1));
        assertEquals("fuel 12345/99999 · 12.3/ly", lines.get(2));
        assertEquals("cargo 999999/1000000 (100%)", lines.get(3));
    }

    @Test
    void cargoPercentageIsRoundedToTheNearestPoint() {
        assertEquals(48, percent(145f, 300f));
        assertEquals(0, percent(0f, 300f));
        assertEquals(100, percent(300f, 300f));
        assertEquals(7, percent(1f, 14f));
        assertEquals(-1, percent(5f, 0f));
    }

    private static int percent(float used, float max) {
        return new CoopAllyEconomy("Artur", true, 0f, 0f, 0f, 0f, 0f, used, max, NOW).cargoPercent();
    }

    // ---- staleness ----------------------------------------------------------------------------

    @Test
    void aFreshSampleIsDrawn() {
        assertFalse(sample(NOW - 4_000L).stale(NOW));
    }

    @Test
    void aSampleOlderThanTheWindowSaysNoData() {
        CoopAllyEconomy old = sample(NOW - CoopAllyEconomy.STALE_AFTER_MILLIS - 1L);

        assertTrue(old.stale(NOW));
        assertEquals(List.of("PARTNER ARTUR", "no data"), CoopAllyEconomy.format(old, NOW));
    }

    @Test
    void theStalenessWindowIsFiveSeconds() {
        assertEquals(5_000L, CoopAllyEconomy.STALE_AFTER_MILLIS);
    }

    @Test
    void russianNoData() {
        CoopUiLang.setRussian(true);

        assertEquals(List.of("НАПАРНИК ARTUR", "нет данных"),
                CoopAllyEconomy.format(sample(NOW - 6_000L), NOW));
    }

    @Test
    void aPendingRecordDrawsTheHeadingAndNoData() {
        assertEquals(List.of("PARTNER ARTUR", "no data"),
                CoopAllyEconomy.format(CoopAllyEconomy.pending("Artur"), NOW));
        assertFalse(CoopAllyEconomy.pending("Artur").hasData());
    }

    @Test
    void aClockThatWentBackwardsCountsAsStale() {
        assertTrue(sample(NOW + 10_000L).stale(NOW),
                "a wall clock that stepped back must not freeze a reading on screen forever");
    }

    // ---- box geometry -------------------------------------------------------------------------

    private static final float SCREEN_WIDTH = 1920f;
    private static final float SCREEN_HEIGHT = 1080f;
    private static final float LINE_HEIGHT = 18f;
    private static final float PAD_X = CoopLinkHud.PANEL_PAD_X;
    private static final float PAD_Y = CoopLinkHud.PANEL_PAD_Y;
    private static final float GAP = CoopLinkHud.PANEL_GAP;

    private static CoopLinkHud.PanelBox box(CoopHudCorner corner, int firstRow, int lineCount) {
        float firstRowY = CoopLinkHud.anchor(corner, SCREEN_WIDTH, SCREEN_HEIGHT, 0f, LINE_HEIGHT).y();
        return CoopLinkHud.panelBox(corner, SCREEN_WIDTH, firstRowY, LINE_HEIGHT, firstRow,
                200f, lineCount, PAD_X, PAD_Y, GAP);
    }

    @Test
    void topRightPanelHangsBelowTheRowsAndFlushesRight() {
        CoopLinkHud.PanelBox box = box(CoopHudCorner.TOP_RIGHT, 1, 4);

        assertEquals(200f + PAD_X * 2f, box.w(), 0.001f);
        assertEquals(4 * LINE_HEIGHT + PAD_Y * 2f, box.h(), 0.001f);
        assertEquals(SCREEN_WIDTH - CoopLinkHud.SIDE_MARGIN - box.w(), box.x(), 0.001f);
        // Row 1's top, minus the gap, minus the box: its bottom edge, i.e. it hangs downward.
        float rowOneTop = SCREEN_HEIGHT - CoopLinkHud.TOP_OFFSET - LINE_HEIGHT;
        assertEquals(rowOneTop - GAP - box.h(), box.y(), 0.001f);
    }

    @Test
    void bottomLeftPanelSitsAboveTheRows() {
        CoopLinkHud.PanelBox box = box(CoopHudCorner.BOTTOM_LEFT, 1, 4);

        assertEquals(CoopLinkHud.SIDE_MARGIN, box.x(), 0.001f);
        float rowOneTop = CoopLinkHud.BOTTOM_OFFSET + LINE_HEIGHT + LINE_HEIGHT;
        assertEquals(rowOneTop + GAP, box.y(), 0.001f,
                "a bottom corner's panel grows away from the screen edge, like the rows do");
    }

    @Test
    void panelNeverOverlapsTheRowAboveIt() {
        for (CoopHudCorner corner : CoopHudCorner.values()) {
            CoopLinkHud.PanelBox box = box(corner, 2, 1);
            boolean top = corner == CoopHudCorner.TOP_LEFT || corner == CoopHudCorner.TOP_RIGHT;
            float rowTwoTop = CoopLinkHud.rowY(corner,
                    CoopLinkHud.anchor(corner, SCREEN_WIDTH, SCREEN_HEIGHT, 0f, LINE_HEIGHT).y(),
                    LINE_HEIGHT, 2);
            if (top) {
                assertTrue(box.y() + box.h() <= rowTwoTop, corner + " box must sit below row 2");
            } else {
                assertTrue(box.y() >= rowTwoTop, corner + " box must sit above row 2");
            }
        }
    }
}

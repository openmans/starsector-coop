package coop.ui;

import coop.net.CoopMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.1 wording, both languages, with no game running: the feed line and the HUD row are the only
 * things a player ever sees of a mark, so the exact characters are the feature.
 *
 * <p>The language is pinned in {@code @BeforeEach} because {@link CoopUiLang} is global: a test that
 * matched both languages instead would depend on whichever test ran first.
 */
class CoopMapMarkTextTest {

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    private static CoopMapMark.View view(String sender, String label, String system,
                                         boolean sameSystem, boolean hyperspace,
                                         float distance, float bearing) {
        return new CoopMapMark.View(sender, label, system, sameSystem, hyperspace, distance,
                bearing, 10_000L);
    }

    // ---- the feed line ---------------------------------------------------------------------

    @Test
    void englishFeedLineNamesTheSpotTheSystemAndTheDistance() {
        String line = CoopMapMarkText.feedLine(view("Arthur", "Derinkuyu", "Al Gebbar", true, false,
                1240f, 90f));

        assertEquals("Arthur marked: Derinkuyu — Al Gebbar, 1 240 su", line);
    }

    @Test
    void russianFeedLineIsTheOneThePlayerAskedFor() {
        CoopUiLang.setRussian(true);

        String line = CoopMapMarkText.feedLine(view("Артур", "Derinkuyu", "Al Gebbar", true, false,
                1240f, 90f));

        assertEquals("Артур отметил: Derinkuyu — Al Gebbar, 1 240 su", line);
    }

    @Test
    void aMarkInAnotherSystemSaysSoInsteadOfInventingADistance() {
        CoopUiLang.setRussian(true);

        String line = CoopMapMarkText.feedLine(view("Артур", "Derinkuyu", "Corvus", false, false,
                1240f, -1f));

        assertEquals("Артур отметил: Derinkuyu — Corvus, другая система", line);
    }

    @Test
    void hyperspaceHasNoDistanceEither() {
        String line = CoopMapMarkText.feedLine(view("Arthur", "Derinkuyu", "hyperspace", true, true,
                1240f, -1f));

        assertEquals("Arthur marked: Derinkuyu — hyperspace", line);
    }

    @Test
    void anUnnamedMarkStillReadsAsAPlace() {
        CoopUiLang.setRussian(true);

        String line = CoopMapMarkText.feedLine(view("Артур", "", "Al Gebbar", true, false, 12f, 90f));

        assertEquals("Артур отметил: отмеченная точка — Al Gebbar, 12 su", line);
    }

    @Test
    void anUnnameableSystemReadsAsUnknownRatherThanBlank() {
        String line = CoopMapMarkText.feedLine(view("Arthur", "X", "", false, false, 0f, -1f));

        assertEquals("Arthur marked: X — unknown system, other system", line);
    }

    @Test
    void ownFeedLineIsFirstPerson() {
        assertEquals("You marked: Derinkuyu — Al Gebbar",
                CoopMapMarkText.ownFeedLine("Derinkuyu", "Al Gebbar"));
        CoopUiLang.setRussian(true);
        assertEquals("Вы отметили: Derinkuyu — Al Gebbar",
                CoopMapMarkText.ownFeedLine("Derinkuyu", "Al Gebbar"));
        assertEquals("Вы отметили: отмеченная точка", CoopMapMarkText.ownFeedLine("", ""));
    }

    // ---- the HUD row -----------------------------------------------------------------------

    @Test
    void hudRowLeadsWithTheCompassArrowAndEndsWithTheDistance() {
        String line = CoopMapMarkText.hudLine(view("Arthur", "Derinkuyu", "Al Gebbar", true, false,
                1240f, 90f), CoopHudState.SEPARATOR_DOT);

        assertEquals("-> Derinkuyu · Arthur · Al Gebbar · 1 240 su", line);
    }

    @Test
    void hudRowFallsBackToThePipeOnAFontThatCannotDrawAMiddleDot() {
        String line = CoopMapMarkText.hudLine(view("Arthur", "Derinkuyu", "Al Gebbar", true, false,
                12f, 0f), CoopHudState.SEPARATOR_PIPE);

        assertEquals("^ Derinkuyu | Arthur | Al Gebbar | 12 su", line);
    }

    @Test
    void hudRowForAnotherSystemKeepsTheNameAndDropsTheArrow() {
        CoopUiLang.setRussian(true);

        String line = CoopMapMarkText.hudLine(view("Артур", "Derinkuyu", "Corvus", false, false,
                1240f, -1f), CoopHudState.SEPARATOR_DOT);

        assertEquals("Derinkuyu · Артур · Corvus · другая система", line);
    }

    @Test
    void aMissingRowFormatsToNothingSoTheHudDrawsNothing() {
        assertEquals("", CoopMapMarkText.hudLine(null, CoopHudState.SEPARATOR_DOT));
        assertEquals("", CoopMapMarkText.feedLine(null));
    }

    // ---- numbers and arrows ----------------------------------------------------------------

    @Test
    void distancesAreGroupedInThreesAndAlwaysInSu() {
        assertEquals("0 su", CoopMapMarkText.distanceSu(0f));
        assertEquals("12 su", CoopMapMarkText.distanceSu(12f));
        assertEquals("1 240 su", CoopMapMarkText.distanceSu(1240f));
        assertEquals("1 234 567 su", CoopMapMarkText.distanceSu(1_234_567f));
        assertEquals("1 240 su", CoopMapMarkText.distanceSu(1239.6f), "rounded, not truncated");
        assertEquals("0 su", CoopMapMarkText.distanceSu(-5f), "a negative distance is not a distance");
    }

    @Test
    void arrowsAreEightPointAsciiBecauseTheFontHasNoArrowGlyphs() {
        assertEquals("^", CoopMapMarkText.arrow(0f));
        assertEquals("^>", CoopMapMarkText.arrow(45f));
        assertEquals("->", CoopMapMarkText.arrow(90f));
        assertEquals("v>", CoopMapMarkText.arrow(135f));
        assertEquals("v", CoopMapMarkText.arrow(180f));
        assertEquals("<v", CoopMapMarkText.arrow(225f));
        assertEquals("<-", CoopMapMarkText.arrow(270f));
        assertEquals("<^", CoopMapMarkText.arrow(315f));
        assertEquals("->", CoopMapMarkText.arrow(450f), "wraps past a full turn");
        assertEquals("", CoopMapMarkText.arrow(-1f), "no bearing, no arrow");
    }

    // ---- geometry and lifetime -------------------------------------------------------------

    @Test
    void aMarkInTheSameSystemGetsDistanceAndBearingFromTheLocalFleet() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(CoopMessages.mapMark(
                "s", 1L, 0L, "system_geb", 50f, 0f, "Spot", 1L, "Arthur"));
        CoopMapMark.Owner own = new CoopMapMark.Owner("system_geb", "Al Gebbar", false, 0f, 0f);

        CoopMapMark.View view = CoopMapMark.view(mark, own, "Al Gebbar", 5_000L);

        assertTrue(view.sameSystem());
        assertTrue(view.hasBearing());
        assertEquals(50f, view.distanceSu(), 0.01f);
        assertEquals(90f, view.bearingDegrees(), 0.01f, "due east is 90 degrees clockwise from north");
        assertEquals(5_000L, view.receivedAtMillis());
        assertEquals("Al Gebbar", view.systemName());
    }

    @Test
    void aMarkInAnotherSystemHasNoBearingAndKeepsTheResolvedName() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(CoopMessages.mapMark(
                "s", 1L, 0L, "system_corvus", 30f, 40f, "Spot", 1L, "Arthur"));
        CoopMapMark.Owner own = new CoopMapMark.Owner("system_geb", "Al Gebbar", false, 0f, 0f);

        CoopMapMark.View view = CoopMapMark.view(mark, own, "Corvus", 5_000L);

        assertFalse(view.sameSystem());
        assertFalse(view.hasBearing());
        assertEquals("Corvus", view.systemName());
        assertEquals(-1f, view.bearingDegrees(), 0.001f);
    }

    @Test
    void aSharedHyperspaceLocationHasNoDistance() {
        CoopMessages.MapMark mark = CoopMessages.parseMapMark(CoopMessages.mapMark(
                "s", 1L, 0L, "hyperspace", 30f, 40f, "Spot", 1L, "Arthur"));
        CoopMapMark.Owner own = new CoopMapMark.Owner("hyperspace", "hyperspace", true, 0f, 0f);

        CoopMapMark.View view = CoopMapMark.view(mark, own, "hyperspace", 5_000L);

        assertTrue(view.sameSystem());
        assertTrue(view.hyperspace());
        assertFalse(view.hasBearing());
    }

    @Test
    void aMarkLivesFiveMinutesAndThenStopsBeingDrawn() {
        assertEquals(5L * 60_000L, CoopMapMark.TTL_MILLIS);
        assertTrue(CoopMapMark.isFresh(1_000L, 1_000L + CoopMapMark.TTL_MILLIS - 1L));
        assertFalse(CoopMapMark.isFresh(1_000L, 1_000L + CoopMapMark.TTL_MILLIS));
        assertFalse(CoopMapMark.isFresh(0L, 5L), "never received is never fresh");
    }

    @Test
    void noOwnerNoView() {
        assertNull(CoopMapMark.view(null, new CoopMapMark.Owner("a", "A", false, 0f, 0f), "A", 1L));
        assertNull(CoopMapMark.view(CoopMessages.parseMapMark(CoopMessages.mapMark(
                "s", 1L, 0L, "a", 0f, 0f, "x", 1L, "S")), null, "A", 1L));
    }
}

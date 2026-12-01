package coop.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The PING button's click test: the one place that maps the engine's pointer readings into the UI
 * space the HUD draws in. Pure arithmetic on purpose — the bug this covers was a coordinate-scale
 * bug, and a coordinate-scale bug is exactly the kind of thing a GL-bound test cannot pin down.
 */
class CoopUiScaleTest {

    /** A 1920 x 1080 UI screen at the given multiplier; the pixels are {@code 1920 * scale} wide. */
    private static CoopUiScale.Surface surface(float scale) {
        return CoopUiScale.Surface.of(1920f, 1080f, scale);
    }

    /** The button's box on that screen: bottom-right corner, 8 px in, 220 px up. */
    private static CoopLinkHud.PillRect button() {
        return CoopPingButton.rectFor(1920f, 64f, 15f);
    }

    // ---- the engine's own units: identity, at every scale ------------------------------------

    /**
     * The regression: {@code getMouseX()} / {@code InputEventAPI.getX()} are already divided by
     * {@code screenScaleMult} inside the engine, so a UI-space reading must be taken at face value. A
     * second division at scale 2 used to look at half the coordinates and miss the button entirely.
     */
    @Test
    void aUiReadingIsTakenAtFaceValueAtAnyScale() {
        CoopLinkHud.PillRect rect = button();
        float insideX = rect.x() + rect.w() / 2f;
        float insideY = rect.y() + rect.h() / 2f;

        for (float scale : new float[]{1f, 1.25f, 1.5f, 2f, 3f}) {
            CoopUiScale.Surface surface = surface(scale);

            assertTrue(CoopUiScale.isHit(rect, surface, insideX, insideY, insideX, insideY),
                    "a cursor on the button must hit it at scale " + scale);
            assertFalse(CoopUiScale.isHit(rect, surface,
                            rect.x() - 40f, rect.y(), rect.x() - 40f, rect.y()),
                    "a cursor left of the button must miss it at scale " + scale);
        }
    }

    /** Both sides of the scale question: a reading outside the UI screen is a pixel reading. */
    @Test
    void aPixelReadingIsMappedDownToTheUiScale() {
        CoopLinkHud.PillRect rect = button();
        CoopUiScale.Surface surface = surface(2f);
        // The same physical point on a 3840 x 2160 screen, reported in window pixels.
        float rawX = (rect.x() + rect.w() / 2f) * 2f;
        float rawY = (rect.y() + rect.h() / 2f) * 2f;

        assertTrue(CoopUiScale.isHit(rect, surface, rawX, rawY, rawX, rawY),
                "a pixel reading of the button's centre must still hit it");
        assertFalse(CoopUiScale.isHit(rect, surface,
                        (rect.x() - 10f) * 2f, (rect.y() - 10f) * 2f,
                        (rect.x() - 10f) * 2f, (rect.y() - 10f) * 2f),
                "a pixel reading ten UI pixels short of the button must miss it");
    }

    // ---- the two sources ----------------------------------------------------------------------

    @Test
    void eitherThePointerOrTheClickIsEnoughOnItsOwn() {
        CoopLinkHud.PillRect rect = button();
        float cx = rect.x() + rect.w() / 2f;
        float cy = rect.y() + rect.h() / 2f;

        assertTrue(CoopUiScale.isHit(rect, surface(2f), cx, cy, Float.NaN, Float.NaN),
                "the settings' mouse alone must be enough");
        assertTrue(CoopUiScale.isHit(rect, surface(2f), Float.NaN, Float.NaN, cx, cy),
                "the click's own position alone must be enough");
        assertFalse(CoopUiScale.isHit(rect, surface(2f), Float.NaN, Float.NaN, 10f, 10f));
    }

    /** The click that counts is the click that was made, not where the mouse happened to be. */
    @Test
    void theClickWinsWhenTheTwoDisagree() {
        CoopLinkHud.PillRect rect = button();
        float cx = rect.x() + rect.w() / 2f;
        float cy = rect.y() + rect.h() / 2f;

        assertTrue(CoopUiScale.isHit(rect, surface(1f), 100f, 100f, cx, cy),
                "a stale mouse reading must not veto the click that landed on the button");
    }

    // ---- edges and bad input ------------------------------------------------------------------

    @Test
    void aPointJustOutsideTheRectIsNotAHit() {
        CoopLinkHud.PillRect rect = button();
        CoopUiScale.Surface surface = surface(2f);

        assertFalse(CoopUiScale.isHit(rect, surface,
                rect.x() - 1f, rect.y() + 1f, rect.x() - 1f, rect.y() + 1f));
        assertFalse(CoopUiScale.isHit(rect, surface,
                rect.x() + 1f, rect.y() + rect.h() + 1f, rect.x() + 1f, rect.y() + rect.h() + 1f));
    }

    @Test
    void aNullRectIsNeverAHitAndAMissingSurfaceFallsBackToUiUnits() {
        assertFalse(CoopUiScale.isHit(null, null, 1900f, 230f, 1900f, 230f));
        assertTrue(CoopUiScale.isHit(button(), null, 1900f, 230f, 1900f, 230f),
                "with no settings object the reading is taken at face value, which is the UI case");
    }

    @Test
    void aBrokenScaleMultiplierIsTreatedAsOne() {
        for (float bad : new float[]{0f, -2f, Float.NaN, Float.POSITIVE_INFINITY}) {
            CoopUiScale.Surface surface = CoopUiScale.Surface.of(1920f, 1080f, bad);

            assertEquals(1f, surface.scale(), 0.0001f, "scale " + bad + " must be sanitised");
        }
        assertTrue(CoopUiScale.isHit(button(), CoopUiScale.Surface.of(1920f, 1080f, 0f),
                1900f, 230f, 1900f, 230f));
    }

    @Test
    void aNegativeScreenSizeCollapsesToZeroRatherThanThrowing() {
        CoopUiScale.Surface surface = CoopUiScale.Surface.of(-100f, -100f, 2f);

        assertEquals(0f, surface.width(), 0.0001f);
        assertEquals(0f, surface.height(), 0.0001f);
        assertTrue(surface.looksRaw(10f, 10f), "nothing can be a UI coordinate on a 0 x 0 screen");
    }

    @Test
    void looksRawOnlyPastTheUiScreen() {
        CoopUiScale.Surface surface = surface(2f);

        assertFalse(surface.looksRaw(0f, 0f));
        assertFalse(surface.looksRaw(1920f, 1080f));
        assertTrue(surface.looksRaw(1921.5f, 500f));
        assertTrue(surface.looksRaw(500f, 1081.5f));
    }

    @Test
    void toUiIsTheIdentityInsideTheScreenAndADivisionOutsideIt() {
        CoopUiScale.Surface surface = surface(2f);

        float[] inside = CoopUiScale.toUi(surface, 1000f, 500f);
        assertEquals(1000f, inside[0], 0.0001f);
        assertEquals(500f, inside[1], 0.0001f);

        float[] raw = CoopUiScale.toUi(surface, 3840f, 2160f);
        assertEquals(1920f, raw[0], 0.0001f);
        assertEquals(1080f, raw[1], 0.0001f);
    }

    @Test
    void containsIsTheSameQuestionWithoutTheSecondSource() {
        CoopLinkHud.PillRect rect = button();

        assertTrue(CoopUiScale.contains(rect, surface(2f), 1900f, 230f));
        assertFalse(CoopUiScale.contains(rect, surface(2f), 100f, 230f));
        assertFalse(CoopUiScale.contains(null, surface(2f), 1900f, 230f));
    }
}

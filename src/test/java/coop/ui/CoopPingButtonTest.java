package coop.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.4: the PING button's box. Pure geometry — the draw itself needs GL, but the margins the player
 * asked for (8 px from the right edge, and 200 px higher than the original 20 px) and the
 * containment the click path depends on do not.
 */
class CoopPingButtonTest {

    private static final float SCREEN_WIDTH = 1920f;
    private static final float SCREEN_HEIGHT = 1080f;
    private static final float TEXT_WIDTH = 64f;
    private static final float LINE_HEIGHT = 15f;

    @Test
    void theButtonSitsTwoHundredPixelsHigherThanItUsedTo() {
        CoopLinkHud.PillRect rect = CoopPingButton.rectFor(SCREEN_WIDTH, TEXT_WIDTH, LINE_HEIGHT);

        assertEquals(20f + CoopPingButton.RAISED_BY, CoopPingButton.BOTTOM_MARGIN, 0.001f,
                "the old margin was 20 and the player asked for +200");
        assertEquals(220f, CoopPingButton.BOTTOM_MARGIN, 0.001f);
        assertEquals(CoopPingButton.BOTTOM_MARGIN, rect.y(), 0.001f,
                "bottom edge is 220 px up from the screen's bottom edge");
    }

    @Test
    void theButtonClearsTheVanillaCampaignBarAndTheHudRows() {
        // The bar is a little under 40 px; the HUD's own bottom-corner rows start at y = 60 from the
        // bottom edge. A button at 20 used to share the bar's strip of screen, which is exactly the
        // strip vanilla treats as its own.
        CoopLinkHud.PillRect rect = CoopPingButton.rectFor(SCREEN_WIDTH, 60f, 24f);

        assertTrue(rect.y() > 40f, "the vanilla campaign bar is a little under 40 px tall: " + rect);
        assertTrue(rect.y() > CoopLinkHud.BOTTOM_OFFSET,
                "the button now sits above the HUD rows instead of in their strip: " + rect);
        assertTrue(rect.y() + rect.h() <= SCREEN_HEIGHT, "and still on screen: " + rect);
    }

    @Test
    void theButtonSitsInTheBottomRightCornerAtTheAgreedMargins() {
        CoopLinkHud.PillRect rect = CoopPingButton.rectFor(SCREEN_WIDTH, TEXT_WIDTH, LINE_HEIGHT);

        assertEquals(SCREEN_WIDTH - CoopPingButton.RIGHT_MARGIN, rect.x() + rect.w(), 0.001f,
                "right edge is 8 px from the screen's right edge");
        assertEquals(TEXT_WIDTH + CoopPingButton.PAD_X * 2f, rect.w(), 0.001f);
        assertEquals(LINE_HEIGHT + CoopPingButton.PAD_Y * 2f, rect.h(), 0.001f);
    }

    @Test
    void theButtonStaysOnScreenAndClearOfTheBottomEdge() {
        for (float width : new float[]{1280f, 1920f, 2560f, 3440f}) {
            CoopLinkHud.PillRect rect = CoopPingButton.rectFor(width, TEXT_WIDTH, LINE_HEIGHT);

            assertTrue(rect.x() >= 0f, "the button must not run off the left of a " + width + " px screen");
            assertTrue(rect.y() > 0f, "the button must sit above the bottom edge");
            assertTrue(rect.x() + rect.w() <= width, "the button must stay inside the screen");
        }
    }

    @Test
    void containmentIsInclusiveAndRejectsTheCornersOutside() {
        CoopLinkHud.PillRect rect = CoopPingButton.rectFor(SCREEN_WIDTH, TEXT_WIDTH, LINE_HEIGHT);

        assertTrue(rect.contains(rect.x(), rect.y()));
        assertTrue(rect.contains(rect.x() + rect.w(), rect.y() + rect.h()));
        assertFalse(rect.contains(rect.x() - 1f, rect.y()));
        assertFalse(rect.contains(rect.x(), rect.y() + rect.h() + 1f));
    }

    @Test
    void theActiveRectIsOnlySetByDrawingOrByTest() {
        CoopPingButton.setActiveRectForTest(new CoopLinkHud.PillRect(10f, 20f, 30f, 40f));
        assertTrue(CoopPingButton.isPointInButton(20f, 30f));
        assertTrue(CoopPingButton.isEventInButton(20f, 30f),
                "with no game the event test falls back to UI-space containment");

        CoopPingButton.clear();

        assertFalse(CoopPingButton.isPointInButton(20f, 30f), "a hidden button is not clickable");
        assertFalse(CoopPingButton.isEventInButton(20f, 30f));
    }

    @Test
    void theLabelIsThePlayersLanguage() {
        boolean wasRussian = CoopUiLang.isRussian();
        try {
            CoopUiLang.setRussian(true);
            assertEquals("ПИНГ", CoopPingButton.label());
            CoopUiLang.setRussian(false);
            assertEquals("PING", CoopPingButton.label());
        } finally {
            CoopUiLang.setRussian(wasRussian);
        }
    }

    @Test
    void theHintLineIsTheTwoSentenceTheModeAdvertises() {
        boolean wasRussian = CoopUiLang.isRussian();
        try {
            CoopUiLang.setRussian(true);
            assertEquals("ПИНГ: ЛКМ — метка, ПКМ — выход", CoopPingMode.hintLine());
            CoopUiLang.setRussian(false);
            assertEquals("PING: LMB marks, RMB exits", CoopPingMode.hintLine());
        } finally {
            CoopUiLang.setRussian(wasRussian);
        }
    }
}

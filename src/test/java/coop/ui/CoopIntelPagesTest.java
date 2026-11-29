package coop.ui;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The coop intel pages must not hold the shared pause: they are views the mod tells players to open
 * mid-play, and a page that keeps the partner frozen reads as a pause that never lifts.
 */
class CoopIntelPagesTest {

    @AfterEach
    void reset() {
        CoopIntelPages.clearForTests();
    }

    @Test
    void noPageHasEverBeenDrawnSoNothingIsExempt() {
        assertFalse(CoopIntelPages.visibleNow(1_000L));
    }

    @Test
    void aPageThatIsStillBeingDrawnExemptsThePause() {
        CoopIntelPages.markVisible(1_000L);
        assertTrue(CoopIntelPages.visibleNow(1_000L));
        assertTrue(CoopIntelPages.visibleNow(1_700L));
    }

    @Test
    void aPageThatStoppedBeingDrawnStopsExemptingAfterTheTtl() {
        CoopIntelPages.markVisible(1_000L);
        assertFalse(CoopIntelPages.visibleNow(1_751L));
    }

    @Test
    void theMarkerIsRefreshedByEveryDrawnFrame() {
        CoopIntelPages.markVisible(1_000L);
        CoopIntelPages.markVisible(1_600L);
        assertTrue(CoopIntelPages.visibleNow(2_300L));
    }

    @Test
    void clearingTheMarkerDropsTheExemption() {
        CoopIntelPages.markVisible(1_000L);
        CoopIntelPages.clearForTests();
        assertFalse(CoopIntelPages.visibleNow(1_000L));
    }
}

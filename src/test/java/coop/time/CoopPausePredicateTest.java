package coop.time;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13's truth table, asserted without an engine: every combination of screen facts and policy values
 * produces "no pause", and the one explicit lever that still pauses is the bridge's press.
 */
class CoopPausePredicateTest {

    @Test
    void noScreenEverPausesWhateverIsOpenAndWhateverThePolicySays() {
        for (int mask = 0; mask < 8; mask++) {
            boolean dialog = (mask & 1) != 0;
            boolean coreTab = (mask & 2) != 0;
            boolean policy = (mask & 4) != 0;

            assertFalse(CoopPausePredicate.screenPauses(dialog, coreTab, policy),
                    "dialog=" + dialog + " coreTab=" + coreTab + " policy=" + policy);
        }
    }

    @Test
    void aTradeDialogAndTheMenuInParticularPauseNothing() {
        // The two terms that used to be hardwired (market correctness and "he left the game"): both
        // are local views now, and the trade correctness they bought is MARKET_TXN's problem.
        assertFalse(CoopPausePredicate.screenPauses(true, false, true));
        assertFalse(CoopPausePredicate.screenPauses(true, false, false));
        assertFalse(CoopPausePredicate.screenPauses(false, true, true));
        assertFalse(CoopPausePredicate.screenPauses(false, true, false));
    }

    @Test
    void theBridgePressIsTheOnlyClientSidePauseLeft() {
        assertTrue(CoopPausePredicate.manualPauses(true));
        assertFalse(CoopPausePredicate.manualPauses(false));
    }
}

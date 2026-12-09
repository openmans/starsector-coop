package coop.interest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The thresholds themselves: 3000 to enter (strictly), 3600 to leave (strictly beyond), and the band
 * in between that belongs to neither decision.
 */
class CoopInterestRulesTest {

    @Test
    void theConstantsAreTheDecidedOnes() {
        assertEquals(3000f, CoopInterestRules.ENTER_SU, 0f);
        assertEquals(3600f, CoopInterestRules.LEAVE_SU, 0f);
        assertEquals(3000L, CoopInterestRules.MIN_DWELL_MS);
    }

    @Test
    void enteringIsStrictlyUnder3000() {
        assertTrue(CoopInterestRules.withinEnter(0f));
        assertTrue(CoopInterestRules.withinEnter(2999f));
        assertTrue(CoopInterestRules.withinEnter(2999.99f));
        assertFalse(CoopInterestRules.withinEnter(3000f), "exactly 3000 is not under 3000");
        assertFalse(CoopInterestRules.withinEnter(3000.01f));
        assertFalse(CoopInterestRules.withinEnter(3100f));
        assertFalse(CoopInterestRules.withinEnter(3700f));
    }

    @Test
    void leavingStartsStrictlyBeyond3600() {
        assertTrue(CoopInterestRules.withinLeave(0f));
        assertTrue(CoopInterestRules.withinLeave(3000f));
        assertTrue(CoopInterestRules.withinLeave(3100f));
        assertTrue(CoopInterestRules.withinLeave(3600f), "exactly 3600 is still inside the split radius");
        assertFalse(CoopInterestRules.withinLeave(3600.01f));
        assertFalse(CoopInterestRules.withinLeave(3700f));
    }

    @Test
    void theBandBetweenEnterAndLeaveIsHysteresis() {
        float band = 3100f;

        assertFalse(CoopInterestRules.withinEnter(band), "3100 must not link a fresh pair");
        assertTrue(CoopInterestRules.withinLeave(band), "3100 must not split a linked pair");
    }

    @Test
    void sameCellIgnoresDistanceAndNullsAreNeverACell() {
        CoopCell jangala = CoopCell.system("jangala");

        assertTrue(CoopInterestRules.sameCell(jangala, jangala));
        assertTrue(CoopInterestRules.sameCell(CoopCell.hyper(), CoopCell.hyper()));
        assertTrue(CoopInterestRules.sameCell(CoopCell.system("corvus"), CoopCell.system("corvus")));
        assertFalse(CoopInterestRules.sameCell(jangala, CoopCell.system("corvus")));
        assertFalse(CoopInterestRules.sameCell(jangala, CoopCell.hyper()));
        assertFalse(CoopInterestRules.sameCell(jangala, null));
        assertFalse(CoopInterestRules.sameCell(null, jangala));
        assertFalse(CoopInterestRules.sameCell(null, null));
    }
}

package coop.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live test 0.6.9: with the host in hyperspace the guest opened a market, and the client closed the
 * window a second and a half later with "окно было без действий". The panel was empty because the
 * market gate holds the trade options until the host's snapshot lands - a five second budget. The
 * guard must never fire inside that wait.
 */
class CoopEmptyDialogPolicyTest {

    @Test
    void aDialogThatHasOptionsIsNeverReported() {
        assertFalse(CoopEmptyDialogPolicy.shouldReport(true, false, 60_000L));
    }

    @Test
    void anOutstandingMarketSnapshotIsAWaitNotAProblem() {
        assertFalse(CoopEmptyDialogPolicy.shouldReport(false, true, 60_000L),
                "the gate's own budget is 5 s; closing inside it loses the market");
    }

    @Test
    void aGenuinelyEmptyDialogIsReportedAfterTheGrace() {
        assertTrue(CoopEmptyDialogPolicy.shouldReport(false, false, CoopEmptyDialogPolicy.GRACE_MILLIS));
        assertTrue(CoopEmptyDialogPolicy.shouldReport(false, false, 60_000L));
    }

    @Test
    void thePolicyOnlyReportsNeverCloses() {
        // No "shouldClose" exists on CoopEmptyDialogPolicy any more: a dialog the player opened is
        // the player's to close (live 0.7.0-exp.5, second player's trade window).
        boolean hasClose = false;
        for (java.lang.reflect.Method m : CoopEmptyDialogPolicy.class.getDeclaredMethods()) {
            if (m.getName().equals("shouldClose")) {
                hasClose = true;
            }
        }
        assertFalse(hasClose, "the pump must not be able to dismiss a dialog without options");
    }

    @Test
    void theGraceOutlastsTheMarketGate() {
        assertTrue(CoopEmptyDialogPolicy.GRACE_MILLIS > 5_000L,
                "a shorter grace turns the gate's own wait into a closed window");
    }

    @Test
    void justUnderTheGraceNothingIsReported() {
        assertFalse(CoopEmptyDialogPolicy.shouldReport(false, false,
                CoopEmptyDialogPolicy.GRACE_MILLIS - 1));
    }
}

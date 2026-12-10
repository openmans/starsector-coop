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
    void aDialogThatHasOptionsIsNeverClosed() {
        assertFalse(CoopEmptyDialogPolicy.shouldClose(true, false, 60_000L));
    }

    @Test
    void anOutstandingMarketSnapshotIsAWaitNotASoftlock() {
        assertFalse(CoopEmptyDialogPolicy.shouldClose(false, true, 60_000L),
                "the gate's own budget is 5 s; closing inside it loses the market");
    }

    @Test
    void aGenuinelyEmptyDialogIsClosedAfterTheGrace() {
        assertTrue(CoopEmptyDialogPolicy.shouldClose(false, false, CoopEmptyDialogPolicy.GRACE_MILLIS));
        assertTrue(CoopEmptyDialogPolicy.shouldClose(false, false, 60_000L));
    }

    @Test
    void theGraceOutlastsTheMarketGate() {
        assertTrue(CoopEmptyDialogPolicy.GRACE_MILLIS > 5_000L,
                "a shorter grace turns the gate's own wait into a closed window");
    }

    @Test
    void justUnderTheGraceNothingHappens() {
        assertFalse(CoopEmptyDialogPolicy.shouldClose(false, false,
                CoopEmptyDialogPolicy.GRACE_MILLIS - 1));
    }
}

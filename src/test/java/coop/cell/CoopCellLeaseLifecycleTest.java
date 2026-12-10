package coop.cell;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3: one answer to "who owns this cell". The pieces existed since the model pass but nothing in the
 * engine used them; this is the rule the pump now follows, so it is tested as a rule.
 */
class CoopCellLeaseLifecycleTest {

    private static final long T0 = 1_000_000L;

    @Test
    void afreeCellIsAdopted() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        assertEquals(CoopCellLeaseLifecycle.Enter.ADOPTED,
                lifecycle.enter("core:jangala", "host", CoopWriterRank.HOST, T0));
        assertEquals("host", lifecycle.ownerOf("core:jangala", T0));
        assertTrue(lifecycle.mayWrite("core:jangala", "host", T0));
        assertEquals(1, lifecycle.events().size(), "one line per transition, not per tick");
    }

    @Test
    void theOwnersNextTickIsARenewalNotANewAdopt() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        lifecycle.enter("core:jangala", "host", CoopWriterRank.HOST, T0);
        assertEquals(CoopCellLeaseLifecycle.Enter.RENEWED,
                lifecycle.enter("core:jangala", "host", CoopWriterRank.HOST, T0 + 5_000L));
        assertEquals(1, lifecycle.events().size(), "a renewal is not a transition worth logging");
    }

    @Test
    void aSecondPlayerNeverEvictsTheHolder() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        lifecycle.enter("core:jangala", "host", CoopWriterRank.HOST, T0);
        assertEquals(CoopCellLeaseLifecycle.Enter.HELD_BY_OTHER,
                lifecycle.enter("core:jangala", "guest", CoopWriterRank.GUEST, T0 + 1_000L));
        assertEquals("host", lifecycle.ownerOf("core:jangala", T0 + 1_000L));
        assertFalse(lifecycle.mayWrite("core:jangala", "guest", T0 + 1_000L),
                "the newcomer adopts their state instead of writing");
    }

    @Test
    void leavingHandsTheCellOver() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        lifecycle.enter("core:jangala", "host", CoopWriterRank.HOST, T0);
        assertTrue(lifecycle.leave("core:jangala", "host", T0 + 1_000L));
        assertEquals("", lifecycle.ownerOf("core:jangala", T0));
        assertEquals(CoopCellLeaseLifecycle.Enter.ADOPTED,
                lifecycle.enter("core:jangala", "guest", CoopWriterRank.GUEST, T0 + 1_000L));
    }

    @Test
    void aSilentOwnerLosesTheCell() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        lifecycle.enter("core:jangala", "host", CoopWriterRank.HOST, T0);
        long afterTtl = T0 + CellLeaseRegistry.DEFAULT_TTL_MILLIS + 1L;

        assertEquals(1, lifecycle.sweep(afterTtl).size());
        assertEquals("", lifecycle.ownerOf("core:jangala", afterTtl),
                "a lease nobody renews is not ownership, it is a stale claim");
        assertEquals(CoopCellLeaseLifecycle.Enter.ADOPTED,
                lifecycle.enter("core:jangala", "guest", CoopWriterRank.GUEST, afterTtl));
    }

    @Test
    void blankInputsAreRefusedRatherThanGuessed() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        assertEquals(CoopCellLeaseLifecycle.Enter.HELD_BY_OTHER,
                lifecycle.enter("", "host", CoopWriterRank.HOST, T0));
        assertEquals(CoopCellLeaseLifecycle.Enter.HELD_BY_OTHER,
                lifecycle.enter("core:jangala", "  ", CoopWriterRank.HOST, T0));
        assertFalse(lifecycle.leave("core:jangala", "", T0));
        assertEquals("", lifecycle.ownerOf("", T0));
    }

    @Test
    void theEventLogIsBounded() {
        CoopCellLeaseLifecycle lifecycle = new CoopCellLeaseLifecycle();
        for (int i = 0; i < 200; i++) {
            lifecycle.enter("cell-" + i, "host", CoopWriterRank.HOST, T0 + i);
        }
        assertTrue(lifecycle.events().size() <= 64, "a long session must not grow this without bound");
    }
}

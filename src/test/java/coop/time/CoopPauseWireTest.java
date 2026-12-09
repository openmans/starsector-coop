package coop.time;

import coop.ui.CoopHudState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13, second live run: the host pressed pause in hyperspace and the guest, sitting in a system, froze
 * with him. The snapshot carries one boolean, so the cluster — which cluster the press belongs to —
 * rides the holder token instead; these are the rules the guest applies it by.
 */
class CoopPauseWireTest {

    @Test
    void aTokenRoundTripsThroughTheSeparator() {
        String stamped = CoopPauseWire.encode(CoopHudState.HOLDER_HOST, "place:corvus");
        assertEquals(CoopHudState.HOLDER_HOST + "#place:corvus", stamped);
        assertEquals(CoopHudState.HOLDER_HOST, CoopPauseWire.token(stamped));
        assertEquals("place:corvus", CoopPauseWire.cluster(stamped));
    }

    @Test
    void anUnscopedTokenIsUnchanged() {
        assertEquals("host", CoopPauseWire.encode("host", null));
        assertEquals("host", CoopPauseWire.encode("host", "  "));
        assertEquals("", CoopPauseWire.encode("", "place:corvus"));
        assertEquals("host", CoopPauseWire.token("host"));
        assertEquals("", CoopPauseWire.cluster("host"));
    }

    @Test
    void aStampedPauseHoldsOnlyInItsOwnCluster() {
        String stamped = CoopPauseWire.encode(CoopHudState.HOLDER_HOST, "place:corvus");
        assertTrue(CoopPauseWire.appliesHere(stamped, "place:corvus"));
        assertFalse(CoopPauseWire.appliesHere(stamped, "coop:a,b"));
        assertFalse(CoopPauseWire.appliesHere(stamped, "place:jangala"));
    }

    @Test
    void anUnstampedPauseHoldsEverywhere() {
        // Pre-R13 peers and every holder that is not the host's own press.
        assertTrue(CoopPauseWire.appliesHere("host", "place:corvus"));
        assertTrue(CoopPauseWire.appliesHere("guest", "coop:a,b"));
        assertTrue(CoopPauseWire.appliesHere(null, "place:corvus"));
    }

    @Test
    void anUnknownLocalClusterFallsBackToApplying() {
        // Refusing to pause on a key we could not compute is worse than one extra frozen frame.
        assertTrue(CoopPauseWire.appliesHere("host#place:corvus", null));
        assertTrue(CoopPauseWire.appliesHere("host#place:corvus", "  "));
    }
}

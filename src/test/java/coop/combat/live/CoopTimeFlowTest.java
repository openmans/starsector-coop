package coop.combat.live;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The time-flow decision table: what may travel on the wire, what the receiver writes, and why the
 * product can never be the authority's value twice.
 */
class CoopTimeFlowTest {

    private static final float EPS = 1e-4f;

    // ---- sanitise ---------------------------------------------------------------------------------

    @Test
    void nonFiniteAndNonPositiveValuesMeanNoModifier() {
        assertEquals(1f, CoopTimeFlow.sanitise(Float.NaN), EPS);
        assertEquals(1f, CoopTimeFlow.sanitise(Float.POSITIVE_INFINITY), EPS);
        assertEquals(1f, CoopTimeFlow.sanitise(Float.NEGATIVE_INFINITY), EPS);
        assertEquals(1f, CoopTimeFlow.sanitise(0f), EPS);
        assertEquals(1f, CoopTimeFlow.sanitise(-0.5f), EPS);
    }

    @Test
    void ordinaryValuesPassThroughAndExtremesAreClamped() {
        assertEquals(0.25f, CoopTimeFlow.sanitise(0.25f), EPS);
        assertEquals(1f, CoopTimeFlow.sanitise(1f), EPS);
        assertEquals(3f, CoopTimeFlow.sanitise(3f), EPS);
        assertEquals(CoopTimeFlow.MIN_MULT, CoopTimeFlow.sanitise(0.0001f), EPS);
        assertEquals(CoopTimeFlow.MAX_MULT, CoopTimeFlow.sanitise(1000f), EPS);
    }

    // ---- what is worth a wire entry ---------------------------------------------------------------

    @Test
    void onlyHullsWhoseClockDiffersAreSent() {
        assertFalse(CoopTimeFlow.worthSending(1f));
        assertFalse(CoopTimeFlow.worthSending(1.005f), "under the epsilon: the puppet's own copy agrees");
        assertFalse(CoopTimeFlow.worthSending(0.995f));
        assertTrue(CoopTimeFlow.worthSending(0.9f), "a PhaseField-like hullmod is worth a wire entry");
        assertTrue(CoopTimeFlow.worthSending(0.33f), "a phased phase cloak is worth a wire entry");
        assertTrue(CoopTimeFlow.worthSending(2f));
        assertFalse(CoopTimeFlow.worthSending(Float.NaN), "a broken stat is not a value to send");
    }

    // ---- the wire's own quantisation ---------------------------------------------------------------

    @Test
    void aPerShipMultiplierSurvivesTheWireAtThreeDecimals() {
        for (float value : new float[]{0.05f, 0.1f, 0.25f, 0.333f, 0.5f, 1f, 1.25f, 2f, 20f}) {
            short packed = CoopTimeFlow.encodeMult(value);
            assertEquals(value, CoopTimeFlow.decodeMult(packed), 0.002f,
                    "1/1000 resolution for " + value);
        }
    }

    @Test
    void thePackedFormNeverDecodesToAZeroOrNegativeMultiplier() {
        assertEquals(1f, CoopTimeFlow.decodeMult((short) 0), EPS);
        assertEquals(1f, CoopTimeFlow.decodeMult((short) -50), EPS);
        assertEquals(CoopTimeFlow.MAX_MULT, CoopTimeFlow.decodeMult(Short.MAX_VALUE), 0.02f);
    }

    // ---- the ratio the receiver writes -------------------------------------------------------------

    @Test
    void theRatioMakesTheLocalStatEqualToTheAuthoritysValue() {
        // The case the feature exists for: the authority's phased hull runs at 0.33 and the puppet's
        // own copy also computed 0.33 - nothing to do.
        assertEquals(1f, CoopTimeFlow.ratioFor(0.33f, 0.33f), EPS);
        // The authority's hullmod says 0.5, the puppet's copy (different flux) computed 1.0.
        float ratio = CoopTimeFlow.ratioFor(0.5f, 1f);
        assertEquals(0.5f, ratio, EPS);
        assertEquals(0.5f, 1f * ratio, EPS, "local * ratio == authority");
        // And the other way round: the puppet over-slowed itself, so the ratio speeds it back up.
        assertEquals(2f, CoopTimeFlow.ratioFor(1f, 0.5f), EPS);
        // Composition: 0.25 authority, 0.6 local (two hullmods on the puppet only).
        ratio = CoopTimeFlow.ratioFor(0.25f, 0.6f);
        assertEquals(0.25f, 0.6f * ratio, EPS);
    }

    @Test
    void aRatioIsNeverAppliedTwice() {
        // The double-count guard, stated as arithmetic: the caller removes its key, reads `local`,
        // and writes `ratio`. Repeating the whole operation with the ratio now in the stat must land on
        // the authority's value again, because `local` was measured after the removal.
        float authority = 0.4f;
        float hullModOnly = 0.8f;              // what the puppet's own hullmod gives
        float ratio = CoopTimeFlow.ratioFor(authority, hullModOnly);
        float afterFirstApply = hullModOnly * ratio;
        assertEquals(authority, afterFirstApply, EPS);
        // Second frame: remove the key (back to hullModOnly), measure, re-apply the same ratio.
        float afterSecondApply = hullModOnly * CoopTimeFlow.ratioFor(authority, hullModOnly);
        assertEquals(authority, afterSecondApply, EPS, "level-triggered, so it converges, never stacks");
    }

    @Test
    void anUnusableLocalValueGetsNoRatio() {
        assertTrue(Float.isNaN(CoopTimeFlow.ratioFor(0.5f, 0f)), "a zero local value cannot be fixed");
        assertTrue(Float.isNaN(CoopTimeFlow.ratioFor(0.5f, -1f)));
        assertTrue(Float.isNaN(CoopTimeFlow.ratioFor(0.5f, Float.NaN)));
    }

    @Test
    void anAbsurdRatioIsRejectedInsteadOfWritten() {
        // 20x authority against a hull that claims 0.05 is a factor of 400 - that is a corrupt frame,
        // not a slow-motion effect.
        assertTrue(Float.isNaN(CoopTimeFlow.ratioFor(20f, 0.05f)));
        // The band itself is what is tested here, not one specific number.
        assertEquals(400f, CoopTimeFlow.ratioFor(20f, 0.05f, 1f, 1000f), 0.1f);
        assertTrue(Float.isNaN(CoopTimeFlow.ratioFor(1f, 1f, 0.5f, 2f)) == false,
                "an in-band ratio of 1 stays usable");
        assertTrue(Float.isNaN(CoopTimeFlow.ratioFor(4f, 1f, 0.5f, 2f)), "out of band");
    }

    @Test
    void aRatioThatRoundsToOneIsExactlyOne() {
        // 1/1000 is the wire's resolution, so anything closer than half a step is the same value and
        // must not write a modifier at all.
        assertEquals(1f, CoopTimeFlow.ratioFor(1.0001f, 1f), 0f);
        assertEquals(1f, CoopTimeFlow.ratioFor(0.9999f, 1f), 0f);
        assertTrue(CoopTimeFlow.ratioFor(1.01f, 1f) != 1f);
    }

    @Test
    void aNaNOrInfiniteAuthorityValueMeansOne() {
        assertEquals(1f, CoopTimeFlow.ratioFor(Float.NaN, 1f), 0f);
        assertEquals(1f, CoopTimeFlow.ratioFor(Float.POSITIVE_INFINITY, 1f), 0f);
    }
}

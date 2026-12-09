package coop.combat.live;

import com.fs.starfarer.api.combat.ShipSystemAPI;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two phase-cloak decisions the two sides of a co-op battle have to agree on: whether the pilot's
 * held button is already satisfied (authority) and what a puppet's cloak must be shown (client).
 *
 * <p>The failure these pin down is the one a player reports as "my phase cloak will not stay on": the
 * authority asked the cloak's own flags, the stream asked {@code ShipAPI.isPhased()}, and the two
 * disagreed for a hull the engine already had on the phase layer — so every retry window issued
 * another toggle.
 */
class CoopPhasePresentationTest {

    // ---- what the puppet's cloak is told ----------------------------------------------------------

    @Test
    void aPhasedHullIsFullyPhasedAndAnUnphasedOneIsIdle() {
        assertEquals(ShipSystemAPI.SystemState.ACTIVE,
                CoopPhasePresentation.stateFor(true));
        assertEquals(ShipSystemAPI.SystemState.IDLE,
                CoopPhasePresentation.stateFor(false));
        assertEquals(1f, CoopPhasePresentation.effectFor(true), 0f);
        assertEquals(0f, CoopPhasePresentation.effectFor(false), 0f);
    }

    @Test
    void aCloakIsDrivenSeparatelyOnlyWhenItIsNotTheSystemTheFrameDescribes() {
        // afflictor-like: a system AND a cloak. The system column carries the system, so the flag has
        // to drive the cloak itself.
        assertTrue(CoopPhasePresentation.cloakIsSeparateSystem(true, false));
        // A plain phase ship: the cloak IS the system, so the streamed system state already drives it
        // and a second write from the flag would fight that one.
        assertFalse(CoopPhasePresentation.cloakIsSeparateSystem(true, true));
        // No cloak at all.
        assertFalse(CoopPhasePresentation.cloakIsSeparateSystem(false, false));
        assertFalse(CoopPhasePresentation.cloakIsSeparateSystem(false, true));
    }

    // ---- is the pilot's request already satisfied ------------------------------------------------

    @Test
    void aShieldedHullIsJudgedByItsShield() {
        assertTrue(CoopPhasePresentation.intentSatisfied(true, true, false, false));
        assertFalse(CoopPhasePresentation.intentSatisfied(true, false, false, false));
        // A hull with a shield and a cloak: the button belongs to the shield, so a phased hull with
        // its shield down is not "satisfied" - the pilot asked for the shield.
        assertFalse(CoopPhasePresentation.intentSatisfied(true, false, true, true));
    }

    @Test
    void aPhaseHullIsSatisfiedByEitherTheEngineVerdictOrTheCloakState() {
        // The reported failure: no shield, the engine says phased, the cloak reports nothing active.
        assertTrue(CoopPhasePresentation.intentSatisfied(false, false, true, false),
                "an engine-phased hull must never be toggled again");
        // Charge-up / charge-down: the cloak is active, the engine has not phased it yet.
        assertTrue(CoopPhasePresentation.intentSatisfied(false, false, false, true));
        // Neither: the toggle has to go out.
        assertFalse(CoopPhasePresentation.intentSatisfied(false, false, false, false));
        // Both agree, the ordinary case.
        assertTrue(CoopPhasePresentation.intentSatisfied(false, false, true, true));
    }

    @Test
    void aHullWithNoShieldAndNoCloakNeverLooksSatisfied() {
        assertFalse(CoopPhasePresentation.intentSatisfied(false, false, false, false));
    }

    // ---- one owner for the cloak ----------------------------------------------------------------

    @Test
    void fAndThePhaseButtonAreTheSameControlWhenTheCloakIsTheSystem() {
        // A plain phase ship: F would toggle the cloak, and so does the level-triggered intent - two
        // writers, one cloak, a flash instead of a phase. Such a hull folds F into the intent.
        assertTrue(CoopPhasePresentation.systemIsPhaseCloak(true, true));
        // A hull with a system AND a cloak: F belongs to the other system and must be forwarded.
        assertFalse(CoopPhasePresentation.systemIsPhaseCloak(true, false));
        assertFalse(CoopPhasePresentation.systemIsPhaseCloak(false, false));
        // The two questions are exact complements on a hull that has a cloak at all, which is what
        // keeps the two call sites honest.
        for (boolean isSystem : new boolean[]{true, false}) {
            assertTrue(CoopPhasePresentation.systemIsPhaseCloak(true, isSystem)
                            != CoopPhasePresentation.cloakIsSeparateSystem(true, isSystem),
                    "one or the other, never both, when the cloak is a system=" + isSystem);
        }
        assertFalse(CoopPhasePresentation.cloakIsSeparateSystem(false, true),
                "no cloak means nothing to drive, whatever the system column says");
    }
}

package coop.combat;

import coop.combat.CoopMirrorDeployGuard.Decision;
import coop.combat.CoopMirrorDeployGuard.Refusal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one-hull-one-ship rule of a drop-in deployment, without an engine.
 *
 * <p>The bug these pin: the deploy loop used to remember the fleet member ids it had spawned, and a
 * mirror roster rebuilt from its snapshot hands every hull a <b>new</b> member id while the engine
 * keeps reporting the old one. Both halves of the old check then failed together, every hull looked
 * missing and the guest's whole fleet was spawned a second time. The rule here is keyed on
 * {@code (owner, hullId)} counts, which a rebuild cannot invalidate.
 */
class CoopMirrorDeployGuardTest {

    @Test
    void aHullThatWasSpawnedIsRefusedOnTheNextPass() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster = roster("m-1", "hammerhead");

        List<Decision> first = guard.plan("guest-a", roster, List.of("m-1"), Set.of());
        assertEquals(Refusal.NONE, first.get(0).refusal(), "nothing has been deployed yet");
        guard.noteSpawned("guest-a", first.get(0));

        List<Decision> second = guard.plan("guest-a", roster, List.of("m-1"), Set.of());
        assertEquals(Refusal.ALREADY_SPAWNED, second.get(0).refusal(),
                "the same member id is never spawned twice");
        assertFalse(second.get(0).deploy());

        List<Decision> third = guard.plan("guest-a", roster, List.of("m-1"), Set.of("m-1"));
        assertEquals(Refusal.PRESENT, third.get(0).refusal(),
                "a hull the engine already lists is refused on the cheapest check there is");
    }

    @Test
    void aRebuiltRosterUnderBrandNewIdsDeploysNothing() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> before = roster("m-1", "hammerhead", "m-2", "mule");
        for (Decision decision : guard.plan("guest-a", before, List.of("m-1", "m-2"), Set.of())) {
            assertTrue(decision.deploy(), decision + " should be deployable on the first pass");
            guard.noteSpawned("guest-a", decision);
        }

        // The mirror's roster was rebuilt: same two hulls, two brand new member ids, and the engine
        // still reports the OLD ones (that is what makes the id-keyed check blind).
        List<CoopAllyDeployFilter.Candidate> rebuilt = roster("n-1", "hammerhead", "n-2", "mule");
        List<Decision> second = guard.plan("guest-a", rebuilt, List.of("n-1", "n-2"), Set.of());

        assertEquals(2, second.size());
        for (Decision decision : second) {
            assertEquals(Refusal.HULL_COUNT_MET, decision.refusal(),
                    "the rebuilt hull is the hull this battle already has: " + decision);
            assertFalse(decision.deploy(), decision + " must not be spawned again");
        }
    }

    @Test
    void aRebuiltRosterInADifferentOrderIsStillRefused() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> before = roster("m-1", "hammerhead", "m-2", "mule");
        for (Decision decision : guard.plan("guest-a", before, List.of("m-1", "m-2"), Set.of())) {
            guard.noteSpawned("guest-a", decision);
        }

        List<CoopAllyDeployFilter.Candidate> reordered = roster("n-2", "mule", "n-1", "hammerhead");
        List<Decision> second = guard.plan("guest-a", reordered, List.of("n-2", "n-1"), Set.of());

        assertFalse(second.get(0).deploy(), "the mule is already in the fight");
        assertFalse(second.get(1).deploy(), "and so is the hammerhead");
    }

    @Test
    void aHullTheEngineAlreadyHoldsIsAdoptedSoARebuildCannotDoubleIt() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster = roster("m-1", "hammerhead");

        List<Decision> planned = guard.plan("guest-a", roster, List.of("m-1"), Set.of("m-1"));
        assertEquals(Refusal.PRESENT, planned.get(0).refusal(),
                "somebody else deployed it (reserves, vanilla's own dialog, an older build)");

        List<Decision> rebuilt = guard.plan("guest-a", roster("n-1", "hammerhead"),
                List.of("n-1"), Set.of());
        assertEquals(Refusal.HULL_COUNT_MET, rebuilt.get(0).refusal(),
                "an adopted hull counts: the rebuilt id must not become a second ship");
    }

    @Test
    void aGenuinelyNewHullOfATypeTheFleetAlreadyHasIsStillDeployed() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> one = roster("m-1", "hammerhead");
        Decision first = guard.plan("guest-a", one, List.of("m-1"), Set.of()).get(0);
        guard.noteSpawned("guest-a", first);

        // The partner bought a second Hammerhead while the fight was on.
        List<CoopAllyDeployFilter.Candidate> two = roster("m-1", "hammerhead", "m-2", "hammerhead");
        List<Decision> planned = guard.plan("guest-a", two, List.of("m-1", "m-2"), Set.of());

        assertEquals(Refusal.ALREADY_SPAWNED, planned.get(0).refusal());
        assertEquals(Refusal.NONE, planned.get(1).refusal(),
                "the second hull is not a duplicate: the roster genuinely offers two now");
    }

    @Test
    void twoHullsOfOneTypeAreBothDeployedExactlyOnce() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster =
                roster("m-1", "hammerhead", "m-2", "hammerhead");

        List<Decision> planned = guard.plan("guest-a", roster, List.of("m-1", "m-2"), Set.of());
        assertTrue(planned.get(0).deploy(), "a two-Hammerhead fleet deploys two Hammerheads");
        assertTrue(planned.get(1).deploy());
        guard.noteSpawned("guest-a", planned.get(0));
        guard.noteSpawned("guest-a", planned.get(1));

        assertEquals(2, guard.heldCount("guest-a", "hammerhead"));
        List<Decision> again = guard.plan("guest-a", roster, List.of("m-1", "m-2"), Set.of());
        assertFalse(again.get(0).deploy(), "and then neither of them again");
        assertFalse(again.get(1).deploy());
    }

    @Test
    void onePlayersFleetDoesNotSuppressAnothers() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> own = roster("a-1", "hammerhead");
        guard.noteSpawned("guest-a", guard.plan("guest-a", own, List.of("a-1"), Set.of()).get(0));

        List<CoopAllyDeployFilter.Candidate> other = roster("b-1", "hammerhead");
        List<Decision> planned = guard.plan("guest-b", other, List.of("b-1"), Set.of());
        assertEquals(Refusal.NONE, planned.get(0).refusal(),
                "two pilots, two hulls: a count is per owner");
        assertEquals(1, guard.heldCount("guest-a", "hammerhead"));
        assertEquals(0, guard.heldCount("guest-b", "hammerhead"));
    }

    @Test
    void aHullThatDiedDoesNotComeBackWhenTheEngineStopsListingIt() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster = roster("m-1", "hammerhead");
        guard.noteSpawned("guest-a", guard.plan("guest-a", roster, List.of("m-1"), Set.of()).get(0));

        // engine.getShips() no longer carries it: the hull was destroyed.
        List<Decision> afterDeath = guard.plan("guest-a", roster, List.of("m-1"), Set.of());
        assertFalse(afterDeath.get(0).deploy(), "a dead mirror ship must not be re-spawned");
    }

    @Test
    void aSkippedCivilianIsCountedOnceAndNeverDeployed() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        CoopAllyDeployFilter.Candidate warship =
                new CoopAllyDeployFilter.Candidate("w-1", "hammerhead", true, false, false);
        CoopAllyDeployFilter.Candidate freighter =
                new CoopAllyDeployFilter.Candidate("c-1", "atlas", false, false, true);
        List<CoopAllyDeployFilter.Candidate> roster = List.of(warship, freighter);

        assertTrue(guard.noteSkipped("guest-a", roster, "c-1"), "the freighter stays at home");
        assertFalse(guard.noteSkipped("guest-a", roster, "c-1"), "and is reported once");

        // The roster was rebuilt: the same freighter under a new id is not a new event.
        List<CoopAllyDeployFilter.Candidate> rebuilt = List.of(warship,
                new CoopAllyDeployFilter.Candidate("c-2", "atlas", false, false, true));
        assertFalse(guard.noteSkipped("guest-a", rebuilt, "c-2"),
                "a rebuilt civilian hull must not re-log the same filter decision");

        List<Decision> planned = guard.plan("guest-a", roster, List.of("w-1", "c-1"), Set.of());
        assertEquals(Refusal.NONE, planned.get(0).refusal());
        assertEquals(Refusal.SKIPPED, planned.get(1).refusal(),
                "a civilian hull left at home is never spawned");
    }

    @Test
    void aOneShipRequestDoesNotPromoteAHeldBackHullAfterARebuild() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster =
                roster("m-1", "hammerhead", "m-2", "hammerhead");
        Decision only = guard.plan("guest-a", roster, List.of("m-1"), Set.of()).get(0);
        assertEquals(Refusal.NONE, only.refusal());
        guard.noteSpawned("guest-a", only);

        List<CoopAllyDeployFilter.Candidate> rebuilt =
                roster("n-1", "hammerhead", "n-2", "hammerhead");
        List<Decision> again = guard.plan("guest-a", rebuilt, List.of("n-1"), Set.of());

        assertEquals(Refusal.HULL_COUNT_MET, again.get(0).refusal(),
                "the one ship the guest asked for is already in: the roster must not promote the second");
    }

    @Test
    void aHullTheEngineHoldsOutsideTheSelectionDoesNotBlockTheSelection() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster =
                roster("m-1", "hammerhead", "m-2", "hammerhead");

        // The engine already holds m-1 (some other path deployed it); the guest asked for m-2 only.
        List<Decision> planned = guard.plan("guest-a", roster, List.of("m-2"), Set.of("m-1"));

        assertEquals(Refusal.NONE, planned.get(0).refusal(),
                "an already-present hull outside the request must not stand in for the requested one");
    }

    @Test
    void resetLetsTheNextBattleDeployTheSameFleetAgain() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        List<CoopAllyDeployFilter.Candidate> roster = roster("m-1", "hammerhead");
        guard.noteSpawned("guest-a", guard.plan("guest-a", roster, List.of("m-1"), Set.of()).get(0));
        assertFalse(guard.plan("guest-a", roster, List.of("m-1"), Set.of()).get(0).deploy());

        guard.reset();

        assertEquals(Refusal.NONE, guard.plan("guest-a", roster, List.of("m-1"), Set.of())
                .get(0).refusal(), "a new battle deploys afresh");
        assertEquals(0, guard.heldCount("guest-a", "hammerhead"));
        assertTrue(guard.spawnedMemberIds().isEmpty());
    }

    @Test
    void anEmptySelectionPlansNothing() {
        CoopMirrorDeployGuard guard = new CoopMirrorDeployGuard();
        assertTrue(guard.plan("guest-a", roster("m-1", "hammerhead"), List.of(), Set.of()).isEmpty());
        assertTrue(guard.plan("guest-a", null, null, null).isEmpty());
    }

    @Test
    void everyRefusalHasAStableLogToken() {
        assertEquals("present", Refusal.PRESENT.logName());
        assertEquals("already-spawned", Refusal.ALREADY_SPAWNED.logName());
        assertEquals("hull-count-met", Refusal.HULL_COUNT_MET.logName());
        assertEquals("skipped", Refusal.SKIPPED.logName());
        assertEquals("none", Refusal.NONE.logName());
    }

    /** Candidates in engine order; ids and hull ids given in pairs. */
    private static List<CoopAllyDeployFilter.Candidate> roster(String... idHullPairs) {
        List<CoopAllyDeployFilter.Candidate> roster = new ArrayList<>();
        for (int i = 0; i + 1 < idHullPairs.length; i += 2) {
            roster.add(new CoopAllyDeployFilter.Candidate(idHullPairs[i], idHullPairs[i + 1],
                    false, false, false));
        }
        return roster;
    }
}

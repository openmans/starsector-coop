package coop.combat.live;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ghost-ship guards for the live co-op battle stream.
 *
 * <p>The authority used to walk only {@code engine.getShips()} when looking for deaths, so a ship
 * that left the engine without an alive-to-dead transition (fighter docked into its carrier, wreck
 * pulled, station removed) was never reported and stayed on the partner's screen forever. The fix
 * is a periodic set difference between the netIds still tracked and the ships the engine lists; the
 * difference itself is engine-free, which is what this test pins down.
 */
class CoopLiveCombatGhostShipTest {

    @Test
    void reportsExactlyTheShipsThatLeftTheEngine() {
        Set<Integer> tracked = setOf(1, 2, 3, 4);

        assertEquals(List.of(2, 4),
                CoopLiveCombatAuthority.netIdsMissingFrom(tracked, List.of(1, 3)));
    }

    @Test
    void staysSilentWhenEveryTrackedShipIsStillListed() {
        // A hulk is still returned by engine.getShips(), so a wreck the partner must keep seeing is
        // not "missing" - only a ship the engine really took away is.
        Set<Integer> tracked = setOf(7, 8, 9);

        assertEquals(List.of(),
                CoopLiveCombatAuthority.netIdsMissingFrom(tracked, List.of(7, 8, 9)));
    }

    @Test
    void answersNothingWithoutTrackedShips() {
        assertEquals(List.of(), CoopLiveCombatAuthority.netIdsMissingFrom(Set.of(), List.of(1, 2)));
        assertEquals(List.of(), CoopLiveCombatAuthority.netIdsMissingFrom(null, List.of(1, 2)));
    }

    @Test
    void refusesToSweepWhenThePresentHalfIsUnknown() {
        // Callers guard the real engine list too; a null here means "we do not know", and guessing
        // "everything vanished" would delete the whole puppet arena and re-spawn it under new netIds.
        assertEquals(List.of(), CoopLiveCombatAuthority.netIdsMissingFrom(setOf(1, 2), null));
    }

    @Test
    void keepsTrackedOrderSoSwarmsAreReportedStably() {
        Set<Integer> tracked = new LinkedHashSet<>(List.of(5, 2, 9, 11));

        assertEquals(List.of(5, 9, 11),
                CoopLiveCombatAuthority.netIdsMissingFrom(tracked, List.of(2)));
    }

    @Test
    void handlesCarrierSizedMassRemovalsWithoutLosingAny() {
        Set<Integer> tracked = new LinkedHashSet<>();
        for (int netId = 1; netId <= 400; netId++) {
            tracked.add(netId);
        }
        List<Integer> present = new ArrayList<>();
        for (int netId = 1; netId <= 150; netId++) {
            present.add(netId);
        }

        List<Integer> missing = CoopLiveCombatAuthority.netIdsMissingFrom(tracked, present);

        assertEquals(250, missing.size());
        assertEquals(151, missing.get(0));
        assertEquals(400, missing.get(missing.size() - 1));
    }

    @Test
    void acceptsAnyCollectionOfPresentNetIds() {
        // engine.getShips() is a List and the sweep builds a Set; both shapes must work, duplicates
        // and all.
        assertEquals(List.of(3),
                CoopLiveCombatAuthority.netIdsMissingFrom(setOf(1, 2, 3), List.of(2, 2, 1, 2)));
    }

    @Test
    void deadAndHulkSamplesAreTreatedAsDeaths() {
        assertTrue(CoopLiveCombatClient.sampleSaysDead(CoopCombatNetCodec.FLAG_DEAD));
        assertTrue(CoopLiveCombatClient.sampleSaysDead(CoopCombatNetCodec.FLAG_HULK));
        assertTrue(CoopLiveCombatClient.sampleSaysDead(
                CoopCombatNetCodec.FLAG_DEAD | CoopCombatNetCodec.FLAG_HULK));
    }

    @Test
    void liveAndFighterSamplesAreNotDeaths() {
        // FLAG_FIGHTER alone must never kill a puppet: fighters are long-lived enough to be streamed
        // and are removed only by an explicit removal or by their own dead/hulk state.
        int live = CoopCombatNetCodec.FLAG_SHIELD_ON | CoopCombatNetCodec.FLAG_FIGHTER
                | CoopCombatNetCodec.FLAG_PHASED;
        assertFalse(CoopLiveCombatClient.sampleSaysDead(live));
        assertFalse(CoopLiveCombatClient.sampleSaysRemoved(live));
    }

    @Test
    void onlyRetreatedSamplesAreRemovals() {
        assertTrue(CoopLiveCombatClient.sampleSaysRemoved(CoopCombatNetCodec.FLAG_RETREATED));
        assertTrue(CoopLiveCombatClient.sampleSaysRemoved(
                CoopCombatNetCodec.FLAG_RETREATED | CoopCombatNetCodec.FLAG_FIGHTER));
        assertFalse(CoopLiveCombatClient.sampleSaysRemoved(CoopCombatNetCodec.FLAG_DEAD));
        assertFalse(CoopLiveCombatClient.sampleSaysRemoved(CoopCombatNetCodec.FLAG_HULK));
        // A retreated hull is gone, not a wreck: it must not be reported as a death.
        assertFalse(CoopLiveCombatClient.sampleSaysDead(CoopCombatNetCodec.FLAG_RETREATED));
    }

    @Test
    void stateFlagBitsStayDistinct() {
        int[] bits = {
                CoopCombatNetCodec.FLAG_SHIELD_ON,
                CoopCombatNetCodec.FLAG_OVERLOADED,
                CoopCombatNetCodec.FLAG_VENTING,
                CoopCombatNetCodec.FLAG_PHASED,
                CoopCombatNetCodec.FLAG_HULK,
                CoopCombatNetCodec.FLAG_FIGHTER,
                CoopCombatNetCodec.FLAG_DEAD,
                CoopCombatNetCodec.FLAG_RETREATED
        };
        int all = 0;
        for (int bit : bits) {
            assertEquals(0, all & bit, "Duplicate flag bit " + bit);
            all |= bit;
        }
        assertEquals(0xFF, all);
    }

    private static Set<Integer> setOf(Integer... ids) {
        return new LinkedHashSet<>(List.of(ids));
    }
}

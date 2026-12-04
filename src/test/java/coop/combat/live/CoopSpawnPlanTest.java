package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9.1/R9.2: the pure decisions of the client's spawn pass. No engine, no clock: every case is the
 * decision table {@link CoopLiveCombatClient} walks, stated on its own so a wrong group order or a
 * wrong child match fails here instead of in a battle.
 */
class CoopSpawnPlanTest {

    private static final String BATTLE = "battle-tree";

    @Test
    void aModuleIsAFrameThatNamesAParent() {
        assertTrue(CoopSpawnPlan.isModule(module(7, 3, "station_armor_a", "station_armor_a_Std")));
        assertFalse(CoopSpawnPlan.isModule(ship(8, "kite", "kite_Std")),
                "an ordinary ship is not a module even with no parent");
        assertFalse(CoopSpawnPlan.isModule(module(9, 0, "hull", "variant")),
                "module=1 without a parent netId is not a tree node: there is nothing to attach to");
    }

    @Test
    void creationOrderPutsEveryParentBeforeEveryModule() {
        ShipSpawn child = module(2, 1, "station_child", "station_child_Std");
        ShipSpawn parent = ship(1, "station_orbital", "station_orbital_Std");
        ShipSpawn other = ship(3, "kite", "kite_Std");
        ShipSpawn grandChild = module(4, 2, "armor", "armor_Std");

        List<ShipSpawn> ordered = CoopSpawnPlan.creationOrder(List.of(child, parent, grandChild, other));

        assertEquals(List.of(1, 3, 2, 4), ordered.stream().map(ShipSpawn::netId).toList(),
                "ships keep their arrival order, then modules in theirs: a module frame must never be"
                        + " created before the parent frame in the same batch");
    }

    @Test
    void anEmptyBatchIsAnEmptyOrder() {
        assertEquals(List.of(), CoopSpawnPlan.creationOrder(List.of()));
        assertEquals(List.of(), CoopSpawnPlan.creationOrder(null));
    }

    @Test
    void aModuleWaitsForAParentItCannotSeeAndAttachesWhenItCan() {
        ShipSpawn child = module(2, 1, "station_child", "station_child_Std");

        assertEquals(CoopSpawnPlan.Route.MODULE_WAIT,
                CoopSpawnPlan.route(child, false, false));
        assertEquals(CoopSpawnPlan.Route.MODULE_ATTACH,
                CoopSpawnPlan.route(child, true, false));
        assertEquals(CoopSpawnPlan.Route.MODULE_FALLBACK,
                CoopSpawnPlan.route(child, false, true),
                "a parent that never arrives must not keep the module out of the arena forever");
        assertEquals(CoopSpawnPlan.Route.MODULE_ATTACH,
                CoopSpawnPlan.route(child, true, true),
                "a parent that arrives late still wins over the fallback");
    }

    @Test
    void anOrdinaryShipAndAFighterHaveTheirOwnRoutes() {
        assertEquals(CoopSpawnPlan.Route.SHIP, CoopSpawnPlan.route(ship(1, "kite", "kite_Std"), false, false));
        assertEquals(CoopSpawnPlan.Route.FIGHTER,
                CoopSpawnPlan.route(fighter(2, "talon", "talon_wing"), false, false));
    }

    @Test
    void awaitsParentIsTrueOnlyWhileTheParentIsUnknown() {
        ShipSpawn child = module(2, 1, "station_child", "station_child_Std");
        assertTrue(CoopSpawnPlan.awaitsParent(child, Set.of(5, 6)));
        assertFalse(CoopSpawnPlan.awaitsParent(child, Set.of(5, 1)));
        assertFalse(CoopSpawnPlan.awaitsParent(ship(2, "kite", "kite_Std"), Set.of(5)));
    }

    @Test
    void aModuleBindsToTheChildWithItsOwnVariantFirst() {
        List<CoopSpawnPlan.ChildModule> children = List.of(
                new CoopSpawnPlan.ChildModule(0, "station_armor", "station_armor_a_Std"),
                new CoopSpawnPlan.ChildModule(1, "station_armor", "station_armor_b_Std"));

        assertEquals(1, CoopSpawnPlan.matchChild(children,
                module(7, 3, "station_armor", "station_armor_b_Std"), Set.of()),
                "the variant id is what tells two modules of the same hull apart");
    }

    @Test
    void aClaimedChildIsNeverHandedOutTwice() {
        List<CoopSpawnPlan.ChildModule> children = List.of(
                new CoopSpawnPlan.ChildModule(0, "station_gun", "station_gun_Std"),
                new CoopSpawnPlan.ChildModule(1, "station_gun", "station_gun_Std"));

        assertEquals(0, CoopSpawnPlan.matchChild(children,
                module(7, 3, "station_gun", "station_gun_Std"), Set.of()));
        assertEquals(1, CoopSpawnPlan.matchChild(children,
                module(8, 3, "station_gun", "station_gun_Std"), Set.of(0)),
                "two identical modules are two children, one frame each");
        assertEquals(-1, CoopSpawnPlan.matchChild(children,
                module(9, 3, "station_gun", "station_gun_Std"), Set.of(0, 1)),
                "a third frame for two children is a hull the engine did not build: spawn it");
    }

    @Test
    void theHullIdMatchesWhenTheVariantIdDoesNot() {
        List<CoopSpawnPlan.ChildModule> children =
                List.of(new CoopSpawnPlan.ChildModule(0, "station_armor", "station_armor_Std"));

        assertEquals(0, CoopSpawnPlan.matchChild(children,
                module(7, 3, "station_armor", "some_other_variant"), Set.of()));
    }

    @Test
    void noChildrenMeansNoMatch() {
        assertEquals(-1, CoopSpawnPlan.matchChild(List.of(),
                module(7, 3, "station_armor", "station_armor_Std"), Set.of()));
        assertEquals(-1, CoopSpawnPlan.matchChild(null,
                module(7, 3, "station_armor", "station_armor_Std"), Set.of()));
    }

    @Test
    void aPendingModuleExpiresOnlyAfterItsWait() {
        ShipSpawn child = module(2, 1, "station_child", "station_child_Std");
        CoopSpawnPlan.PendingModule pending = CoopSpawnPlan.PendingModule.of(child, 1_000L);

        assertEquals(1_000L + CoopSpawnPlan.MODULE_WAIT_MILLIS, pending.deadlineMillis());
        assertEquals(List.of(), CoopSpawnPlan.expiredWaiters(List.of(pending),
                pending.deadlineMillis() - 1L));
        assertEquals(List.of(2), CoopSpawnPlan.expiredWaiters(List.of(pending),
                pending.deadlineMillis()));
        assertTrue(CoopSpawnPlan.waitingNetIds(List.of(pending), 1_500L).contains(2));
        assertTrue(CoopSpawnPlan.waitingNetIds(List.of(pending), pending.deadlineMillis()).isEmpty());
    }

    // ---- fixtures -------------------------------------------------------------------------------

    static ShipSpawn ship(int netId, String hullId, String variantId) {
        return frame(netId, hullId, variantId, false, false, 0);
    }

    static ShipSpawn fighter(int netId, String hullId, String variantId) {
        return frame(netId, hullId, variantId, true, false, 0);
    }

    static ShipSpawn module(int netId, int parentNetId, String hullId, String variantId) {
        return frame(netId, hullId, variantId, false, true, parentNetId);
    }

    private static ShipSpawn frame(int netId, String hullId, String variantId,
                                   boolean fighter, boolean module, int parentNetId) {
        return new ShipSpawn(BATTLE, netId, 1, "", "mem-" + netId, hullId, variantId,
                "hull " + netId, 0, 0, List.of(), List.of(), List.of(), List.of(),
                100f, 200f, 0f, 0f, 0f, 1_000f, 1_000f, 0.7f, fighter, module, parentNetId);
    }
}

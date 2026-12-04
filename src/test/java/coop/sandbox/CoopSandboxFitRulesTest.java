package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the mount rules the fit dialog filters by. */
class CoopSandboxFitRulesTest {

    private static CoopSandboxFitRules.Slot slot(String size, String type) {
        return new CoopSandboxFitRules.Slot("s", size, type, false, false, false, false);
    }

    private static CoopSandboxFitRules.Weapon weapon(String size, String type) {
        return new CoopSandboxFitRules.Weapon("w", "Weapon", size, type, 5, false, Set.of());
    }

    @Test
    void aWeaponMayBeSmallerThanItsSlotButNeverLarger() {
        assertTrue(CoopSandboxFitRules.isCompatible(slot("LARGE", "BALLISTIC"),
                weapon("SMALL", "BALLISTIC")));
        assertTrue(CoopSandboxFitRules.isCompatible(slot("MEDIUM", "BALLISTIC"),
                weapon("MEDIUM", "BALLISTIC")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "BALLISTIC"),
                weapon("MEDIUM", "BALLISTIC")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "BALLISTIC"),
                weapon("HUGE", "BALLISTIC")));
    }

    @Test
    void aUniversalMountTakesEveryOrdinaryWeaponType() {
        CoopSandboxFitRules.Slot universal = slot("MEDIUM", "UNIVERSAL");
        assertTrue(CoopSandboxFitRules.isCompatible(universal, weapon("SMALL", "BALLISTIC")));
        assertTrue(CoopSandboxFitRules.isCompatible(universal, weapon("SMALL", "ENERGY")));
        assertTrue(CoopSandboxFitRules.isCompatible(universal, weapon("SMALL", "MISSILE")));
    }

    @Test
    void dedicatedMountsTakeOnlyTheirOwnType() {
        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "BALLISTIC"),
                weapon("SMALL", "BALLISTIC")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "BALLISTIC"),
                weapon("SMALL", "ENERGY")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "MISSILE"),
                weapon("SMALL", "BALLISTIC")));
    }

    @Test
    void hybridSynergyAndCompositeFollowTheVanillaMountTable() {
        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "HYBRID"),
                weapon("SMALL", "BALLISTIC")));
        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "HYBRID"),
                weapon("SMALL", "ENERGY")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "HYBRID"),
                weapon("SMALL", "MISSILE")));

        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "SYNERGY"),
                weapon("SMALL", "ENERGY")));
        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "SYNERGY"),
                weapon("SMALL", "MISSILE")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "SYNERGY"),
                weapon("SMALL", "BALLISTIC")));

        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "COMPOSITE"),
                weapon("SMALL", "BALLISTIC")));
        assertTrue(CoopSandboxFitRules.isCompatible(slot("SMALL", "COMPOSITE"),
                weapon("SMALL", "MISSILE")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "COMPOSITE"),
                weapon("SMALL", "ENERGY")));
    }

    @Test
    void builtInDecorativeAndSystemSlotsAreNotChoices() {
        CoopSandboxFitRules.Weapon gun = weapon("SMALL", "BALLISTIC");
        assertFalse(new CoopSandboxFitRules.Slot("s", "SMALL", "BALLISTIC", true, false, false,
                false).isFittable());
        assertFalse(new CoopSandboxFitRules.Slot("s", "SMALL", "BALLISTIC", false, true, false,
                false).isFittable());
        assertFalse(new CoopSandboxFitRules.Slot("s", "SMALL", "BALLISTIC", false, false, true,
                false).isFittable());
        assertFalse(CoopSandboxFitRules.isCompatible(new CoopSandboxFitRules.Slot("s", "SMALL",
                "BALLISTIC", true, false, false, false), gun));
    }

    @Test
    void systemAndDecorativeWeaponsAreNotOffered() {
        assertFalse(new CoopSandboxFitRules.Weapon("w", "W", "SMALL", "SYSTEM", 0, false,
                Set.of()).isFittable());
        assertFalse(new CoopSandboxFitRules.Weapon("w", "W", "SMALL", "DECORATIVE", 0, false,
                Set.of()).isFittable());
        assertFalse(new CoopSandboxFitRules.Weapon("w", "W", "SMALL", "BUILT_IN", 0, false,
                Set.of()).isFittable());
        assertFalse(new CoopSandboxFitRules.Weapon("w", "W", "SMALL", "BALLISTIC", 0, true,
                Set.of()).isFittable());
        assertTrue(weapon("SMALL", "BALLISTIC").isFittable());
    }

    @Test
    void unknownTypesAreRefusedRatherThanWavedThrough() {
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "BALLISTIC"),
                weapon("SMALL", "PLASMA")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "WEIRD"),
                weapon("SMALL", "BALLISTIC")));
        assertFalse(CoopSandboxFitRules.isCompatible(null, weapon("SMALL", "BALLISTIC")));
        assertFalse(CoopSandboxFitRules.isCompatible(slot("SMALL", "BALLISTIC"), null));
    }

    @Test
    void compatibleWeaponsAreLargerFirstThenByName() {
        List<CoopSandboxFitRules.Weapon> all = List.of(
                new CoopSandboxFitRules.Weapon("a", "A", "SMALL", "BALLISTIC", 1, false, Set.of()),
                new CoopSandboxFitRules.Weapon("b", "Zulu", "LARGE", "BALLISTIC", 1, false,
                        Set.of()),
                new CoopSandboxFitRules.Weapon("c", "Alpha", "LARGE", "BALLISTIC", 1, false,
                        Set.of()),
                new CoopSandboxFitRules.Weapon("d", "Missile", "SMALL", "MISSILE", 1, false,
                        Set.of()));
        List<String> ids = CoopSandboxFitRules.compatible(slot("LARGE", "BALLISTIC"), all)
                .stream().map(CoopSandboxFitRules.Weapon::weaponId).toList();
        assertEquals(List.of("c", "b", "a"), ids);
        assertTrue(CoopSandboxFitRules.compatible(null, all).isEmpty());
        assertTrue(CoopSandboxFitRules.compatible(slot("SMALL", "BALLISTIC"), null).isEmpty());
    }

    @Test
    void ventsAndCapsAreClampedAndModsFollowTheirHullFamily() {
        assertEquals(0, CoopSandboxFitRules.clampVents(-4));
        assertEquals(CoopSandboxFitRules.MAX_VENTS, CoopSandboxFitRules.clampVents(99_999));
        assertEquals(7, CoopSandboxFitRules.clampCaps(7));
        assertTrue(new CoopSandboxFitRules.Mod("m", "M", false, false, false, 5)
                .selectable(false));
        assertFalse(new CoopSandboxFitRules.Mod("m", "M", false, false, false, 5)
                .selectable(true));
        assertTrue(new CoopSandboxFitRules.Mod("d", "D", false, false, true, 0).selectable(true));
        assertFalse(new CoopSandboxFitRules.Mod("d", "D", false, false, true, 0).selectable(false));
        assertFalse(new CoopSandboxFitRules.Mod("h", "H", true, false, false, 0).selectable(false));
    }
}

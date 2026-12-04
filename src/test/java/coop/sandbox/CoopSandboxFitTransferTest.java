package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: copying a fit from one hull onto another. */
class CoopSandboxFitTransferTest {

    private static CoopSandboxFitRules.Slot slot(String id, String size, String type) {
        return new CoopSandboxFitRules.Slot(id, size, type, false, false, false, false);
    }

    private static CoopSandboxFitRules.Weapon weapon(String id, String size, String type) {
        return new CoopSandboxFitRules.Weapon(id, id, size, type, 5, false, Set.of());
    }

    private static CoopSandboxFitRules.Mod mod(String id) {
        return new CoopSandboxFitRules.Mod(id, id, false, false, false, 10);
    }

    @Test
    void copyingOnTheSameHullKeepsWeaponsGroupsModsAndWings() {
        List<CoopSandboxFitRules.Slot> slots = List.of(
                slot("WS1", "SMALL", "BALLISTIC"),
                slot("WS2", "SMALL", "BALLISTIC"),
                slot("WS 010", "MEDIUM", "LAUNCH_BAY"));
        List<CoopSandboxFitRules.Weapon> catalog = List.of(
                weapon("autocannon", "SMALL", "BALLISTIC"),
                weapon("lightmg", "SMALL", "BALLISTIC"));
        List<CoopSandboxFitRules.Mod> mods = List.of(mod("heavyauth"));
        CoopSandboxFit source = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withWeapon("WS2", "lightmg")
                .withGroup("WS1", 2, CoopSandboxFit.Group.ALTERNATING, false)
                .withHullMod("heavyauth", true)
                .withWing("WS 010", "talon")
                .withVents(5).withCaps(7);
        CoopSandboxFit copy = CoopSandboxFitTransfer.remap(source, slots, slots, catalog, mods);
        assertEquals("autocannon", copy.weaponOf("WS1"));
        assertEquals("lightmg", copy.weaponOf("WS2"));
        assertEquals(2, copy.groupNumberOf("WS1"));
        assertTrue(copy.groupOf("WS1").isAlternating());
        assertFalse(copy.groupOf("WS1").autofire());
        assertTrue(copy.hasHullMod("heavyauth"));
        assertEquals("talon", copy.wingOf("WS 010"));
        assertEquals(5, copy.vents());
        assertEquals(7, copy.caps());
    }

    @Test
    void copyingOntoAnotherHullKeepsOnlyWeaponsAndModsTheTargetOffers() {
        List<CoopSandboxFitRules.Slot> sourceSlots = List.of(
                slot("WS1", "SMALL", "BALLISTIC"),
                slot("WS2", "LARGE", "BALLISTIC"));
        List<CoopSandboxFitRules.Slot> targetSlots = List.of(
                slot("T1", "MEDIUM", "ENERGY"),
                slot("T2", "SMALL", "BALLISTIC"));
        List<CoopSandboxFitRules.Weapon> catalog = List.of(
                weapon("autocannon", "SMALL", "BALLISTIC"),
                weapon("heavymortar", "LARGE", "BALLISTIC"),
                weapon("pulselaser", "MEDIUM", "ENERGY"));
        CoopSandboxFit source = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withWeapon("WS2", "heavymortar")
                .withHullMod("heavyauth", true)
                .withWing("WS 010", "talon")
                .withVents(3);
        CoopSandboxFit copy = CoopSandboxFitTransfer.remap(source, sourceSlots, targetSlots,
                catalog, List.of());
        assertEquals("autocannon", copy.weaponOf("T2"));
        assertEquals("", copy.weaponOf("T1"));
        assertTrue(copy.hullMods().isEmpty());
        assertTrue(copy.wings().isEmpty());
        assertEquals(3, copy.vents());
    }

    @Test
    void theSameWeaponIsNeverPlacedTwiceEvenWhenTwoTargetSlotsWouldTakeIt() {
        List<CoopSandboxFitRules.Slot> target = List.of(
                slot("T1", "SMALL", "BALLISTIC"), slot("T2", "SMALL", "BALLISTIC"));
        List<CoopSandboxFitRules.Weapon> catalog = List.of(
                weapon("autocannon", "SMALL", "BALLISTIC"));
        CoopSandboxFit source = CoopSandboxFit.empty().withWeapon("WS1", "autocannon");
        CoopSandboxFit copy = CoopSandboxFitTransfer.remap(source,
                List.of(slot("WS1", "SMALL", "BALLISTIC")), target, catalog, List.of());
        assertEquals(1, copy.weaponCount());
        assertEquals("autocannon", copy.weaponOf("T1"));
        assertEquals("", copy.weaponOf("T2"));
    }

    @Test
    void aTargetWithNoFittableMountGetsAnEmptyFit() {
        CoopSandboxFit copy = CoopSandboxFitTransfer.remap(
                CoopSandboxFit.empty().withWeapon("WS1", "autocannon"),
                List.of(slot("WS1", "SMALL", "BALLISTIC")), List.of(),
                List.of(weapon("autocannon", "SMALL", "BALLISTIC")), List.of());
        assertTrue(copy.isEmpty());
        assertTrue(CoopSandboxFitTransfer.remap(null, List.of(), List.of(), List.of(), List.of())
                .isEmpty());
    }

    @Test
    void aModTheTargetCannotBuildInStaysAPlainModAndAnSMODIsDropped() {
        CoopSandboxFitRules.Mod noBuildIn = new CoopSandboxFitRules.Mod("armoredmount",
                "Armored Mount", false, false, false, 5, true, false, false);
        List<CoopSandboxFitRules.Slot> slots = List.of(slot("WS1", "SMALL", "BALLISTIC"));
        CoopSandboxFit source = CoopSandboxFit.empty()
                .withHullMod("armoredmount", true)
                .withSMod("armoredmount", true);
        CoopSandboxFit copy = CoopSandboxFitTransfer.remap(source, slots, slots,
                List.of(), List.of(noBuildIn));
        assertTrue(copy.hasHullMod("armoredmount"));
        assertFalse(copy.hasSMod("armoredmount"));
    }
}

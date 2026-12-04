package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the immutable fit, its edits and its one-field wire form. */
class CoopSandboxFitTest {

    @Test
    void twoEntriesForOneSlotCollapseToTheLastAndBlankIdsAreDropped() {
        List<CoopSandboxFit.Fitted> input = new ArrayList<>();
        input.add(new CoopSandboxFit.Fitted("ws1", "autocannon"));
        input.add(new CoopSandboxFit.Fitted("ws1", "heavymortar"));
        input.add(new CoopSandboxFit.Fitted(" ", "heavymortar"));
        input.add(new CoopSandboxFit.Fitted("ws2", null));
        CoopSandboxFit fit = new CoopSandboxFit(input, List.of("a", "a", " "), null, -1, -1);
        assertEquals(2, fit.weapons().size());
        assertEquals("heavymortar", fit.weaponOf("ws1"));
        assertEquals("", fit.weaponOf("ws2"));
        assertEquals(List.of("a"), fit.hullMods());
        assertEquals(0, fit.vents());
        assertEquals(0, fit.caps());
    }

    @Test
    void settingAndClearingAWeaponKeepsTheOtherSlots() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("ws1", "autocannon")
                .withWeapon("ws2", "heavymortar");
        assertEquals(2, fit.weaponCount());
        assertTrue(fit.hasWeapon("ws1"));
        CoopSandboxFit cleared = fit.withWeapon("ws1", "");
        assertFalse(cleared.hasWeapon("ws1"));
        assertTrue(cleared.hasWeapon("ws2"));
        assertEquals(fit, fit.withWeapon("", "autocannon"));
    }

    @Test
    void hullModsAndSModsToggleIndependently() {
        CoopSandboxFit fit = CoopSandboxFit.empty().withHullMod("heavyauth", true)
                .withSMod("heavyauth", true);
        assertTrue(fit.hasHullMod("heavyauth"));
        assertTrue(fit.hasSMod("heavyauth"));
        CoopSandboxFit off = fit.withHullMod("heavyauth", false);
        assertFalse(off.hasHullMod("heavyauth"));
        assertTrue(off.hasSMod("heavyauth"));
    }

    @Test
    void ventsAndCapsAreClampedAndTheFitIsEmptyOnlyWhenNothingIsSet() {
        CoopSandboxFit fit = CoopSandboxFit.empty().withVents(5).withCaps(7);
        assertEquals(5, fit.vents());
        assertEquals(7, fit.caps());
        assertFalse(fit.isEmpty());
        assertEquals(CoopSandboxFitRules.MAX_VENTS, fit.withVents(99_999).vents());
        assertTrue(CoopSandboxFit.empty().isEmpty());
    }

    @Test
    void theWireFormRoundTripsEveryPart() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withWeapon("WS2", "heavymortar")
                .withHullMod("heavyauth", true)
                .withHullMod("armoredmount", true)
                .withSMod("heavyauth", true)
                .withVents(12)
                .withCaps(20)
                .withGroup("WS1", 2, CoopSandboxFit.Group.ALTERNATING, false)
                .withGroup("WS2", 5);
        String encoded = fit.encode();
        assertFalse(encoded.contains("|"));
        assertFalse(encoded.contains("\n"));
        CoopSandboxFit decoded = CoopSandboxFit.decode(encoded);
        assertEquals(fit, decoded);
    }

    @Test
    void aMalformedWireBodyIsAnEmptyFitNotAnException() {
        assertTrue(CoopSandboxFit.decode(null).isEmpty());
        assertTrue(CoopSandboxFit.decode("").isEmpty());
        assertTrue(CoopSandboxFit.decode("junk~W:badpair~V:abc~Z:what").isEmpty());
        assertEquals(2, CoopSandboxFit.decode("W:ws1=gun1;ws2=gun2").weaponCount());
    }

    @Test
    void aFutureSectionIsIgnoredRatherThanMisread() {
        CoopSandboxFit fit = CoopSandboxFit.decode("W:ws1=gun1~X:newthing~M:mod1");
        assertEquals("gun1", fit.weaponOf("ws1"));
        assertEquals(List.of("mod1"), fit.hullMods());
    }

    @Test
    void theSummaryNamesTheCounts() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("ws1", "gun")
                .withHullMod("m1", true)
                .withSMod("m1", true)
                .withVents(10)
                .withCaps(12);
        assertTrue(fit.summary().contains("1 weapon"));
        assertTrue(fit.summary().contains("1 mod"));
        assertTrue(fit.summary().contains("1 S-mod"));
        assertTrue(fit.summary().contains("10 vents"));
    }

    @Test
    void aRecordIsAnImmutableCopyOfItsLists() {
        List<String> mods = new ArrayList<>();
        mods.add("m1");
        CoopSandboxFit fit = new CoopSandboxFit(List.of(), mods, List.of(), 0, 0);
        mods.add("m2");
        assertEquals(List.of("m1"), fit.hullMods());
    }

    @Test
    void aSlotWithNoAssignmentIsGroupOneLinkedAutofireOn() {
        CoopSandboxFit fit = CoopSandboxFit.empty().withWeapon("WS1", "autocannon");
        CoopSandboxFit.Group group = fit.groupOf("WS1");
        assertEquals(1, group.group());
        assertEquals(CoopSandboxFit.Group.LINKED, group.type());
        assertTrue(group.autofire());
        assertTrue(group.isDefault());
        assertTrue(fit.groups().isEmpty());
    }

    @Test
    void movingASlotIntoAGroupAdoptsThatGroupsTypeAndAutofire() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withWeapon("WS2", "heavymortar")
                .withGroup("WS2", 3, CoopSandboxFit.Group.ALTERNATING, false)
                .withGroup("WS1", 3);
        assertEquals(3, fit.groupNumberOf("WS1"));
        assertEquals(CoopSandboxFit.Group.ALTERNATING, fit.groupOf("WS1").type());
        assertFalse(fit.groupOf("WS1").autofire());
        assertEquals(List.of(3), fit.groupNumbers());
    }

    @Test
    void changingTheGroupTypeTouchesEverySlotAlreadyInThatGroup() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withGroup("WS1", 2)
                .withGroup("WS2", 2)
                .withGroup("WS2", 2, CoopSandboxFit.Group.ALTERNATING, true);
        assertEquals(CoopSandboxFit.Group.ALTERNATING, fit.groupOf("WS1").type());
        assertEquals(CoopSandboxFit.Group.ALTERNATING, fit.groupOf("WS2").type());
        assertEquals(2, fit.groups().size());
    }

    @Test
    void groupsAreClampedToOneThroughFiveAndSurviveTheWire() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withWeapon("WS2", "heavymortar")
                .withGroup("WS1", 99, "alternating", false)
                .withGroup("WS2", -4);
        assertEquals(5, fit.groupNumberOf("WS1"));
        assertEquals(1, fit.groupNumberOf("WS2"));
        CoopSandboxFit decoded = CoopSandboxFit.decode(fit.encode());
        assertEquals(fit, decoded);
        assertEquals(CoopSandboxFit.Group.ALTERNATING, decoded.groupOf("WS1").type());
        assertFalse(decoded.groupOf("WS1").autofire());
    }

    @Test
    void clearingAWeaponKeepsItsGroupForWhenTheSlotIsFilledAgain() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withGroup("WS1", 4)
                .withWeapon("WS1", "");
        assertEquals(4, fit.groupNumberOf("WS1"));
        assertFalse(fit.hasWeapon("WS1"));
        assertTrue(fit.clearGroups().groups().isEmpty());
    }

    @Test
    void aWireBodyWithoutAGroupSectionStillReadsAndKeepsTheDefaults() {
        CoopSandboxFit fit = CoopSandboxFit.decode("W:ws1=gun1~V:3");
        assertEquals("gun1", fit.weaponOf("ws1"));
        assertEquals(1, fit.groupNumberOf("ws1"));
        assertTrue(fit.groupOf("ws1").isDefault());
    }

    @Test
    void wingsAreKeyedByBayAndSurviveTheWire() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWing("WS 010", "talon")
                .withWing("WS 011", "broadsword");
        assertEquals("talon", fit.wingOf("WS 010"));
        assertEquals(2, fit.wingCount());
        CoopSandboxFit decoded = CoopSandboxFit.decode(fit.encode());
        assertEquals(fit, decoded);
        assertEquals("broadsword", decoded.wingOf("WS 011"));
    }

    @Test
    void theNewestWingForABayWinsAndAnEmptyWingClearsIt() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWing("WS 010", "talon")
                .withWing("WS 010", "wasp")
                .withWing("WS 011", "broadsword")
                .withWing("WS 010", "");
        assertEquals("", fit.wingOf("WS 010"));
        assertEquals(1, fit.wingCount());
        assertEquals("broadsword", fit.wingOf("WS 011"));
        assertEquals(fit, fit.withWing("", "talon"));
    }

    @Test
    void aFitWithWingsIsNotEmptyAndTheSummaryNamesThem() {
        CoopSandboxFit fit = CoopSandboxFit.empty().withWing("WS 010", "talon");
        assertFalse(fit.isEmpty());
        assertTrue(fit.summary().contains("0 weapons"));
        assertTrue(fit.summary().contains("1 wing"));
    }
}

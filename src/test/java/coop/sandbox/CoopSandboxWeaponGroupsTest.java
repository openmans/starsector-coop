package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11.2: the dense weapon-group plan the engine is asked to build from a fit. */
class CoopSandboxWeaponGroupsTest {

    @Test
    void noFittedWeaponsMeansNoGroups() {
        assertTrue(CoopSandboxWeaponGroups.build(List.of(), List.of()).isEmpty());
        assertTrue(CoopSandboxWeaponGroups.build(null, null).isEmpty());
    }

    @Test
    void unassignedSlotsAllLandInGroupOneLinkedAutofireOn() {
        List<CoopSandboxWeaponGroups.Plan> plan = CoopSandboxWeaponGroups.build(
                List.of("WS1", "WS2"), List.of());
        assertEquals(1, plan.size());
        assertEquals(1, plan.get(0).group());
        assertFalse(plan.get(0).alternating());
        assertTrue(plan.get(0).autofire());
        assertEquals(List.of("WS1", "WS2"), plan.get(0).slots());
    }

    @Test
    void aGapIsKeptAsAnEmptyGroupSoTheCockpitKeyStillMeansGroupTwo() {
        CoopSandboxFit fit = CoopSandboxFit.empty()
                .withWeapon("WS1", "autocannon")
                .withWeapon("WS2", "heavymortar")
                .withGroup("WS1", 3)
                .withGroup("WS2", 2, CoopSandboxFit.Group.ALTERNATING, false);
        List<CoopSandboxWeaponGroups.Plan> plan = CoopSandboxWeaponGroups.build(
                List.of("WS1", "WS2"), fit.groups());
        assertEquals(3, plan.size());
        assertEquals(1, plan.get(0).group());
        assertTrue(plan.get(0).isEmpty());
        assertEquals(2, plan.get(1).group());
        assertTrue(plan.get(1).alternating());
        assertFalse(plan.get(1).autofire());
        assertEquals(List.of("WS2"), plan.get(1).slots());
        assertEquals(List.of("WS1"), plan.get(2).slots());
    }

    @Test
    void aTopGroupOfFiveProducesFiveDensePlansAndBuiltInsStayWhereTheyArePut() {
        List<CoopSandboxFit.Group> assignments = List.of(
                new CoopSandboxFit.Group("WS1", 5, "linked", true),
                new CoopSandboxFit.Group("TPC", 5, "linked", true));
        List<CoopSandboxWeaponGroups.Plan> plan = CoopSandboxWeaponGroups.build(
                List.of("TPC", "WS1", "WS2"), assignments);
        assertEquals(5, plan.size());
        assertEquals(List.of("TPC", "WS1"), plan.get(4).slots());
        assertEquals(List.of("WS2"), plan.get(0).slots());
    }

    @Test
    void everySlotOfAGroupSharesTheGroupsTypeWhicheverSlotWasNamedFirst() {
        List<CoopSandboxFit.Group> assignments = List.of(
                new CoopSandboxFit.Group("WS2", 3, "alternating", true),
                new CoopSandboxFit.Group("WS1", 3, "alternating", true));
        List<CoopSandboxWeaponGroups.Plan> plan = CoopSandboxWeaponGroups.build(
                List.of("WS1", "WS2"), assignments);
        assertEquals(List.of("WS1", "WS2"), plan.get(2).slots());
        assertTrue(plan.get(2).alternating());
    }

    @Test
    void theCycleHelpersWalkOneToFiveAndBackToLinked() {
        assertEquals(2, CoopSandboxWeaponGroups.nextGroup(1));
        assertEquals(1, CoopSandboxWeaponGroups.nextGroup(5));
        assertEquals(1, CoopSandboxWeaponGroups.nextGroup(9));
        assertEquals("ALTERNATING", CoopSandboxWeaponGroups.nextType("LINKED"));
        assertEquals("LINKED", CoopSandboxWeaponGroups.nextType("ALTERNATING"));
        assertEquals("ALTERNATING", CoopSandboxWeaponGroups.nextType(null));
    }

    @Test
    void thePlanDescribesItselfForThePanel() {
        CoopSandboxWeaponGroups.Plan plan = new CoopSandboxWeaponGroups.Plan(2, true, false,
                List.of("WS1"));
        assertEquals("Group 2: alternating, autofire off (1 slots)", plan.describe());
    }
}

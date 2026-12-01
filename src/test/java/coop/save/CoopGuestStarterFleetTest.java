package coop.save;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The explicit "no fleet of your own" rule: one buildable vanilla frigate and 1000 credits, never a
 * hull taken from the host's fleet. These tests pin the preference order, the empty-plan fallback
 * and the fact that applying a plan clears the previous (host's) ships.
 */
class CoopGuestStarterFleetTest {

    @Test
    void theWayfarerStartingVariantIsPreferred() {
        CoopGuestStarterFleet.Plan plan =
                CoopGuestStarterFleet.choose(variant -> Set.of("wayfarer_Starting").contains(variant));

        assertTrue(plan.hasShips());
        assertEquals(1, plan.ships().size());
        assertEquals("wayfarer", plan.ships().get(0).hullId());
        assertEquals("wayfarer_Starting", plan.ships().get(0).variantId());
        assertEquals(1000.0, plan.credits());
        assertEquals(CoopGuestStarterFleet.REASON, plan.reason());
    }

    @Test
    void aTrimmedInstallFallsBackToTheNextBuildableFrigate() {
        CoopGuestStarterFleet.Plan plan = CoopGuestStarterFleet.choose(
                variant -> variant.equals("hound_Standard") || variant.equals("wolf_Standard"));

        assertEquals("hound", plan.ships().get(0).hullId());
        assertEquals("hound_Standard", plan.ships().get(0).variantId());
    }

    @Test
    void theStartingVariantBeatsAPlainStandardOneForTheSameHull() {
        CoopGuestStarterFleet.Plan plan = CoopGuestStarterFleet.choose(
                variant -> variant.startsWith("wayfarer_"));

        assertEquals("wayfarer_Starting", plan.ships().get(0).variantId());
    }

    @Test
    void noBuildableHullIsAnExplicitEmptyPlanNotTheHostFleet() {
        CoopGuestStarterFleet.Plan plan = CoopGuestStarterFleet.choose(variant -> false);

        assertFalse(plan.hasShips());
        assertEquals(1000.0, plan.credits());
        assertTrue(plan.reason().contains("no-starter-hull-resolves"), plan.reason());
    }

    @Test
    void aProbeThatThrowsCountsAsUnavailable() {
        CoopGuestStarterFleet.Plan plan = CoopGuestStarterFleet.choose(variant -> {
            if (variant.equals("wayfarer_Starting")) {
                throw new IllegalStateException("spec store not ready");
            }
            return variant.equals("hound_Standard");
        });

        assertEquals("hound_Standard", plan.ships().get(0).variantId());
    }

    @Test
    void applyingThePlanClearsTheHostShipsAndSetsTheStarter() {
        CoopGuestStarterFleet.Plan plan =
                CoopGuestStarterFleet.choose(variant -> variant.equals("wayfarer_Starting"));
        RecordingTarget target = new RecordingTarget();
        target.ships.add("host-eagle");
        target.ships.add("host-onslaught");
        target.credits = 84512;
        target.cargo = 12;

        int added = CoopGuestStarterFleet.apply(plan, target);

        assertEquals(1, added);
        assertEquals(List.of("wayfarer_Starting"), target.ships);
        assertEquals(1000f, target.credits);
        assertEquals(0, target.cargo);
        assertEquals(1, target.clearedFleetTimes);
    }

    @Test
    void theEmptyPlanStillClearsTheHostShips() {
        CoopGuestStarterFleet.Plan plan = CoopGuestStarterFleet.choose(variant -> false);
        RecordingTarget target = new RecordingTarget();
        target.ships.add("host-eagle");
        target.credits = 5000;

        int added = CoopGuestStarterFleet.apply(plan, target);

        assertEquals(0, added);
        assertTrue(target.ships.isEmpty(), "an empty starter fleet means no ship, not the host's");
        assertEquals(1000f, target.credits);
    }

    @Test
    void describeNamesTheHullAndCredits() {
        CoopGuestStarterFleet.Plan plan =
                CoopGuestStarterFleet.choose(variant -> variant.equals("wayfarer_Starting"));

        assertEquals("1x wayfarer (wayfarer_Starting), 1000 credits",
                CoopGuestStarterFleet.describe(plan));
    }

    /** Minimal in-memory Target; records what the applier did. */
    private static final class RecordingTarget implements CoopGuestSnapshotRestorer.Target {
        final List<String> ships = new ArrayList<>();
        float credits;
        int cargo;
        int clearedFleetTimes;

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setCredits(double credits) {
            this.credits = (float) credits;
        }

        @Override
        public void clearCargo() {
            cargo = 0;
        }

        @Override
        public boolean addCargoStack(CoopGuestSnapshot.CargoStack stack) {
            cargo++;
            return true;
        }

        @Override
        public void clearFleetAndOfficers() {
            ships.clear();
            clearedFleetTimes++;
        }

        @Override
        public boolean addShip(CoopGuestSnapshot.Ship ship) {
            ships.add(ship.getVariantId());
            return true;
        }

        @Override
        public boolean addOfficer(CoopGuestSnapshot.Officer officer) {
            return true;
        }

        @Override
        public void moveToLocation(String locationId) {
        }
    }
}

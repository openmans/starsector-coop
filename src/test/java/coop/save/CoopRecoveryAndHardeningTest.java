package coop.save;

import coop.colony.CoopColonyManagement;
import coop.net.CoopReconnectCoordinator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for items 1.2 (colony admin codec & conflict guard), 2.2 (per-peer reconnect grace), and
 * 2.3 (guest snapshot restoration).
 */
class CoopRecoveryAndHardeningTest {

    @Test
    void colonyAdminAndBaseContentHashRoundTripAndDetectConcurrentConflicts() {
        CoopColonyManagement.AdminState admin = new CoopColonyManagement.AdminState(
                CoopColonyManagement.AdminKind.AI_CORE, "admin_1", "alpha_core",
                "Alpha Core", "graphics/portraits/portrait_ai2b.png", "hypercognition=1");
        CoopColonyManagement.State base = new CoopColonyManagement.State(
                "r1", "jangala", "p1", true, false, false, true, List.of(), List.of());
        CoopColonyManagement.State edited = new CoopColonyManagement.State(
                "r2", "jangala", "p2", true, false, true, true, List.of(), List.of(),
                admin, base.contentHash());

        CoopColonyManagement.State decoded = CoopColonyManagement.decode(edited.encode());
        assertEquals(admin, decoded.admin());
        assertEquals(base.contentHash(), decoded.baseContentHash());
        assertFalse(decoded.conflictsWith(base.contentHash()));
        assertTrue(decoded.conflictsWith("different_canonical_hash"));
    }

    @Test
    void perPeerReconnectCoordinatorExpiresAndResumesGuestsIndependently() {
        CoopReconnectCoordinator coord = new CoopReconnectCoordinator(10_000L,
                new CoopReconnectCoordinator.Listener() {
                    @Override public void onGraceStarted(CoopReconnectCoordinator.State state, long graceMillis) { }
                    @Override public void onResumed(CoopReconnectCoordinator.State previous) { }
                    @Override public void onEnded(CoopReconnectCoordinator.State previous, String reason) { }
                });

        assertTrue(coord.beginHostWaitForPeer("s1", "g1", 1000L));
        assertTrue(coord.beginHostWaitForPeer("s1", "g2", 5000L));
        assertEquals(List.of("g1", "g2"), coord.waitingPeerIds());

        // g2 returns on time
        assertEquals(CoopReconnectCoordinator.ResumeDecision.ACCEPT,
                coord.evaluatePeerResumeRequest("s1", "g2"));
        assertTrue(coord.resumePeer("g2"));
        assertFalse(coord.isPeerWaiting("g2"));
        assertTrue(coord.isPeerWaiting("g1"));

        // g1 expires at t=11000 without affecting any other peer
        assertEquals(List.of("g1"), coord.tickExpiredPeers(11_000L));
        assertTrue(coord.waitingPeerIds().isEmpty());
    }

    @Test
    void guestSnapshotRestorerRestoresCreditsCargoShipsOfficersAndLocation() {
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setPlayerId("g1");
        snapshot.setCredits(123_456.0);
        snapshot.setLocationId("corvus");
        snapshot.setCargo(List.of(new CoopGuestSnapshot.CargoStack("RESOURCES", "supplies", 250)));
        snapshot.setShips(List.of(new CoopGuestSnapshot.Ship(
                "m1", "wolf", "wolf_Assault", "ISS Star", "Jane Doe", 0.7f, 0.9f, "", "", "")));
        snapshot.setOfficers(List.of(new CoopGuestSnapshot.Officer("Jane Doe", "aggressive", 5, "helmsmanship:1")));

        List<String> ops = new ArrayList<>();
        CoopGuestSnapshotRestorer.RestoreReport report = CoopGuestSnapshotRestorer.restore(
                snapshot, new CoopGuestSnapshotRestorer.Target() {
                    @Override public boolean isReady() { return true; }
                    @Override public void setCredits(double credits) { ops.add("cr:" + (long) credits); }
                    @Override public void clearCargo() { ops.add("clearCargo"); }
                    @Override public boolean addCargoStack(CoopGuestSnapshot.CargoStack s) { ops.add("cargo:" + s.getId()); return true; }
                    @Override public void clearFleetAndOfficers() { ops.add("clearFleet"); }
                    @Override public boolean addShip(CoopGuestSnapshot.Ship s) { ops.add("ship:" + s.getShipName()); return true; }
                    @Override public boolean addOfficer(CoopGuestSnapshot.Officer o) { ops.add("off:" + o.getName()); return true; }
                    @Override public void moveToLocation(String loc) { ops.add("loc:" + loc); }
                });

        assertTrue(report.applied());
        assertEquals(1, report.shipsRestored());
        assertEquals(1, report.cargoStacksRestored());
        assertEquals(1, report.officersRestored());
        assertEquals(123_456.0, report.creditsRestored());
        assertEquals("corvus", report.locationId());
        assertTrue(ops.contains("ship:ISS Star"));
        assertTrue(ops.contains("off:Jane Doe"));
    }

    @Test
    void aSnapshotWhoseHullsDoNotResolveLeavesTheFleetCargoAndCreditsAlone() {
        // "My fleet disappeared when I joined": clearing the fleet and then failing to build a single
        // hull (a modded ship, or a refit id that exists only in the sender's save) leaves the player
        // flying nothing while the report claims it applied. Refuse before touching anything.
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setCredits(50_000.0);
        snapshot.setCargo(List.of(new CoopGuestSnapshot.CargoStack("RESOURCES", "supplies", 10)));
        snapshot.setShips(List.of(new CoopGuestSnapshot.Ship(
                "m1", "modded_hull", "", "ISS Missing", "", 1f, 1f, "", "", "")));

        List<String> ops = new ArrayList<>();
        CoopGuestSnapshotRestorer.RestoreReport report = CoopGuestSnapshotRestorer.restore(
                snapshot, new CoopGuestSnapshotRestorer.Target() {
                    @Override public boolean isReady() { return true; }
                    @Override public void setCredits(double credits) { ops.add("cr"); }
                    @Override public void clearCargo() { ops.add("clearCargo"); }
                    @Override public boolean addCargoStack(CoopGuestSnapshot.CargoStack s) { ops.add("cargo"); return true; }
                    @Override public void clearFleetAndOfficers() { ops.add("clearFleet"); }
                    @Override public boolean addShip(CoopGuestSnapshot.Ship s) { ops.add("ship"); return false; }
                    @Override public boolean addOfficer(CoopGuestSnapshot.Officer o) { ops.add("off"); return true; }
                    @Override public void moveToLocation(String loc) { ops.add("loc"); }
                    @Override public boolean canBuildShips(List<CoopGuestSnapshot.Ship> ships) { return false; }
                });

        assertFalse(report.applied());
        assertEquals(0, report.shipsRestored());
        assertEquals(List.of(), ops, "nothing may be overwritten when the fleet cannot be rebuilt");
    }

    @Test
    void anEmptySnapshotClearsTheHostFleetInsteadOfLeavingIt() {
        // A guest whose captured fleet was empty (it had sold everything) must come back empty, not
        // keep the host's ships from the shared save it loaded.
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setCredits(500.0);
        List<String> ops = new ArrayList<>();
        CoopGuestSnapshotRestorer.RestoreReport report = CoopGuestSnapshotRestorer.restore(
                snapshot, new CoopGuestSnapshotRestorer.Target() {
                    @Override public boolean isReady() { return true; }
                    @Override public void setCredits(double credits) { ops.add("cr"); }
                    @Override public void clearCargo() { ops.add("clearCargo"); }
                    @Override public boolean addCargoStack(CoopGuestSnapshot.CargoStack s) { return true; }
                    @Override public void clearFleetAndOfficers() { ops.add("clearFleet"); }
                    @Override public boolean addShip(CoopGuestSnapshot.Ship s) { ops.add("ship"); return true; }
                    @Override public boolean addOfficer(CoopGuestSnapshot.Officer o) { return true; }
                    @Override public void moveToLocation(String loc) { }
                });

        assertTrue(report.applied());
        assertEquals(0, report.shipsRestored());
        assertTrue(ops.contains("clearFleet"), "the host's ships must not survive an empty restore");
    }
}

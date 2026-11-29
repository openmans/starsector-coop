package coop.desync;

import coop.desync.CoopWorldFingerprint.Colony;
import coop.desync.CoopWorldFingerprint.Fingerprint;
import coop.desync.CoopWorldFingerprint.NpcFleetCount;
import coop.desync.CoopWorldFingerprint.Reputation;
import coop.desync.CoopWorldFingerprint.WorldState;
import coop.desync.CoopWorldFingerprintMonitor.Decision;
import coop.desync.CoopWorldFingerprintMonitor.Status;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R4-2: the anti-spam half of the detector. A permanently diverged world would otherwise write the
 * same warning every 30 s for the rest of the session, and the one sample that mattered would be
 * buried. These tests advance a fake clock instead of waiting two minutes in a live campaign.
 */
class CoopWorldFingerprintMonitorTest {

    private static Fingerprint fingerprint(String colonyName, String time, int npcCount) {
        WorldState state = new WorldState(time,
                List.of(new Colony(colonyName, 5, List.of("population"))),
                List.of(new Reputation("hegemony", 0)),
                List.of(new NpcFleetCount("pirates", npcCount)));
        return CoopWorldFingerprint.of(state);
    }

    private static Fingerprint fingerprint(String time) {
        return CoopWorldFingerprint.of(new WorldState(time,
                List.of(new Colony("Alpha", 5, List.of("population"))),
                List.of(new Reputation("hegemony", 0)),
                List.of(new NpcFleetCount("pirates", 1))));
    }

    @Test
    void matchingSampleWritesNothing() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint same = fingerprint("206-3-18T14");

        Decision decision = monitor.observe(same, "jangala", same, "jangala", 1_000L);

        assertEquals(Status.MATCH, decision.status());
        assertFalse(decision.reported());
        assertNull(decision.component());
        assertEquals(0, monitor.consecutiveMismatches());
    }

    @Test
    void firstMismatchIsReportedAndNamesTheComponent() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();

        Decision decision = monitor.observe(fingerprint("206-3-18T14"), "jangala",
                fingerprint("206-3-18T15"), "jangala", 1_000L);

        assertEquals(Status.REPORT, decision.status());
        assertTrue(decision.reported());
        assertEquals(CoopWorldFingerprint.COMPONENT_DAY, decision.component());
        assertEquals(fingerprint("206-3-18T14").hash(), decision.localHash());
        assertEquals(fingerprint("206-3-18T15").hash(), decision.remoteHash());
    }

    @Test
    void secondMismatchInsideTwoMinutesIsSuppressed() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint local = fingerprint("206-3-18T14");
        Fingerprint remote = fingerprint("206-3-18T15");

        assertEquals(Status.REPORT, monitor.observe(local, "a", remote, "a", 1_000L).status());
        assertEquals(Status.SUPPRESSED, monitor.observe(local, "a", remote, "a", 90_000L).status());
        assertEquals(Status.SUPPRESSED, monitor.observe(local, "a", remote, "a", 120_999L).status());
        assertEquals(Status.MATCH, monitor.observe(local, "a", local, "a", 120_999L).status());
        assertEquals(Status.REPORT, monitor.observe(local, "a", remote, "a", 121_000L).status());
    }

    @Test
    void threeConsecutiveMismatchesThenSilence() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint local = fingerprint("206-3-18T14");
        Fingerprint remote = fingerprint("206-3-18T15");

        assertEquals(Status.REPORT, monitor.observe(local, "a", remote, "a", 0L).status());
        assertEquals(Status.SUPPRESSED, monitor.observe(local, "a", remote, "a", 30_000L).status());
        assertEquals(Status.SUPPRESSED, monitor.observe(local, "a", remote, "a", 60_000L).status());
        assertEquals(3, monitor.consecutiveMismatches());
        assertEquals(Status.SILENCED, monitor.observe(local, "a", remote, "a", 90_000L).status());
        assertEquals(Status.SILENCED, monitor.observe(local, "a", remote, "a", 10_000_000L).status());
        assertTrue(monitor.silenced());
    }

    @Test
    void aSecondReportIsPossibleOnlyAfterTwoMinutesAndAMatch() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint local = fingerprint("206-3-18T14");
        Fingerprint remote = fingerprint("206-3-18T15");

        assertEquals(Status.REPORT, monitor.observe(local, "a", remote, "a", 0L).status());
        assertEquals(Status.MATCH, monitor.observe(local, "a", local, "a", 10_000L).status());
        // A match resets the streak; the throttle still refuses a report before 120 s.
        assertEquals(Status.SUPPRESSED, monitor.observe(local, "a", remote, "a", 60_000L).status());
        assertEquals(Status.MATCH, monitor.observe(local, "a", local, "a", 90_000L).status());
        assertEquals(Status.REPORT, monitor.observe(local, "a", remote, "a", 120_000L).status());
    }

    @Test
    void matchesResetTheConsecutiveCount() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint local = fingerprint("206-3-18T14");
        Fingerprint remote = fingerprint("206-3-18T15");

        monitor.observe(local, "a", remote, "a", 0L);
        assertEquals(1, monitor.consecutiveMismatches());
        assertEquals(Status.MATCH, monitor.observe(local, "a", local, "a", 30_000L).status());
        assertEquals(0, monitor.consecutiveMismatches());
    }

    @Test
    void npcMismatchNeedsTwoSamplesAndOnlyInsideTheSameSystem() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint local = fingerprint("206-3-18T14");
        Fingerprint remoteNpc = CoopWorldFingerprint.of(new WorldState("206-3-18T14",
                List.of(new Colony("Alpha", 5, List.of("population"))),
                List.of(new Reputation("hegemony", 0)),
                List.of(new NpcFleetCount("pirates", 2))));

        assertEquals(Status.MATCH, monitor.observe(local, "jangala", remoteNpc, "corvus", 0L).status(),
                "different systems: the NPC difference is expected");
        assertEquals(0, monitor.consecutiveMismatches());

        assertEquals(Status.SUPPRESSED, monitor.observe(local, "jangala", remoteNpc, "jangala", 1_000L).status(),
                "first NPC-only sample is a suspicion");
        Decision confirmed = monitor.observe(local, "jangala", remoteNpc, "jangala", 31_000L);
        assertEquals(Status.REPORT, confirmed.status());
        assertEquals(CoopWorldFingerprint.COMPONENT_NPC, confirmed.component());
    }

    @Test
    void resetClearsTheSilenceLatch() {
        CoopWorldFingerprintMonitor monitor = new CoopWorldFingerprintMonitor();
        Fingerprint local = fingerprint("206-3-18T14");
        Fingerprint remote = fingerprint("206-3-18T15");
        for (int i = 0; i < 4; i++) {
            monitor.observe(local, "a", remote, "a", i * 30_000L);
        }
        assertTrue(monitor.silenced());

        monitor.reset();

        assertFalse(monitor.silenced());
        assertEquals(Status.REPORT, monitor.observe(local, "a", remote, "a", 0L).status());
    }
}

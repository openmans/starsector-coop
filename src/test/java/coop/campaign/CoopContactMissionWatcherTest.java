package coop.campaign;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The diff half of the contact journal: appeared / changed / disappeared, a null read that must
 * not look like "everything vanished", and revisions that always move forward even when two events
 * land in the same millisecond.
 */
class CoopContactMissionWatcherTest {

    private static final String OWNER = "player-host";

    private static final class FakeProbe implements CoopContactMissionWatcher.Probe {
        private List<CoopContactMission> records = new ArrayList<>();
        private boolean unreadable;

        @Override
        public List<CoopContactMission> snapshot(String ownerPlayerId) {
            if (unreadable) {
                return null;
            }
            List<CoopContactMission> copy = new ArrayList<>();
            for (CoopContactMission record : records) {
                copy.add(record.withOwner(ownerPlayerId, ""));
            }
            return copy;
        }
    }

    private static CoopContactMission mission(String missionId, CoopContactMission.State state,
                                              int credits, long daysLeft, String stage) {
        return new CoopContactMission(missionId, OWNER, "", "person-1", "Santiago", "hegemony",
                "NON_PRIORITY", "jangala", "Job " + missionId, state, credits, 100, daysLeft,
                1L, stage);
    }

    private static CoopContactMissionWatcher watcher(FakeProbe probe, AtomicLong clock) {
        return new CoopContactMissionWatcher(probe, clock::get);
    }

    @Test
    void firstPollReportsEveryAcceptedMission() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));

        List<CoopContactMission> events = watcher.poll(OWNER);

        assertEquals(1, events.size());
        assertEquals("m1", events.get(0).missionId());
        assertEquals(CoopContactMission.State.ACCEPTED, events.get(0).state());
        assertEquals(10000, events.get(0).credits());
        assertEquals(12L, events.get(0).deadlineDays());
        assertTrue(events.get(0).revision() > 0L);
        assertEquals(OWNER, events.get(0).ownerPlayerId());
    }

    @Test
    void anUnchangedPollSendsNothing() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));
        watcher.poll(OWNER);

        assertTrue(watcher.poll(OWNER).isEmpty(),
                "polling the same intel twice must not waken the partner's UI");
    }

    @Test
    void completionIsOneUpdateWithTheResultReward() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));
        watcher.poll(OWNER);

        probe.records.set(0, mission("m1", CoopContactMission.State.COMPLETED, 33000, 0L, "Done"));
        List<CoopContactMission> events = watcher.poll(OWNER);

        assertEquals(1, events.size());
        assertEquals(CoopContactMission.State.COMPLETED, events.get(0).state());
        assertEquals(33000, events.get(0).credits());
    }

    @Test
    void contactAvailabilityAndDeadlineChangesAreUpdates() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));
        watcher.poll(OWNER);

        CoopContactMission rebooked = new CoopContactMission("m1", OWNER, "", "person-1",
                "Santiago", "hegemony", "SUSPENDED", "jangala", "Job m1",
                CoopContactMission.State.ACCEPTED, 10000, 100, 5L, 1L, "Deliver");
        probe.records.set(0, rebooked);
        List<CoopContactMission> events = watcher.poll(OWNER);

        assertEquals(1, events.size());
        assertEquals("SUSPENDED", events.get(0).contactState());
        assertEquals(5L, events.get(0).deadlineDays());
    }

    @Test
    void aVanishedMissionBecomesOneGoneEvent() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));
        long acceptedRevision = watcher.poll(OWNER).get(0).revision();

        probe.records.clear();
        List<CoopContactMission> events = watcher.poll(OWNER);

        assertEquals(1, events.size());
        assertEquals(CoopContactMission.State.GONE, events.get(0).state());
        assertEquals("m1", events.get(0).missionId());
        assertTrue(events.get(0).revision() > acceptedRevision);
        // The gone event is not re-sent on the next poll.
        assertTrue(watcher.poll(OWNER).isEmpty());
    }

    @Test
    void anUnreadableManagerKeepsTheBaselineInsteadOfClearingIt() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));
        watcher.poll(OWNER);

        probe.unreadable = true;
        assertTrue(watcher.poll(OWNER).isEmpty(), "a failed read is not 'all missions are gone'");

        probe.unreadable = false;
        assertTrue(watcher.poll(OWNER).isEmpty(), "the baseline survived the failed read");
    }

    @Test
    void adoptingASnapshotSuppressesItsReEmission() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));

        List<CoopContactMission> snapshot = watcher.captureStamped(OWNER);
        watcher.adoptBaseline(snapshot);

        assertTrue(watcher.poll(OWNER).isEmpty());
    }

    @Test
    void revisionsAreStrictlyIncreasingEvenWithinOneMillisecond() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        AtomicLong frozenClock = new AtomicLong(5000L);
        CoopContactMissionWatcher watcher = watcher(probe, frozenClock);

        long first = watcher.poll(OWNER).get(0).revision();
        probe.records.set(0, mission("m1", CoopContactMission.State.COMPLETED, 10000, 12L, "Done"));
        long second = watcher.poll(OWNER).get(0).revision();

        assertTrue(second > first, "a same-millisecond event must still sort after the previous one");
    }

    @Test
    void duplicateMissionIdsInOneReadProduceOneEvent() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));

        assertEquals(1, watcher.poll(OWNER).size());
    }

    @Test
    void aGuestCopyOfAHostMissionIsDroppedBeforeMirroring() {
        CoopContactMission hostMission = mission("shared-save-id",
                CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver");
        CoopContactMission guestMission = mission("guest-only-id",
                CoopContactMission.State.ACCEPTED, 5000, 3L, "Survey");

        List<CoopContactMission> kept = CoopContactMissionWatcher.excludingMissionIds(
                List.of(hostMission, guestMission), Set.of("shared-save-id"));

        assertEquals(1, kept.size());
        assertEquals("guest-only-id", kept.get(0).missionId());
    }

    @Test
    void aBlankOwnerNeverReadsTheEngine() {
        FakeProbe probe = new FakeProbe();
        probe.records.add(mission("m1", CoopContactMission.State.ACCEPTED, 10000, 12L, "Deliver"));
        CoopContactMissionWatcher watcher = watcher(probe, new AtomicLong(1000L));

        assertTrue(watcher.poll(" ").isEmpty());
        assertTrue(watcher.poll(null).isEmpty());
    }
}

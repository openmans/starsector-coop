package coop.net;

import com.fs.starfarer.api.Global;
import coop.handshake.CoopHandshakeManifest;
import coop.save.CoopGuestSnapshot;
import coop.save.CoopGuestSnapshotStore;
import coop.seed.CoopSeedSync;
import coop.session.CoopLobbyState;
import coop.session.CoopSessionState;
import coop.testing.ApiProxies;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import coop.time.CoopTimeLock;
import coop.ui.CoopSessionIntelFeed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R2 conclusion: the three-guest harness that was never run, live or automated.
 *
 * <p>One host pump and up to four guest pumps, all driving the real {@link CoopNetPump} over the
 * shared {@link RecordingNetService} fake. Everything below the pump is the production code:
 * lobby hello/accept, handshake, seed lock, per-guest snapshot restore, per-peer reconnect grace,
 * kick and the full-room refusal. The fake only moves frames between the pumps and names the peer
 * that produced them, which is what a real transport does.
 *
 * <p>The frame order is deliberately "all guests speak, then the host answers": a three-player
 * session in the wild is a join wave, not three perfectly serialised joins, and a host that mishandles
 * two hellos in one drain is exactly what a serialised harness would hide.
 */
class CoopMultiGuestHarnessTest {

    private static final long SEED = 42424242L;
    private static final String SEED_STRING = "harness-seed";
    private static final String FINGERPRINT = "harness-fingerprint";
    private static final String CAMPAIGN = "harness-campaign";
    private static final String HOST_ID = "host-player";
    private static final String HOST_NAME = "Host";
    private static final CoopHandshakeManifest MANIFEST =
            new CoopHandshakeManifest("0.98a-RC8", "0.1.0", "commit-harness", List.of());

    private static final AtomicClock CLOCK = new AtomicClock();

    @BeforeEach
    void setUp() {
        Global.setSettings(ApiProxies.whiteSettings());
        Global.setSector(null);
        CoopGuestSnapshotStore.clear();
        coop.ui.CoopUiLang.setRussian(false);
        CLOCK.set(10_000L);
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
        CoopSessionIntelFeed.uninstall();
        CoopGuestSnapshotStore.clear();
        coop.stats.CoopSessionStatsStore.clear();
        coop.presence.CoopPresenceRegistry.clear();
    }

    /**
     * The conclusion of R2. Three guests are welcomed, each gets the host's one seed plus only its
     * own fleet restore, and a fourth player is refused without touching the three seats.
     */
    @Test
    void threeGuestsAreWelcomedEachGetsItsOwnSeedAndSnapshotAndAFourthIsRefused() {
        Harness harness = new Harness(4);
        Rig alice = harness.guests.get(0);
        Rig bob = harness.guests.get(1);
        Rig carol = harness.guests.get(2);
        Rig dave = harness.guests.get(3);

        // All three seats have a stored fleet, each distinguishable by its credits.
        CoopGuestSnapshotStore.publish(alice.id, snapshotFor(alice, 11_000.0));
        CoopGuestSnapshotStore.publish(bob.id, snapshotFor(bob, 22_000.0));
        CoopGuestSnapshotStore.publish(carol.id, snapshotFor(carol, 33_000.0));

        harness.exchange(5);

        // ---- three welcome seats -----------------------------------------------------------------
        assertEquals(3, harness.host.session.maxGuests(),
                "the host must be sized for the three configured guest slots");
        assertEquals(3, harness.host.session.guestCount(),
                "the host must seat exactly the three admitted guests, not the refused fourth");
        assertFalse(harness.host.session.hasGuest(dave.id),
                "the refused fourth must never enter the host's guest table");
        assertTrue(harness.host.pump.gameplaySessionActiveForBridge(),
                "the host session must be live once all three guests seed-locked");
        String sessionId = harness.host.session.sessionId();
        assertNotNull(sessionId);
        assertEquals(SEED, harness.host.session.seedLong());

        for (Rig guest : List.of(alice, bob, carol)) {
            assertEquals(sessionId, guest.session.sessionId(),
                    guest.name + " must hold the host's session id");
            assertEquals(CoopLobbyState.GUEST_CONNECTED, guest.session.connectionState(),
                    guest.name + " must be a connected guest, not a rejected one");
            assertTrue(guest.session.handshakeValidated(), guest.name + " must pass the handshake");
            assertEquals(SEED, guest.session.seedLong(), guest.name + " must lock the host's seed");
            assertEquals(SEED_STRING, guest.session.seedString());
            assertTrue(guest.pump.gameplaySessionActiveForBridge(),
                    guest.name + " must be in the live session");

            assertEquals(1, countOf(guest.received, CoopMessages.Type.LOBBY_ACCEPT),
                    guest.name + " must receive exactly one LOBBY_ACCEPT: " + types(guest.received));
            assertEquals(1, countOf(guest.received, CoopMessages.Type.HANDSHAKE_RESULT),
                    guest.name + " must receive the handshake verdict");
            assertEquals(1, countOf(guest.received, CoopMessages.Type.SEED_LOCK_REQUEST),
                    guest.name + " must receive the seed lock request: " + types(guest.received));
            CoopMessages.Message seedRequest = lastOf(guest.received, CoopMessages.Type.SEED_LOCK_REQUEST);
            assertEquals(SEED, CoopMessages.payload(seedRequest).requiredLong("seedLong"));
            assertEquals(SEED_STRING, CoopMessages.payload(seedRequest).requiredString("seedString"));

            CoopSessionState.PeerSession hostView = harness.host.session.guest(guest.id);
            assertNotNull(hostView, "the host must hold a row for " + guest.name);
            assertTrue(hostView.handshakeValidated(), guest.name + " row must be handshaken");
            assertTrue(hostView.seedLocked(), guest.name + " row must be seed-locked");
        }

        // ---- each guest gets its OWN snapshot, and the transfer is unicast ----------------------
        for (Rig guest : List.of(alice, bob, carol)) {
            List<CoopMessages.Message> restores = allOf(guest.received,
                    CoopMessages.Type.GUEST_SNAPSHOT_RESTORE);
            assertEquals(1, restores.size(),
                    guest.name + " must receive exactly one fleet restore, not somebody else's and"
                            + " not a broadcast duplicate: " + types(guest.received));
            CoopGuestSnapshot restored =
                    CoopGuestSnapshot.decodeBody(CoopMessages.requiredPayloadString(restores.get(0), "body"));
            assertEquals(guest.id, restored.getPlayerId(),
                    guest.name + " must be restored from its own record");
            assertEquals(creditsFor(guest.id), restored.getCredits(), 0.0,
                    guest.name + " must not be handed another guest's credits");
        }
        // A restore is a per-guest message: it must never be written with send(), whose only
        // meaning on a multi-guest host is "all of you".
        assertTrue(harness.host.net.broadcasts.stream()
                        .noneMatch(m -> m.type() == CoopMessages.Type.GUEST_SNAPSHOT_RESTORE),
                "no fleet restore may be broadcast to every guest");
        assertTrue(harness.host.net.sendToTargets.containsAll(List.of(alice.id, bob.id, carol.id)),
                "each restore must be addressed to its own guest: " + harness.host.net.sendToTargets);

        // ---- each guest's own snapshot is stored and credited under its own id ------------------
        CoopGuestSnapshot bobSnapshot = snapshotFor(bob, 22_000.0);
        harness.host.net.inbound.add(CoopMessages.guestSnapshot(
                        sessionId, 900L, CLOCK.get(), bobSnapshot.encodeBody())
                .withSenderId(bob.id));
        harness.exchange(1);
        assertNotNull(CoopGuestSnapshotStore.latest(bob.id),
                "the host must store each guest's snapshot under that guest's own id");
        assertEquals(22_000.0, CoopGuestSnapshotStore.latest(bob.id).getCredits());
        coop.stats.CoopSessionStats stats = coop.stats.CoopSessionStatsStore.current();
        assertNotNull(stats, "the host tally must be published once a guest snapshot arrives");
        assertEquals(22_000L, stats.player(bob.id).netWorthCredits(),
                "the sender's credits must be credited to the sender, not to the primary guest");
        assertEquals(0L, stats.player(alice.id).netWorthCredits(),
                "another guest's snapshot must not overwrite Alice's net worth");

        // ---- the fourth player is refused without disturbing the three --------------------------
        List<CoopMessages.Message> rejects = allOf(dave.received, CoopMessages.Type.LOBBY_REJECT);
        assertEquals(1, rejects.size(),
                "the fourth player must get one refusal, not silence: " + types(dave.received));
        String reason = CoopMessages.requiredPayloadString(rejects.get(0), "reason");
        // The direct in-game lobby words this refusal as "Lobby is full (3 guests)"; lobby_full is
        // the same verdict's token on the relay and pre-game-lobby paths. Either spelling proves
        // the seat math, and the assertion below is deliberately about the verdict, not the prose.
        String lower = reason.toLowerCase(Locale.ROOT);
        assertTrue(lower.contains("full") || lower.contains("lobby_full"),
                "the refusal must say the room is full: " + reason);
        assertEquals(CoopLobbyState.REJECTED, dave.session.connectionState(),
                "the fourth guest must be told it was refused");
        assertEquals(0, countOf(dave.received, CoopMessages.Type.LOBBY_ACCEPT),
                "the fourth player must never be accepted");
        assertEquals(0, countOf(dave.received, CoopMessages.Type.HANDSHAKE_RESULT),
                "the fourth player never reaches the handshake");
        assertEquals(0, countOf(dave.received, CoopMessages.Type.SEED_LOCK_REQUEST),
                "the fourth player never reaches the seed lock");
        assertEquals(3, harness.host.session.guestCount(),
                "the refusal must not evict or replace an admitted guest");
        assertEquals(sessionId, harness.host.session.sessionId(),
                "the running session id must survive the refusal");
        assertTrue(harness.host.net.sendToTargets.contains(dave.id),
                "the refusal must be addressed to the fourth player only");
        assertTrue(harness.host.net.broadcasts.stream()
                        .noneMatch(m -> m.type() == CoopMessages.Type.LOBBY_REJECT),
                "a full-lobby refusal must never be broadcast to the seated guests");
        assertEquals(0, countOf(alice.received, CoopMessages.Type.LOBBY_REJECT),
                "an admitted guest must not receive another player's refusal");
    }

    /**
     * One guest's link dies. The session, the other two players and their restores stay intact:
     * no kick is synthesised, no desync dialog is raised, and the two survivors can still exchange
     * a relayed mark.
     */
    @Test
    void oneGuestDisconnectingDoesNotDisturbTheOtherTwo() {
        Harness harness = new Harness(3);
        Rig alice = harness.guests.get(0);
        Rig bob = harness.guests.get(1);
        Rig carol = harness.guests.get(2);
        harness.exchange(4);

        harness.disconnect(bob);
        harness.exchange(2);

        assertTrue(harness.host.pump.gameplaySessionActiveForBridge(),
                "losing one of three links must not end the host's session");
        assertEquals(3, harness.host.session.guestCount(),
                "the dropped guest keeps its row through the per-peer grace window");
        assertTrue(allOf(harness.host.net.sent, CoopMessages.Type.SESSION_LEAVE).isEmpty(),
                "a disconnect must never be turned into a kick");
        for (Rig survivor : List.of(alice, carol)) {
            assertTrue(survivor.pump.gameplaySessionActiveForBridge(),
                    survivor.name + " must keep playing when another guest drops");
            assertNull(survivor.pump.desyncReasonForTest(),
                    survivor.name + " must not see a desync for somebody else's link");
            assertEquals(0, countOf(survivor.received, CoopMessages.Type.SESSION_LEAVE),
                    survivor.name + " must not be told to leave");
        }
        assertNull(harness.host.pump.desyncReasonForTest(),
                "a mid-session guest drop owes the host a grace window, not a desync dialog");
        assertEquals(0, countOf(harness.host.net.sent, CoopMessages.Type.SESSION_LEAVE));

        // The two survivors still share one session: a mark from Alice is relayed to Carol.
        harness.host.net.inbound.add(CoopMessages.mapMark(sessionOf(harness), 40L, CLOCK.get(),
                        "loc-harness", 10f, 20f, "Harness Mark", CLOCK.get(), alice.name)
                .withSenderId(alice.id));
        harness.exchange(1);
        assertTrue(allOf(carol.received, CoopMessages.Type.MAP_MARK).stream()
                        .anyMatch(m -> "Harness Mark".equals(
                                CoopMessages.parseMapMark(m).label())),
                "the two remaining guests must still be a working pair: " + types(carol.received));
    }

    /**
     * The host kicks one guest on purpose. The other two keep playing, the kicked one is told why
     * and stops dialling, and no survivor sees a desync.
     */
    @Test
    void kickingOneGuestLeavesTwoPlaying() {
        Harness harness = new Harness(3);
        Rig alice = harness.guests.get(0);
        Rig bob = harness.guests.get(1);
        Rig carol = harness.guests.get(2);
        harness.exchange(4);

        assertTrue(harness.host.pump.kickGuest(bob.id), "the host must be able to kick a seated guest");
        harness.deliverHostOutbox();
        bob.pump.advance(0f);
        bob.net.connected = false;

        assertFalse(bob.pump.gameplaySessionActiveForBridge(),
                "the kicked guest's session must be over on its side");
        CoopMessages.Message leave = lastOf(bob.received, CoopMessages.Type.SESSION_LEAVE);
        assertEquals(CoopNetPump.KICK_REASON, CoopMessages.parseSessionLeaveReason(leave));
        assertTrue(bob.net.stopReconnectingReasons.contains(CoopNetPump.KICK_REASON),
                "a kicked guest must stop walking back into the host's lobby");

        harness.exchange(2);

        assertTrue(harness.host.pump.gameplaySessionActiveForBridge(),
                "the host keeps playing with two guests");
        assertEquals(2, harness.host.session.guestCount());
        assertFalse(harness.host.session.guestIds().contains(bob.id),
                "the kicked guest must be out of the host's table");
        for (Rig survivor : List.of(alice, carol)) {
            assertTrue(survivor.pump.gameplaySessionActiveForBridge(),
                    survivor.name + " must keep playing after the kick");
            assertNull(survivor.pump.desyncReasonForTest(),
                    survivor.name + " must not be desynced because another guest was removed");
            assertEquals(0, countOf(survivor.received, CoopMessages.Type.SESSION_LEAVE),
                    survivor.name + " must not be kicked alongside " + bob.name);
        }
        assertNull(harness.host.pump.desyncReasonForTest(),
                "a deliberate kick is not a desync");
        assertEquals(1, harness.host.net.droppedGuests.size(),
                "only the kicked guest's link is closed: " + harness.host.net.droppedGuests);
        assertEquals(bob.id, harness.host.net.droppedGuests.get(0));
    }

    // ---- harness -------------------------------------------------------------------------------

    private static String sessionOf(Harness harness) {
        return harness.host.session.sessionId();
    }

    private static CoopGuestSnapshot snapshotFor(Rig guest, double credits) {
        CoopGuestSnapshot snapshot = new CoopGuestSnapshot();
        snapshot.setPlayerId(guest.id);
        snapshot.setPlayerName(guest.name);
        snapshot.setCampaignId(CAMPAIGN);
        snapshot.setSeedString(SEED_STRING);
        snapshot.setCapturedAtMillis(CLOCK.get());
        snapshot.setCredits(credits);
        return snapshot;
    }

    private static double creditsFor(String playerId) {
        if (playerId.endsWith("alice")) {
            return 11_000.0;
        }
        if (playerId.endsWith("bob")) {
            return 22_000.0;
        }
        return 33_000.0;
    }

    /**
     * One host pump plus N guest pumps, wired the way the real transport wires them: a guest's
     * frames go to the host stamped with that guest's id, and the host's frames go to every
     * attached guest (broadcast) or to the one guest a {@code sendTo} named.
     */
    private static final class Harness {
        final Rig host;
        final List<Rig> guests = new ArrayList<>();

        Harness(int guestCount) {
            FakeNet hostNet = new FakeNet(CoopConnectionRole.HOST, HOST_ID);
            CoopSessionState hostSession = new CoopSessionState(
                    TestSessions.sequencedIds("lobby-harness", HOST_ID, "session-harness"));
            hostSession.startHost(HOST_NAME);
            host = new Rig(HOST_ID, HOST_NAME, hostNet, hostSession, pump(hostNet, hostSession));

            String[][] players = {
                    {"guest-alice", "Alice"},
                    {"guest-bob", "Bob"},
                    {"guest-carol", "Carol"},
                    {"guest-dave", "Dave"},
            };
            for (int i = 0; i < guestCount; i++) {
                String id = players[i][0];
                String name = players[i][1];
                FakeNet net = new FakeNet(CoopConnectionRole.GUEST, id);
                CoopSessionState session = new CoopSessionState(() -> id);
                session.startGuest(name);
                guests.add(new Rig(id, name, net, session, pump(net, session)));
                // The real host attaches each accepted TCP link and learns the sender id from the
                // first frame. A host with maxGuests=3 has three such links; the fourth player in
                // the harness is the extra connection the full room refuses, so it is not in the
                // broadcast set even though the pump can still address a reject to it.
                if (i < 3) {
                    hostNet.attachedPeers.add(id);
                }
            }
        }

        /** Everyone speaks, then the host answers; repeat. */
        void exchange(int rounds) {
            for (int round = 0; round < rounds; round++) {
                for (Rig guest : guests) {
                    if (!guest.net.connected) {
                        continue;
                    }
                    guest.pump.advance(0f);
                    assertNoFrameFailure(guest);
                    for (Delivery delivery : guest.net.takeOutbox()) {
                        host.net.inbound.add(delivery.message().withSenderId(guest.id));
                    }
                }
                host.pump.advance(0f);
                assertNoFrameFailure(host);
                deliverHostOutbox();
            }
        }

        void deliverHostOutbox() {
            for (Delivery delivery : host.net.takeOutbox()) {
                if (delivery.target() == null) {
                    broadcast(delivery.message());
                    continue;
                }
                Rig target = guestById(delivery.target());
                // sendTo() on the real transport falls back to a broadcast when the id names no
                // live peer. Reproducing that here is what makes a stale unicast visible.
                if (target == null || !target.net.connected) {
                    broadcast(delivery.message());
                } else {
                    target.receive(delivery.message().withSenderId(host.id));
                }
            }
        }

        private void broadcast(CoopMessages.Message message) {
            for (Rig guest : guests) {
                // A broadcast is written to every attached link. The refused fourth player has a
                // connection the pump can address, but it is not one of the host's guest slots.
                if (guest.net.connected && host.net.attachedPeers.contains(guest.id)) {
                    guest.receive(message.withSenderId(host.id));
                }
            }
        }

        private Rig guestById(String id) {
            for (Rig guest : guests) {
                if (guest.id.equals(id)) {
                    return guest;
                }
            }
            return null;
        }

        void disconnect(Rig guest) {
            guest.net.connected = false;
            host.net.attachedPeers.remove(guest.id);
            // The transport names every proven link that went away; that event is what opens the
            // per-peer grace window instead of the aggregate single-peer teardown.
            host.net.droppedPeers.add(guest.id);
        }

        private static void assertNoFrameFailure(Rig rig) {
            assertEquals(0, rig.pump.frameFailureCount(),
                    rig.name + "'s pump frame threw; the harness is exercising a broken path");
        }
    }

    private static final class Rig {
        final String id;
        final String name;
        final FakeNet net;
        final CoopSessionState session;
        final CoopNetPump pump;
        final List<CoopMessages.Message> received = new ArrayList<>();

        Rig(String id, String name, FakeNet net, CoopSessionState session, CoopNetPump pump) {
            this.id = id;
            this.name = name;
            this.net = net;
            this.session = session;
            this.pump = pump;
        }

        void receive(CoopMessages.Message message) {
            received.add(message);
            net.inbound.add(message);
        }
    }

    private record Delivery(String target, CoopMessages.Message message) {
    }

    /**
     * The existing fake plus the two things a multi-guest wire needs: a queue of dropped-peer
     * events and a way to see which destination each outbound frame was written to.
     */
    private static final class FakeNet extends RecordingNetService {
        final String playerId;
        final Deque<String> droppedPeers = new ArrayDeque<>();
        final List<String> droppedGuests = new ArrayList<>();
        /** Messages written with send(), i.e. delivered to every attached peer. */
        final List<CoopMessages.Message> broadcasts = new ArrayList<>();
        private final List<Delivery> outbox = new ArrayList<>();

        FakeNet(CoopConnectionRole role, String playerId) {
            super(role);
            this.playerId = playerId;
        }

        @Override
        public int peerCapacity() {
            return role() == CoopConnectionRole.HOST ? 3 : 1;
        }

        @Override
        public void send(CoopMessages.Message message) {
            super.send(message);
            broadcasts.add(message);
            outbox.add(new Delivery(null, message));
        }

        @Override
        public void sendTo(String senderId, CoopMessages.Message message) {
            super.sendTo(senderId, message);
            outbox.add(new Delivery(senderId, message));
        }

        @Override
        public String pollDroppedPeer() {
            return droppedPeers.poll();
        }

        @Override
        public boolean dropGuest(String senderId, String reason) {
            droppedGuests.add(senderId);
            attachedPeers.remove(senderId);
            // Other links remain up, so the aggregate connection stays connected.
            return true;
        }

        List<Delivery> takeOutbox() {
            List<Delivery> drained = new ArrayList<>(outbox);
            outbox.clear();
            return drained;
        }
    }

    private static CoopNetPump pump(FakeNet net, CoopSessionState session) {
        return new CoopNetPump(net, session, CLOCK::get,
                () -> MANIFEST, () -> false,
                () -> new CoopSeedSync.SeedData(SEED, SEED_STRING, FINGERPRINT),
                () -> FINGERPRINT,
                () -> SEED_STRING,
                new CoopTimeLock(),
                () -> CAMPAIGN, ignored -> { }, () -> false, () -> "", () -> true);
    }

    private static final class AtomicClock {
        private long now;

        long get() {
            return now;
        }

        void set(long now) {
            this.now = now;
        }
    }

    private static int countOf(List<CoopMessages.Message> messages, CoopMessages.Type type) {
        return allOf(messages, type).size();
    }

    private static List<CoopMessages.Message> allOf(List<CoopMessages.Message> messages,
                                                    CoopMessages.Type type) {
        return messages.stream().filter(m -> m.type() == type).toList();
    }

    private static CoopMessages.Message lastOf(List<CoopMessages.Message> messages,
                                               CoopMessages.Type type) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).type() == type) {
                return messages.get(i);
            }
        }
        throw new AssertionError("no " + type + " in " + types(messages));
    }

    private static List<CoopMessages.Type> types(List<CoopMessages.Message> messages) {
        return messages.stream().map(CoopMessages.Message::type).toList();
    }
}

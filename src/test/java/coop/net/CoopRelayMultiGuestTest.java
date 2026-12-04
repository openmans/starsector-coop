package coop.net;

import coop.launcher.CoopRelayServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real {@link CoopRelayServer} plus real {@link CoopNetService} clients: one host, three
 * guests, one room. The pure room rules live in {@code CoopRelayRouterTest}; this test proves the
 * wiring the player actually gets — three bridges on one room, traffic that reaches only its own
 * peer, and a freed slot refilled for a replacement guest without restarting the host.
 */
class CoopRelayMultiGuestTest {

    private static final String ADDRESS = "coop.relayAddress";
    private static final String ROOM = "coop.relayRoom";
    private static final String TOKEN = "coop.relayToken";
    private static final int MAX_GUESTS = 3;

    private final List<CoopNetService> services = new ArrayList<>();
    private CoopRelayServer relay;

    @AfterEach
    void tearDown() {
        for (CoopNetService service : services) {
            service.shutdown();
        }
        services.clear();
        if (relay != null) {
            try {
                relay.close();
            } catch (Exception ignored) {
                // test cleanup
            }
            relay = null;
        }
        System.clearProperty(ADDRESS);
        System.clearProperty(ROOM);
        System.clearProperty(TOKEN);
        System.clearProperty(CoopNetStartupConfig.MAX_GUESTS_PROPERTY);
    }

    @Test
    void threeGuestsShareOneRelayRoomAndEachGetsOnlyItsOwnTraffic() throws Exception {
        startRelay("ROOM-3");
        CoopNetService host = startHost("host-1");
        CoopNetService guestA = connectGuest("guest-a");
        CoopNetService guestB = connectGuest("guest-b");
        CoopNetService guestC = connectGuest("guest-c");

        assertTrue(waitUntil(() -> host.isConnected() && guestA.isConnected()
                && guestB.isConnected() && guestC.isConnected(), 10_000L),
                "host + three guests must all be bridged through one room");
        assertEquals(MAX_GUESTS, host.peerCapacity());
        assertEquals(MAX_GUESTS, liveChannels(host), "one host socket per joined guest");
        assertTrue(host.relayTransportActive());
        assertTrue(guestA.relayTransportActive() && guestB.relayTransportActive()
                && guestC.relayTransportActive());

        // Host -> all: the host's broadcast is written to each of its three slots.
        host.send(CoopMessages.ping(null, host.nextSeq(), 1_000L));
        pump();
        assertPingFrom(guestA, "host-1", "guest A must receive the host's broadcast");
        assertPingFrom(guestB, "host-1", "guest B must receive the host's broadcast");
        assertPingFrom(guestC, "host-1", "guest C must receive the host's broadcast");

        // Guest -> host: only the host sees it.
        guestA.send(CoopMessages.ping(null, guestA.nextSeq(), 2_000L));
        pump();
        assertPingFrom(host, "guest-a", "the host must receive guest A's frame");
        assertNoMessage(guestB, "guest-b must never see a frame another guest sent");
        assertNoMessage(guestC, "guest C must never see a frame another guest sent");

        // Addressed by player id: now that the host has heard guest A, sendTo() is a unicast to
        // that slot rather than the broadcast fallback.
        host.sendTo("guest-a", CoopMessages.ping(null, host.nextSeq(), 2_500L));
        pump();
        assertPingFrom(guestA, "host-1", "sendTo(guest-a) must reach guest A");
        assertNoMessage(guestB, "an addressed frame must not be broadcast to guest B");
        assertNoMessage(guestC, "an addressed frame must not be broadcast to guest C");

        // Guest -> guest has no path at all: guest B's frame reaches the host and nobody else.
        guestB.send(CoopMessages.ping(null, guestB.nextSeq(), 3_000L));
        pump();
        assertPingFrom(host, "guest-b", "the host must receive guest B's frame");
        assertNoMessage(guestA, "guest A must never see a frame addressed to the host");
        assertNoMessage(guestC, "guest C must never see a frame addressed to the host");
    }

    @Test
    void aFreedSlotIsRefilledSoAReplacementGuestCanJoinWithoutRestartingTheHost() throws Exception {
        startRelay("ROOM-REFILL");
        CoopNetService host = startHost("host-1");
        CoopNetService guestA = connectGuest("guest-a");
        CoopNetService guestB = connectGuest("guest-b");
        CoopNetService guestC = connectGuest("guest-c");
        assertTrue(waitUntil(() -> liveChannels(host) == MAX_GUESTS, 10_000L),
                "all three slots start bridged");

        // A real quit: shutdown() clears the role, so this guest does not redial and genuinely
        // frees its slot rather than racing the replacement for it.
        guestB.shutdown();
        services.remove(guestB);
        assertTrue(waitUntil(() -> liveChannels(host) == MAX_GUESTS - 1, 10_000L),
                "the host must notice the dropped bridge and free that slot");

        // The host refills the relay slot on its own; a replacement then joins it. Without the
        // refill the relay would answer lobby_full forever, because the room now has no unclaimed
        // host socket.
        CoopNetService replacement = connectReplacementWhenRefilled("guest-d");

        assertTrue(replacement.isConnected());
        assertTrue(waitUntil(() -> liveChannels(host) == MAX_GUESTS, 10_000L),
                "the refilled slot must be bridged to the replacement, alongside the two survivors");
        assertTrue(guestA.isConnected(), "the first survivor must keep its bridge");
        assertTrue(guestC.isConnected(), "the second survivor must keep its bridge");

        replacement.send(CoopMessages.ping(null, replacement.nextSeq(), 4_000L));
        pump();
        assertPingFrom(host, "guest-d", "the host must see the replacement's frames on the new slot");
        assertNoMessage(guestA, "the replacement must not be bridged into a survivor's stream");
    }

    private void startRelay(String room) throws Exception {
        relay = new CoopRelayServer(0);
        relay.startAsync();
        System.setProperty(ADDRESS, "127.0.0.1:" + relay.boundPort());
        System.setProperty(ROOM, room);
        System.setProperty(TOKEN, "tok-3");
        System.setProperty(CoopNetStartupConfig.MAX_GUESTS_PROPERTY, Integer.toString(MAX_GUESTS));
    }

    private CoopNetService startHost(String playerId) {
        CoopNetService host = new CoopNetService();
        services.add(host);
        host.setLocalSenderId(playerId);
        host.startHost(0);
        return host;
    }

    private CoopNetService connectGuest(String playerId) {
        CoopNetService guest = new CoopNetService();
        services.add(guest);
        guest.setLocalSenderId(playerId);
        guest.connect("relay-is-the-wire", 7777);
        return guest;
    }

    /**
     * Retries until the host's refilled relay slot exists. A join that lands before the refill is
     * answered {@code lobby_full}, which is the same refusal a full room gives; the test treats it
     * as "not yet" and tries again.
     */
    private CoopNetService connectReplacementWhenRefilled(String playerId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        String last = "";
        while (System.currentTimeMillis() < deadline) {
            CoopNetService candidate = new CoopNetService();
            candidate.setLocalSenderId(playerId);
            try {
                candidate.connect("relay-is-the-wire", 7777);
                services.add(candidate);
                return candidate;
            } catch (CoopNetService.RelayRefusalException ex) {
                last = ex.relayReason();
                candidate.shutdown();
                pump();
                Thread.sleep(100L);
            }
        }
        throw new AssertionError("the relay never refilled the dropped slot: " + last);
    }

    private int liveChannels(CoopNetService service) {
        int live = 0;
        for (int slot = 0; slot < service.peerCapacity(); slot++) {
            if (service.peerForTest(slot).channelLive()) {
                live++;
            }
        }
        return live;
    }

    /** One "campaign frame" for every service: poll, flush, keepalive. */
    private void pump() {
        for (CoopNetService service : services) {
            service.flushOutbound();
        }
    }

    private boolean waitUntil(BooleanSupplier condition, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            pump();
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20L);
        }
        pump();
        return condition.getAsBoolean();
    }

    private static void assertPingFrom(CoopNetService receiver, String senderId, String message)
            throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            CoopMessages.Message inbound = receiver.pollInbound();
            if (inbound != null && inbound.type() == CoopMessages.Type.PING) {
                assertEquals(senderId, inbound.senderId(), message);
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError(message + " (no PING from " + senderId + ")");
    }

    /**
     * Nothing at all may arrive for a guest while another guest's frame is being routed. The
     * service auto-queues nothing in this window: only real bytes on this guest's own bridge can
     * produce an inbound message.
     */
    private void assertNoMessage(CoopNetService receiver, String message) throws Exception {
        long deadline = System.currentTimeMillis() + 300L;
        while (System.currentTimeMillis() < deadline) {
            pump();
            CoopMessages.Message inbound = receiver.pollInbound();
            assertNull(inbound, message);
            Thread.sleep(10L);
        }
    }
}

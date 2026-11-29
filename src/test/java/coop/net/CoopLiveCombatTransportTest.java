package coop.net;

import com.fs.starfarer.api.Global;
import coop.combat.live.CoopLiveCombatAuthority;
import coop.combat.live.CoopLiveCombatSession;
import coop.session.CoopSessionState;
import coop.testing.RecordingNetService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5-2 M1: the live-combat transport's addressing contract, driven through the real
 * {@link CoopNetPump#liveCombatTransport()} against {@link RecordingNetService}.
 *
 * <p>What has to hold before three players can share one battle:
 * <ul>
 *   <li>an addressed frame is handed to {@code sendTo}/{@code sendDatagramTo} with exactly the named
 *       peer, so no other client's socket is fed;</li>
 *   <li>the pre-R5 two-argument forms still take the 1:1 path - partner-unicast on a host, broadcast
 *       otherwise - byte for byte.</li>
 * </ul>
 * The socket itself is the fake's business: what is pinned here is the routing decision the pump
 * makes, which is the whole of the M1 change.
 */
class CoopLiveCombatTransportTest {

    @BeforeEach
    void stubSettings() {
        Global.setSettings(coop.testing.ApiProxies.whiteSettings());
    }

    @AfterEach
    void clearStatics() {
        // The pump installs itself as the HUD's session intel feed; a leaked one would answer for
        // the next test's session.
        coop.ui.CoopSessionIntelFeed.uninstall();
        Global.setSector(null);
    }

    @Test
    void addressedTcpReachesOnlyTheNamedPeer() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopLiveCombatAuthority.Transport wire = pumpFor(service).liveCombatTransport();

        wire.sendTcp("guest-b", CoopMessages.Type.COMBAT_SPAWN, "CS|b");
        wire.sendTcp("guest-c", CoopMessages.Type.COMBAT_EVENT, "CE|c");

        assertEquals(List.of("guest-b", "guest-c"), service.sendToTargets,
                "each addressed frame must be unicast to exactly its own peer, in order");
        assertEquals(2, service.sent.size(), "an addressed frame travels once, not once per client");
        assertEquals(CoopMessages.Type.COMBAT_SPAWN, service.sent.get(0).type());
        assertTrue(service.sent.get(0).payloadJson().contains("CS|b"));
        assertTrue(service.sent.get(1).payloadJson().contains("CE|c"));
    }

    @Test
    void addressedUdpReachesOnlyTheNamedPeer() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopLiveCombatAuthority.Transport wire = pumpFor(service).liveCombatTransport();

        wire.sendUdp("guest-b", CoopMessages.Type.COMBAT_STATE, "SS|b", 5_000L);
        wire.sendUdp("guest-c", CoopMessages.Type.COMBAT_STATE, "SS|c", 5_100L);

        assertEquals(List.of("guest-b", "guest-c"), service.datagramTargets,
                "each addressed datagram must be queued for exactly its own peer");
        assertEquals(2, service.datagrams.size());
        assertTrue(service.datagrams.get(0).contains("SS|b"));
        assertTrue(service.datagrams.get(1).contains("SS|c"));
    }

    @Test
    void legacyFormsStillTakeTheOneToOnePath() throws Exception {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNetPump pump = pumpFor(service);
        CoopLiveCombatAuthority.Transport wire = pump.liveCombatTransport();

        // Armed 1:1: the unaddressed form must go to the partner, exactly as before R5-2.
        CoopLiveCombatSession session = liveCombatSessionOf(pump);
        session.armAuthorityForPartner("guest-a", "Alice");

        wire.sendTcp(CoopMessages.Type.COMBAT_SPAWN, "CS|a");
        wire.sendUdp(CoopMessages.Type.COMBAT_STATE, "SS|a", 5_000L);

        assertEquals(List.of("guest-a"), service.sendToTargets,
                "the 1:1 TCP form must still unicast the armed partner");
        // The 1:1 UDP stream has always gone through the broadcast primitive: sendDatagram feeds
        // every peer's queue, which with one guest is the same packet. Keeping that exact path is
        // the point of "no behaviour change"; only the addressed overload takes sendDatagramTo.
        assertEquals(List.of(), service.datagramTargets,
                "the 1:1 UDP form must stay on the pre-R5 broadcast primitive");
        assertEquals(1, service.sent.size());
        assertEquals(1, service.datagrams.size());
    }

    @Test
    void unarmedLegacyFormsBroadcastRatherThanNameAPeer() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopLiveCombatAuthority.Transport wire = pumpFor(service).liveCombatTransport();

        wire.sendTcp(CoopMessages.Type.COMBAT_SPAWN, "CS|x");
        wire.sendUdp(CoopMessages.Type.COMBAT_STATE, "SS|x", 5_000L);

        assertEquals(List.of(), service.sendToTargets);
        assertEquals(List.of(), service.datagramTargets);
        assertEquals(1, service.sent.size(), "the frame still leaves through the socket");
        assertEquals(1, service.datagrams.size());
    }

    /**
     * The transport interface's default bodies are the compatibility promise: every fake and every
     * existing transport that knows only the two-argument forms keeps compiling and keeps receiving
     * addressed traffic on its broadcast seam.
     */
    @Test
    void transportDefaultsForwardTheAddressedFormToTheBroadcastSeam() {
        BroadcastOnlyTransport wire = new BroadcastOnlyTransport();

        wire.sendTcp("guest-b", CoopMessages.Type.COMBAT_SPAWN, "CS|b");
        wire.sendUdp("guest-b", CoopMessages.Type.COMBAT_STATE, "SS|b", 7_000L);

        assertEquals(List.of(CoopMessages.Type.COMBAT_SPAWN, CoopMessages.Type.COMBAT_STATE),
                wire.types);
        assertEquals(List.of("CS|b"), wire.tcpBodies);
        assertEquals(List.of("SS|b"), wire.udpBodies);
        assertEquals(List.of(7_000L), wire.udpStamps);
    }

    // ---- plumbing -------------------------------------------------------------------------------

    /** A pump whose session state carries an id, because live-combat TCP bodies require one. */
    private static CoopNetPump pumpFor(RecordingNetService service) {
        CoopSessionState state = new CoopSessionState(() -> "id") {
            @Override
            public synchronized String sessionId() {
                return "session-live-test";
            }
        };
        return new CoopNetPump(service, state, () -> 5_000L);
    }

    /** The pump opens its live-combat session in its constructor; the 1:1 arming lives on it. */
    private static CoopLiveCombatSession liveCombatSessionOf(CoopNetPump pump) throws Exception {
        Field field = CoopNetPump.class.getDeclaredField("liveCombatSession");
        field.setAccessible(true);
        return (CoopLiveCombatSession) field.get(pump);
    }

    /** Implements only the pre-R5 methods, as every existing transport does. */
    private static final class BroadcastOnlyTransport implements CoopLiveCombatAuthority.Transport {
        final List<CoopMessages.Type> types = new java.util.ArrayList<>();
        final List<String> tcpBodies = new java.util.ArrayList<>();
        final List<String> udpBodies = new java.util.ArrayList<>();
        final List<Long> udpStamps = new java.util.ArrayList<>();

        @Override
        public void sendTcp(CoopMessages.Type type, String body) {
            types.add(type);
            tcpBodies.add(body);
        }

        @Override
        public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
            types.add(type);
            udpBodies.add(body);
            udpStamps.add(nowMillis);
        }
    }
}

package coop.net;

import com.fs.starfarer.api.Global;
import coop.session.CoopSessionState;
import coop.testing.ApiProxies;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import coop.trade.CoopTradeSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.6 pump wiring: a trade request travels over {@code TRADE_SYNC} and needs no docking, no shared
 * system and no proximity — the dialog is opened by the frame, not by an interaction target.
 *
 * <p>Also pins the two rules that keep a replaced trade from splitting: a new trade id retires the
 * old session with an ABORT the partner can act on, and the frame tick re-sends whatever phase the
 * partner has not acknowledged. Both live in the pump, so they are tested through the real
 * {@code handleTradeSync} dispatch and the real outbound recording.
 */
class CoopTradePumpTest {

    private static final String GUEST = "guest-player";
    private static final String HOST = "host-player";

    private RecordingNetService service;
    private CoopSessionState session;
    private CoopNetPump pump;

    @BeforeEach
    void setUp() {
        Global.setSettings(ApiProxies.whiteSettings());
        coop.ui.CoopHudNotice.clear();
        session = TestSessions.activeHostSession();
        service = new RecordingNetService(CoopConnectionRole.HOST);
        pump = new CoopNetPump(service, session, () -> 5_000L);
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
    }

    private void inbound(String body) {
        pump.handleTradeSync(CoopMessages.tradeSync(session.sessionId(), service.nextSeq(),
                1_000L, body));
    }

    private void open(String tradeId) {
        inbound(CoopTradeSession.encodeOffer(tradeId, GUEST, "OPEN",
                CoopTradeSession.Offer.EMPTY));
    }

    /** Every trade frame this pump handed to the transport, decoded. */
    private List<CoopTradeSession.WireFrame> sentTrades() {
        List<CoopTradeSession.WireFrame> out = new ArrayList<>();
        for (CoopMessages.Message message : service.sent) {
            if (message.type() != CoopMessages.Type.TRADE_SYNC) {
                continue;
            }
            CoopTradeSession.WireFrame frame =
                    CoopTradeSession.decodeOffer(CoopMessages.parseBody(message));
            assertNotNull(frame, "the pump must only send decodable trade frames");
            out.add(frame);
        }
        return out;
    }

    // ---- R8.6: a request at a distance ---------------------------------------------------------

    @Test
    void aTradeRequestFromThePartnerOpensWithoutDockingOrProximity() {
        open("trade-distance-1");

        CoopTradeSession active = pump.activeTradeSessionForTest();
        assertNotNull(active, "the OPEN frame must create the session, not a docking check");
        assertEquals("trade-distance-1", active.tradeId());
        assertEquals(GUEST, active.initiatorId());
        assertEquals(HOST, active.partnerId());
        assertEquals(CoopTradeSession.State.OPEN, active.state());
    }

    @Test
    void offersTravelBothWaysOverTheDistanceTrade() {
        open("trade-distance-2");
        // The host never docks, never sees a market: only the frame lands.
        inbound(CoopTradeSession.encodeOffer("trade-distance-2", GUEST,
                "OFFER", new CoopTradeSession.Offer(7_500L, List.of(), List.of(), List.of(),
                        false, false)));

        CoopTradeSession active = pump.activeTradeSessionForTest();
        assertNotNull(active);
        assertEquals(7_500L, active.offerOf(GUEST).credits());
    }

    // ---- a replaced trade is retired, never silently dropped -----------------------------------

    @Test
    void aDifferentTradeIdRetiresTheOldTradeWithAnAbort() {
        open("trade-old");
        open("trade-new");

        CoopTradeSession active = pump.activeTradeSessionForTest();
        assertNotNull(active);
        assertEquals("trade-new", active.tradeId());

        CoopTradeSession.WireFrame abort = null;
        for (CoopTradeSession.WireFrame frame : sentTrades()) {
            if (CoopTradeSession.ACTION_ABORT.equals(frame.action())
                    && "trade-old".equals(frame.tradeId())) {
                abort = frame;
            }
        }
        assertNotNull(abort, "the previous partner must be told the old trade is off");
        assertEquals(HOST, abort.playerId());
        assertEquals("superseded", abort.reason());
    }

    // ---- the frame tick repeats what the partner has not acknowledged --------------------------

    @Test
    void theFrameTickRepeatsAnUnacknowledgedConfirm() {
        CoopTradeSession manual = new CoopTradeSession("trade-tick", HOST, GUEST);
        manual.updateOfferDetailed(HOST, 4_000L, List.of(), List.of());
        assertTrue(manual.lock(HOST));
        assertTrue(manual.lock(GUEST));
        assertTrue(manual.localConfirm(HOST, new AlwaysReady()).size() >= 1);
        pump.setActiveTradeSessionForTest(manual);

        pump.tickTradeSessionForTest();

        CoopTradeSession.WireFrame repeat = null;
        for (CoopTradeSession.WireFrame frame : sentTrades()) {
            if (CoopTradeSession.ACTION_CONFIRM.equals(frame.action())) {
                repeat = frame;
            }
        }
        assertNotNull(repeat, "the pump must repeat the phase the partner has not acknowledged");
        assertEquals("trade-tick", repeat.tradeId());
        assertEquals(HOST, repeat.playerId());
        assertEquals(4_000L, repeat.offer().credits());
    }

    @Test
    void aSettledTradeSendsNothingOnTheFrameTick() {
        CoopTradeSession manual = new CoopTradeSession("trade-quiet", HOST, GUEST);
        manual.updateOfferDetailed(HOST, 1_000L, List.of(), List.of());
        manual.updateOfferDetailed(GUEST, 0L, List.of(), List.of());
        manual.lock(HOST);
        manual.lock(GUEST);
        // Both sides' confirm and ready phases, in the order the partner's frames really arrive.
        manual.localConfirm(HOST, new AlwaysReady());
        manual.onRemote(GUEST, CoopTradeSession.ACTION_CONFIRM, "", manual.offerOf(GUEST),
                manual.offersDigest(), new AlwaysReady());
        manual.onRemote(GUEST, CoopTradeSession.ACTION_READY, "", manual.offerOf(GUEST),
                manual.offersDigest(), new AlwaysReady());
        manual.onRemote(GUEST, CoopTradeSession.ACTION_COMMITTED, "", manual.offerOf(GUEST),
                manual.offersDigest(), new AlwaysReady());
        manual.onRemote(GUEST, CoopTradeSession.ACTION_ACK, "", manual.offerOf(GUEST),
                manual.offersDigest(), new AlwaysReady());
        assertEquals(CoopTradeSession.State.COMMITTED, manual.state());
        pump.setActiveTradeSessionForTest(manual);

        pump.tickTradeSessionForTest();

        assertTrue(sentTrades().isEmpty(),
                "a settled trade must not keep the wire busy: " + sentTrades());
    }

    /** A bridge that validates and applies nothing: enough to drive the phase machine. */
    private static final class AlwaysReady implements CoopTradeSession.TradeBridge {
        @Override
        public boolean prepare(String localPlayerId, String partnerId,
                               CoopTradeSession.Offer outgoing, CoopTradeSession.Offer incoming) {
            return true;
        }

        @Override
        public boolean commit(String localPlayerId, String partnerId,
                              CoopTradeSession.Offer outgoing, CoopTradeSession.Offer incoming) {
            return true;
        }

        @Override
        public void rollback() {
        }

        @Override
        public String failureReason() {
            return "";
        }
    }
}

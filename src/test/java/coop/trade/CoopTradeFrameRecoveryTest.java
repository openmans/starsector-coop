package coop.trade;

import coop.trade.CoopTradeFakes.FakeFleet;
import coop.trade.CoopTradeSession.CargoItem;
import coop.trade.CoopTradeSession.Offer;
import coop.trade.CoopTradeSession.ShipTransfer;
import coop.trade.CoopTradeSession.State;
import coop.trade.CoopTradeSession.WireFrame;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static coop.trade.CoopTradeSession.ACTION_ABORT;
import static coop.trade.CoopTradeSession.ACTION_ACK;
import static coop.trade.CoopTradeSession.ACTION_COMMITTED;
import static coop.trade.CoopTradeSession.ACTION_CONFIRM;
import static coop.trade.CoopTradeSession.ACTION_LOCK;
import static coop.trade.CoopTradeSession.ACTION_OFFER;
import static coop.trade.CoopTradeSession.ACTION_READY;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R3 lost-frame recovery: what happens to a two-phase trade when one phase frame never reaches the
 * partner.
 *
 * <p>Each test drops exactly one frame out of the {@code TRADE_SYNC} stream — the same thing a
 * reconnect that wipes the outbound queue, a cap eviction or a link that dies mid-write does — and
 * then proves the protocol either recovers through
 * {@link CoopTradeSession#unacknowledgedPhaseFrame} or refuses the trade outright. No test may end
 * with one fleet holding a half the other never gave: that is the failure the two-phase handshake
 * exists to prevent.
 */
class CoopTradeFrameRecoveryTest {

    private static final String TRADE_ID = "trade-r3-lost";

    /** One player: its own fleet, session and engine half. */
    private static final class Party {
        final String id;
        final FakeFleet fleet;
        final CoopTradeSession session;
        final CoopTradeTransfer bridge;

        Party(String localId, FakeFleet fleet) {
            this.id = localId;
            this.fleet = fleet;
            this.bridge = new CoopTradeTransfer(fleet);
            this.session = new CoopTradeSession(TRADE_ID, "host", "guest");
        }
    }

    /**
     * FIFO hop between the two machines that can lose one frame on purpose. It decodes every body
     * exactly as the pump does and carries the digest through, so the tests exercise the real wire.
     */
    private static final class LossyLink {
        final Party a;
        final Party b;
        final Deque<String[]> queue = new ArrayDeque<>();
        /** Action whose next frame from {@code dropFrom} is discarded instead of delivered. */
        String dropAction = "";
        String dropFrom = "";
        boolean dropped;

        LossyLink(Party a, Party b) {
            this.a = a;
            this.b = b;
        }

        /** Drops the first {@code action} frame this party produces from now on. */
        void loseOnce(String fromId, String action) {
            dropFrom = fromId;
            dropAction = action;
            dropped = false;
        }

        void send(Party from, List<String> frames) {
            for (String frame : frames) {
                WireFrame decoded = CoopTradeSession.decodeOffer(frame);
                assertNotNull(decoded, "every trade frame must decode");
                if (!dropped && from.id.equals(dropFrom)
                        && actionMatches(dropAction, decoded.action())) {
                    dropped = true;
                    continue;
                }
                queue.add(new String[]{from.id, frame});
            }
        }

        private static boolean actionMatches(String expected, String actual) {
            return expected.equals(actual)
                    || (ACTION_ABORT.equals(expected)
                    && CoopTradeSession.ACTION_CANCEL.equals(actual));
        }

        /** Delivers every queued frame, including the ones the answers produce. */
        void pump() {
            int guard = 0;
            while (!queue.isEmpty() && guard++ < 64) {
                String[] next = queue.poll();
                Party from = a.id.equals(next[0]) ? a : b;
                Party to = from == a ? b : a;
                WireFrame frame = CoopTradeSession.decodeOffer(next[1]);
                assertNotNull(frame, "every trade frame must decode");
                send(to, to.session.onRemote(from.id, frame.action(), frame.reason(),
                        frame.offer(), frame.pairDigest(), to.bridge));
            }
            assertTrue(queue.isEmpty(), "the handshake must settle");
        }
    }

    private static void offer(Party party, LossyLink link, long credits, List<CargoItem> cargo,
                              List<ShipTransfer> ships) {
        party.session.updateOfferDetailed(party.id, credits, cargo, ships);
        link.send(party, List.of(CoopTradeSession.encodeOffer(
                TRADE_ID, party.id, ACTION_OFFER, party.session.offerOf(party.id))));
        link.pump();
    }

    private static void lock(Party party, LossyLink link) {
        party.session.lock(party.id);
        link.send(party, List.of(CoopTradeSession.encodeOffer(
                TRADE_ID, party.id, ACTION_LOCK, party.session.offerOf(party.id))));
        link.pump();
    }

    private static void confirm(Party party, LossyLink link) {
        link.send(party, party.session.localConfirm(party.id, party.bridge));
        link.pump();
    }

    /** Feeds one frame straight into a session, exactly as the pump's dispatch does. */
    private static List<String> deliver(Party to, String wire) {
        WireFrame frame = CoopTradeSession.decodeOffer(wire);
        assertNotNull(frame, "a repeated frame must still decode");
        return to.session.onRemote(frame.playerId(), frame.action(), frame.reason(),
                frame.offer(), frame.pairDigest(), to.bridge);
    }

    private static Party host(FakeFleet fleet) {
        return new Party("host", fleet);
    }

    private static Party guest(FakeFleet fleet) {
        return new Party("guest", fleet);
    }

    /** A bridge whose validation always refuses with a fixed reason. */
    private static final class RefusingBridge implements CoopTradeSession.TradeBridge {
        private final String reason;

        RefusingBridge(String reason) {
            this.reason = reason;
        }

        @Override
        public boolean prepare(String localPlayerId, String partnerId, Offer outgoing,
                               Offer incoming) {
            return false;
        }

        @Override
        public boolean commit(String localPlayerId, String partnerId, Offer outgoing,
                              Offer incoming) {
            return false;
        }

        @Override
        public void rollback() {
        }

        @Override
        public String failureReason() {
            return reason;
        }
    }

    // ---- tests ---------------------------------------------------------------------------------

    /**
     * The frame that matters most: the applying side's COMMITTED. Without a repeat the other client
     * stays applied-but-READY — its dialog never closes, and one cancel there rolls back a trade the
     * partner has already finished.
     */
    @Test
    void aDroppedCommittedFrameIsRepeatedUntilThePartnerAcknowledges() {
        Party host = host(new FakeFleet(50_000L).withShip("h-1"));
        Party guest = guest(new FakeFleet(1_000L).withCargo("supplies", 20));
        LossyLink link = new LossyLink(host, guest);

        offer(host, link, 5_000L, List.of(), List.of(CoopTradeFakes.transfer("h-1")));
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 20)), List.of());
        lock(host, link);
        lock(guest, link);

        // The host's COMMITTED is the frame that goes missing.
        link.loseOnce("host", ACTION_COMMITTED);
        confirm(host, link);
        confirm(guest, link);
        assertTrue(link.dropped, "the test must actually have dropped the frame");

        assertEquals(State.COMMITTED, host.session.state());
        assertEquals(State.READY, guest.session.state(),
                "the guest applied but never heard that the host did");
        assertTrue(guest.session.isApplied("guest"));
        // Both halves are applied; the divergence is the phase, and that is what the repeat closes.
        assertEquals(6_000L, guest.fleet.credits());
        assertEquals(1, guest.fleet.roster.size());

        String repeat = host.session.unacknowledgedPhaseFrame("host");
        assertNotNull(repeat, "the host must keep offering its COMMITTED");
        assertEquals(ACTION_COMMITTED, CoopTradeSession.decodeOffer(repeat).action());

        // The repeat lands: the guest finishes, and its ACK retires the host's repeat.
        List<String> answers = deliver(guest, repeat);
        assertEquals(State.COMMITTED, guest.session.state());
        assertEquals(1, answers.size(), "one ACK for the COMMITTED that finally arrived");
        assertEquals(ACTION_ACK, CoopTradeSession.decodeOffer(answers.get(0)).action());

        deliver(host, answers.get(0));
        assertNull(host.session.unacknowledgedPhaseFrame("host"),
                "the ACK is what tells the host to stop repeating");

        // Both fleets hold exactly the deal, once.
        assertEquals(45_000L, host.fleet.credits());
        assertEquals(0, host.fleet.roster.size());
        assertEquals(20, host.fleet.commodityQuantity("supplies"));
        assertEquals(6_000L, guest.fleet.credits());
        assertEquals(0, guest.fleet.commodityQuantity("supplies"));
        assertEquals(1, guest.fleet.roster.size());
    }

    /** A dropped READY leaves the partner unable to prepare; the repeat is what lets it start. */
    @Test
    void aDroppedReadyFrameIsRepeatedUntilThePartnerCanPrepare() {
        Party host = host(new FakeFleet(50_000L));
        Party guest = guest(new FakeFleet(0L).withCargo("supplies", 5));
        LossyLink link = new LossyLink(host, guest);

        offer(host, link, 2_000L, List.of(), List.of());
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 5)), List.of());
        lock(host, link);
        lock(guest, link);

        link.loseOnce("host", ACTION_READY);
        confirm(host, link);
        confirm(guest, link);
        assertTrue(link.dropped, "the test must actually have dropped the frame");

        // The host applied its half; the guest is still LOCKED, because the gate it is missing is the
        // host's READY. That is a half-applied trade, and the repeat is what closes it.
        assertEquals(State.READY, host.session.state());
        assertEquals(State.LOCKED, guest.session.state());
        assertTrue(host.session.isApplied("host"));
        assertFalse(guest.session.isApplied("guest"));
        assertEquals(48_000L, host.fleet.credits(), "the host's half ran: it paid");
        assertEquals(5, host.fleet.commodityQuantity("supplies"), "and it received");
        assertEquals(0L, guest.fleet.credits(), "the guest's half did not run");
        assertEquals(5, guest.fleet.commodityQuantity("supplies"));

        String repeat = host.session.unacknowledgedPhaseFrame("host");
        assertNotNull(repeat, "the host prepared, so its READY is still owed");
        assertEquals(ACTION_READY, CoopTradeSession.decodeOffer(repeat).action());

        // The repeat lets the guest prepare, and the handshake then settles on its own.
        link.send(guest, deliver(guest, repeat));
        link.pump();

        assertEquals(State.COMMITTED, host.session.state());
        assertEquals(State.COMMITTED, guest.session.state());
        assertEquals(48_000L, host.fleet.credits());
        assertEquals(5, host.fleet.commodityQuantity("supplies"));
        assertEquals(2_000L, guest.fleet.credits());
        assertEquals(0, guest.fleet.commodityQuantity("supplies"));
    }

    /** A dropped ABORT must keep travelling: the other side is otherwise still able to confirm. */
    @Test
    void aDroppedAbortFrameIsRepeatedSoThePartnerNeverApplies() {
        Party host = host(new FakeFleet(50_000L));
        Party guest = guest(new FakeFleet(1_000L).withCargo("supplies", 20));
        LossyLink link = new LossyLink(host, guest);

        // A ship the guest does not own: its own prepare refuses the whole deal.
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 20)),
                List.of(CoopTradeFakes.transfer("ghost")));
        offer(host, link, 5_000L, List.of(), List.of());
        lock(host, link);
        lock(guest, link);

        link.loseOnce("guest", ACTION_ABORT);
        confirm(host, link);
        confirm(guest, link);
        assertTrue(link.dropped, "the test must actually have dropped the frame");

        assertEquals(State.CANCELLED, guest.session.state());
        assertEquals(State.LOCKED, host.session.state(),
                "the host never heard about the refusal and must not apply anything");
        assertEquals(50_000L, host.fleet.credits());
        assertEquals(20, guest.fleet.commodityQuantity("supplies"));

        String repeat = guest.session.unacknowledgedPhaseFrame("guest");
        assertNotNull(repeat, "the abort is still owed to the partner");
        assertEquals(ACTION_ABORT, CoopTradeSession.decodeOffer(repeat).action());

        List<String> answers = deliver(host, repeat);
        assertEquals(State.CANCELLED, host.session.state());
        assertEquals("prepare-failed:ship-not-in-fleet:ghost", host.session.cancelReason());
        assertEquals(1, answers.size(), "the abort is echoed once so the sender can stop");
        assertEquals(ACTION_ABORT, CoopTradeSession.decodeOffer(answers.get(0)).action());

        // The echo retires the guest's repeat, and neither fleet moved.
        deliver(guest, answers.get(0));
        assertNull(guest.session.unacknowledgedPhaseFrame("guest"));
        assertEquals(50_000L, host.fleet.credits());
        assertEquals(1_000L, guest.fleet.credits());
        assertEquals(20, guest.fleet.commodityQuantity("supplies"));
        assertEquals(0, host.fleet.commodityQuantity("supplies"));
        assertFalse(guest.bridge.hasPendingChanges());
        assertFalse(host.bridge.hasPendingChanges());
    }

    /**
     * A dropped LOCK looks like "the partner never locked" to a side that is still in OPEN — and that
     * side cannot ask for the missing frame, because it does not know one exists. The locked side
     * repeats its own LOCK until the confirm phase starts, which is what un-sticks the trade.
     */
    @Test
    void aDroppedLockFrameIsRepeatedSoTheTradeStillStarts() {
        Party host = host(new FakeFleet(10_000L));
        Party guest = guest(new FakeFleet(0L).withCargo("fuel", 10));
        LossyLink link = new LossyLink(host, guest);

        offer(host, link, 1_000L, List.of(), List.of());
        offer(guest, link, 0L, List.of(new CargoItem("fuel", 10)), List.of());

        // The guest locks, but the host never hears it.
        link.loseOnce("guest", ACTION_LOCK);
        lock(host, link);
        lock(guest, link);
        assertTrue(link.dropped, "the test must actually have dropped the frame");

        assertEquals(State.OPEN, host.session.state(), "the host is missing the guest's lock");
        assertEquals(State.LOCKED, guest.session.state());

        String repeat = guest.session.unacknowledgedPhaseFrame("guest");
        assertNotNull(repeat, "the guest's lock is unacknowledged, so it must be repeated");
        assertEquals(ACTION_LOCK, CoopTradeSession.decodeOffer(repeat).action());

        assertTrue(deliver(host, repeat).isEmpty());
        assertEquals(State.LOCKED, host.session.state());
        assertTrue(host.session.offerOf("guest").locked());
    }

    /**
     * The one loss that cannot be repaired by repeating a phase: the guest's last OFFER. Its confirm
     * carries a digest of both offers, the host's copy is stale, and the mismatch must refuse the
     * trade <em>before</em> either fleet is touched.
     */
    @Test
    void divergedOffersAbortBeforeAnythingMoves() {
        Party host = host(new FakeFleet(50_000L).withCargo("supplies", 100));
        Party guest = guest(new FakeFleet(1_000L).withCargo("supplies", 20));
        LossyLink link = new LossyLink(host, guest);

        // The host sees the guest's old offer (5 supplies); the new one (20) never arrives.
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 5)), List.of());
        offer(host, link, 5_000L, List.of(), List.of());
        link.loseOnce("guest", ACTION_OFFER);
        guest.session.updateOfferDetailed("guest", 0L, List.of(new CargoItem("supplies", 20)),
                List.of());
        link.send(guest, List.of(CoopTradeSession.encodeOffer(
                TRADE_ID, "guest", ACTION_OFFER, guest.session.offerOf("guest"))));
        link.pump();
        assertTrue(link.dropped, "the test must actually have dropped the frame");
        assertEquals(5, host.session.offerOf("guest").cargo().get(0).quantity());

        lock(host, link);
        lock(guest, link);
        confirm(host, link);
        confirm(guest, link);

        assertEquals(State.CANCELLED, host.session.state());
        assertEquals(State.CANCELLED, guest.session.state());
        assertTrue(host.session.cancelReason().startsWith("offer-mismatch"),
                "the host must be told the two views differ: " + host.session.cancelReason());
        assertFalse(host.session.isApplied("host"));
        assertFalse(guest.session.isApplied("guest"));
        // Nothing moved: not credits, not cargo, no ships.
        assertEquals(50_000L, host.fleet.credits());
        assertEquals(100, host.fleet.commodityQuantity("supplies"));
        assertEquals(1_000L, guest.fleet.credits());
        assertEquals(20, guest.fleet.commodityQuantity("supplies"));
    }

    /** The pair digest is symmetric: each side computes it from its own copies of both offers. */
    @Test
    void bothSidesComputeTheSameDigestForTheSameDeal() {
        Party host = host(new FakeFleet(1_000L));
        Party guest = guest(new FakeFleet(0L));
        LossyLink link = new LossyLink(host, guest);

        offer(host, link, 500L, List.of(new CargoItem("fuel", 10), new CargoItem("supplies", 3)),
                List.of(CoopTradeFakes.transfer("h-1")));
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 7)), List.of());

        assertEquals(host.session.offersDigest(), guest.session.offersDigest());

        // The digest follows the deal: a changed offer on either side changes it.
        String before = host.session.offersDigest();
        offer(host, link, 500L, List.of(new CargoItem("fuel", 11), new CargoItem("supplies", 3)),
                List.of(CoopTradeFakes.transfer("h-1")));
        assertNotEquals(before, host.session.offersDigest());
        assertEquals(host.session.offersDigest(), guest.session.offersDigest(),
                "and both sides still agree after the update");
    }

    /**
     * The original R3 bug: a local refusal of confirm closed the dialog as CANCELLED without telling
     * the partner, who could then still commit. The session's answer to a refused confirm is
     * {@code CONFIRM + ABORT} in one list — the dialog forwards every frame it is given — so the
     * refusal always reaches the partner.
     */
    @Test
    void aRefusedLocalConfirmStillProducesTheAbortFrame() {
        Party host = host(new FakeFleet(10_000L));
        CoopTradeSession session = host.session;
        session.updateOfferDetailed("host", 1_000L, List.of(), List.of());
        session.lock("host");
        session.lock("guest");
        // The partner has already confirmed; this side's own confirm is what runs prepare.
        session.onRemote("guest", ACTION_CONFIRM, "", session.offerOf("guest"),
                session.offersDigest(), new RefusingBridge("not-enough-credits"));

        List<String> frames = session.localConfirm("host", new RefusingBridge("not-enough-credits"));

        assertEquals(State.CANCELLED, session.state());
        assertEquals(2, frames.size(), "the confirm and the abort, in that order");
        WireFrame confirm = CoopTradeSession.decodeOffer(frames.get(0));
        WireFrame abort = CoopTradeSession.decodeOffer(frames.get(1));
        assertNotNull(confirm);
        assertNotNull(abort);
        assertEquals(ACTION_CONFIRM, confirm.action());
        assertEquals(ACTION_ABORT, abort.action());
        assertEquals("prepare-failed:not-enough-credits", abort.reason());
        // ...and the abort is what the frame tick keeps repeating until the partner echoes it.
        String repeat = session.unacknowledgedPhaseFrame("host");
        assertNotNull(repeat);
        assertEquals(ACTION_ABORT, CoopTradeSession.decodeOffer(repeat).action());
    }

    /** Pre-0.4.6 peers send no digest; the receiver must not refuse them. */
    @Test
    void aFrameWithoutADigestSkipsTheMismatchCheck() {
        Party host = host(new FakeFleet(10_000L));
        Party guest = guest(new FakeFleet(0L));
        LossyLink link = new LossyLink(host, guest);
        offer(host, link, 1_000L, List.of(), List.of());
        lock(host, link);
        lock(guest, link);

        // Hand-built pre-0.4.6 CONFIRM: no H| line at all.
        WireFrame oldConfirm = CoopTradeSession.decodeOffer(CoopTradeSession.encodeOffer(
                TRADE_ID, "guest", ACTION_CONFIRM, guest.session.offerOf("guest")));
        assertNotNull(oldConfirm);
        assertTrue(oldConfirm.pairDigest().isEmpty());

        List<String> answers = host.session.onRemote("guest", ACTION_CONFIRM, "",
                oldConfirm.offer(), oldConfirm.pairDigest(), host.bridge);

        assertEquals(State.LOCKED, host.session.state(), "no digest means no mismatch refusal");
        assertTrue(host.session.offerOf("guest").confirmed());
        assertTrue(answers.isEmpty());
    }

    /** A clean settle is acknowledged both ways, so the wire goes quiet on its own. */
    @Test
    void aSettledTradeStopsRepeating() {
        Party host = host(new FakeFleet(10_000L));
        Party guest = guest(new FakeFleet(0L));
        LossyLink link = new LossyLink(host, guest);
        offer(host, link, 1_000L, List.of(), List.of());
        lock(host, link);
        lock(guest, link);
        confirm(host, link);
        confirm(guest, link);
        assertEquals(State.COMMITTED, host.session.state());
        assertEquals(State.COMMITTED, guest.session.state());

        // Every COMMITTED was answered with an ACK in that exchange, so nothing is owed on either side.
        assertNull(host.session.unacknowledgedPhaseFrame("host"));
        assertNull(guest.session.unacknowledgedPhaseFrame("guest"));

        // A cancelled session stops repeating its abort once the partner echoes it.
        Party second = host(new FakeFleet(1_000L));
        List<String> abort = second.session.localAbort("host", second.bridge, "test");
        assertEquals(1, abort.size());
        assertNotNull(second.session.unacknowledgedPhaseFrame("host"));
        deliver(second, CoopTradeSession.encodeOffer(TRADE_ID, "guest", ACTION_ABORT,
                Offer.EMPTY));
        assertNull(second.session.unacknowledgedPhaseFrame("host"));
    }
}

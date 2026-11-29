package coop.trade;

import coop.trade.CoopTradeFakes.FakeFleet;
import coop.trade.CoopTradeSession.CargoItem;
import coop.trade.CoopTradeSession.Offer;
import coop.trade.CoopTradeSession.ShipTransfer;
import coop.trade.CoopTradeSession.State;
import coop.trade.CoopTradeSession.WireFrame;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static coop.trade.CoopTradeSession.ACTION_LOCK;
import static coop.trade.CoopTradeSession.ACTION_OFFER;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two-sided handshake: two {@link CoopTradeSession}s and two {@link CoopTradeTransfer}s wired to
 * each other by an in-memory link that carries the real {@code TRADE_SYNC} bodies.
 *
 * <p>These are the tests that pin the R3a contract — a trade commits only when <em>both</em> engines
 * validated and applied, a refusal on either side aborts both before anything moves, and an abort that
 * arrives after a commit rolls that commit back.
 */
class CoopTradeHandshakeTest {

    private static final String TRADE_ID = "trade-r3a";

    /** One player: its own fleet, its own session, its own engine half. */
    private static final class Party {
        final String id;
        final FakeFleet fleet;
        final CoopTradeSession session;
        final CoopTradeTransfer bridge;

        Party(String localId, FakeFleet fleet, String initiatorId, String partnerId) {
            this.id = localId;
            this.fleet = fleet;
            this.bridge = new CoopTradeTransfer(fleet);
            this.session = new CoopTradeSession(TRADE_ID, initiatorId, partnerId);
        }
    }

    /** FIFO hop between the two machines; every frame is decoded exactly as the pump decodes it. */
    private static final class Link {
        final Party a;
        final Party b;
        final Deque<String[]> queue = new ArrayDeque<>();
        int hops;

        Link(Party a, Party b) {
            this.a = a;
            this.b = b;
        }

        void send(Party from, List<String> frames) {
            for (String frame : frames) {
                queue.add(new String[]{from.id, frame});
            }
        }

        /** Delivers every queued frame, including the ones the answers produce. */
        int pump() {
            int guard = 0;
            while (!queue.isEmpty() && guard++ < 64) {
                String[] next = queue.poll();
                Party from = a.id.equals(next[0]) ? a : b;
                Party to = from == a ? b : a;
                WireFrame frame = CoopTradeSession.decodeOffer(next[1]);
                assertNotNull(frame, "every trade frame must decode");
                hops++;
                send(to, to.session.onRemote(from.id, frame.action(), frame.reason(),
                        frame.offer(), to.bridge));
            }
            assertTrue(queue.isEmpty(), "the handshake must settle");
            return hops;
        }
    }

    private static void offer(Party party, Link link, long credits, List<CargoItem> cargo,
                              List<ShipTransfer> ships) {
        party.session.updateOfferDetailed(party.id, credits, cargo, ships);
        link.send(party, List.of(CoopTradeSession.encodeOffer(
                TRADE_ID, party.id, ACTION_OFFER, party.session.offerOf(party.id))));
        link.pump();
    }

    private static void lock(Party party, Link link) {
        party.session.lock(party.id);
        link.send(party, List.of(CoopTradeSession.encodeOffer(
                TRADE_ID, party.id, ACTION_LOCK, party.session.offerOf(party.id))));
        link.pump();
    }

    private static void confirm(Party party, Link link) {
        link.send(party, party.session.localConfirm(party.id, party.bridge));
        link.pump();
    }

    private static Party host(FakeFleet fleet) {
        return new Party("host", fleet, "host", "guest");
    }

    private static Party guest(FakeFleet fleet) {
        return new Party("guest", fleet, "host", "guest");
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void confirmingFromOneSideAloneAppliesNothing() {
        Party host = host(new FakeFleet(50_000L).withShip("h-1"));
        Party guest = guest(new FakeFleet(0L));
        Link link = new Link(host, guest);

        offer(host, link, 5_000L, List.of(), List.of(CoopTradeFakes.transfer("h-1")));
        lock(host, link);
        lock(guest, link);
        assertEquals(State.LOCKED, host.session.state());

        confirm(host, link);

        assertEquals(State.LOCKED, host.session.state());
        assertEquals(50_000L, host.fleet.credits());
        assertTrue(host.fleet.roster.containsKey("h-1"));
        assertFalse(host.session.isApplied("host"));
        assertTrue(guest.session.offerOf("host").confirmed());
        assertEquals(State.LOCKED, guest.session.state());
    }

    @Test
    void aTradeCommitsOnlyAfterBothSidesValidatedAndApplied() {
        Party host = host(new FakeFleet(50_000L).withShip("h-1").withCargo("fuel", 0));
        Party guest = guest(new FakeFleet(1_000L).withCargo("supplies", 20));
        Link link = new Link(host, guest);

        offer(host, link, 5_000L, List.of(), List.of(CoopTradeFakes.transfer("h-1")));
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 20)), List.of());
        lock(host, link);
        lock(guest, link);

        confirm(host, link);
        assertEquals(State.LOCKED, host.session.state());
        assertEquals(State.LOCKED, guest.session.state());
        assertEquals(20, guest.fleet.commodityQuantity("supplies"));

        confirm(guest, link);

        assertEquals(State.COMMITTED, host.session.state());
        assertEquals(State.COMMITTED, guest.session.state());
        assertTrue(host.session.isApplied("host"));
        assertTrue(guest.session.isApplied("guest"));

        // Host sent 5 000 credits and one ship, received the guest's supplies.
        assertEquals(45_000L, host.fleet.credits());
        assertFalse(host.fleet.roster.containsKey("h-1"));
        assertEquals(20, host.fleet.commodityQuantity("supplies"));
        // Guest received both, gave up its supplies.
        assertEquals(6_000L, guest.fleet.credits());
        assertEquals(0, guest.fleet.commodityQuantity("supplies"));
        assertEquals(1, guest.fleet.addedShips);
        assertEquals(1, guest.fleet.roster.size());
    }

    @Test
    void oneBadShipOnTheGiverSideAbortsBothAndMovesNothing() {
        Party host = host(new FakeFleet(50_000L).withCargo("fuel", 0));
        Party guest = guest(new FakeFleet(1_000L).withCargo("supplies", 20));
        Link link = new Link(host, guest);

        // "ghost" is in the offer but not in the host's fleet: an offer can be edited while the
        // partner is locking, and the check has to happen at settlement time, not at click time.
        offer(host, link, 5_000L, List.of(new CargoItem("supplies", 0)),
                List.of(CoopTradeFakes.transfer("ghost")));
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 20)), List.of());
        lock(host, link);
        lock(guest, link);

        confirm(host, link);
        confirm(guest, link);

        assertEquals(State.CANCELLED, host.session.state());
        assertEquals(State.CANCELLED, guest.session.state());
        assertTrue(host.session.cancelReason().startsWith("prepare-failed:ship-not-in-fleet:ghost"),
                host.session.cancelReason());
        assertEquals("prepare-failed:ship-not-in-fleet:ghost", guest.session.cancelReason());

        // Nothing at all moved on either side — not the credits, not the supplies.
        assertEquals(50_000L, host.fleet.credits());
        assertEquals(0, host.fleet.commodityQuantity("supplies"));
        assertEquals(1_000L, guest.fleet.credits());
        assertEquals(20, guest.fleet.commodityQuantity("supplies"));
        assertEquals(0, guest.fleet.addedShips);
    }

    @Test
    void anIncomingShipThisInstallCannotBuildAbortsBoth() {
        Party host = host(new FakeFleet(50_000L));
        Party guest = guest(new FakeFleet(0L).withDescriptor(CoopTradeFakes.unknownHull("g-1")));
        Link link = new Link(host, guest);

        offer(guest, link, 0L, List.of(), List.of(CoopTradeFakes.unknownHull("g-1")));
        offer(host, link, 2_000L, List.of(), List.of());
        lock(host, link);
        lock(guest, link);
        confirm(host, link);
        confirm(guest, link);

        assertEquals(State.CANCELLED, host.session.state());
        assertTrue(host.session.cancelReason().startsWith("prepare-failed:incoming-ship-unknown-hull"),
                host.session.cancelReason());
        assertEquals(State.CANCELLED, guest.session.state());
        assertEquals(50_000L, host.fleet.credits());
    }

    @Test
    void closingTheDialogAbortsThePartner() {
        Party host = host(new FakeFleet(10_000L));
        Party guest = guest(new FakeFleet(0L).withCargo("supplies", 5));
        Link link = new Link(host, guest);

        offer(host, link, 1_000L, List.of(), List.of());
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 5)), List.of());
        lock(host, link);
        lock(guest, link);

        // The host pressed Escape / the dialog was dismissed: the frame the old code never sent.
        link.send(host, host.session.localAbort(host.id, host.bridge, "dialog-closed"));
        link.pump();

        assertEquals(State.CANCELLED, host.session.state());
        assertEquals(State.CANCELLED, guest.session.state());
        assertEquals("dialog-closed", guest.session.cancelReason());
        assertEquals(10_000L, host.fleet.credits());
        assertEquals(5, guest.fleet.commodityQuantity("supplies"));
    }

    @Test
    void abortAfterOneSideCommittedRollsThatSideBack() {
        Party host = host(new FakeFleet(50_000L).withShip("h-1").withCargo("fuel", 0));
        Party guest = guest(new FakeFleet(1_000L).withCargo("supplies", 20));
        Link link = new Link(host, guest);

        offer(host, link, 5_000L, List.of(), List.of(CoopTradeFakes.transfer("h-1")));
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 20)), List.of());
        lock(host, link);
        lock(guest, link);

        // The guest cannot rebuild the incoming hull: its commit fails after its own half ran, rolls
        // itself back and aborts. The host has already applied by then and must roll back too.
        guest.fleet.failNextAdds = 1;

        confirm(host, link);
        confirm(guest, link);

        assertEquals(State.CANCELLED, host.session.state());
        assertEquals(State.CANCELLED, guest.session.state());
        assertTrue(host.session.cancelReason().startsWith("commit-failed"),
                host.session.cancelReason());

        assertEquals(50_000L, host.fleet.credits());
        assertEquals(0, host.fleet.commodityQuantity("supplies"));
        assertEquals(List.of("Ship h-1"), host.fleet.shipNames());
        assertEquals(1_000L, guest.fleet.credits());
        assertEquals(20, guest.fleet.commodityQuantity("supplies"));
        assertFalse(host.bridge.hasPendingChanges());
        assertFalse(guest.bridge.hasPendingChanges());
    }

    @Test
    void duplicateFramesDoNotApplyTheTradeTwice() {
        Party host = host(new FakeFleet(50_000L).withShip("h-1"));
        Party guest = guest(new FakeFleet(0L).withCargo("supplies", 20));
        Link link = new Link(host, guest);

        offer(host, link, 5_000L, List.of(), List.of(CoopTradeFakes.transfer("h-1")));
        offer(guest, link, 0L, List.of(new CargoItem("supplies", 20)), List.of());
        lock(host, link);
        lock(guest, link);
        confirm(host, link);
        confirm(guest, link);
        assertEquals(State.COMMITTED, host.session.state());

        long hostCredits = host.fleet.credits();
        int guestCredits = guest.fleet.commodityQuantity("supplies");

        // A retransmitted COMMITTED / READY is a no-op: the phase flags, not the frame, gate the apply.
        link.send(host, List.of(CoopTradeSession.encodeOffer(TRADE_ID, host.id,
                CoopTradeSession.ACTION_COMMITTED, host.session.offerOf(host.id))));
        link.send(guest, List.of(CoopTradeSession.encodeOffer(TRADE_ID, guest.id,
                CoopTradeSession.ACTION_READY, guest.session.offerOf(guest.id))));
        link.pump();

        assertEquals(State.COMMITTED, host.session.state());
        assertEquals(hostCredits, host.fleet.credits());
        assertEquals(guestCredits, guest.fleet.commodityQuantity("supplies"));
        assertEquals(1, guest.fleet.addedShips);
    }
}

package coop.trade;

import coop.trade.CoopTradeFakes.FakeFleet;
import coop.trade.CoopTradeSession.CargoItem;
import coop.trade.CoopTradeSession.Offer;
import coop.trade.CoopTradeSession.ShipTransfer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One client's half of a direct trade: what {@link CoopTradeTransfer} accepts, what it refuses, and
 * the rule the whole feature rests on — <b>one bad ship means nothing moves</b>, not even the credits
 * and cargo that could have been applied on their own.
 */
class CoopTradeTransferTest {

    private static final String LOCAL = "host";
    private static final String PARTNER = "guest";

    private static Offer offer(long credits, List<CargoItem> cargo, List<ShipTransfer> ships) {
        return new Offer(credits, cargo, List.of(), ships, false, false);
    }

    private static Offer emptyOffer() {
        return Offer.EMPTY;
    }

    private static Offer shipOffer(ShipTransfer... ships) {
        return offer(0L, List.of(), List.of(ships));
    }

    // ---- prepare --------------------------------------------------------------------------------

    @Test
    void prepareAcceptsAnOwnedLiveOfferAndMovesNothing() {
        FakeFleet fleet = new FakeFleet(10_000L).withShip("ship-1").withCargo("supplies", 40);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer outgoing = offer(2_500L, List.of(new CargoItem("supplies", 30)),
                List.of(CoopTradeFakes.transfer("ship-1")));

        assertTrue(bridge.prepare(LOCAL, PARTNER, outgoing, emptyOffer()));
        assertEquals(10_000L, fleet.credits());
        assertEquals(40, fleet.commodityQuantity("supplies"));
        assertTrue(fleet.roster.containsKey("ship-1"));
    }

    @Test
    void prepareRejectsAShipThisFleetDoesNotOwn() {
        FakeFleet fleet = new FakeFleet(0L).withShip("ship-1");
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER, shipOffer(CoopTradeFakes.transfer("not-mine")),
                emptyOffer()));
        assertEquals("ship-not-in-fleet:not-mine", bridge.failureReason());
    }

    @Test
    void prepareRejectsADestroyedShip() {
        FakeFleet fleet = new FakeFleet(0L)
                .withShip(CoopTradeFakes.ship("wreck", false, false, false, false));
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER, shipOffer(CoopTradeFakes.transfer("wreck")),
                emptyOffer()));
        assertEquals("ship-destroyed:wreck", bridge.failureReason());
    }

    @Test
    void prepareRejectsAMothballedShip() {
        FakeFleet fleet = new FakeFleet(0L)
                .withShip(CoopTradeFakes.ship("stored", false, true, true, false));
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER, shipOffer(CoopTradeFakes.transfer("stored")),
                emptyOffer()));
        assertEquals("ship-mothballed:stored", bridge.failureReason());
    }

    @Test
    void prepareRejectsTheFlagship() {
        FakeFleet fleet = new FakeFleet(0L)
                .withShip(CoopTradeFakes.ship("flag", true, false, true, false));
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER, shipOffer(CoopTradeFakes.transfer("flag")),
                emptyOffer()));
        assertEquals("ship-flagship:flag", bridge.failureReason());
    }

    @Test
    void prepareRejectsTheSameShipTwice() {
        FakeFleet fleet = new FakeFleet(0L).withShip("ship-1");
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER,
                shipOffer(CoopTradeFakes.transfer("ship-1"), CoopTradeFakes.transfer("ship-1")),
                emptyOffer()), "expected a refusal");
        assertEquals("ship-duplicate:ship-1", bridge.failureReason());
    }

    @Test
    void prepareRejectsMoreThanTheShipLimit() {
        FakeFleet fleet = new FakeFleet(0L);
        List<ShipTransfer> tooMany = new ArrayList<>();
        for (int i = 0; i <= CoopTradeSession.MAX_TRANSFER_SHIPS; i++) {
            String id = "ship-" + i;
            fleet.withShip(id);
            tooMany.add(CoopTradeFakes.transfer(id));
        }
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER, offer(0L, List.of(), tooMany), emptyOffer()));
        assertEquals("ship-limit:" + tooMany.size(), bridge.failureReason());
    }

    @Test
    void prepareRejectsAnIncomingShipWithNoDescriptor() {
        FakeFleet fleet = new FakeFleet(0L);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        // A pre-R3a peer sends S|memberId only: there is no hull this install could build.
        Offer incoming = new Offer(0L, List.of(), List.of("their-ship"), false, false);
        assertFalse(bridge.prepare(LOCAL, PARTNER, emptyOffer(), incoming));
        assertEquals("incoming-ship-descriptor-missing:their-ship", bridge.failureReason());
    }

    @Test
    void prepareRejectsAnIncomingHullThisInstallCannotBuild() {
        FakeFleet fleet = new FakeFleet(0L);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer incoming = shipOffer(CoopTradeFakes.unknownHull("their-ship"));
        assertFalse(bridge.prepare(LOCAL, PARTNER, emptyOffer(), incoming));
        assertEquals("incoming-ship-unknown-hull:onslaught", bridge.failureReason());
    }

    @Test
    void prepareRejectsMoreCreditsThanTheHoldHas() {
        FakeFleet fleet = new FakeFleet(500L);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER, offer(1_000L, List.of(), List.of()), emptyOffer()));
        assertEquals("not-enough-credits", bridge.failureReason());
    }

    @Test
    void prepareRejectsMoreCargoThanTheHoldHas() {
        FakeFleet fleet = new FakeFleet(0L).withCargo("supplies", 5);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        assertFalse(bridge.prepare(LOCAL, PARTNER,
                offer(0L, List.of(new CargoItem("supplies", 6)), List.of()), emptyOffer()));
        assertEquals("not-enough-cargo:supplies", bridge.failureReason());
    }

    // ---- commit / rollback ----------------------------------------------------------------------

    @Test
    void commitMovesCreditsCargoAndShipsBothWays() {
        FakeFleet fleet = new FakeFleet(10_000L).withShip("ship-1").withCargo("supplies", 40);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer outgoing = offer(2_500L, List.of(new CargoItem("supplies", 30)),
                List.of(CoopTradeFakes.transfer("ship-1")));
        Offer incoming = offer(1_000L, List.of(new CargoItem("fuel", 12)),
                List.of(CoopTradeFakes.transfer("their-ship")));

        assertTrue(bridge.commit(LOCAL, PARTNER, outgoing, incoming));
        assertEquals(8_500L, fleet.credits());
        assertEquals(10, fleet.commodityQuantity("supplies"));
        assertEquals(12, fleet.commodityQuantity("fuel"));
        assertFalse(fleet.roster.containsKey("ship-1"));
        assertEquals(1, fleet.addedShips);
        assertTrue(bridge.hasPendingChanges());
    }

    @Test
    void oneUnavailableShipRefusesTheWholeDeal() {
        FakeFleet fleet = new FakeFleet(10_000L).withShip("ship-1").withCargo("supplies", 40);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer outgoing = offer(2_500L, List.of(new CargoItem("supplies", 30)),
                List.of(CoopTradeFakes.transfer("ship-1"), CoopTradeFakes.transfer("sold-yesterday")));

        assertFalse(bridge.prepare(LOCAL, PARTNER, outgoing, emptyOffer()));
        assertFalse(bridge.commit(LOCAL, PARTNER, outgoing, emptyOffer()));

        // Neither the credits, nor the cargo, nor the good ship moved.
        assertEquals(10_000L, fleet.credits());
        assertEquals(40, fleet.commodityQuantity("supplies"));
        assertTrue(fleet.roster.containsKey("ship-1"));
        assertFalse(bridge.hasPendingChanges());
    }

    @Test
    void commitRevalidatesSoACargoSoldInBetweenRefusesTheDeal() {
        FakeFleet fleet = new FakeFleet(1_000L).withShip("ship-1").withCargo("supplies", 10);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer outgoing = offer(0L, List.of(new CargoItem("supplies", 10)),
                List.of(CoopTradeFakes.transfer("ship-1")));

        assertTrue(bridge.prepare(LOCAL, PARTNER, outgoing, emptyOffer()));
        fleet.cargo.clear();   // sold between the READY frame and the commit

        assertFalse(bridge.commit(LOCAL, PARTNER, outgoing, emptyOffer()));
        assertEquals("not-enough-cargo:supplies", bridge.failureReason());
        assertTrue(fleet.roster.containsKey("ship-1"));
    }

    @Test
    void rollbackRestoresEverythingTheCommitChanged() {
        FakeFleet fleet = new FakeFleet(10_000L).withShip("ship-1").withCargo("supplies", 40);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer outgoing = offer(2_500L, List.of(new CargoItem("supplies", 30)),
                List.of(CoopTradeFakes.transfer("ship-1")));
        Offer incoming = offer(1_000L, List.of(new CargoItem("fuel", 12)),
                List.of(CoopTradeFakes.transfer("their-ship")));

        assertTrue(bridge.commit(LOCAL, PARTNER, outgoing, incoming));
        bridge.rollback();

        assertEquals(10_000L, fleet.credits());
        assertEquals(40, fleet.commodityQuantity("supplies"));
        assertEquals(0, fleet.commodityQuantity("fuel"));
        assertEquals(List.of("Ship ship-1"), fleet.shipNames());
        assertFalse(bridge.hasPendingChanges());
    }

    @Test
    void commitRollsItselfBackWhenTheIncomingShipCannotBeBuilt() {
        FakeFleet fleet = new FakeFleet(10_000L).withShip("ship-1").withCargo("supplies", 40);
        CoopTradeTransfer bridge = new CoopTradeTransfer(fleet);

        Offer outgoing = offer(2_500L, List.of(new CargoItem("supplies", 30)),
                List.of(CoopTradeFakes.transfer("ship-1")));
        Offer incoming = shipOffer(CoopTradeFakes.transfer("their-ship"));
        fleet.failNextAdds = 1;   // the rebuild fails after the outgoing half already ran

        assertFalse(bridge.commit(LOCAL, PARTNER, outgoing, incoming));

        assertEquals(10_000L, fleet.credits());
        assertEquals(40, fleet.commodityQuantity("supplies"));
        assertEquals(List.of("Ship ship-1"), fleet.shipNames());
        assertFalse(bridge.hasPendingChanges());
    }
}

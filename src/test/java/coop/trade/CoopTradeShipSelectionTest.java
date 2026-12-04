package coop.trade;

import coop.trade.CoopTradeSession.Offer;
import coop.trade.CoopTradeSession.ShipTransfer;
import coop.trade.CoopTradeFleet.Ship;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R3 ship picker: the list the trade dialog shows and the rule the settlement enforces are one rule.
 *
 * <p>The picker filters the player's roster with {@link CoopTradeFleet.Ship#offerable()} — no
 * flagship, no mothballed hull, no fighter wing, no dead slot. If that filter and
 * {@link CoopTradeTransfer#prepare} ever disagreed, the dialog would offer a ship the commit then
 * refuses, and the whole trade would abort after both players had already agreed to it. These tests
 * walk the roster and require the two answers to match for every shape of slot.
 */
class CoopTradeShipSelectionTest {

    private static List<Ship> roster() {
        return List.of(
                CoopTradeFakes.ship("line-1"),
                CoopTradeFakes.ship("line-2"),
                CoopTradeFakes.ship("flagship", true, false, true, false),
                CoopTradeFakes.ship("mothballed", false, true, true, false),
                CoopTradeFakes.ship("wreck", false, false, false, false),
                CoopTradeFakes.ship("wing", false, false, true, true));
    }

    @Test
    void everyShipThePickerShowsIsAcceptedAndEveryShipItHidesIsRefused() {
        for (Ship ship : roster()) {
            CoopTradeFakes.FakeFleet fleet = new CoopTradeFakes.FakeFleet(0L).withShip(ship);
            List<ShipTransfer> offer = List.of(ship.descriptor());
            CoopTradeTransfer transfer = new CoopTradeTransfer(fleet);

            boolean accepted = transfer.prepare("me", "partner",
                    new Offer(0L, List.of(), List.of(), offer, false, false), Offer.EMPTY);

            assertEquals(ship.offerable(), accepted,
                    "picker and settlement disagree on " + ship.memberId()
                            + " (" + transfer.failureReason() + ")");
        }
    }

    @Test
    void thePickerShowsExactlyTheLiveLineShips() {
        List<String> shown = new ArrayList<>();
        for (Ship ship : roster()) {
            if (ship.offerable()) {
                shown.add(ship.memberId());
            }
        }
        assertEquals(List.of("line-1", "line-2"), shown,
                "the flagship, mothballed hulls, wrecks and fighter wings stay home");
    }

    /** The counter in the dialog is {@code MAX_TRANSFER_SHIPS}; the settlement refuses one more. */
    @Test
    void thePickerCounterMatchesWhatTheTradeCanCarry() {
        CoopTradeFakes.FakeFleet fleet = new CoopTradeFakes.FakeFleet(0L);
        List<ShipTransfer> eight = new ArrayList<>();
        for (int i = 1; i <= CoopTradeSession.MAX_TRANSFER_SHIPS + 1; i++) {
            Ship ship = CoopTradeFakes.ship("line-" + i);
            fleet.withShip(ship);
            if (i <= CoopTradeSession.MAX_TRANSFER_SHIPS) {
                eight.add(ship.descriptor());
            }
        }
        CoopTradeTransfer transfer = new CoopTradeTransfer(fleet);

        assertTrue(transfer.prepare("me", "partner",
                new Offer(0L, List.of(), List.of(), eight, false, false), Offer.EMPTY));

        List<ShipTransfer> nine = new ArrayList<>(eight);
        nine.add(CoopTradeFakes.ship("line-" + (CoopTradeSession.MAX_TRANSFER_SHIPS + 1)).descriptor());
        assertFalse(transfer.prepare("me", "partner",
                new Offer(0L, List.of(), List.of(), nine, false, false), Offer.EMPTY));
        assertTrue(transfer.failureReason().startsWith("ship-limit"), transfer.failureReason());
    }

    /** A ship that left the roster between the click and the lock is refused, not silently dropped. */
    @Test
    void aShipSoldAfterItWasPickedRefusesTheWholeTrade() {
        CoopTradeFakes.FakeFleet fleet = new CoopTradeFakes.FakeFleet(0L);
        Ship picked = CoopTradeFakes.ship("line-1");
        fleet.withShip(picked);
        CoopTradeTransfer transfer = new CoopTradeTransfer(fleet);
        Offer offer = new Offer(0L, List.of(), List.of(), List.of(picked.descriptor()), false, false);
        assertTrue(transfer.prepare("me", "partner", offer, Offer.EMPTY));

        fleet.roster.remove("line-1");

        assertFalse(transfer.prepare("me", "partner", offer, Offer.EMPTY));
        assertEquals("ship-not-in-fleet:line-1", transfer.failureReason());
    }
}

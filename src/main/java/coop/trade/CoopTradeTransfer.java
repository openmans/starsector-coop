package coop.trade;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Applies one client's half of a direct trade to its own {@link CoopTradeFleet}, in two phases.
 *
 * <p>{@link #prepare} proves the whole local half can be applied — every offered ship is owned, alive,
 * not the flagship and not mothballed, every credit and stack is actually in the hold, and every ship
 * arriving from the partner can be rebuilt from this install's spec store — and changes nothing.
 * {@link #commit} re-runs that same check and only then mutates, journaling every change so
 * {@link #rollback} can undo it if the partner could not match its own half.
 *
 * <p><b>A trade is all-or-nothing.</b> One unowned or destroyed ship fails {@code prepare}, the
 * session broadcasts {@code ABORT} before anything is touched, and neither side's credits, cargo or
 * ships move. A commit that fails part-way undoes its own journal before returning false, so a caller
 * never has to reason about a half-applied fleet.
 */
public final class CoopTradeTransfer implements CoopTradeSession.TradeBridge {

    private final CoopTradeFleet fleet;

    /** Journal of the last successful {@link #commit}, newest last. */
    private final List<CoopTradeSession.ShipTransfer> removedShips = new ArrayList<>();
    private final List<String> addedShipIds = new ArrayList<>();
    private final List<CoopTradeSession.CargoItem> removedCargo = new ArrayList<>();
    private final List<CoopTradeSession.CargoItem> addedCargo = new ArrayList<>();
    private long creditsTaken;
    private long creditsGiven;
    private String failureReason = "";

    public CoopTradeTransfer(CoopTradeFleet fleet) {
        this.fleet = Objects.requireNonNull(fleet, "fleet");
    }

    @Override
    public boolean prepare(String localPlayerId, String partnerId,
                           CoopTradeSession.Offer outgoing, CoopTradeSession.Offer incoming) {
        failureReason = "";
        return validateOutgoing(outgoing) && validateIncoming(incoming);
    }

    private boolean validateOutgoing(CoopTradeSession.Offer outgoing) {
        List<CoopTradeSession.ShipTransfer> ships = outgoing.ships();
        if (ships.size() > CoopTradeSession.MAX_TRANSFER_SHIPS) {
            return fail("ship-limit:" + ships.size());
        }
        Set<String> seen = new HashSet<>();
        for (CoopTradeSession.ShipTransfer ship : ships) {
            if (ship.memberId().isEmpty()) {
                return fail("ship-id-missing");
            }
            if (!seen.add(ship.memberId())) {
                return fail("ship-duplicate:" + ship.memberId());
            }
            CoopTradeFleet.Ship own = fleet.ship(ship.memberId());
            if (own == null) {
                return fail("ship-not-in-fleet:" + ship.memberId());
            }
            if (!own.alive()) {
                return fail("ship-destroyed:" + ship.memberId());
            }
            if (own.flagship()) {
                return fail("ship-flagship:" + ship.memberId());
            }
            if (own.mothballed()) {
                return fail("ship-mothballed:" + ship.memberId());
            }
            if (own.fighterWing()) {
                return fail("ship-fighter-wing:" + ship.memberId());
            }
        }
        if (outgoing.credits() > fleet.credits()) {
            return fail("not-enough-credits");
        }
        for (CoopTradeSession.CargoItem item : outgoing.cargo()) {
            if (item.quantity() <= 0 || item.commodityId().isEmpty()) {
                continue;
            }
            if (fleet.commodityQuantity(item.commodityId()) < item.quantity()) {
                return fail("not-enough-cargo:" + item.commodityId());
            }
        }
        return true;
    }

    private boolean validateIncoming(CoopTradeSession.Offer incoming) {
        List<CoopTradeSession.ShipTransfer> ships = incoming.ships();
        if (ships.size() > CoopTradeSession.MAX_TRANSFER_SHIPS) {
            return fail("incoming-ship-limit:" + ships.size());
        }
        Set<String> seen = new HashSet<>();
        for (CoopTradeSession.ShipTransfer ship : ships) {
            if (ship.memberId().isEmpty()) {
                return fail("incoming-ship-id-missing");
            }
            if (!seen.add(ship.memberId())) {
                return fail("incoming-ship-duplicate:" + ship.memberId());
            }
            if (!ship.hasDescriptor()) {
                // The partner only sent a member id: there is no hull this client could build, and
                // guessing one would silently hand over the wrong ship.
                return fail("incoming-ship-descriptor-missing:" + ship.memberId());
            }
            if (!fleet.canBuild(ship)) {
                return fail("incoming-ship-unknown-hull:"
                        + (ship.hullId().isEmpty() ? ship.variantId() : ship.hullId()));
            }
        }
        return true;
    }

    @Override
    public boolean commit(String localPlayerId, String partnerId,
                          CoopTradeSession.Offer outgoing, CoopTradeSession.Offer incoming) {
        // Re-validate: the fleet can move between the READY frame and the commit (a market purchase,
        // a battle result). Committing on a stale validation is exactly how a trade half-applies.
        if (!prepare(localPlayerId, partnerId, outgoing, incoming)) {
            return false;
        }
        try {
            for (CoopTradeSession.ShipTransfer ship : outgoing.ships()) {
                CoopTradeFleet.Ship own = fleet.ship(ship.memberId());
                if (own == null || !fleet.removeShip(ship.memberId())) {
                    throw new IllegalStateException("could not remove " + ship.memberId());
                }
                removedShips.add(own.descriptor());
            }
            for (CoopTradeSession.CargoItem item : outgoing.cargo()) {
                if (item.quantity() <= 0 || item.commodityId().isEmpty()) {
                    continue;
                }
                fleet.removeCommodity(item.commodityId(), item.quantity());
                removedCargo.add(item);
            }
            if (outgoing.credits() > 0L) {
                fleet.subtractCredits(outgoing.credits());
                creditsTaken += outgoing.credits();
            }

            for (CoopTradeSession.CargoItem item : incoming.cargo()) {
                if (item.quantity() <= 0 || item.commodityId().isEmpty()) {
                    continue;
                }
                fleet.addCommodity(item.commodityId(), item.quantity());
                addedCargo.add(item);
            }
            if (incoming.credits() > 0L) {
                fleet.addCredits(incoming.credits());
                creditsGiven += incoming.credits();
            }
            for (CoopTradeSession.ShipTransfer ship : incoming.ships()) {
                String createdId = fleet.addShip(ship);
                if (createdId == null || createdId.isEmpty()) {
                    throw new IllegalStateException("could not rebuild " + ship.memberId());
                }
                addedShipIds.add(createdId);
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            failureReason = "apply-failed:" + ex.getClass().getSimpleName();
            rollback();
            return false;
        }
    }

    /**
     * Undoes the last commit in reverse order. Best effort by contract: a rollback that cannot
     * complete still cancels the trade, and the journal is cleared so a second call is a no-op.
     */
    @Override
    public void rollback() {
        for (int i = addedShipIds.size() - 1; i >= 0; i--) {
            try {
                fleet.removeShip(addedShipIds.get(i));
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort.
            }
        }
        addedShipIds.clear();
        if (creditsGiven > 0L) {
            try {
                fleet.subtractCredits(creditsGiven);
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort.
            }
            creditsGiven = 0L;
        }
        for (int i = addedCargo.size() - 1; i >= 0; i--) {
            CoopTradeSession.CargoItem item = addedCargo.get(i);
            try {
                fleet.removeCommodity(item.commodityId(), item.quantity());
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort.
            }
        }
        addedCargo.clear();

        for (int i = removedCargo.size() - 1; i >= 0; i--) {
            CoopTradeSession.CargoItem item = removedCargo.get(i);
            try {
                fleet.addCommodity(item.commodityId(), item.quantity());
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort.
            }
        }
        removedCargo.clear();
        if (creditsTaken > 0L) {
            try {
                fleet.addCredits(creditsTaken);
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort.
            }
            creditsTaken = 0L;
        }
        for (int i = removedShips.size() - 1; i >= 0; i--) {
            try {
                fleet.addShip(removedShips.get(i));
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort.
            }
        }
        removedShips.clear();
    }

    @Override
    public String failureReason() {
        return failureReason;
    }

    /** True when this bridge is holding changes that {@link #rollback()} would undo. */
    public boolean hasPendingChanges() {
        return !removedShips.isEmpty() || !addedShipIds.isEmpty() || !removedCargo.isEmpty()
                || !addedCargo.isEmpty() || creditsTaken > 0L || creditsGiven > 0L;
    }

    private boolean fail(String reason) {
        failureReason = reason;
        return false;
    }
}

package coop.trade;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hand-written fakes and helpers for the trade tests — no Mockito, no engine, no sector.
 *
 * <p>{@link FakeFleet} is a complete {@link CoopTradeFleet}: credits, commodity stacks and a ship
 * roster, with {@code failAddShip} to make the second half of a commit fail after the first half has
 * already been applied (the exact shape a rollback has to survive).
 */
final class CoopTradeFakes {

    static final String HULL = "hammerhead";
    static final String VARIANT = "hammerhead_Assault";

    private CoopTradeFakes() {
    }

    static CoopTradeFleet.Ship ship(String id) {
        return ship(id, false, false, true, false);
    }

    static CoopTradeFleet.Ship ship(String id, boolean flagship, boolean mothballed,
                                    boolean alive, boolean fighterWing) {
        return new CoopTradeFleet.Ship(id, VARIANT, HULL, "Ship " + id, 1f, 0.8f,
                flagship, mothballed, alive, fighterWing);
    }

    static CoopTradeSession.ShipTransfer transfer(String id) {
        return new CoopTradeSession.ShipTransfer(id, VARIANT, HULL, "Ship " + id, 0.75f, 0.6f);
    }

    /** A transfer descriptor for a hull this install cannot build. */
    static CoopTradeSession.ShipTransfer unknownHull(String id) {
        return new CoopTradeSession.ShipTransfer(id, "onslaught_Elite", "onslaught", "Big",
                1f, 0.9f);
    }

    static final class FakeFleet implements CoopTradeFleet {

        long credits;
        final Map<String, Integer> cargo = new LinkedHashMap<>();
        final Map<String, Ship> roster = new LinkedHashMap<>();
        final Set<String> buildable = new LinkedHashSet<>(List.of(VARIANT, HULL + "_Hull"));
        /** How many upcoming {@link #addShip} calls must fail (the first half of a commit is orphaned). */
        int failNextAdds;
        int addedShips;
        private int nextId = 1;

        FakeFleet(long credits) {
            this.credits = credits;
        }

        FakeFleet withShip(String id) {
            roster.put(id, CoopTradeFakes.ship(id));
            return this;
        }

        FakeFleet withShip(Ship ship) {
            roster.put(ship.memberId(), ship);
            return this;
        }

        /** Adds a ship from a transfer descriptor, for "my own hull this install knows nothing about". */
        FakeFleet withDescriptor(CoopTradeSession.ShipTransfer ship) {
            roster.put(ship.memberId(), new Ship(ship.memberId(), ship.variantId(), ship.hullId(),
                    ship.shipName(), ship.hullFraction(), ship.cr(), false, false, true, false));
            return this;
        }

        FakeFleet withCargo(String commodityId, int quantity) {
            cargo.put(commodityId, quantity);
            return this;
        }

        @Override
        public long credits() {
            return credits;
        }

        @Override
        public int commodityQuantity(String commodityId) {
            return cargo.getOrDefault(commodityId, 0);
        }

        @Override
        public List<Ship> ships() {
            return List.copyOf(roster.values());
        }

        @Override
        public Ship ship(String memberId) {
            return roster.get(memberId);
        }

        @Override
        public boolean canBuild(CoopTradeSession.ShipTransfer ship) {
            return buildable.contains(ship.variantId())
                    || buildable.contains(ship.hullId() + "_Hull");
        }

        @Override
        public boolean removeShip(String memberId) {
            return roster.remove(memberId) != null;
        }

        @Override
        public String addShip(CoopTradeSession.ShipTransfer ship) {
            if (failNextAdds > 0) {
                failNextAdds--;
                return "";
            }
            addedShips++;
            String id = "added-" + nextId++;
            roster.put(id, new Ship(id, ship.variantId(), ship.hullId(), ship.shipName(),
                    ship.hullFraction(), ship.cr(), false, false, true, false));
            return id;
        }

        @Override
        public void addCredits(long amount) {
            credits += amount;
        }

        @Override
        public void subtractCredits(long amount) {
            credits -= amount;
        }

        @Override
        public void addCommodity(String commodityId, int quantity) {
            cargo.merge(commodityId, quantity, Integer::sum);
        }

        @Override
        public void removeCommodity(String commodityId, int quantity) {
            int left = cargo.getOrDefault(commodityId, 0) - quantity;
            if (left <= 0) {
                cargo.remove(commodityId);
            } else {
                cargo.put(commodityId, left);
            }
        }

        /** Every ship name in the roster, sorted: the shape a rollback assertion compares. */
        List<String> shipNames() {
            return roster.values().stream().map(Ship::shipName).sorted().toList();
        }
    }
}

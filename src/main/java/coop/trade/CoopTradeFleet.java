package coop.trade;

import coop.trade.CoopTradeSession.ShipTransfer;

import java.util.List;

/**
 * The engine seam a trade settles through: everything {@link CoopTradeTransfer} needs to validate and
 * apply one player's half, and nothing else.
 *
 * <p>Kept deliberately tiny and engine-free so the whole two-phase handshake — including the "one bad
 * ship refuses the trade" rule — can be tested with hand-written fakes, exactly like the rest of the
 * trade package. {@link #local()} is the live adapter over the local player's campaign fleet.
 */
public interface CoopTradeFleet {

    /** One fleet slot as the trade sees it. */
    record Ship(String memberId, String variantId, String hullId, String shipName,
                float hullFraction, float cr, boolean flagship, boolean mothballed, boolean alive,
                boolean fighterWing) {

        /** The wire descriptor a receiver rebuilds this hull from. */
        public ShipTransfer descriptor() {
            return new ShipTransfer(memberId, variantId, hullId, shipName, hullFraction, cr);
        }

        /** True when this slot may be offered in a trade. */
        public boolean offerable() {
            return !memberId.isBlank() && alive && !flagship && !mothballed && !fighterWing;
        }
    }

    long credits();

    int commodityQuantity(String commodityId);

    /** Every fleet slot, in roster order. */
    List<Ship> ships();

    /** The slot with this engine id, or null when this fleet does not own it. */
    Ship ship(String memberId);

    /** True when this install can rebuild the hull described by {@code ship}. */
    boolean canBuild(ShipTransfer ship);

    /** Removes the slot; false when this fleet does not own it. */
    boolean removeShip(String memberId);

    /** Creates and attaches the ship; returns the new engine member id, or {@code ""} on failure. */
    String addShip(ShipTransfer ship);

    void addCredits(long amount);

    void subtractCredits(long amount);

    void addCommodity(String commodityId, int quantity);

    void removeCommodity(String commodityId, int quantity);

    /** The local player's own fleet, resolved on every call so a save reload is never stale. */
    static CoopTradeFleet local() {
        return new LiveTradeFleet(null);
    }

    /** Adapter over a specific fleet, for callers that already hold one. */
    static CoopTradeFleet of(com.fs.starfarer.api.campaign.CampaignFleetAPI fleet) {
        return new LiveTradeFleet(fleet);
    }
}

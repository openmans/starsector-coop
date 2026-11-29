package coop.trade;

import coop.trade.CoopTradeSession.ShipTransfer;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberStatusAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.fleet.RepairTrackerAPI;
import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link CoopTradeFleet} over a real campaign fleet.
 *
 * <p>Engine access is confined to this class, and every method degrades to "nothing happened" when the
 * game is not running (no sector, no fleet, no cargo). That is what keeps {@link CoopTradeTransfer}
 * testable and stops a trade frame arriving during a load from throwing into the pump.
 */
final class LiveTradeFleet implements CoopTradeFleet {

    /** A hull at or below this fraction is treated as destroyed and cannot be offered. */
    static final float ALIVE_HULL_FLOOR = 0.01f;

    private final CampaignFleetAPI fixedFleet;

    /** @param fixedFleet the fleet to settle against, or null to resolve the player's own each call */
    LiveTradeFleet(CampaignFleetAPI fixedFleet) {
        this.fixedFleet = fixedFleet;
    }

    private CampaignFleetAPI fleet() {
        if (fixedFleet != null) {
            return fixedFleet;
        }
        try {
            return Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private CargoAPI cargo() {
        CampaignFleetAPI fleet = fleet();
        return fleet == null ? null : fleet.getCargo();
    }

    @Override
    public long credits() {
        try {
            CargoAPI cargo = cargo();
            if (cargo == null || cargo.getCredits() == null) {
                return 0L;
            }
            return Math.max(0L, (long) Math.floor(cargo.getCredits().get()));
        } catch (RuntimeException | LinkageError ex) {
            return 0L;
        }
    }

    @Override
    public int commodityQuantity(String commodityId) {
        if (commodityId == null || commodityId.isBlank()) {
            return 0;
        }
        try {
            CargoAPI cargo = cargo();
            return cargo == null ? 0 : Math.max(0, (int) Math.floor(cargo.getCommodityQuantity(commodityId)));
        } catch (RuntimeException | LinkageError ex) {
            return 0;
        }
    }

    @Override
    public List<Ship> ships() {
        CampaignFleetAPI fleet = fleet();
        if (fleet == null || fleet.getFleetData() == null) {
            return List.of();
        }
        List<Ship> out = new ArrayList<>();
        try {
            for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
                Ship ship = toShip(member);
                if (ship != null) {
                    out.add(ship);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not read the player fleet roster", ex);
            return List.of();
        }
        return List.copyOf(out);
    }

    @Override
    public Ship ship(String memberId) {
        if (memberId == null || memberId.isBlank()) {
            return null;
        }
        for (Ship ship : ships()) {
            if (memberId.equals(ship.memberId())) {
                return ship;
            }
        }
        return null;
    }

    private static Ship toShip(FleetMemberAPI member) {
        if (member == null) {
            return null;
        }
        String id;
        try {
            id = member.getId();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        if (id == null || id.isBlank()) {
            return null;
        }
        String variantId = "";
        String hullId = "";
        try {
            variantId = member.getVariant() == null || member.getVariant().getHullVariantId() == null
                    ? "" : member.getVariant().getHullVariantId();
            hullId = member.getHullId() == null ? "" : member.getHullId();
        } catch (RuntimeException | LinkageError ignored) {
            // An unreadable variant leaves an id-only descriptor; the receiver refuses that ship
            // rather than guessing at a hull.
        }
        String shipName = "";
        try {
            shipName = member.getShipName() == null ? "" : member.getShipName();
        } catch (RuntimeException | LinkageError ignored) {
            // Cosmetic only.
        }
        float hullFraction = 1f;
        boolean alive = true;
        try {
            FleetMemberStatusAPI status = member.getStatus();
            if (status != null) {
                hullFraction = status.getHullFraction();
                alive = hullFraction > ALIVE_HULL_FLOOR;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // No status reads as a healthy ship: the engine's own default.
        }
        float cr = 1f;
        try {
            RepairTrackerAPI tracker = member.getRepairTracker();
            if (tracker != null) {
                cr = tracker.getCR();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // CR is informational on the wire; the receiver clamps it anyway.
        }
        boolean flagship = false;
        boolean mothballed = false;
        boolean fighterWing = false;
        try {
            flagship = member.isFlagship();
            mothballed = member.isMothballed();
            fighterWing = member.getType() == FleetMemberType.FIGHTER_WING;
        } catch (RuntimeException | LinkageError ignored) {
            // Conservative defaults: an unreadable slot stays offerable and is refused on validate.
        }
        return new Ship(id, variantId, hullId, shipName, hullFraction, cr, flagship, mothballed,
                alive, fighterWing);
    }

    @Override
    public boolean canBuild(ShipTransfer ship) {
        return ship != null && !resolveCreationId(ship).isEmpty();
    }

    @Override
    public boolean removeShip(String memberId) {
        if (memberId == null || memberId.isBlank()) {
            return false;
        }
        try {
            CampaignFleetAPI fleet = fleet();
            if (fleet == null || fleet.getFleetData() == null) {
                return false;
            }
            for (FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
                if (member != null && memberId.equals(member.getId())) {
                    fleet.getFleetData().removeFleetMember(member);
                    return true;
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not remove ship " + memberId, ex);
        }
        return false;
    }

    @Override
    public String addShip(ShipTransfer ship) {
        if (ship == null) {
            return "";
        }
        String creationId = resolveCreationId(ship);
        if (creationId.isEmpty()) {
            return "";
        }
        try {
            CampaignFleetAPI fleet = fleet();
            if (fleet == null || fleet.getFleetData() == null) {
                return "";
            }
            FleetMemberAPI created = Global.getFactory().createFleetMember(FleetMemberType.SHIP, creationId);
            if (created == null) {
                return "";
            }
            // Only ids this install actually has are ever passed here (resolveCreationId), so the
            // engine cannot silently substitute its placeholder hull.
            if (!ship.shipName().isEmpty()) {
                created.setShipName(ship.shipName());
            }
            if (created.getStatus() != null) {
                created.getStatus().setHullFraction(ship.hullFraction());
            }
            if (created.getRepairTracker() != null) {
                created.getRepairTracker().setCR(ship.cr());
            }
            fleet.getFleetData().addFleetMember(created);
            String id = created.getId();
            return id == null ? "" : id;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not rebuild ship "
                    + ship.hullId() + " (" + creationId + ")", ex);
            return "";
        }
    }

    @Override
    public void addCredits(long amount) {
        if (amount <= 0L) {
            return;
        }
        try {
            CargoAPI cargo = cargo();
            if (cargo != null && cargo.getCredits() != null) {
                cargo.getCredits().add(amount);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not add credits", ex);
        }
    }

    @Override
    public void subtractCredits(long amount) {
        if (amount <= 0L) {
            return;
        }
        try {
            CargoAPI cargo = cargo();
            if (cargo != null && cargo.getCredits() != null) {
                cargo.getCredits().subtract(amount);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not subtract credits", ex);
        }
    }

    @Override
    public void addCommodity(String commodityId, int quantity) {
        if (commodityId == null || commodityId.isBlank() || quantity <= 0) {
            return;
        }
        try {
            CargoAPI cargo = cargo();
            if (cargo != null) {
                cargo.addCommodity(commodityId, quantity);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not add " + commodityId, ex);
        }
    }

    @Override
    public void removeCommodity(String commodityId, int quantity) {
        if (commodityId == null || commodityId.isBlank() || quantity <= 0) {
            return;
        }
        try {
            CargoAPI cargo = cargo();
            if (cargo != null) {
                cargo.removeCommodity(commodityId, quantity);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(LiveTradeFleet.class, "Coop trade could not remove " + commodityId, ex);
        }
    }

    /**
     * Which id to hand {@code createFleetMember}: the sender's variant when this install has it, else
     * the hull's empty {@code "_Hull"} variant. The engine does not reject an unknown variant id — it
     * substitutes {@code errorShipVariant} and prints nothing — so the id must be checked here first.
     */
    static String resolveCreationId(ShipTransfer ship) {
        if (ship == null) {
            return "";
        }
        if (!ship.variantId().isEmpty() && variantExists(ship.variantId())) {
            return ship.variantId();
        }
        String hull = ship.hullId();
        if (!hull.isEmpty()) {
            String hullVariant = hull.endsWith("_Hull") ? hull : hull + "_Hull";
            if (variantExists(hullVariant)) {
                return hullVariant;
            }
        }
        return "";
    }

    static boolean variantExists(String variantId) {
        if (variantId == null || variantId.isBlank()) {
            return false;
        }
        try {
            return Global.getSettings().getVariant(variantId) != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }
}

package coop.save;

import java.util.List;
import java.util.function.Predicate;

/**
 * The fleet a guest gets when it has <b>no</b> fleet of its own: a first join with neither a Player
 * Vault save on the host nor a stored snapshot.
 *
 * <p><b>Why an explicit rule.</b> Until 0.4.3 that case kept whatever the loaded save carried, and
 * the loaded save was the host's: the guest woke up flying the host's ships, credits and cargo. The
 * fallback must never again be "leave the foreign fleet alone". The rule is deliberately small and
 * deterministic so it can be tested and so a player can see exactly what happened:
 *
 * <ul>
 *   <li><b>one</b> frigate — the first hull in {@link #HULL_PREFERENCE} whose starting variant this
 *       install can build (a vanilla player-issue frigate; no host ship is consulted);</li>
 *   <li>{@link #STARTING_CREDITS} credits and <b>no</b> cargo, no officers — a clean start;</li>
 *   <li>when no hull resolves at all (a stripped install), an empty fleet with the same credits —
 *       still not the host's fleet.</li>
 * </ul>
 *
 * <p>The engine never decides the shape: {@link #choose(Predicate)} takes a variant probe so the
 * decision is pure and unit-tested, and {@link #apply(Plan, CoopGuestSnapshotRestorer.Target)}
 * applies it through the same seam the snapshot restore uses.
 */
public final class CoopGuestStarterFleet {

    /** Enough to buy fuel and supplies for the first hop, not enough to distort a campaign. */
    public static final double STARTING_CREDITS = 1000.0;

    /** Why the plan exists; rides the guest's log and feed line. */
    public static final String REASON = "first-join-with-no-personal-fleet";

    /**
     * Preference order of player-issue frigates. {@code wayfarer} is the vanilla start hull and is
     * present in every install; the rest are the same-class fallbacks for a modded or trimmed one.
     */
    public static final List<String> HULL_PREFERENCE = List.of("wayfarer", "hound", "lasher", "wolf");

    /** Variant suffix preference for one hull, best first. */
    private static final List<String> VARIANT_SUFFIXES = List.of("_Starting", "_Standard", "_Hull");

    public record ShipSpec(String hullId, String variantId, String shipName) {
    }

    /**
     * @param ships   the starter ships (empty when no hull resolves on this install)
     * @param credits credits the guest receives
     * @param reason  greppable explanation, always set
     */
    public record Plan(List<ShipSpec> ships, double credits, String reason) {
        public Plan {
            ships = ships == null ? List.of() : List.copyOf(ships);
            reason = reason == null ? "" : reason;
        }

        public boolean hasShips() {
            return !ships.isEmpty();
        }
    }

    private CoopGuestStarterFleet() {
    }

    /**
     * Picks the starter ship. {@code variantAvailable} answers whether this install can build a
     * variant id; the first hull/suffix pair it accepts wins, so the answer is stable across two
     * players of the same build and never depends on the host's fleet.
     */
    public static Plan choose(Predicate<String> variantAvailable) {
        if (variantAvailable != null) {
            for (String hull : HULL_PREFERENCE) {
                for (String suffix : VARIANT_SUFFIXES) {
                    String variant = hull + suffix;
                    boolean ok;
                    try {
                        ok = variantAvailable.test(variant);
                    } catch (RuntimeException | LinkageError ignored) {
                        ok = false;
                    }
                    if (ok) {
                        return new Plan(List.of(new ShipSpec(hull, variant, "Coop Starter")),
                                STARTING_CREDITS, REASON);
                    }
                }
            }
        }
        return new Plan(List.of(), STARTING_CREDITS,
                "no-starter-hull-resolves-on-this-install: empty fleet with "
                        + Math.round(STARTING_CREDITS) + " credits");
    }

    /**
     * Applies the plan through the restore seam: clears the foreign fleet, its officers and cargo,
     * sets the starting credits, then adds the starter ship. Returns the number of ships added.
     * Never leaves the previous (host) ships behind, even for the empty plan.
     */
    public static int apply(Plan plan, CoopGuestSnapshotRestorer.Target target) {
        if (plan == null || target == null || !target.isReady()) {
            return 0;
        }
        target.setCredits(plan.credits());
        target.clearCargo();
        target.clearFleetAndOfficers();
        int added = 0;
        for (ShipSpec spec : plan.ships()) {
            CoopGuestSnapshot.Ship ship = toSnapshotShip(spec);
            if (target.addShip(ship)) {
                added++;
            }
        }
        return added;
    }

    /** The starter ship in the shape the restorer already knows how to build. */
    public static CoopGuestSnapshot.Ship toSnapshotShip(ShipSpec spec) {
        CoopGuestSnapshot.Ship ship = new CoopGuestSnapshot.Ship();
        ship.setHullId(spec.hullId());
        ship.setVariantId(spec.variantId());
        ship.setShipName(spec.shipName());
        ship.setCr(0.7f);
        ship.setHullFraction(1f);
        return ship;
    }

    /** Feed/log label for the plan, e.g. {@code 1x wayfarer (wayfarer_Starting), 1000 credits}. */
    public static String describe(Plan plan) {
        if (plan == null) {
            return "no starter plan";
        }
        if (!plan.hasShips()) {
            return "0 ships (no starter hull resolved), " + Math.round(plan.credits()) + " credits";
        }
        ShipSpec spec = plan.ships().get(0);
        return plan.ships().size() + "x " + spec.hullId() + " (" + spec.variantId() + "), "
                + Math.round(plan.credits()) + " credits";
    }
}

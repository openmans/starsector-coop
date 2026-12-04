package coop.sandbox;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * R11.2: which fighter wings a carrier's launch bay may take, as a pure rule.
 *
 * <p>Starsector's bays carry a size ({@code SMALL}/{@code MEDIUM}/{@code LARGE}) for the mount art,
 * but the fitting rule is by type: a launch bay takes any LPC, and every LPC flies a
 * {@code FIGHTER}-size hull. The dialog therefore shows bays by slot and offers every wing the game
 * knows for that bay, minus the ones hidden from the codex; a wing whose variant is missing or is not
 * a fighter is not offered at all, because the engine would refuse it in the bay.
 *
 * <p>Pure: ids and labels in, records out. The engine adapter reads the catalogs.
 */
public final class CoopSandboxWings {

    /** The mount type a fighter wing needs. */
    public static final String LAUNCH_BAY = "LAUNCH_BAY";
    /** The hull size every fighter wing's variant has. */
    public static final String FIGHTER = "FIGHTER";

    /** One launch bay of a hull, as the fit dialog lists it. */
    public record Bay(String slotId, String size, String type) {

        public Bay {
            slotId = slotId == null ? "" : slotId.trim();
            size = canon(size);
            type = canon(type);
        }

        public boolean isLaunchBay() {
            return !slotId.isEmpty() && LAUNCH_BAY.equals(type);
        }

        public String describe() {
            String sizeText = size.isEmpty() ? "?" : size.toLowerCase(Locale.ROOT);
            return slotId + " [" + sizeText + " bay]";
        }
    }

    /** One wing the dialog may offer for a bay. */
    public record Choice(String wingId, String name, String role, String size, boolean hidden) {

        public Choice {
            wingId = wingId == null ? "" : wingId.trim();
            name = name == null ? "" : name.trim();
            role = role == null ? "" : role.trim();
            size = canon(size);
        }

        /** A broken spec (no variant, not a fighter) is not a choice. */
        public boolean isSelectable() {
            return !wingId.isEmpty() && !hidden && FIGHTER.equals(size);
        }

        public String label() {
            String text = name.isEmpty() ? wingId : name;
            return role.isEmpty() ? text : text + " (" + role.toLowerCase(Locale.ROOT) + ")";
        }
    }

    private CoopSandboxWings() {
    }

    /** True when the wing may be put in the bay. */
    public static boolean fits(Bay bay, Choice wing) {
        return bay != null && wing != null && bay.isLaunchBay() && wing.isSelectable();
    }

    /** Every wing that fits the bay, by name. Never null. */
    public static List<Choice> compatible(Bay bay, List<Choice> wings) {
        if (bay == null || wings == null || wings.isEmpty()) {
            return List.of();
        }
        List<Choice> out = new ArrayList<>();
        for (Choice wing : wings) {
            if (fits(bay, wing)) {
                out.add(wing);
            }
        }
        out.sort((left, right) -> left.name().compareToIgnoreCase(right.name()));
        return List.copyOf(out);
    }

    private static String canon(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }
}

package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * R11: whether a weapon fits a slot, in the terms Starsector's outfitting screen uses.
 *
 * <p>The fit dialog has to answer this question for every slot and every weapon in the game, and it
 * has to answer it <em>before</em> asking the engine, because the engine's own
 * {@code WeaponSlotAPI.weaponFits} needs a live variant and a live ship. The rules here are the
 * documented mount rules, written as a pure table:
 *
 * <ul>
 *   <li><b>Size.</b> A weapon may be no larger than its slot; smaller weapons fit larger slots.</li>
 *   <li><b>Mount type.</b> A dedicated mount takes its own weapon type; a hybrid takes ballistics
 *       and energy; a synergy takes energy and missiles; a composite takes ballistics and missiles;
 *       a universal takes everything.</li>
 *   <li><b>Non-slots.</b> Built-in, decorative, system and hidden slots are not choices.</li>
 * </ul>
 *
 * <p>The engine adapter still asks {@code weaponFits} when it builds the real variant - this class
 * is the dialog's fast, testable filter, not a replacement for the engine's last word.
 */
public final class CoopSandboxFitRules {

    /** The largest number of vents or capacitors a sandbox fit accepts, so a typo cannot break a hull. */
    public static final int MAX_VENTS = 1_000;
    public static final int MAX_CAPS = 1_000;

    /** One mount on a hull, as the fit dialog lists it. */
    public record Slot(String slotId, String size, String type, boolean builtIn,
                       boolean decorative, boolean system, boolean hidden) {

        public Slot {
            slotId = trim(slotId);
            size = canon(size);
            type = canon(type);
        }

        /** True when a weapon may be put in this mount at all. */
        public boolean isFittable() {
            return !slotId.isEmpty() && !builtIn && !decorative && !system && !hidden;
        }

        /** {@code Small ballistic}, for the row's secondary line. */
        public String describe() {
            String sizeText = size.isEmpty() ? "?" : size.toLowerCase(Locale.ROOT);
            String typeText = type.isEmpty() ? "?" : type.toLowerCase(Locale.ROOT);
            return sizeText + " " + typeText;
        }
    }

    /** One weapon the dialog may offer. */
    public record Weapon(String weaponId, String name, String size, String type, int opCost,
                         boolean hidden, Set<String> tags) {

        public Weapon {
            weaponId = trim(weaponId);
            name = trim(name);
            size = canon(size);
            type = canon(type);
            opCost = Math.max(0, opCost);
            tags = tags == null ? Set.of() : new LinkedHashSet<>(tags);
        }

        /** True for a weapon a player can fit (not a system, decorative or built-in one). */
        public boolean isFittable() {
            return !weaponId.isEmpty() && !hidden && !"SYSTEM".equals(type)
                    && !"BUILT_IN".equals(type) && !"DECORATIVE".equals(type)
                    && !"STATION_MODULE".equals(type) && !"LAUNCH_BAY".equals(type);
        }

        public String label() {
            return (name.isEmpty() ? weaponId : name) + " (" + opCost + " OP)";
        }
    }

    /**
     * One hullmod the dialog may toggle.
     *
     * <p>The flags are the game's own tags: {@code dmod} marks a D-mod, {@code no_build_in} a mod
     * that cannot be made a built-in (S-mod), {@code DO_can_not_add} a mod the campaign refuses to
     * install, {@code civOnly} a civilian-only mod. {@code hidden} covers both hide flags.
     */
    public record Mod(String modId, String name, boolean hidden, boolean hiddenEverywhere,
                      boolean dMod, int cost, boolean noBuildIn, boolean notAddable,
                      boolean civOnly) {

        public Mod {
            modId = trim(modId);
            name = trim(name);
            cost = Math.max(0, cost);
        }

        /** Kept for callers that predate the tag flags; assumes a plain, installable hullmod. */
        public Mod(String modId, String name, boolean hidden, boolean hiddenEverywhere,
                   boolean dMod, int cost) {
            this(modId, name, hidden, hiddenEverywhere, dMod, cost, false, false, false);
        }

        /**
         * A mod is offered when the game does not hide it and it belongs to the hull's family:
         * D-mods only on a D-hull, civilian-only mods only on a civilian hull. Ordinary mods are
         * offered on every hull, including a D-hull (a damaged ship can still be fitted).
         */
        public boolean selectable(boolean hullIsDHull) {
            return selectable(hullIsDHull, true, false);
        }

        /**
         * The full rule. {@code forSMod} asks the stricter question: can this be built in? A D-mod
         * cannot, and neither can a mod tagged {@code no_build_in}.
         */
        public boolean selectable(boolean hullIsDHull, boolean hullIsCivilian, boolean forSMod) {
            if (modId.isEmpty() || hidden || hiddenEverywhere || notAddable) {
                return false;
            }
            if (forSMod && (dMod || noBuildIn)) {
                return false;
            }
            if (dMod && !hullIsDHull) {
                return false;
            }
            return !civOnly || hullIsCivilian;
        }

        /** True when this mod may be made a built-in (S-mod). */
        public boolean canSMod() {
            return !modId.isEmpty() && !hidden && !hiddenEverywhere && !notAddable && !dMod
                    && !noBuildIn;
        }

        public String label() {
            return (name.isEmpty() ? modId : name) + (cost > 0 ? " (" + cost + " OP)" : "");
        }
    }

    private CoopSandboxFitRules() {
    }

    /**
     * The rule table: may {@code weapon} go into {@code slot}?
     *
     * <p>Unknown types are refused rather than waved through. A weapon whose type this table does
     * not know is a weapon the dialog cannot promise the engine will accept; refusing it turns a
     * mysterious engine refusal into a row that is visibly not offered.
     */
    public static boolean isCompatible(Slot slot, Weapon weapon) {
        if (slot == null || weapon == null || !slot.isFittable() || !weapon.isFittable()) {
            return false;
        }
        if (!sizeFits(slot.size(), weapon.size())) {
            return false;
        }
        return typeAccepts(slot.type(), weapon.type());
    }

    /** True when a weapon of {@code weaponSize} physically fits a mount of {@code slotSize}. */
    public static boolean sizeFits(String slotSize, String weaponSize) {
        int slot = sizeRank(slotSize);
        int weapon = sizeRank(weaponSize);
        return slot >= 0 && weapon >= 0 && weapon <= slot;
    }

    /** The mount-type rule. Public so the dialog and the tests read the same table. */
    public static boolean typeAccepts(String slotType, String weaponType) {
        String mount = canon(slotType);
        String gun = canon(weaponType);
        if (mount.isEmpty() || gun.isEmpty()) {
            return false;
        }
        return switch (mount) {
            case "UNIVERSAL" -> switch (gun) {
                case "BALLISTIC", "ENERGY", "MISSILE", "HYBRID", "SYNERGY", "COMPOSITE",
                     "UNIVERSAL" -> true;
                default -> false;
            };
            case "BALLISTIC" -> "BALLISTIC".equals(gun);
            case "ENERGY" -> "ENERGY".equals(gun);
            case "MISSILE" -> "MISSILE".equals(gun);
            case "HYBRID" -> "BALLISTIC".equals(gun) || "ENERGY".equals(gun) || "HYBRID".equals(gun);
            case "SYNERGY" -> "ENERGY".equals(gun) || "MISSILE".equals(gun) || "SYNERGY".equals(gun);
            case "COMPOSITE" -> "BALLISTIC".equals(gun) || "MISSILE".equals(gun)
                    || "COMPOSITE".equals(gun);
            default -> false;
        };
    }

    /** Every weapon that fits the slot, larger first and then by name. Never null. */
    public static List<Weapon> compatible(Slot slot, List<Weapon> weapons) {
        if (slot == null || weapons == null || weapons.isEmpty()) {
            return List.of();
        }
        List<Weapon> out = new ArrayList<>();
        for (Weapon weapon : weapons) {
            if (isCompatible(slot, weapon)) {
                out.add(weapon);
            }
        }
        out.sort((left, right) -> {
            int bySize = Integer.compare(sizeRank(right.size()), sizeRank(left.size()));
            if (bySize != 0) {
                return bySize;
            }
            return left.name().compareToIgnoreCase(right.name());
        });
        return out;
    }

    /** Clamps a requested vent count into the accepted range. */
    public static int clampVents(int value) {
        return Math.max(0, Math.min(MAX_VENTS, value));
    }

    /** Clamps a requested capacitor count into the accepted range. */
    public static int clampCaps(int value) {
        return Math.max(0, Math.min(MAX_CAPS, value));
    }

    /** Small = 0, medium = 1, large = 2; anything else is -1 (does not fit anything). */
    static int sizeRank(String size) {
        return switch (canon(size)) {
            case "SMALL" -> 0;
            case "MEDIUM" -> 1;
            case "LARGE" -> 2;
            default -> -1;
        };
    }

    /** Upper-cased, trimmed, null-safe: the canonical form every comparison uses. */
    static String canon(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}

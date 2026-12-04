package coop.sandbox;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * R11: one hull a sandbox player may spawn, as the picker sees it.
 *
 * <p>The sandbox lists <em>every</em> hull the game knows, which is the point: a test range that
 * only offers the campaign's ships cannot test a modded capital, a station or a civilian hull. The
 * list therefore has to be filterable by the three questions a player actually asks - how big, whose,
 * and what is it called - and those questions are answered here, without an engine class, so the
 * whole search is unit-tested.
 *
 * <p>{@link #size} is the engine's own {@code HullSize} written as text: the sandbox package must
 * stay loadable in a test JVM with no game, and a {@code ShipAPI.HullSize} field would drag the game
 * in. {@link Size#of(String)} maps the engine's {@code name()} back.
 *
 * @param hullId       engine hull id ({@code wolf}, {@code onslaught}); the one field required
 * @param hullName     display name, as the codex shows it
 * @param designation  the class line ({@code Frigate}, {@code Cruiser}) when the hull has one
 * @param size         hull size bucket; {@link Size#OTHER} for a hull the engine does not classify
 * @param factionId    manufacturer / faction key, for the faction filter
 * @param fleetPoints  fleet point cost, for sorting and for the label
 * @param tags         the hull's tag set, copied; never null
 * @param station      true for a station hull
 * @param module       true for a station module (not spawnable on its own)
 * @param civilian     true for a civilian hull
 * @param fighter      true for a fighter/wing hull
 * @param hidden       true for a hull the game hides from the codex
 * @param variantCount how many stock variants the hull has (0 means the picker offers only "empty")
 */
public record CoopSandboxHull(String hullId, String hullName, String designation,
                              Size size, String factionId, int fleetPoints,
                              Set<String> tags, boolean station, boolean module,
                              boolean civilian, boolean fighter, boolean hidden,
                              int variantCount) {

    /** How big a hull is, in the order the picker groups them. */
    public enum Size {
        FIGHTER,
        FRIGATE,
        DESTROYER,
        CRUISER,
        CAPITAL_SHIP,
        /** A hull the engine does not bucket (station, module, modded oddity). */
        OTHER;

        /** The engine's {@code HullSize.name()}, or {@link #OTHER} for anything unknown. */
        public static Size of(String engineName) {
            String value = engineName == null ? "" : engineName.trim().toUpperCase(Locale.ROOT);
            for (Size size : values()) {
                if (size.name().equals(value)) {
                    return size;
                }
            }
            return OTHER;
        }

        /** Ascending size, so a sort puts frigates before capitals and the oddities last. */
        public int rank() {
            return ordinal();
        }

        /** The short label a filter button shows: {@code All}, {@code Frigate}, {@code Capital}. */
        public String shortLabel() {
            return switch (this) {
                case FIGHTER -> "Fighter";
                case FRIGATE -> "Frigate";
                case DESTROYER -> "Destroyer";
                case CRUISER -> "Cruiser";
                case CAPITAL_SHIP -> "Capital";
                case OTHER -> "Other";
            };
        }
    }

    public CoopSandboxHull {
        hullId = trim(hullId);
        hullName = trim(hullName);
        designation = trim(designation);
        size = size == null ? Size.OTHER : size;
        factionId = trim(factionId);
        fleetPoints = Math.max(0, fleetPoints);
        tags = tags == null ? Set.of() : new LinkedHashSet<>(tags);
        variantCount = Math.max(0, variantCount);
    }

    /** True when the hull has an id and can exist on its own in an arena. */
    public boolean isSpawnable() {
        return !hullId.isEmpty() && !module;
    }

    /** True for a hull that is meant to fight (not a pure freighter/tanker/civilian). */
    public boolean isCombat() {
        return !civilian && !module && !fighter;
    }

    /** The hull's name, with the class line when it adds something: {@code Wolf (Frigate)}. */
    public String label() {
        String name = hullName.isEmpty() ? hullId : hullName;
        if (designation.isEmpty() || name.toLowerCase(Locale.ROOT)
                .contains(designation.toLowerCase(Locale.ROOT))) {
            return name;
        }
        return name + " (" + designation + ")";
    }

    /** What the search box matches against: ids, names, the class line, the size and the faction. */
    public String searchText() {
        return (hullId + " " + hullName + " " + designation + " " + size.shortLabel() + " "
                + factionId).toLowerCase(Locale.ROOT);
    }

    /** True when every whitespace-separated word of {@code query} appears in the search text. */
    public boolean matches(String query) {
        String value = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return true;
        }
        String haystack = searchText();
        for (String word : value.split("\\s+")) {
            if (!word.isEmpty() && !haystack.contains(word)) {
                return false;
            }
        }
        return true;
    }

    /** Size first, then the display name, then the id: a stable, human order. */
    public static int compare(CoopSandboxHull left, CoopSandboxHull right) {
        if (left == null && right == null) {
            return 0;
        }
        if (left == null) {
            return 1;
        }
        if (right == null) {
            return -1;
        }
        int bySize = Integer.compare(left.size().rank(), right.size().rank());
        if (bySize != 0) {
            return bySize;
        }
        int byName = left.label().compareToIgnoreCase(right.label());
        if (byName != 0) {
            return byName;
        }
        return left.hullId().compareToIgnoreCase(right.hullId());
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}

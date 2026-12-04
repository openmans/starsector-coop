package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * R11: the three questions the hull picker asks, and the list they produce.
 *
 * <p>Every hull in the game is a lot of rows. The picker stays usable because the list can be
 * narrowed by size, by faction and by a free-text search, and because the narrowing is a pure
 * function of the hull records: the same filter that drives the buttons is the one the tests pin.
 *
 * <p>Defaults are deliberately inclusive - civilian hulls and stations are listed, modules are not,
 * and hidden hulls are not - because a sandbox exists to put odd hulls in front of a weapon, not to
 * police what a player may test. A module is excluded because the engine builds it as part of a
 * parent station; spawning one alone is a broken hull, not an interesting one.
 *
 * @param query           every whitespace-separated word must match the hull's search text
 * @param size            one size, or null for all sizes
 * @param factionId       one faction/manufacturer key, or empty for all
 * @param includeCivilian true to list freighters, tankers and liners
 * @param includeStations true to list station hulls
 * @param includeModules  true to list station modules (off: they need a parent)
 * @param includeHidden   true to list hulls the codex hides
 */
public record CoopSandboxFilters(String query, CoopSandboxHull.Size size, String factionId,
                                 boolean includeCivilian, boolean includeStations,
                                 boolean includeModules, boolean includeHidden) {

    public CoopSandboxFilters {
        query = query == null ? "" : query.trim();
        factionId = factionId == null ? "" : factionId.trim();
    }

    /** The list a fresh picker opens with: everything spawnable, size/faction/query unset. */
    public static CoopSandboxFilters any() {
        return new CoopSandboxFilters("", null, "", true, true, false, false);
    }

    public CoopSandboxFilters withQuery(String value) {
        return new CoopSandboxFilters(value, size, factionId, includeCivilian, includeStations,
                includeModules, includeHidden);
    }

    public CoopSandboxFilters withSize(CoopSandboxHull.Size value) {
        return new CoopSandboxFilters(query, value, factionId, includeCivilian, includeStations,
                includeModules, includeHidden);
    }

    public CoopSandboxFilters withFaction(String value) {
        return new CoopSandboxFilters(query, size, value, includeCivilian, includeStations,
                includeModules, includeHidden);
    }

    /** True when this hull passes every active filter. */
    public boolean accepts(CoopSandboxHull hull) {
        if (hull == null || hull.hullId().isEmpty()) {
            return false;
        }
        if (size != null && hull.size() != size) {
            return false;
        }
        if (!factionId.isEmpty() && !factionId.equalsIgnoreCase(hull.factionId())) {
            return false;
        }
        if (!includeCivilian && hull.civilian()) {
            return false;
        }
        if (!includeStations && hull.station()) {
            return false;
        }
        if (!includeModules && hull.module()) {
            return false;
        }
        if (!includeHidden && hull.hidden()) {
            return false;
        }
        return hull.matches(query);
    }

    /** The accepted hulls, in size/name order. Never null. */
    public List<CoopSandboxHull> apply(List<CoopSandboxHull> hulls) {
        if (hulls == null || hulls.isEmpty()) {
            return List.of();
        }
        List<CoopSandboxHull> out = new ArrayList<>();
        for (CoopSandboxHull hull : hulls) {
            if (accepts(hull)) {
                out.add(hull);
            }
        }
        out.sort(CoopSandboxHull::compare);
        return out;
    }

    /** The distinct faction keys the given hulls carry, sorted, for the faction button. */
    public static List<String> factions(List<CoopSandboxHull> hulls) {
        if (hulls == null || hulls.isEmpty()) {
            return List.of();
        }
        Set<String> factions = new LinkedHashSet<>();
        for (CoopSandboxHull hull : hulls) {
            if (hull != null && !hull.factionId().isEmpty()) {
                factions.add(hull.factionId());
            }
        }
        List<String> out = new ArrayList<>(factions);
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    /**
     * The next faction in the ring: {@code ""} (all), then each faction, then back to all. A
     * faction that has disappeared from the list (a filter changed under it) restarts at all
     * rather than leaving the button on a value nothing can match.
     */
    public static String nextFaction(String current, List<String> factions) {
        List<String> ring = new ArrayList<>();
        ring.add("");
        if (factions != null) {
            for (String faction : factions) {
                if (faction != null && !faction.isBlank() && !faction.equalsIgnoreCase("all")) {
                    ring.add(faction.trim());
                }
            }
        }
        String value = current == null ? "" : current.trim();
        int index = -1;
        for (int i = 0; i < ring.size(); i++) {
            if (ring.get(i).equalsIgnoreCase(value)) {
                index = i;
                break;
            }
        }
        return ring.get(Math.floorMod(index + 1, ring.size()));
    }

    /** The next size in the ring, from {@code null} (all) through every bucket and back. */
    public static CoopSandboxHull.Size nextSize(CoopSandboxHull.Size current) {
        if (current == null) {
            return CoopSandboxHull.Size.FIGHTER;
        }
        int next = current.ordinal() + 1;
        return next >= CoopSandboxHull.Size.values().length ? null
                : CoopSandboxHull.Size.values()[next];
    }

    /** A human label for the faction button: the key, title-cased, or {@code All}. */
    public String factionLabel() {
        if (factionId.isEmpty()) {
            return "All";
        }
        String value = factionId.replace('_', ' ').trim();
        if (value.isEmpty()) {
            return "All";
        }
        return Character.toUpperCase(value.charAt(0)) + value.substring(1).toLowerCase(Locale.ROOT);
    }

    /** A human label for the size button. */
    public String sizeLabel() {
        return size == null ? "All" : size.shortLabel();
    }
}

package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R11.2: the fits a sandbox player saves, per hull, in this session.
 *
 * <p>The campaign's own autofit list is read-only to mods in this build - {@code AutofitVariantsAPI}
 * exposes {@code getTargetVariants} and nothing else - so the sandbox keeps its own list. It is
 * deliberately session-only: the sandbox promises to leave no trace in the save, and a fit saved to
 * the campaign's refit screen would be exactly such a trace. The panel lists these choices next to
 * the stock variants, and spawning from one rebuilds that fit.
 *
 * <p>Names collide often ("Wolf fit", "Wolf fit"), so {@link #save} keeps the first name and numbers
 * the rest; ids never collide because they carry a session counter. Pure and testable: no engine.
 */
public final class CoopSandboxSavedFits {

    /** Prefix of every saved-fit variant id; not a real variant, like the built fit ids. */
    public static final String ID_PREFIX = "sbx_saved_";

    /** One saved fit: an id the picker can select, a display name, and the fit itself. */
    public record Saved(String id, String hullId, String name, CoopSandboxFit fit) {

        public Saved {
            id = id == null ? "" : id.trim();
            hullId = hullId == null ? "" : hullId.trim();
            name = name == null ? "" : name.trim();
            fit = fit == null ? CoopSandboxFit.empty() : fit;
        }

        public String label() {
            return name.isEmpty() ? id : name;
        }
    }

    private final Map<String, List<Saved>> byHull = new LinkedHashMap<>();
    private long seq;

    /** True when the id names a saved fit rather than a stock variant. */
    public static boolean isSavedId(String variantId) {
        return variantId != null && variantId.trim().startsWith(ID_PREFIX);
    }

    /**
     * Saves one fit under a name. A blank name becomes {@code <Hull> fit}; a name already used on
     * the same hull gets a {@code 2}, {@code 3}, ... suffix, so the list never holds two rows that
     * look identical.
     */
    public Saved save(String hullId, String name, CoopSandboxFit fit) {
        String hull = hullId == null ? "" : hullId.trim();
        if (hull.isEmpty()) {
            return null;
        }
        String base = name == null ? "" : name.trim();
        if (base.isEmpty()) {
            base = hull + " fit";
        }
        List<Saved> existing = byHull.computeIfAbsent(hull, key -> new ArrayList<>());
        String unique = base;
        int suffix = 2;
        while (nameTaken(existing, unique)) {
            unique = base + " " + suffix;
            suffix++;
        }
        Saved saved = new Saved(ID_PREFIX + (++seq), hull, unique,
                fit == null ? CoopSandboxFit.empty() : fit);
        existing.add(saved);
        return saved;
    }

    private static boolean nameTaken(List<Saved> saved, String name) {
        for (Saved entry : saved) {
            if (entry.name().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** The saved fits of one hull, in save order. Never null. */
    public List<Saved> list(String hullId) {
        List<Saved> saved = byHull.get(hullId == null ? "" : hullId.trim());
        return saved == null ? List.of() : List.copyOf(saved);
    }

    /** One saved fit by id, or null. */
    public Saved find(String hullId, String id) {
        String key = hullId == null ? "" : hullId.trim();
        String wanted = id == null ? "" : id.trim();
        if (key.isEmpty() || wanted.isEmpty()) {
            return null;
        }
        List<Saved> saved = byHull.get(key);
        if (saved == null) {
            return null;
        }
        for (Saved entry : saved) {
            if (entry.id().equals(wanted)) {
                return entry;
            }
        }
        return null;
    }

    /** Removes one saved fit; false when it was not there. */
    public boolean remove(String hullId, String id) {
        Saved found = find(hullId, id);
        if (found == null) {
            return false;
        }
        byHull.get(hullId.trim()).remove(found);
        return true;
    }

    /** Drops every saved fit; a new campaign or a reset starts empty. */
    public void clear() {
        byHull.clear();
        seq = 0L;
    }

    /** How many fits are saved across all hulls. */
    public int size() {
        int total = 0;
        for (List<Saved> saved : byHull.values()) {
            total += saved.size();
        }
        return total;
    }
}

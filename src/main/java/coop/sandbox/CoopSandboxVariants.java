package coop.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * R11: what a hull can be spawned as, in the order the picker offers it.
 *
 * <p>Three sources, and the player asked for all three: the hull's stock variants, the variants
 * saved in the current campaign, and a bare "empty hull". The stock list is the baseline, a saved
 * variant is the player's own fit and is marked as such, and the empty hull is last because it is
 * the escape hatch - the hull with no weapons and no mods, ready for the fit dialog.
 *
 * <p>Deduplication matters more than it looks: a saved variant usually started life as a stock one,
 * and offering the same id twice would make the picker cycle through an entry that does nothing.
 * The saved role wins when both sources name the same id, because that is the one the player edited.
 *
 * <p>Pure: ids and labels in, records out. The engine adapter supplies the three id lists.
 */
public final class CoopSandboxVariants {

    /** Where a variant choice came from, which is also what its label says. */
    public enum Kind {
        /** A stock variant that ships with the hull. */
        DEFAULT,
        /** A variant the player saved in this campaign. */
        SAVED,
        /** The bare hull: no weapons, no hullmods. */
        EMPTY
    }

    /** One entry of the variant list. {@code variantId} may be empty only for a broken input. */
    public record Choice(String variantId, String label, Kind kind) {

        public Choice {
            variantId = variantId == null ? "" : variantId.trim();
            label = label == null ? "" : label.trim();
            kind = kind == null ? Kind.DEFAULT : kind;
        }

        public boolean isValid() {
            return !variantId.isEmpty();
        }

        /** What the row shows: the label, plus the source when it is not a stock variant. */
        public String rowLabel() {
            String text = label.isEmpty() ? variantId : label;
            return switch (kind) {
                case SAVED -> text + " (saved)";
                case EMPTY -> text + " (empty)";
                case DEFAULT -> text;
            };
        }
    }

    private CoopSandboxVariants() {
    }

    /**
     * The picker's list for one hull.
     *
     * @param hullId       the hull the variants belong to, used to shorten ids into labels
     * @param defaultIds   stock variant ids, in the engine's order
     * @param savedIds     variants saved in the current campaign, in the player's order
     * @param emptyId      the id the adapter will give the bare hull, or empty to offer none
     * @return stock variants, then saved-only variants, then the empty hull; never null
     */
    public static List<Choice> build(String hullId, List<String> defaultIds, List<String> savedIds,
                                     String emptyId) {
        String hull = hullId == null ? "" : hullId.trim();
        Set<String> seen = new LinkedHashSet<>();
        List<Choice> out = new ArrayList<>();

        addAll(out, seen, defaultIds, hull, Kind.DEFAULT);
        if (savedIds != null) {
            for (String raw : savedIds) {
                String id = raw == null ? "" : raw.trim();
                if (id.isEmpty()) {
                    continue;
                }
                int existing = indexOfId(out, id);
                if (existing >= 0) {
                    // A saved variant that started as a stock one is the player's edit of it: the
                    // saved role wins, and the id stays where the stock list put it.
                    Choice previous = out.get(existing);
                    out.set(existing, new Choice(id, previous.label(), Kind.SAVED));
                    continue;
                }
                seen.add(id);
                out.add(new Choice(id, labelFor(hull, id, Kind.SAVED), Kind.SAVED));
            }
        }

        String empty = emptyId == null ? "" : emptyId.trim();
        if (!empty.isEmpty() && seen.add(empty)) {
            out.add(new Choice(empty, "Empty hull", Kind.EMPTY));
        }
        return out;
    }

    private static void addAll(List<Choice> out, Set<String> seen, List<String> ids, String hullId,
                               Kind kind) {
        if (ids == null) {
            return;
        }
        for (String raw : ids) {
            String id = raw == null ? "" : raw.trim();
            if (id.isEmpty() || !seen.add(id)) {
                continue;
            }
            out.add(new Choice(id, labelFor(hullId, id, kind), kind));
        }
    }

    private static int indexOfId(List<Choice> choices, String id) {
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).variantId().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * A display label for a variant id. The engine's ids are {@code hull_Word_Word}; the hull prefix
     * is noise in a list that already belongs to that hull, so it is dropped and the rest is spaced.
     * A saved variant keeps its role in the label, added by {@link Choice#rowLabel()}.
     */
    static String labelFor(String hullId, String variantId, Kind kind) {
        String id = variantId == null ? "" : variantId.trim();
        if (id.isEmpty()) {
            return "";
        }
        if (kind == Kind.EMPTY) {
            return "Empty hull";
        }
        String label = id;
        String prefix = hullId == null ? "" : hullId.trim();
        if (!prefix.isEmpty() && label.toLowerCase(Locale.ROOT)
                .startsWith(prefix.toLowerCase(Locale.ROOT))) {
            label = label.substring(prefix.length());
            if (label.startsWith("_")) {
                label = label.substring(1);
            }
        }
        label = label.replace('_', ' ').trim();
        if (label.isEmpty()) {
            label = id;
        }
        if (label.equalsIgnoreCase("standard") || label.equalsIgnoreCase("default")) {
            return "Standard";
        }
        return label;
    }

    /** The chosen id at {@code index}, or {@code ""} when the list has no such row. */
    public static String idAt(List<Choice> choices, int index) {
        if (choices == null || index < 0 || index >= choices.size()) {
            return "";
        }
        Choice choice = choices.get(index);
        return choice == null ? "" : choice.variantId();
    }

    /** The index of {@code variantId}, or 0 (the first entry) when it is not in the list. */
    public static int indexOf(List<Choice> choices, String variantId) {
        if (choices == null || choices.isEmpty()) {
            return 0;
        }
        String id = variantId == null ? "" : variantId.trim();
        for (int i = 0; i < choices.size(); i++) {
            Choice choice = choices.get(i);
            if (choice != null && choice.variantId().equals(id)) {
                return i;
            }
        }
        return 0;
    }

    /** Moves {@code index} by {@code delta} through the list, wrapping. Empty list gives 0. */
    public static int cycle(List<Choice> choices, int index, int delta) {
        int size = choices == null ? 0 : choices.size();
        if (size <= 0) {
            return 0;
        }
        return Math.floorMod(index + delta, size);
    }
}

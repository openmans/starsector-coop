package coop.interest;

import java.util.Objects;

/**
 * One cell of the co-op interest model: the granularity at which "being together" is decided.
 *
 * <p>For {@link CoopCellKind#SYSTEM} the id is the location (system) id, and two players whose cells
 * are equal are together on any distance - a cell is the system in its entirety, as the R13 decision
 * put it. For {@link CoopCellKind#HYPER} there is a single cell whose id is always
 * {@link #HYPER_ID}; proximity inside it is judged separately by {@link CoopInterestRules}.
 *
 * <p>Immutable record: equality is exactly the pair (kind, id), which is what
 * {@link CoopInterestRules#sameCell} exposes as a predicate.
 */
public record CoopCell(CoopCellKind kind, String id) {

    /** The only id a {@link CoopCellKind#HYPER} cell may carry; hyperspace is not divided by id. */
    public static final String HYPER_ID = "HYPER";

    public CoopCell {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("cell id must not be blank");
        }
        // A hyperspace cell with a made-up id would silently split hyperspace into several cells,
        // i.e. players standing on top of each other would not be together. Refuse it at construction.
        if (kind == CoopCellKind.HYPER && !HYPER_ID.equals(id)) {
            throw new IllegalArgumentException(
                    "the hyperspace cell id is \"" + HYPER_ID + "\", got \"" + id + "\"");
        }
    }

    /** The cell of one whole star system, keyed by its location id. */
    public static CoopCell system(String systemId) {
        return new CoopCell(CoopCellKind.SYSTEM, systemId);
    }

    /** The single hyperspace cell. */
    public static CoopCell hyper() {
        return new CoopCell(CoopCellKind.HYPER, HYPER_ID);
    }

    public boolean isHyper() {
        return kind == CoopCellKind.HYPER;
    }
}

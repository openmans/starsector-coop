package coop.cell;

import coop.interest.CoopCell;

import java.util.Objects;

/**
 * The canonical string key that {@link CellLeaseRegistry} and {@link CellStore} use for an interest
 * cell.
 *
 * <p>Leases and versions are keyed by a string rather than by a {@link CoopCell} because they outlive
 * the frame that produced them: a lease is renewed 20 s at a time, and a version is compared long
 * after the snapshot it came from. This is the one place where the interest model's cell is projected
 * onto that key, so the two cell kinds can never collide - the kind name is part of the key, and no
 * two {@link coop.interest.CoopCellKind} constants share a name.
 */
public final class CoopCellKey {

    private CoopCellKey() {
    }

    /**
     * The key for a cell.
     *
     * @param cell the interest cell
     * @return {@code "<KIND>:<id>"}, for example {@code "SYSTEM:jangala"} or {@code "HYPER:HYPER"}
     */
    public static String of(CoopCell cell) {
        Objects.requireNonNull(cell, "cell");
        return cell.kind().name() + ':' + cell.id();
    }
}

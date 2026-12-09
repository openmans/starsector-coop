package coop.cell;

/**
 * Why a cell write was accepted or refused, in the order the V4 state layer evaluates it.
 *
 * <p>The values are a closed set because the caller has to act on each one differently: an accepted
 * write advances the cell, a conflict or stale sequence means "resync and retry from the new base",
 * and an ownership refusal means "stop writing this cell at all".
 */
public enum CellWriteResult {
    /** The write was applied; the cell now carries the new version and hash. */
    ACCEPTED,
    /** The writer's base is not the cell's current version (or a first-write base is missing/spurious). */
    CONFLICT,
    /** A live lease exists but belongs to another writer. */
    NOT_OWNER,
    /** The base matched but the new sequence number is not strictly greater than the base's. */
    STALE_SEQ,
    /** No live lease exists for the cell, so nobody may write it. */
    NO_LEASE
}

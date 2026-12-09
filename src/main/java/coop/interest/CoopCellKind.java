package coop.interest;

/**
 * What kind of space an interest cell (a "who is together with whom" cell) is carved out of.
 *
 * <p>The co-op interest model has exactly two granularities, and they are not comparable: a
 * {@link #SYSTEM} cell is a whole star system, so every player in it is together no matter where
 * they stand; a {@link #HYPER} cell is a radius in hyperspace, so proximity decides. The kind is part
 * of {@link CoopCell}'s identity, so the same textual id can never make a system cell and a
 * hyperspace cell compare equal.
 */
public enum CoopCellKind {
    /** One whole star system, identified by its location id. Distance inside it is irrelevant. */
    SYSTEM,
    /** Hyperspace, one global cell; players are together only while near each other. */
    HYPER
}

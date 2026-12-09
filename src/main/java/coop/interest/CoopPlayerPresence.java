package coop.interest;

import java.util.Objects;

/**
 * One player's position as the interest model sees it: who, in which cell, and where inside it.
 *
 * <p>{@code x}/{@code y} are the player's system-local or hyperspace coordinates, whichever the cell
 * describes; the model does not care which, only that two presences in the same cell can be compared
 * with {@link #distanceTo}. Immutable record.
 */
public record CoopPlayerPresence(String playerId, CoopCell cell, float x, float y) {

    public CoopPlayerPresence {
        Objects.requireNonNull(playerId, "playerId");
        if (playerId.isBlank()) {
            throw new IllegalArgumentException("playerId must not be blank");
        }
        Objects.requireNonNull(cell, "cell");
    }

    /**
     * Straight-line distance to another presence, in the units of the shared coordinate space. The
     * caller is responsible for only asking about presences in the same cell; the number is still
     * well defined across cells, it just has no meaning there.
     */
    public float distanceTo(CoopPlayerPresence other) {
        Objects.requireNonNull(other, "other");
        return (float) Math.hypot((double) x - other.x, (double) y - other.y);
    }

    /** True when both presences sit in the same cell; distance plays no part. */
    public boolean sameCellAs(CoopPlayerPresence other) {
        return other != null && cell.equals(other.cell);
    }
}

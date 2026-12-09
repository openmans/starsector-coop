package coop.cell;

import java.util.Objects;

/**
 * A time-bounded right to simulate and write one {@link CellStore} cell, granted by the host.
 *
 * <p>The interval is half-open: a lease is live for every {@code now} strictly before
 * {@link #expiresAtMillis} and dead from that instant on, which is what makes an expiry exact rather
 * than "expires somewhere in the next millisecond". {@link #grantedAtMillis} is provenance, not a
 * lower bound - a clock correction that puts {@code now} before the grant must not revoke a lease
 * that the holder is still renewing.
 *
 * <p>Immutable value: two leases are equal only when every field matches, so a renewal (new expiry,
 * or even a new grant time) is observably a different lease. A lease must last a positive amount of
 * time; a zero-length grant is refused rather than being a lease that is never live.
 */
public record CellLease(
        String cellKey,
        String ownerId,
        CoopWriterRank rank,
        long grantedAtMillis,
        long expiresAtMillis) {

    public CellLease {
        Objects.requireNonNull(cellKey, "cellKey");
        if (cellKey.isBlank()) {
            throw new IllegalArgumentException("cellKey must not be blank");
        }
        Objects.requireNonNull(ownerId, "ownerId");
        if (ownerId.isBlank()) {
            throw new IllegalArgumentException("ownerId must not be blank");
        }
        Objects.requireNonNull(rank, "rank");
        if (expiresAtMillis <= grantedAtMillis) {
            throw new IllegalArgumentException(
                    "lease must end after it starts: " + grantedAtMillis + " -> " + expiresAtMillis);
        }
    }

    /**
     * Whether the lease is still in force at {@code nowMillis}.
     *
     * @param nowMillis the caller's clock; equal to {@link #expiresAtMillis} already means expired
     */
    public boolean isValidAt(long nowMillis) {
        return nowMillis < expiresAtMillis;
    }

    /**
     * How much of the lease is left at {@code nowMillis}, clamped at zero once it has expired.
     *
     * @param nowMillis the caller's clock
     * @return the time until expiry in milliseconds, never negative
     */
    public long ttlRemaining(long nowMillis) {
        if (nowMillis >= expiresAtMillis) {
            return 0L;
        }
        long remaining = expiresAtMillis - nowMillis;
        // A clock far enough below the grant could overflow the subtraction; a lease is then simply
        // reported as "plenty left" rather than as a negative duration.
        return remaining > 0L ? remaining : Long.MAX_VALUE;
    }
}

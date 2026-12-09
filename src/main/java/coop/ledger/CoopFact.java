package coop.ledger;

/**
 * One immutable global fact, as the host ordered it.
 *
 * <p><b>Identity is {@code id}, order is {@code hostSeq}.</b> The id dedupes re-delivery (the same
 * fact can arrive more than once after a drop or a resend); the sequence number is assigned by the
 * host on receipt and is the only ordering the ledger trusts. {@code atHostMillis} is the world
 * calendar time the fact belongs to and is used for offline catch-up, never for ordering: a fact
 * about day 12 can arrive after a fact about day 14, and both keep their host order.
 *
 * <p>{@code cellKey} is the interest cell the fact was raised in (a system id, or the hyperspace
 * cell). It does not affect ordering; it exists so a later phase can route or filter a fact without
 * parsing {@code payload}. {@code payload} is an opaque, kind-specific body (the eventual wire
 * codec will own its format) and may be empty.
 *
 * <p>The compact constructor normalizes instead of storing nullable fields: a blank id, a missing
 * kind or a negative sequence is a programming error and throws; a null payload or cell becomes
 * {@code ""}; a negative timestamp is clamped to 0.
 */
public record CoopFact(String id, CoopFactKind kind, long hostSeq, long atHostMillis,
                       String cellKey, String payload) {

    public CoopFact {
        id = id == null ? "" : id.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("fact id is required");
        }
        if (kind == null) {
            throw new IllegalArgumentException("fact kind is required: " + id);
        }
        if (hostSeq < 0L) {
            throw new IllegalArgumentException("hostSeq must be >= 0: " + hostSeq);
        }
        atHostMillis = Math.max(0L, atHostMillis);
        cellKey = cellKey == null ? "" : cellKey.trim();
        payload = payload == null ? "" : payload;
    }

    /** Convenience for a fact with no cell and no payload. */
    public static CoopFact of(String id, CoopFactKind kind, long hostSeq, long atHostMillis) {
        return new CoopFact(id, kind, hostSeq, atHostMillis, "", "");
    }
}

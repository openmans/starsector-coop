package coop.ledger;

import java.util.List;

/**
 * Pure catch-up planner for the R13 fact journal: after a reconnect it produces the ordered batch
 * the host must resend, and it remembers what the peer has acknowledged so a stale handshake cannot
 * push the replay backwards.
 *
 * <p><b>What is sent.</b> {@link #plan(long, int)} returns retained facts with {@code hostSeq}
 * strictly greater than the peer's watermark, in the ledger's host order — never arrival order, never
 * a timestamp order. The watermark is the higher of the caller-supplied peer watermark and the
 * highest sequence {@link #acknowledge(long)} has recorded: a peer that reports an older position
 * after a drop gets only what is genuinely new, not an acknowledged fact a second time.
 *
 * <p><b>Idempotent by construction.</b> Planning does not consume anything: calling
 * {@link #plan(long, int)} twice with the same watermark returns the same facts, and delivering a
 * batch twice is harmless because the peer's ledger dedupes by fact id. Only an acknowledgement
 * moves the planner's watermark, so a batch lost in flight is re-offered on the next plan — the
 * absence of an ack, not a timer, is what triggers a resend.
 *
 * <p><b>Cap and order.</b> {@code maxFacts} bounds one batch. The cap truncates the <em>tail</em>:
 * a batch always starts at the oldest missed fact, because a relay that skipped a fact and came
 * back for it later would deliver it out of host order. The caller acks the last fact of the batch
 * and plans again. A zero cap sends nothing; a negative one is a programming error.
 *
 * <p><b>Gaps.</b> {@link #hasGap(long)} reports the one loss the planner cannot fix: the peer's
 * watermark lies inside the prefix {@link CoopFactLedger#compact(long)} already folded away, so
 * facts it never received no longer exist to be resent. The answer is computed from the effective
 * watermark, so an acknowledgement above the pruned prefix clears it. A numbered hole that the
 * host itself has not filled is not a gap in this sense — that fact was never appended, there is
 * nothing to resend, and {@link CoopFactLedger#gaps()} is where the host tracks it.
 *
 * <p><b>Not thread-safe.</b> Like the ledger it wraps, this is a session model driven by one pump.
 */
public final class CoopFactCatchUp {

    private final CoopFactLedger ledger;

    /** Highest sequence the peer has confirmed; monotonic, survives reconnects. */
    private long acknowledgedSeq;

    public CoopFactCatchUp(CoopFactLedger ledger) {
        if (ledger == null) {
            throw new IllegalArgumentException("ledger is required");
        }
        this.ledger = ledger;
    }

    /**
     * The batch to send now: every retained fact after the peer's watermark, in host order, at most
     * {@code maxFacts} of them. Pure — no watermark inside this planner moves.
     *
     * @param peerKnownSeq the peer's last known host sequence, from the reconnect handshake; a
     *                     value below zero means "from the start" and a report older than a
     *                     recorded acknowledgement is ignored
     * @param maxFacts     batch cap; {@code 0} yields an empty list, a negative value is rejected
     * @return an immutable, ordered batch, empty when the peer is caught up or the journal is empty
     */
    public List<CoopFact> plan(long peerKnownSeq, int maxFacts) {
        if (maxFacts < 0) {
            throw new IllegalArgumentException("maxFacts must be >= 0: " + maxFacts);
        }
        if (maxFacts == 0) {
            return List.of();
        }
        List<CoopFact> pending = ledger.since(effectiveWatermark(peerKnownSeq));
        if (pending.size() <= maxFacts) {
            return pending;
        }
        return List.copyOf(pending.subList(0, maxFacts));
    }

    /**
     * Records that the peer has applied everything up to {@code seq}. Monotonic: a stale or
     * out-of-order acknowledgement never moves the watermark backwards.
     */
    public void acknowledge(long seq) {
        if (seq > acknowledgedSeq) {
            acknowledgedSeq = seq;
        }
    }

    /** Highest sequence the peer has acknowledged; starts at 0 (nothing confirmed). */
    public long acknowledgedSeq() {
        return acknowledgedSeq;
    }

    /**
     * True when the peer's position is below the prefix the ledger already compacted, so the facts
     * it missed are gone and the catch-up cannot be complete. Computed from the effective
     * watermark, so a later acknowledgement above the pruned prefix clears the verdict.
     */
    public boolean hasGap(long peerKnownSeq) {
        return effectiveWatermark(peerKnownSeq) < ledger.compactedThroughSeq();
    }

    /** The one watermark both entry points agree on: peer-reported, floored by the ack, clamped at 0. */
    private long effectiveWatermark(long peerKnownSeq) {
        return Math.max(Math.max(0L, peerKnownSeq), acknowledgedSeq);
    }
}

package coop.colony;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R10.6: the partner's consent for a destructive colony action, with a deadline.
 *
 * <p><b>Why a consent and not a lock.</b> The roadmap's rule is that leaving a colony, demolishing an
 * industry, pulling an AI core or burning a market happens only after the other player says yes, and
 * that a refusal <em>cancels</em> the action rather than being recorded as an opinion. So the sender
 * parks the edit, asks, and either ships it on a yes or reverts to the last state both engines hold
 * on a no or a timeout. This class is the pure state machine behind that: one pending proposal, a
 * deadline, and an outcome that says exactly which of the four things happened.
 *
 * <p><b>The deadline is absolute millis, and expiry is lazy.</b> There is no timer thread in this mod
 * (and no {@code Thread} is allowed), so a proposal does not expire by itself: the caller ticks
 * {@link #expire(long)} from the campaign pump. A reply that arrives after the deadline but before
 * the tick is judged expired on arrival, which is the conservative ordering — the action stays
 * cancelled.
 *
 * <p><b>One proposal at a time.</b> Two players can each have one destructive intent in flight; the
 * session is two people and a second local proposal while the first is unanswered is a UI bug, not a
 * scenario worth a queue. {@link #open} refuses while one is pending and says so.
 */
public final class CoopColonyVote {

    /** How long the partner has to answer before the action is cancelled. */
    public static final long DEFAULT_TIMEOUT_MILLIS = 30_000L;

    /** Which destructive action is being asked about. */
    public enum Kind {
        /** Abandon the colony (vanilla's own teardown runs if approved). */
        LEAVE_COLONY,
        /** Remove one industry. */
        DEMOLISH_INDUSTRY,
        /** Pull an installed AI core out of an industry or from the colony admin slot. */
        REMOVE_AI_CORE,
        /** Burn the market (raid/bombardment outcome). */
        BURN_MARKET,
        /** R10.7: found a colony inside a system the partner has claimed. */
        FOUND_COLONY
    }

    /**
     * One pending question.
     *
     * @param id              sender-minted, unique per session
     * @param detail          human-readable subject ("Heavy Industry", "Сжечь рынок")
     * @param requesterName   display name, so the receiver's page can name who is asking
     * @param deadlineMillis  absolute wall clock; see the class doc on lazy expiry
     */
    public record Proposal(String id, Kind kind, String marketId, String detail,
                           String requesterId, String requesterName,
                           long createdAtMillis, long deadlineMillis) {

        public Proposal {
            id = require(id, "id");
            kind = kind == null ? Kind.LEAVE_COLONY : kind;
            marketId = marketId == null ? "" : marketId.trim();
            detail = detail == null ? "" : detail.trim();
            requesterId = requesterId == null ? "" : requesterId.trim();
            requesterName = requesterName == null ? "" : requesterName.trim();
        }

        public boolean expired(long nowMillis) {
            return nowMillis >= deadlineMillis;
        }

        public long remainingMillis(long nowMillis) {
            return Math.max(0L, deadlineMillis - nowMillis);
        }

        /** Seconds left, rounded up, for a countdown a player can read. */
        public int remainingSeconds(long nowMillis) {
            return (int) ((remainingMillis(nowMillis) + 999L) / 1000L);
        }

        /** The short subject used in a feed line, never blank. */
        public String subject() {
            if (!detail.isEmpty()) {
                return detail;
            }
            return switch (kind) {
                case LEAVE_COLONY -> "leave colony";
                case DEMOLISH_INDUSTRY -> "demolish industry";
                case REMOVE_AI_CORE -> "remove AI core";
                case BURN_MARKET -> "burn market";
                case FOUND_COLONY -> "found colony";
            };
        }
    }

    /** What a reply or a deadline decided. */
    public enum Outcome {
        /** The proposal is still open. */
        PENDING,
        /** Approved; the parked action may be shipped. */
        APPROVED,
        /** Explicitly refused; the action must be cancelled. */
        REJECTED,
        /** Nobody answered in time; treated as refused. */
        EXPIRED,
        /** No such proposal (already answered, or never seen here). */
        UNKNOWN
    }

    private final Map<String, Proposal> pending = new LinkedHashMap<>();

    /**
     * Opens a proposal.
     *
     * @return the proposal, or {@code null} when one is already pending or the id is blank
     */
    public Proposal open(String id, Kind kind, String marketId, String detail, String requesterId,
                         String requesterName, long nowMillis) {
        return open(id, kind, marketId, detail, requesterId, requesterName, nowMillis,
                DEFAULT_TIMEOUT_MILLIS);
    }

    public Proposal open(String id, Kind kind, String marketId, String detail, String requesterId,
                         String requesterName, long nowMillis, long timeoutMillis) {
        if (id == null || id.trim().isEmpty() || !pending.isEmpty()) {
            return null;
        }
        long timeout = timeoutMillis <= 0L ? DEFAULT_TIMEOUT_MILLIS : timeoutMillis;
        Proposal proposal = new Proposal(id.trim(), kind, marketId, detail, requesterId,
                requesterName, nowMillis, nowMillis + timeout);
        pending.put(proposal.id(), proposal);
        return proposal;
    }

    /** The open proposal, or {@code null}. */
    public Proposal pending() {
        return pending.isEmpty() ? null : pending.values().iterator().next();
    }

    public boolean isPending() {
        return !pending.isEmpty();
    }

    /**
     * A reply from the partner.
     *
     * <p>The decision is taken against the deadline: a yes that arrives after it is an
     * {@link Outcome#EXPIRED}, not an approval. Removed either way, approved or refused.
     */
    public Outcome respond(String id, boolean approved, long nowMillis) {
        Proposal proposal = id == null ? null : pending.remove(id.trim());
        if (proposal == null) {
            return Outcome.UNKNOWN;
        }
        if (proposal.expired(nowMillis)) {
            return Outcome.EXPIRED;
        }
        return approved ? Outcome.APPROVED : Outcome.REJECTED;
    }

    /**
     * Drops (and returns) every proposal whose deadline has passed. Called from the pump tick, so a
     * silent partner does not leave a destructive action parked for the rest of the session.
     */
    public List<Proposal> expire(long nowMillis) {
        List<Proposal> expired = new ArrayList<>();
        List<String> ids = new ArrayList<>(pending.keySet());
        for (String id : ids) {
            Proposal proposal = pending.get(id);
            if (proposal != null && proposal.expired(nowMillis)) {
                pending.remove(id);
                expired.add(proposal);
            }
        }
        return expired;
    }

    /** Session teardown / test reset. */
    public void clear() {
        pending.clear();
    }

    private static String require(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(field + " is blank");
        }
        return value.trim();
    }
}

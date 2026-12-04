package coop.pvp;

/**
 * R5: one host's pending PvP invitation, and every way it can stop being one.
 *
 * <p>The arena must never start without a live "yes" from the invited guest, and a "yes" must never
 * start an arena the host has already given up on. Both facts live in this state machine:
 *
 * <pre>
 *   open(offer)                     -&gt; PENDING
 *   accept(same id, guest, in time) -&gt; ACCEPTED   (the one state that may start a battle)
 *   decline(same id, guest)         -&gt; DECLINED
 *   cancel(same id, host)           -&gt; CANCELLED
 *   now &gt; createdAt + TTL           -&gt; EXPIRED
 * </pre>
 *
 * <p>A reply that names a different invite, arrives from the wrong player, or lands after the TTL is
 * rejected without moving the state - the house version of "somebody else's answer is not yours".
 * Opening a second offer supersedes the first: one host has one duel in the works.
 *
 * <p>Pure: wall clock in, enums out. The whole table is pinned in {@code CoopPvpInviteTest}.
 */
public final class CoopPvpInviteLedger {

    /** What happened to an answer. */
    public enum Answer {
        /** The invite was pending, in time, and the right player said yes. */
        ACCEPTED,
        DECLINED,
        /** The host called it off. */
        CANCELLED,
        /** No invite by that id is pending - already answered, superseded, or never existed. */
        STALE,
        /** The id matched but the sender is not the invited guest (or not the host, for a cancel). */
        WRONG_PLAYER,
        /** The invite outlived its TTL before this answer arrived. */
        EXPIRED,
        /** The message itself was malformed or named nobody. */
        INVALID
    }

    /** The ledger's state as of a given moment. */
    public enum State {
        /** No offer was ever made, or the last one was consumed by a started arena. */
        NONE,
        PENDING,
        ACCEPTED,
        DECLINED,
        CANCELLED,
        EXPIRED
    }

    private final long ttlMillis;

    private CoopPvpInvite pending;
    private State state = State.NONE;
    private long decidedAtMillis;

    public CoopPvpInviteLedger() {
        this(CoopPvpInvite.DEFAULT_TTL_MILLIS);
    }

    public CoopPvpInviteLedger(long ttlMillis) {
        this.ttlMillis = ttlMillis <= 0L ? CoopPvpInvite.DEFAULT_TTL_MILLIS : ttlMillis;
    }

    /**
     * Host side: records a fresh offer. A pending offer is superseded (its id stops matching, so a
     * late accept of it lands as {@link Answer#STALE} rather than starting a different arena).
     *
     * @return true when the offer is valid and is now the pending one
     */
    public boolean open(CoopPvpInvite invite, long nowMillis) {
        if (invite == null || !invite.isValid()) {
            return false;
        }
        pending = invite;
        state = State.PENDING;
        decidedAtMillis = 0L;
        expire(nowMillis);
        return state == State.PENDING;
    }

    /** Host side: the guest says yes. */
    public Answer accept(String inviteId, String responderId, long nowMillis) {
        return answer(inviteId, responderId, nowMillis, State.ACCEPTED);
    }

    /** Host side: the guest says no. */
    public Answer decline(String inviteId, String responderId, long nowMillis) {
        return answer(inviteId, responderId, nowMillis, State.DECLINED);
    }

    /** Guest side (or host before an answer): the offer is withdrawn. */
    public Answer cancel(String inviteId, String byPlayerId, long nowMillis) {
        expire(nowMillis);
        if (pending == null || inviteId == null || !inviteId.trim().equals(pending.inviteId())) {
            return Answer.STALE;
        }
        if (state != State.PENDING) {
            return state == State.EXPIRED ? Answer.EXPIRED : Answer.STALE;
        }
        String caller = byPlayerId == null ? "" : byPlayerId.trim();
        boolean allowed = caller.isEmpty()
                || caller.equals(pending.hostPlayerId())
                || caller.equals(pending.guestPlayerId());
        if (!allowed) {
            return Answer.WRONG_PLAYER;
        }
        state = State.CANCELLED;
        decidedAtMillis = nowMillis;
        return Answer.CANCELLED;
    }

    private Answer answer(String inviteId, String responderId, long nowMillis, State success) {
        expire(nowMillis);
        if (pending == null || inviteId == null || !inviteId.trim().equals(pending.inviteId())) {
            return Answer.STALE;
        }
        if (state != State.PENDING) {
            return state == State.EXPIRED ? Answer.EXPIRED : Answer.STALE;
        }
        String guest = responderId == null ? "" : responderId.trim();
        if (!guest.equals(pending.guestPlayerId())) {
            return Answer.WRONG_PLAYER;
        }
        state = success;
        decidedAtMillis = nowMillis;
        return success == State.ACCEPTED ? Answer.ACCEPTED : Answer.DECLINED;
    }

    /** Moves a pending offer past its TTL. Safe to call every frame. */
    public State expire(long nowMillis) {
        if (state == State.PENDING && pending != null) {
            long age = nowMillis - pending.createdAtMillis();
            if (age >= ttlMillis) {
                state = State.EXPIRED;
                decidedAtMillis = nowMillis;
            }
        }
        return state;
    }

    /** The ledger's state, with the TTL applied to {@code nowMillis}. */
    public State stateAt(long nowMillis) {
        return expire(nowMillis);
    }

    /** The offer still waiting for an answer, or null when there is none. */
    public CoopPvpInvite pendingAt(long nowMillis) {
        return expire(nowMillis) == State.PENDING ? pending : null;
    }

    /** The invite id a pending offer answers, or {@code ""}. */
    public String pendingInviteId(long nowMillis) {
        CoopPvpInvite invite = pendingAt(nowMillis);
        return invite == null ? "" : invite.inviteId();
    }

    /**
     * Host side, once per arena: the accepted offer, consumed exactly once. A second call returns
     * null, so a duplicated ACCEPT cannot start a second battle.
     */
    public CoopPvpInvite consumeAccepted() {
        if (state != State.ACCEPTED || pending == null) {
            return null;
        }
        CoopPvpInvite accepted = pending;
        pending = null;
        state = State.NONE;
        decidedAtMillis = 0L;
        return accepted;
    }

    /** True while an offer is outstanding (in time). */
    public boolean isPending(long nowMillis) {
        return pendingAt(nowMillis) != null;
    }

    /** When the current state was last decided (0 for PENDING / NONE). */
    public long decidedAtMillis() {
        return decidedAtMillis;
    }

    public long ttlMillis() {
        return ttlMillis;
    }

    /** Forgets everything: a session ended, or an arena was launched. */
    public void reset() {
        pending = null;
        state = State.NONE;
        decidedAtMillis = 0L;
    }
}

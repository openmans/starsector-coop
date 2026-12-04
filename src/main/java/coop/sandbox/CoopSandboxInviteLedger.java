package coop.sandbox;

/**
 * R11: one host's pending sandbox invitation, and every way it can stop being one.
 *
 * <p>The arena must never start without a live "yes" from the invited guest, and a "yes" must never
 * start an arena the host has already given up on. The state machine is the same four rules the PvP
 * duel uses, kept as its own class so the sandbox's offer cannot be answered by a PvP reply or vice
 * versa:
 *
 * <pre>
 *   open(offer)                     -&gt; PENDING
 *   accept(same id, guest, in time) -&gt; ACCEPTED
 *   decline(same id, guest)         -&gt; DECLINED
 *   cancel(same id, host or guest)  -&gt; CANCELLED
 *   now &gt; createdAt + TTL           -&gt; EXPIRED
 * </pre>
 *
 * <p>Opening a second offer supersedes the first: one host has one sandbox in the works.
 */
public final class CoopSandboxInviteLedger {

    /** What happened to an answer. */
    public enum Answer {
        ACCEPTED,
        DECLINED,
        CANCELLED,
        /** No invite by that id is pending - already answered, superseded, or never existed. */
        STALE,
        /** The id matched but the sender is not the invited guest (or not a party, for a cancel). */
        WRONG_PLAYER,
        /** The invite outlived its TTL before this answer arrived. */
        EXPIRED,
        /** The message itself was malformed or named nobody. */
        INVALID
    }

    /** The ledger's state as of a given moment. */
    public enum State {
        NONE,
        PENDING,
        ACCEPTED,
        DECLINED,
        CANCELLED,
        EXPIRED
    }

    private final long ttlMillis;

    private CoopSandboxInvite pending;
    private State state = State.NONE;
    private long decidedAtMillis;

    public CoopSandboxInviteLedger() {
        this(CoopSandboxInvite.DEFAULT_TTL_MILLIS);
    }

    public CoopSandboxInviteLedger(long ttlMillis) {
        this.ttlMillis = ttlMillis <= 0L ? CoopSandboxInvite.DEFAULT_TTL_MILLIS : ttlMillis;
    }

    /** Host side: records a fresh offer, superseding any previous one. */
    public boolean open(CoopSandboxInvite invite, long nowMillis) {
        if (invite == null || !invite.isValid()) {
            return false;
        }
        pending = invite;
        state = State.PENDING;
        decidedAtMillis = 0L;
        expire(nowMillis);
        return state == State.PENDING;
    }

    public Answer accept(String inviteId, String responderId, long nowMillis) {
        return answer(inviteId, responderId, nowMillis, State.ACCEPTED);
    }

    public Answer decline(String inviteId, String responderId, long nowMillis) {
        return answer(inviteId, responderId, nowMillis, State.DECLINED);
    }

    /** Either party may withdraw the offer. */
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

    public State stateAt(long nowMillis) {
        return expire(nowMillis);
    }

    public CoopSandboxInvite pendingAt(long nowMillis) {
        return expire(nowMillis) == State.PENDING ? pending : null;
    }

    public String pendingInviteId(long nowMillis) {
        CoopSandboxInvite invite = pendingAt(nowMillis);
        return invite == null ? "" : invite.inviteId();
    }

    /** The accepted offer, consumed exactly once. A second call returns null. */
    public CoopSandboxInvite consumeAccepted() {
        if (state != State.ACCEPTED || pending == null) {
            return null;
        }
        CoopSandboxInvite accepted = pending;
        pending = null;
        state = State.NONE;
        decidedAtMillis = 0L;
        return accepted;
    }

    public boolean isPending(long nowMillis) {
        return pendingAt(nowMillis) != null;
    }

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

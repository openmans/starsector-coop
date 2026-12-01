package coop.combat.live;

/**
 * The pilot's shield intent on the client, and the rule that keeps it from fighting the stream.
 *
 * <p>A pilot's right mouse button means exactly one thing: "the shield the other way than I see it
 * now". On this side of a co-op battle the shield the player sees is a <em>projection</em> — the
 * authority owns the real one and streams its state back at 10-20 Hz — so two sources want to write
 * the same boolean:
 *
 * <ul>
 *   <li>the click, which has to show up on the puppet <em>now</em> (waiting a round trip is what a
 *       player reads as "the button does nothing"), and</li>
 *   <li>the authority's {@code FLAG_SHIELD_ON}, which arrives one round trip later and knows
 *       nothing about the click yet.</li>
 * </ul>
 *
 * <p>This class is the arbitration between them, and nothing else: the click wins for
 * {@link #PENDING_MILLIS}, and after that the authority's state is adopted — including the case
 * where it never agreed, because a shield that the engine refuses (overload, venting, no shield
 * fitted) must not leave the client demanding it forever. The engine's own gates are level-checked
 * by the authority, so "asked and refused" has a name here ({@link Settle#GAVE_UP}) instead of
 * becoming an invisible disagreement.
 *
 * <p>Pure state and time in, no engine calls: the whole decision table is pinned by unit tests.
 */
public final class CoopShieldIntent {

    /**
     * How long a click outranks the stream. One round trip is a few tens of milliseconds on a LAN
     * and a few hundred over the internet; a state frame lands every 50-100 ms, so a second and a
     * half is "the answer had every chance to arrive" without being long enough to feel stuck.
     */
    public static final long PENDING_MILLIS = 1_500L;

    /** What one authoritative sample did to the intent. */
    public enum Settle {
        /** Nothing was pending: the authority's state simply became the intent. */
        TRACKED,
        /** The authority agreed with the click; the window closes and the intent stays. */
        CONFIRMED,
        /** Still inside the window and the authority has not caught up; the click holds. */
        PENDING,
        /** The window ran out with the authority disagreeing; its state wins from here. */
        GAVE_UP
    }

    private boolean desired;
    /** Wall clock the click stops outranking the stream; 0 means "no click pending". */
    private long pendingUntilMillis;

    /** What the puppet should show right now. */
    public boolean desired() {
        return desired;
    }

    /** Whether a recent click still outranks the stream (used to skip the authoritative write). */
    public boolean isPending(long nowMillis) {
        return pendingUntilMillis > 0L && nowMillis < pendingUntilMillis;
    }

    /** Adopts a state without a click: a fresh hull, or the level hold of a phase cloak. */
    public void setDesired(boolean on) {
        this.desired = on;
        this.pendingUntilMillis = 0L;
    }

    /** A new hull (or a new battle): its shield is whatever the projection shows, with no click. */
    public void reset(boolean shipOn) {
        setDesired(shipOn);
    }

    /**
     * The player pressed the right mouse button: the intent is the other way round, and it owns the
     * shield until the authority answers or {@link #PENDING_MILLIS} runs out.
     *
     * @return the state the puppet must show immediately (the click's answer, no round trip)
     */
    public boolean click(long nowMillis) {
        desired = !desired;
        pendingUntilMillis = nowMillis + PENDING_MILLIS;
        return desired;
    }

    /**
     * One authoritative shield sample for the hull the player flies.
     *
     * <p>The three rules, in order: nothing pending means the stream is the truth; an agreeing
     * sample confirms the click and closes the window; a disagreeing one is ignored until the
     * window closes, after which the stream wins and the caller is told it gave up.
     */
    public Settle settle(boolean authoritativeOn, long nowMillis) {
        if (pendingUntilMillis == 0L) {
            desired = authoritativeOn;
            return Settle.TRACKED;
        }
        if (authoritativeOn == desired) {
            pendingUntilMillis = 0L;
            return Settle.CONFIRMED;
        }
        if (nowMillis >= pendingUntilMillis) {
            pendingUntilMillis = 0L;
            desired = authoritativeOn;
            return Settle.GAVE_UP;
        }
        return Settle.PENDING;
    }
}

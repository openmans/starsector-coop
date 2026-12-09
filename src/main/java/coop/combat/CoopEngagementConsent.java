package coop.combat;

/**
 * The one rule that keeps co-op from playing the player's fights for them: an engagement is only
 * ever resolved by an action the player took — engage, watch, or hand it to the autoresolver — and
 * never by co-op's own bookkeeping, by a standing toggle, or by the passage of time.
 *
 * <h2>Why this class exists (live defect, 0.6.5)</h2>
 * The maintainer flew alone through hyperspace, pirates engaged the partner mirror, and the fight
 * resolved on its own: no encounter dialog, no arena, no decision — the pirates were simply gone and
 * the result was applied to the fleet. The mechanism was the Phase 33 ally posture: the owner's
 * {@code coop_ally} toggle is a <em>standing availability</em>, and the ally-mirror code treated it as
 * consent for <em>every</em> battle the mirror was pulled into. Vanilla then ran the fight between
 * two AI fleets (the mirror is not {@code isPlayerFleet()}), resolved it, and
 * {@code CoopAllyBattleTracker} read the losses out of it and sent them to the owner.
 *
 * <p>So the two facts this class separates are:
 * <ul>
 *   <li><b>Availability</b> — the standing toggle. It says the mirror <em>may</em> fight as an AI ally
 *       if the owner asks for it. It is not an answer to any particular engagement.</li>
 *   <li><b>Consent</b> — a decision the owner made about <em>this</em> engagement. Only this lets the
 *       engine resolve it.</li>
 * </ul>
 *
 * <p>The default is always {@link Choice#PENDING}, and nothing here turns a pending or declined
 * engagement into a result. That is deliberate: an ignored prompt must leave the fleets engaged with
 * no outcome ({@link #afterWaiting} is the identity for exactly that reason), which is the state
 * vanilla puts you in when you close an encounter without choosing. A timeout that resolved the
 * fight would be the same defect one minute later.
 *
 * <p>Engine-free on purpose: the rule is decided here and only read by the two engine-facing
 * adapters ({@code CoopAllyBattleTracker} and {@code CoopNpcThreatWatcher}), so it can be unit
 * tested without a campaign.
 */
public final class CoopEngagementConsent {

    /** What the player has said about one engagement. */
    public enum Choice {
        /** Asked (or about to be) and not answered: the fight is held. */
        PENDING,
        /** The player fights it (encounter dialog "engage", or the arena). */
        ENGAGE,
        /** The player watches while the fleet fights. An explicit decision, so it may resolve. */
        WATCH,
        /** The player handed it to the autoresolver ("sim"). Explicit, so it may resolve. */
        SIM,
        /** The player said no. The fleets stay engaged; nothing is resolved. */
        DECLINED
    }

    private CoopEngagementConsent() { }

    /** True only for a decision the player actually made. Pending and declined never resolve. */
    public static boolean resolvesOnItsOwn(Choice choice) {
        return choice == Choice.ENGAGE || choice == Choice.WATCH || choice == Choice.SIM;
    }

    /** True while the engagement must be held: fleets engaged, no result, engine must not fight it. */
    public static boolean holdsFleetsEngaged(Choice choice) {
        return !resolvesOnItsOwn(choice);
    }

    /**
     * The choice as the engine-side consent stamp reports it: an explicit per-battle decision, or
     * nothing. A standing toggle is never passed in here — it is availability, not an answer.
     */
    public static Choice observed(boolean ownerDecidedThisBattle) {
        return ownerDecidedThisBattle ? Choice.ENGAGE : Choice.PENDING;
    }

    /** Convenience for the adopters: does this stamp authorise <em>this</em> battle? */
    public static boolean consentedToThisBattle(boolean ownerDecidedThisBattle) {
        return resolvesOnItsOwn(observed(ownerDecidedThisBattle));
    }

    /**
     * The choice after a prompt has been waiting for {@code waitedMillis}. Deliberately the input
     * choice: an unanswered engagement stays unanswered, and a declined one stays declined. Nothing in
     * co-op may convert silence into a result — that is the load-bearing half of the rule.
     */
    public static Choice afterWaiting(Choice choice, long waitedMillis) {
        return choice;
    }

    /**
     * False, in one place, so the distinction cannot quietly regress: a standing availability (the
     * {@code coop_ally} toggle, a transponder setting, a "friendly" flag) is not consent for a
     * particular engagement.
     */
    public static boolean standingAvailabilityIsConsent() {
        return false;
    }
}

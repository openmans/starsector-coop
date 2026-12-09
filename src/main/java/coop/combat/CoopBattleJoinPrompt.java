package coop.combat;

import java.util.Objects;

/**
 * R13: the persistent "your partner is fighting in this system — join?" prompt, as a pure state
 * machine. No engine calls, no clock of its own: every transition is driven by an explicit
 * {@code nowMillis}, which is what lets the whole thing be tested without a sector.
 *
 * <p><b>Why a prompt at all, when {@code ALLY_JOIN_OFFER} already exists.</b> The invitation has
 * always been a dialog at the moment a partner opens an encounter. R13 removes the shared pause, so
 * a player may well enter a system in which the fight is already running: a dialog they never saw
 * is a choice they never got. This model is the standing answer — a banner that survives the
 * dialog being dismissed or declined and lasts until the battle ends.
 *
 * <p><b>States.</b>
 * <ul>
 *   <li>{@link State#IDLE} — no partner battle known; nothing on the HUD.</li>
 *   <li>{@link State#OFFERED} — an invitation is up; expires after {@value #OFFER_TIMEOUT_MILLIS}
 *       ms toward {@link State#DECLINED} (the button is still there, the timer is not).</li>
 *   <li>{@link State#JOINING} — the player pressed Join and the fighters have not answered yet.
 *       {@link #ARENA_WATCHDOG_MILLIS} later the watchdog turns this into
 *       {@link State#UNAVAILABLE} with a reason, so nobody can be stuck on "joining…" forever.</li>
 *   <li>{@link State#DECLINED} — the player said no (or a verdict refused): the banner stays, the
 *       join action stays clickable, until the battle ends.</li>
 *   <li>{@link State#UNAVAILABLE} — the banner is up but the action is not usable: out of range
 *       ("подлети ближе"), or the arena never came up (retryable).</li>
 *   <li>{@link State#JOINED} — in the fight; banner says so and offers nothing.</li>
 * </ul>
 *
 * <p><b>Range is orthogonal to the state.</b> {@link #availableInRange(boolean)} remembers the state
 * it hid behind, so walking away from the fight disables the button and walking back re-enables it
 * in the same condition it had — the model never invents a "you are far away" decision that
 * survives the distance itself.
 */
public final class CoopBattleJoinPrompt {

    /** Same 30 s as {@link CoopAllyReinforceCoordinator#OFFER_TIMEOUT_MILLIS}: one clock, one rule. */
    public static final long OFFER_TIMEOUT_MILLIS = CoopAllyReinforceCoordinator.OFFER_TIMEOUT_MILLIS;

    /**
     * R13: how long "joining…" may last without the arena before the player is handed back to the
     * campaign. The roadmap names 8 s; a live arena that has not started by then is not starting.
     */
    public static final long ARENA_WATCHDOG_MILLIS = 8_000L;

    /** The HUD action id the banner's button carries. One name, so the click cannot go astray. */
    public static final String ACTION_ID = "battle.join";

    /** The reason shown (and the reason nothing happens) when the fight is outside the radius. */
    public static final String REASON_OUT_OF_RANGE = "подлети ближе";

    /** Watchdog reason: the arena never came up. Retryable — pressing again is a fair request. */
    public static final String REASON_ARENA_TIMEOUT = "арена не поднялась за 8 с";

    public enum State {
        IDLE,
        OFFERED,
        JOINING,
        DECLINED,
        UNAVAILABLE,
        JOINED
    }

    /**
     * What the HUD should draw: one RU line naming the partner and the place, plus the action id and
     * whether pressing it can do anything. {@code reason} is the gray tail ("подлети ближе") and is
     * empty whenever the action is usable.
     */
    public record Banner(String text, String actionLabel, String actionId,
                         boolean actionEnabled, String reason) {
        public Banner {
            text = text == null ? "" : text;
            actionLabel = actionLabel == null ? "" : actionLabel;
            actionId = actionId == null ? "" : actionId;
            reason = reason == null ? "" : reason;
        }
    }

    private State state = State.IDLE;
    private String battleId = "";
    private String offerId = "";
    private String partnerName = "";
    private String placeName = "";
    private long expiresAtMillis;
    private long joinStartedAtMillis;
    private String reason = "";
    /**
     * Whether {@code reason} can be cleared by pressing again rather than by flying closer: the
     * arena watchdog is retryable, the range gate is not.
     */
    private boolean reasonRetryable;
    /** The state {@link #UNAVAILABLE} hid behind when the range gate closed the button. */
    private State stateBeforeRange = State.IDLE;
    private boolean inRange = true;
    /** The last {@code now} seen, so {@link #beginJoin()} cannot need a clock of its own. */
    private long lastSeenMillis;
    /** The verdict that put the prompt back into a usable state, for the one feed line. */
    private CoopAllyReinforceCoordinator.JoinOutcome lastVerdict;

    public State state() {
        return state;
    }

    public String battleId() {
        return battleId;
    }

    public String offerId() {
        return offerId;
    }

    public String partnerName() {
        return partnerName;
    }

    public String placeName() {
        return placeName;
    }

    public long expiresAtMillis() {
        return expiresAtMillis;
    }

    public long joinStartedAtMillis() {
        return joinStartedAtMillis;
    }

    public String reason() {
        return reason;
    }

    public boolean inRange() {
        return inRange;
    }

    public CoopAllyReinforceCoordinator.JoinOutcome lastVerdict() {
        return lastVerdict;
    }

    public boolean isIdle() {
        return state == State.IDLE;
    }

    public boolean isJoining() {
        return state == State.JOINING;
    }

    public boolean isJoined() {
        return state == State.JOINED;
    }

    /** True while this prompt is about {@code battleId} in a state that still deserves a banner. */
    public boolean aboutBattle(String battleId) {
        return state != State.IDLE && !this.battleId.isEmpty()
                && this.battleId.equals(clean(battleId));
    }

    /**
     * The invitation, without a wire id. Identical to the five-argument form with an empty offer id;
     * kept because the pump's pre-battle path has an offer id and the local scan does not.
     */
    public boolean offer(String battleId, long nowMillis) {
        return offer(battleId, "", "", "", nowMillis);
    }

    /**
     * Raises (or refreshes) the prompt for one battle.
     *
     * <p>One banner per battle: a repeated offer for the battle already on screen is a no-op unless
     * the prompt has been settled ({@link State#DECLINED} / {@link State#UNAVAILABLE}), in which
     * case a fresh invitation legitimately reopens it. A different battle replaces the banner — the
     * player can only be in one fight.
     *
     * @return true when the banner changed because of this call
     */
    public boolean offer(String battleId, String offerId, String partnerName, String placeName,
                         long nowMillis) {
        String id = clean(battleId);
        if (id.isEmpty()) {
            return false;
        }
        lastSeenMillis = nowMillis;
        boolean sameBattle = id.equals(this.battleId);
        if (sameBattle && (state == State.OFFERED || state == State.JOINING || state == State.JOINED)) {
            return false;
        }
        this.battleId = id;
        this.offerId = clean(offerId);
        this.partnerName = clean(partnerName);
        this.placeName = clean(placeName);
        this.expiresAtMillis = nowMillis + OFFER_TIMEOUT_MILLIS;
        this.joinStartedAtMillis = 0L;
        this.lastVerdict = null;
        this.reason = "";
        this.reasonRetryable = false;
        this.stateBeforeRange = State.OFFERED;
        if (inRange) {
            state = State.OFFERED;
        } else {
            state = State.UNAVAILABLE;
            reason = REASON_OUT_OF_RANGE;
            reasonRetryable = false;
        }
        return true;
    }

    /**
     * "Stay out of this one." The banner does not go away — R13 is a world without a shared pause,
     * so the fight outlives the answer and the player must be able to change their mind.
     *
     * @return true when the prompt was in a state that could be declined
     */
    public boolean decline() {
        if (state != State.OFFERED && !(state == State.UNAVAILABLE && !reasonRetryable)) {
            return false;
        }
        state = State.DECLINED;
        reason = "";
        reasonRetryable = false;
        return true;
    }

    /** {@link #beginJoin(long)} against the last {@code now} any other call carried. */
    public boolean beginJoin() {
        return beginJoin(lastSeenMillis);
    }

    /**
     * The player pressed Join: from here the only honest outcomes are a verdict or the watchdog.
     *
     * @return true when the press was accepted
     */
    public boolean beginJoin(long nowMillis) {
        if (!actionAvailable()) {
            return false;
        }
        lastSeenMillis = nowMillis;
        state = State.JOINING;
        joinStartedAtMillis = nowMillis;
        reason = "";
        reasonRetryable = false;
        return true;
    }

    /**
     * The fighting side's answer.
     *
     * <p>{@code JOINED} settles the banner as "in the fight". {@code DECLINED} (the partner recorded
     * our refusal) settles it as ours to retry. Every refusal — battle over, no mirror, pull-in
     * failed, 3D battle — puts the button <em>back</em> into a usable state instead of leaving the
     * player on a "joining…" line that never resolves: the refusal is the verdict, not a dead end.
     *
     * @return true when the prompt changed because of the verdict
     */
    public boolean onVerdict(CoopAllyReinforceCoordinator.JoinOutcome verdict, long nowMillis) {
        if (verdict == null || state == State.IDLE) {
            return false;
        }
        lastSeenMillis = nowMillis;
        lastVerdict = verdict;
        if (verdict == CoopAllyReinforceCoordinator.JoinOutcome.JOINED) {
            state = State.JOINED;
            reason = "";
            reasonRetryable = false;
            this.offerId = "";
            return true;
        }
        state = State.DECLINED;
        reason = "";
        reasonRetryable = false;
        this.offerId = "";
        return true;
    }

    /** The battle is over (or the partner left it): the banner has nothing left to be about. */
    public boolean onBattleEnded() {
        if (state == State.IDLE) {
            return false;
        }
        state = State.IDLE;
        battleId = "";
        offerId = "";
        partnerName = "";
        placeName = "";
        expiresAtMillis = 0L;
        joinStartedAtMillis = 0L;
        reason = "";
        reasonRetryable = false;
        stateBeforeRange = State.IDLE;
        return true;
    }

    /**
     * The two clocks this model owns.
     *
     * <ol>
     *   <li>An unanswered invitation lapses after {@value #OFFER_TIMEOUT_MILLIS} ms. It lapses into
     *       {@link State#DECLINED}, not into nothing: the fight is still there.</li>
     *   <li>"Joining…" without an arena for {@value #ARENA_WATCHDOG_MILLIS} ms is a stuck prompt, and
     *       a stuck prompt is the one thing R13 may not ship: it becomes
     *       {@link State#UNAVAILABLE} naming the reason, with the action usable again.</li>
     * </ol>
     *
     * @return true when the tick changed anything (the caller posts one feed line for it)
     */
    public boolean tick(long nowMillis) {
        lastSeenMillis = nowMillis;
        if (state == State.JOINING
                && joinStartedAtMillis > 0L
                && nowMillis - joinStartedAtMillis >= ARENA_WATCHDOG_MILLIS) {
            state = State.UNAVAILABLE;
            reason = REASON_ARENA_TIMEOUT;
            reasonRetryable = true;
            stateBeforeRange = State.DECLINED;
            return true;
        }
        if (state == State.OFFERED && expiresAtMillis > 0L && nowMillis >= expiresAtMillis) {
            state = State.DECLINED;
            reason = "";
            reasonRetryable = false;
            return true;
        }
        return false;
    }

    /**
     * The distance gate, applied by the frame scan. Out of range hides the state behind
     * {@link State#UNAVAILABLE} with {@value #REASON_OUT_OF_RANGE}; back in range restores exactly
     * the state it hid (an unexpired offer stays an offer, a declined one stays declined).
     *
     * @return true when the range change altered the prompt
     */
    public boolean availableInRange(boolean inRange) {
        if (this.inRange == inRange) {
            return false;
        }
        this.inRange = inRange;
        if (!inRange) {
            if (state == State.OFFERED || state == State.DECLINED) {
                stateBeforeRange = state;
                state = State.UNAVAILABLE;
                reason = REASON_OUT_OF_RANGE;
                reasonRetryable = false;
                return true;
            }
            return false;
        }
        if (state == State.UNAVAILABLE && !reasonRetryable && REASON_OUT_OF_RANGE.equals(reason)) {
            State restored = stateBeforeRange == State.IDLE ? State.DECLINED : stateBeforeRange;
            state = restored == State.OFFERED && isOfferExpired() ? State.DECLINED : restored;
            reason = "";
            return true;
        }
        return false;
    }

    /** True when pressing the banner's action can do something right now. */
    public boolean actionAvailable() {
        if (!inRange) {
            return false;
        }
        return switch (state) {
            case OFFERED, DECLINED -> true;
            case UNAVAILABLE -> reasonRetryable;
            default -> false;
        };
    }

    /** The action id the banner carries; constant, so a click and a draw agree by construction. */
    public String actionId() {
        return ACTION_ID;
    }

    /**
     * The HUD line, or {@code null} when there is nothing to draw. {@code IDLE} is the only silent
     * state: every other one is a decision the player still has.
     */
    public Banner activeBanner() {
        if (state == State.IDLE) {
            return null;
        }
        String text = bannerText();
        return switch (state) {
            case OFFERED -> new Banner(text, "[Вступить]", ACTION_ID, true, "");
            case DECLINED -> new Banner(text, "[Вступить]", ACTION_ID, true, "");
            case JOINING -> new Banner(text + " · вступаю…", "[Вступаю…]", ACTION_ID, false, "");
            case JOINED -> new Banner(text + " · вы в бою", "", ACTION_ID, false, "");
            case UNAVAILABLE -> new Banner(text, reasonRetryable ? "[Повторить]" : "[Подлети ближе]",
                    ACTION_ID, reasonRetryable, reasonRetryable ? reason : reasonTail());
            default -> null;
        };
    }

    /**
     * {@code Бой · <партнёр> · <место>} — the roadmap's literal shape. A name that never arrived is
     * dropped rather than drawn as an empty segment.
     */
    public String bannerText() {
        StringBuilder text = new StringBuilder("Бой");
        if (!partnerName.isEmpty()) {
            text.append(" · ").append(partnerName);
        }
        if (!placeName.isEmpty()) {
            text.append(" · ").append(placeName);
        }
        return text.toString();
    }

    /** Reset for a new session or a game load: no banner, no memory of the last fight. */
    public void reset() {
        onBattleEnded();
        lastVerdict = null;
        inRange = true;
        lastSeenMillis = 0L;
    }

    private String reasonTail() {
        return reason;
    }

    private boolean isOfferExpired() {
        return expiresAtMillis > 0L && lastSeenMillis >= expiresAtMillis;
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    @Override
    public String toString() {
        return "CoopBattleJoinPrompt{" + state
                + (battleId.isEmpty() ? "" : ", battle=" + battleId)
                + (reason.isEmpty() ? "" : ", reason=" + reason) + '}';
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof CoopBattleJoinPrompt that)) {
            return false;
        }
        return state == that.state && Objects.equals(battleId, that.battleId)
                && Objects.equals(offerId, that.offerId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(state, battleId, offerId);
    }
}

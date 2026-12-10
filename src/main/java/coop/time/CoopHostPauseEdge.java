package coop.time;

/**
 * When a pause the host did not ask for becomes the host's own pause.
 *
 * <p>Vanilla pauses the campaign on its own: a core tab, an interaction dialog, a warning, a battle.
 * None of that is news for the partner (R13 parity: a screen is not a pause), so the pump drives the
 * clock itself and lifts those local pauses. That rule is what makes the one case that <em>is</em> the
 * player's own press invisible when the pause-key interceptor misses the edge - the pump wipes the
 * pause the same frame and ESC looks dead.
 *
 * <p>This is the discriminator: promote only a <b>bare</b> pause edge - nobody already holding, no
 * dialog, no core tab, no menu, no combat. Those five facts are the whole rule, which is why it lives
 * here as a pure function rather than inside the pump.
 */
public final class CoopHostPauseEdge {

    private CoopHostPauseEdge() {
    }

    /**
     * @param observed        the clock is paused right now, and we did not set it
     * @param alreadyHolding  a host intent is already asserted
     * @param inCombat        either player is in combat
     * @param screenOpen      a dialog, a core tab or a menu owns the keyboard
     * @return true when this edge must become the host's shared pause
     */
    public static boolean shouldPromote(boolean observed, boolean alreadyHolding,
                                        boolean inCombat, boolean screenOpen) {
        return observed && !alreadyHolding && !inCombat && !screenOpen;
    }
}

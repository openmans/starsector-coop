package coop.time;

/**
 * R13: the pure truth table of what the client's own {@code CampaignUI} may do to the shared clock.
 *
 * <p><b>Why this exists.</b> Until R13 the guest's pause intent was a single boolean built inline in
 * {@code CoopNetPump.syncGuestSharedPauseIntent} out of three engine reads (an interaction dialog or
 * the menu, a core tab, and the {@code coop.pauseOnGuestScreens} policy) plus the bridge lever. That
 * made the only interesting question - "is this screen allowed to stop the world?" - untestable
 * without a sector, a campaign UI and a live session.
 *
 * <p><b>R13's answer: a screen is never a pause.</b> Trading, the fleet/refit/cargo/intel pages, the
 * campaign map and the coop panel are all local views of a world that keeps running: the partner's
 * galaxy does not stop because one player is reading a market. What the market correctness model used
 * to buy by freezing the world on an open dialog (trades against open-time state) is the MARKET_TXN
 * work's problem now, not a screen predicate's.
 *
 * <p>That leaves exactly one client-side reason to send a pause intent: an explicit press - the
 * player's pause key (which rides its own {@code PAUSE_INTENT(KEY)} path, not this class) or the
 * bridge lever an agent script/test pulls ({@link #manualPauses}). In R13 an explicit press spreads
 * across the cluster the presser sits in, which is what {@link CoopSharedPauseCoordinator}'s cluster
 * intent is for.
 *
 * <p>Every method here is static and engine-free so the decision can be asserted in a plain JUnit
 * test, which is the entire point of pulling it out.
 */
public final class CoopPausePredicate {

    private CoopPausePredicate() {
    }

    /**
     * Whether an open screen raises the shared pause. Always {@code false} in R13.
     *
     * <p>The parameters are deliberately still accepted: callers observe the UI once per frame
     * anyway (the input blocker needs the same facts), and taking them here keeps the call site
     * honest - the answer does not depend on them, and a future re-introduction of a screen pause
     * has one place to change instead of a scattered OR.
     *
     * @param blockingDialogOrMenuOpen an interaction dialog or the in-game menu owns the keyboard
     * @param coreTabOpen             a vanilla core tab (map/fleet/character/refit/cargo/intel) is open
     * @param policyAllowsCoreTabPause what {@code coop.pauseOnGuestScreens} currently says
     */
    public static boolean screenPauses(boolean blockingDialogOrMenuOpen,
                                       boolean coreTabOpen,
                                       boolean policyAllowsCoreTabPause) {
        // R13: no screen pauses the shared world - not the dialog, not the menu, not a core tab under
        // any policy value. Kept as a named false so the call site reads as a decision, and so the
        // tests can prove the three inputs cannot flip it.
        return false;
    }

    /**
     * Whether the local, explicit pause lever is held: the bridge's {@code pause} verb, which an
     * agent script or the sandbox uses to press pause on a guest that has no authority over the
     * clock. This is the only client-side term that still raises the level.
     */
    public static boolean manualPauses(boolean bridgePauseIntent) {
        return bridgePauseIntent;
    }
}

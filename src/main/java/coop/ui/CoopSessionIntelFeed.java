package coop.ui;

import coop.net.CoopConnectionRole;
import coop.net.CoopLinkQuality;
import coop.net.CoopMessages;
import coop.net.CoopPortMapper;

import java.awt.Color;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * The mutable half of the Phase 20.6 intel page: the pump writes into it, {@link CoopSessionIntel}
 * reads {@link #snapshot()} out of it, and the two never touch each other directly.
 *
 * <p><b>Why a static handle.</b> Intel plugins are constructed by XStream on load and by the intel
 * manager on registration; neither hands them a reference to the pump. The plugin therefore reaches
 * the live data through {@link #active()}, and the same handle doubles as the presence flag that
 * decides whether the entry is visible at all - no feed installed means no coop pump running, which
 * means solo play, which means the entry hides itself. The field is {@code volatile} because the
 * intel screen and the campaign pump are not guaranteed to be the same thread.
 *
 * <p><b>What is published and when.</b> Everything except {@link #noteEvent} arrives on the pump's
 * own cadence; {@link #publishLink} is deliberately the only method that appends to the history ring,
 * so the ring's meaning ("one sample per {@code LINK_STATUS} interval") is a property of the call
 * site rather than of a timer inside this class. Calling it every frame would fill the ring with
 * five seconds of history instead of five minutes, which is why the wiring note below is explicit.
 *
 * <h2>Wiring the coordinator must add to {@code CoopNetPump}</h2>
 * Three calls, none of which this worker was allowed to make (see {@link CoopSessionIntel} for the
 * exact snippet):
 * <ol>
 *   <li>{@link #publishSession} + {@link #publishLink} on every {@code LINK_STATUS} interval;</li>
 *   <li>{@link #noteEvent} on each link transition the doctor already logs;</li>
 *   <li>{@link CoopSessionIntel#ensureRegistered} in {@code onGameLoad}, plus
 *       {@link #install(CoopSessionIntelFeed)} when the pump is created and {@link #uninstall} when
 *       it is disposed;</li>
 *   <li>{@link #setPlayerHooks} once the pump exists, so the R2 Players section lists the live guest
 *       table and its Kick rows reach the pump.</li>
 * </ol>
 *
 * <p><b>Total by construction.</b> Every method tolerates nulls and none of them throws: this is
 * telemetry for a UI page, and a malformed peer status must not be able to take down the frame that
 * received it.
 */
public final class CoopSessionIntelFeed {

    /**
     * The feed the intel entry reads. Null means "no coop pump is running in this game", which is
     * the solo-play case and the reason {@link CoopSessionIntel#isHidden()} returns true.
     */
    private static volatile CoopSessionIntelFeed active;

    private final LongSupplier clock;

    private final Deque<CoopSessionIntelModel.HistoryPoint> history = new ArrayDeque<>();
    private final Deque<EventEntry> events = new ArrayDeque<>();
    /** The agent bridge's ring; see {@link #MAX_BRIDGE_EVENTS} for why it is not the page's list. */
    private final Deque<BridgeEvent> bridgeEvents = new ArrayDeque<>();
    private boolean sessionEnded;

    private CoopConnectionRole localRole = CoopConnectionRole.NONE;
    private String sessionState = "";
    private String partnerName = "";
    private CoopSessionIntelModel.LinkSample localLink;
    private CoopSessionIntelModel.LinkSample peerLink;
    private long peerLinkAtMillis;
    private CoopSessionIntelModel.Reachability reachability;
    private volatile Runnable chatOpener;
    private volatile Runnable tradeOpener;
    /** R5: the host's PvP entry point - availability is read live, the press opens the hull picker. */
    private volatile java.util.function.BooleanSupplier pvpAvailable;
    private volatile Runnable pvpOpener;
    /** R11: the host's sandbox entry point, same live-availability rule as the duel. */
    private volatile java.util.function.BooleanSupplier sandboxAvailable;
    private volatile Runnable sandboxOpener;
    private volatile java.util.function.Consumer<String> tradePartnerOpener;
    private volatile java.util.function.Supplier<List<PlayerRow>> playerRows;
    private volatile java.util.function.Predicate<String> kicker;
    private volatile java.util.function.BooleanSupplier dialogSpectatorRejoinAvailable;
    private volatile java.util.function.Supplier<String> dialogSpectatorRejoinLabel;
    private volatile Runnable dialogSpectatorRejoinOpener;
    private volatile java.util.function.BooleanSupplier pauseReleaseAvailable;
    private volatile java.util.function.BooleanSupplier pauseReleaseAction;
    /** R6.4: whether the partner's fleet cards can be opened, and the press that opens them. */
    private volatile java.util.function.BooleanSupplier partnerFleetAvailable;
    private volatile java.util.function.BooleanSupplier partnerFleetOpener;
    /** R8.4: builds the support report text; the page copies it or falls back to showing it. */
    private volatile java.util.function.Supplier<String> reportBuilder;
    /** R8.8: whether a divergence is still open, which component, and the re-send action. */
    private volatile java.util.function.BooleanSupplier desyncRepairAvailable;
    private volatile java.util.function.Supplier<String> desyncComponent;
    private volatile java.util.function.BooleanSupplier desyncRepairAction;
    /** R10.4: the Colonies section rows, built live from the pump and the engine. */
    private volatile java.util.function.Supplier<List<coop.colony.CoopColonyBoard.Row>> colonyRows;
    /** R10: what a Colonies-section button does; {@code (marketId, action) -> accepted}. */
    private volatile java.util.function.BiFunction<String, String, Boolean> colonyAction;
    /** R10.6: the partner's destructive proposal waiting for this player's answer. */
    private volatile java.util.function.Supplier<coop.colony.CoopColonyVote.Proposal> incomingVote;
    /** R10.6: this player's own proposal, waiting for the partner's answer. */
    private volatile java.util.function.Supplier<coop.colony.CoopColonyVote.Proposal> outgoingVote;

    /** Wall-clock timestamp plus the line; the display age is derived at snapshot time. */
    private record EventEntry(long atMillis, String line) {
    }

    /**
     * How many feed lines the agent bridge's {@code feed} verb can look back over.
     *
     * <p>Deliberately ten times {@link CoopSessionIntelModel#MAX_EVENTS} and in its own ring rather
     * than a widening of the page's: the page is a screen a player reads top-down and twenty rows is
     * as much of it as fits, while the question the bridge exists to answer — "what did this
     * instance's screen say over the minute the link died" — is a transcript, and a flapping link
     * writes through twenty rows in seconds.
     */
    public static final int MAX_BRIDGE_EVENTS = 200;

    /**
     * One feed line as the bridge reports it: the wall clock it was posted at, the pump's rate-limit
     * kind, the text the player saw and the colour it was drawn in ({@code #RRGGBB}, or {@code ""}
     * for the feed's default). The page's {@link CoopSessionIntelModel.Event} keeps neither the kind
     * nor the colour, because it renders a relative age and a line and has no use for either.
     */
    public record BridgeEvent(long atMillis, String kind, String text, String color) {
    }

    public CoopSessionIntelFeed() {
        this(System::currentTimeMillis);
    }

    /** Test seam: every timestamp this class takes comes from here, so ages are deterministic. */
    public CoopSessionIntelFeed(LongSupplier clock) {
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    // ---- static handle ---------------------------------------------------------------------------

    /** Publishes this feed as the one the intel entry reads. A null argument uninstalls. */
    public static void install(CoopSessionIntelFeed feed) {
        active = feed;
    }

    /** Session teardown: the intel entry goes back to hiding itself. */
    public static void uninstall() {
        active = null;
    }

    /** The installed feed, or null when there is none. */
    public static CoopSessionIntelFeed active() {
        return active;
    }

    /**
     * The presence flag {@link CoopSessionIntel#isHidden()} reads: a feed is installed and it has a
     * role. Both halves matter - the feed is installed when the pump is created, which happens
     * before the player has actually started hosting or joining anything.
     */
    public static boolean roleActive() {
        CoopSessionIntelFeed feed = active;
        return feed != null && feed.currentRole() != CoopConnectionRole.NONE;
    }

    /** What the intel page renders. Never null: with no feed installed this is the empty model. */
    public static CoopSessionIntelModel currentModel() {
        CoopSessionIntelFeed feed = active;
        return feed == null ? CoopSessionIntelModel.empty() : feed.snapshot();
    }

    /** Registers optional openers for in-game co-op chat and direct player trade dialogs. */
    public void setCommsHooks(Runnable chatOpener, Runnable tradeOpener) {
        this.chatOpener = chatOpener;
        this.tradeOpener = tradeOpener;
        this.tradePartnerOpener = tradeOpener == null ? null : ignored -> tradeOpener.run();
    }

    /** Registers optional openers supporting an explicit partner playerId for direct trade. */
    public void setCommsHooks(Runnable chatOpener, java.util.function.Consumer<String> tradePartnerOpener) {
        this.chatOpener = chatOpener;
        this.tradePartnerOpener = tradePartnerOpener;
        this.tradeOpener = tradePartnerOpener == null ? null : () -> tradePartnerOpener.accept(null);
    }

    /**
     * R2: the connected players and the host's kick action, as two hooks rather than published data.
     *
     * <p>A supplier, where every other reading on this page is published on a cadence, because the
     * list is the one thing a player acts on rather than reads: a row that is still on screen 5 s
     * after the guest left - or missing for 5 s after one joined - is a row the host clicks at the
     * wrong moment. It runs on the UI thread for one render and reads the pump's own table, which is
     * synchronized, so there is no tear to publish around.
     *
     * @param rows   the guest table, host side; null or empty means the section shows "none"
     * @param kicker the host's kick, keyed by player id, answering whether the guest was dropped
     */
    public void setPlayerHooks(java.util.function.Supplier<List<PlayerRow>> rows,
                               java.util.function.Predicate<String> kicker) {
        this.playerRows = rows;
        this.kicker = kicker;
    }

    /** R2: one connected player, as the Players section shows it. The id is what a kick targets. */
    public record PlayerRow(String playerId, String name) {
        public PlayerRow {
            playerId = playerId == null ? "" : playerId.trim();
            String trimmed = name == null ? "" : name.trim();
            name = trimmed.isEmpty() ? "Guest" : trimmed;
        }

        /** A row without an id cannot be kicked and is not rendered; see {@link #players()}. */
        public boolean hasPlayerId() {
            return !playerId.isEmpty();
        }
    }

    /**
     * R2: the connected players, read live from the pump. Empty when no feed is installed, when the
     * local side is the guest, or when the supplier breaks - the page then draws "no players", which
     * is true for every one of those cases.
     */
    public static List<PlayerRow> players() {
        CoopSessionIntelFeed feed = active;
        java.util.function.Supplier<List<PlayerRow>> supplier = feed == null ? null : feed.playerRows;
        if (supplier == null) {
            return List.of();
        }
        try {
            List<PlayerRow> rows = supplier.get();
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<PlayerRow> valid = new ArrayList<>(rows.size());
            for (PlayerRow row : rows) {
                if (row != null && row.hasPlayerId()) {
                    valid.add(row);
                }
            }
            return List.copyOf(valid);
        } catch (RuntimeException | LinkageError ex) {
            return List.of();
        }
    }

    /**
     * R2: whether the Kick control belongs on the page at all. Host only, with a live guest table -
     * a guest sees the list's absence rather than a button it is not allowed to press.
     */
    public static boolean isKickAvailable() {
        CoopSessionIntelFeed feed = active;
        return feed != null && feed.kicker != null
                && feed.currentRole() == CoopConnectionRole.HOST
                && !players().isEmpty();
    }

    /**
     * R2: asks the pump to remove one guest, named by player id and never by display name - two
     * guests may share a name, and a name is not what the transport routes on.
     *
     * @return true when the pump says the guest was actually dropped
     */
    public static boolean requestKick(String playerId) {
        CoopSessionIntelFeed feed = active;
        if (feed == null || playerId == null || playerId.trim().isEmpty()
                || feed.currentRole() != CoopConnectionRole.HOST) {
            return false;
        }
        java.util.function.Predicate<String> kick = feed.kicker;
        if (kick == null) {
            return false;
        }
        try {
            return kick.test(playerId.trim());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    public static boolean isChatAvailable() {
        CoopSessionIntelFeed feed = active;
        return feed != null && feed.chatOpener != null && feed.currentRole() != CoopConnectionRole.NONE;
    }

    public static boolean isTradeAvailable() {
        CoopSessionIntelFeed feed = active;
        return feed != null && (feed.tradePartnerOpener != null || feed.tradeOpener != null)
                && feed.currentRole() != CoopConnectionRole.NONE;
    }

    /** R5: registers the host-only PvP entry point. Pass null to hide the button. */
    public void setPvpHook(java.util.function.BooleanSupplier available, Runnable opener) {
        this.pvpAvailable = available;
        this.pvpOpener = opener;
    }

    /** R11: registers the host-only sandbox entry point. Pass null to hide the button. */
    public void setSandboxHook(java.util.function.BooleanSupplier available, Runnable opener) {
        this.sandboxAvailable = available;
        this.sandboxOpener = opener;
    }

    /** True when this session can offer a sandbox right now (host, one guest, no battle). */
    public static boolean isSandboxAvailable() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() != CoopConnectionRole.HOST) {
            return false;
        }
        java.util.function.BooleanSupplier check = feed.sandboxAvailable;
        if (check == null || feed.sandboxOpener == null) {
            return false;
        }
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Opens the sandbox invitation. Never throws: a button press must not take the page down. */
    public static void requestOpenSandbox() {
        CoopSessionIntelFeed feed = active;
        Runnable opener = feed == null ? null : feed.sandboxOpener;
        if (opener != null) {
            try {
                opener.run();
            } catch (RuntimeException | LinkageError ignored) {
                // never crash intel UI
            }
        }
    }

    /** True when this session can offer a PvP arena right now (host, connected, no battle). */
    public static boolean isPvpAvailable() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() != CoopConnectionRole.HOST) {
            return false;
        }
        java.util.function.BooleanSupplier check = feed.pvpAvailable;
        if (check == null || feed.pvpOpener == null) {
            return false;
        }
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Opens the host's hull picker. Never throws: a button press must not take the intel page down. */
    public static void requestOpenPvp() {
        CoopSessionIntelFeed feed = active;
        Runnable opener = feed == null ? null : feed.pvpOpener;
        if (opener != null) {
            try {
                opener.run();
            } catch (RuntimeException | LinkageError ignored) {
                // never crash intel UI
            }
        }
    }

    public static void requestOpenChat() {
        CoopSessionIntelFeed feed = active;
        Runnable opener = feed == null ? null : feed.chatOpener;
        if (opener != null) {
            try {
                opener.run();
            } catch (RuntimeException | LinkageError ignored) {
                // never crash intel UI
            }
        }
    }

    public static void requestOpenTrade() {
        requestOpenTrade(null);
    }

    public static void requestOpenTrade(String partnerId) {
        CoopSessionIntelFeed feed = active;
        if (feed == null) {
            return;
        }
        java.util.function.Consumer<String> targeted = feed.tradePartnerOpener;
        if (targeted != null) {
            try {
                targeted.accept(partnerId);
            } catch (RuntimeException | LinkageError ignored) {
                // never crash intel UI
            }
            return;
        }
        Runnable opener = feed.tradeOpener;
        if (opener != null) {
            try {
                opener.run();
            } catch (RuntimeException | LinkageError ignored) {
                // never crash intel UI
            }
        }
    }

    /** Registers pump hooks to check and reopen a minimized partner dialog spectator window. */
    public void setDialogSpectatorHook(java.util.function.BooleanSupplier available,
                                       java.util.function.Supplier<String> label,
                                       Runnable opener) {
        this.dialogSpectatorRejoinAvailable = available;
        this.dialogSpectatorRejoinLabel = label;
        this.dialogSpectatorRejoinOpener = opener;
    }

    /** True when the partner has an active open dialog and the player can reopen the spectator window. */
    public static boolean isDialogSpectatorRejoinAvailable() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return false;
        }
        java.util.function.BooleanSupplier check = feed.dialogSpectatorRejoinAvailable;
        if (check == null) {
            return false;
        }
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Short speaker/target description of the partner's active dialog, or {@code ""} if none. */
    public static String dialogSpectatorRejoinLabel() {
        CoopSessionIntelFeed feed = active;
        java.util.function.Supplier<String> supplier = feed == null ? null : feed.dialogSpectatorRejoinLabel;
        if (supplier == null) {
            return "";
        }
        try {
            String value = supplier.get();
            return value == null ? "" : value.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** Requests reopening the live partner dialog spectator window once the campaign map is clear. */
    public static void requestReopenDialogSpectator() {
        CoopSessionIntelFeed feed = active;
        Runnable opener = feed == null ? null : feed.dialogSpectatorRejoinOpener;
        if (opener != null) {
            try {
                opener.run();
            } catch (RuntimeException | LinkageError ignored) {
                // UI button must never crash the intel or comm dialog.
            }
        }
    }

    /**
     * Registers the pump hooks behind the "release the partner's pause" control.
     *
     * <p>Two hooks rather than one, exactly like the Kick row: whether the button belongs on the page
     * is a different question from what pressing it does, and the pump answers both from live state.
     *
     * @param available true while the pause this client sees is held by the other side
     * @param release   the action; answers whether anything was actually released
     */
    public void setPauseReleaseHook(java.util.function.BooleanSupplier available,
                                    java.util.function.BooleanSupplier release) {
        this.pauseReleaseAvailable = available;
        this.pauseReleaseAction = release;
    }

    /**
     * Whether the "release the partner's pause" control belongs on the page at all.
     *
     * <p>Only while the OTHER side is holding the pause: a control that is visible when it would do
     * nothing teaches the player to ignore it, and this one exists to be reached for in exactly the
     * moment the world is frozen and nobody can say why.
     */
    public static boolean isPauseReleaseAvailable() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return false;
        }
        java.util.function.BooleanSupplier check = feed.pauseReleaseAvailable;
        if (check == null) {
            return false;
        }
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Asks the pump to drop the pause the partner is holding. False when nothing was released. */
    public static boolean requestReleasePartnerPause() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return false;
        }
        java.util.function.BooleanSupplier release = feed.pauseReleaseAction;
        if (release == null) {
            return false;
        }
        try {
            return release.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * R6.4: registers the two hooks behind the "Partner's Fleet" button — whether the cards can be
     * opened at all, and the press that opens them.
     *
     * @param available read live, so the button is disabled on the frame the mirror leaves the system
     * @param opener    the pump's {@code showPartnerFleetInfo}; answers whether cards were opened
     */
    public void setPartnerFleetHook(java.util.function.BooleanSupplier available,
                                    java.util.function.BooleanSupplier opener) {
        this.partnerFleetAvailable = available;
        this.partnerFleetOpener = opener;
    }

    /**
     * Whether the page should draw the "Partner's Fleet" row at all: a session is live and the pump
     * installed the hook. Separate from availability because a disabled button is a better answer in
     * this section than a control that vanishes whenever the partner jumps.
     */
    public static boolean isPartnerFleetButtonShown() {
        CoopSessionIntelFeed feed = active;
        return feed != null && feed.partnerFleetOpener != null
                && feed.currentRole() != CoopConnectionRole.NONE;
    }

    /** Whether pressing that button would open the cards right now (the mirror is in this system). */
    public static boolean isPartnerFleetInfoAvailable() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return false;
        }
        java.util.function.BooleanSupplier check = feed.partnerFleetAvailable;
        if (check == null) {
            return false;
        }
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Asks the pump to open the partner's fleet cards. False when nothing could be opened. */
    public static boolean requestShowPartnerFleetInfo() {
        CoopSessionIntelFeed feed = active;
        java.util.function.BooleanSupplier opener = feed == null ? null : feed.partnerFleetOpener;
        if (opener == null) {
            return false;
        }
        try {
            return opener.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * R8.4: registers the builder behind the "copy report" button.
     *
     * <p>A supplier rather than published data: the report is built on a button press, once, from
     * whatever the session looks like at that moment. Building it on a cadence would cost a mod-list
     * walk and a log-tail copy for a text nobody reads until they ask.
     */
    public void setReportHook(java.util.function.Supplier<String> builder) {
        this.reportBuilder = builder;
    }

    /** Whether the page should draw the "copy report" row: a session is live and a builder exists. */
    public static boolean isReportAvailable() {
        CoopSessionIntelFeed feed = active;
        return feed != null && feed.reportBuilder != null
                && feed.currentRole() != CoopConnectionRole.NONE;
    }

    /**
     * The report text for one press, or {@code ""} when there is nothing to report (no pump, no
     * builder, or the builder threw — a support button that can take the intel page down is worse
     * than one that says "unavailable").
     */
    public static String requestSessionReport() {
        CoopSessionIntelFeed feed = active;
        java.util.function.Supplier<String> builder = feed == null ? null : feed.reportBuilder;
        if (builder == null) {
            return "";
        }
        try {
            String report = builder.get();
            return report == null ? "" : report;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    // ---- R8.8: re-send the canonical state -------------------------------------------------------

    /**
     * Registers the pump hooks behind the desync-repair control.
     *
     * <p>Three hooks rather than one published value because the section must disappear the moment a
     * sample says the worlds agree again, and the button's press is a different question from
     * whether it belongs on the page.
     *
     * @param available  true while a reported divergence has not been healed by a matching sample
     * @param component  the diverged component token ({@code colonies}, {@code rep}, ...)
     * @param resend     the press: host re-sends directly, guest asks the host to
     */
    public void setDesyncRepairHook(java.util.function.BooleanSupplier available,
                                    java.util.function.Supplier<String> component,
                                    java.util.function.BooleanSupplier resend) {
        this.desyncRepairAvailable = available;
        this.desyncComponent = component;
        this.desyncRepairAction = resend;
    }

    /** Whether the page should draw the desync-repair section at all. */
    public static boolean isDesyncRepairAvailable() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return false;
        }
        java.util.function.BooleanSupplier check = feed.desyncRepairAvailable;
        if (check == null) {
            return false;
        }
        try {
            return check.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** The component token of the open divergence, or {@code ""} when there is none. */
    public static String desyncComponent() {
        CoopSessionIntelFeed feed = active;
        java.util.function.Supplier<String> supplier = feed == null ? null : feed.desyncComponent;
        if (supplier == null) {
            return "";
        }
        try {
            String value = supplier.get();
            return value == null ? "" : value.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** Asks for the canonical state of the open divergence. True when the request was sent. */
    public static boolean requestDesyncRepair() {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return false;
        }
        java.util.function.BooleanSupplier action = feed.desyncRepairAction;
        if (action == null) {
            return false;
        }
        try {
            return action.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * R10.4: registers the Colonies section's data and its buttons.
     *
     * <p>Suppliers rather than published snapshots, for the same reason the Players list is a
     * supplier: a player clicks a governor button on a row, and a row one frame stale is a click at
     * the wrong colony. The incoming and outgoing proposals are separate suppliers because the page
     * lays them out as two different banners (answer here / waiting there).
     *
     * @param rows         the live rows, in market order
     * @param action       {@code (marketId, action)}; returns whether anything was accepted
     * @param incoming     the partner's proposal waiting for this player, or null
     * @param outgoing     this player's proposal waiting for the partner, or null
     */
    public void setColonyHooks(java.util.function.Supplier<List<coop.colony.CoopColonyBoard.Row>> rows,
                               java.util.function.BiFunction<String, String, Boolean> action,
                               java.util.function.Supplier<coop.colony.CoopColonyVote.Proposal> incoming,
                               java.util.function.Supplier<coop.colony.CoopColonyVote.Proposal> outgoing) {
        this.colonyRows = rows;
        this.colonyAction = action;
        this.incomingVote = incoming;
        this.outgoingVote = outgoing;
    }

    /** Whether the page should draw the Colonies section at all. */
    public static boolean isColoniesAvailable() {
        CoopSessionIntelFeed feed = active;
        return feed != null && feed.colonyRows != null
                && feed.currentRole() != CoopConnectionRole.NONE;
    }

    /** The live colony rows; empty when no feed is installed or the supplier throws. */
    public static List<coop.colony.CoopColonyBoard.Row> colonies() {
        CoopSessionIntelFeed feed = active;
        java.util.function.Supplier<List<coop.colony.CoopColonyBoard.Row>> supplier =
                feed == null ? null : feed.colonyRows;
        if (supplier == null) {
            return List.of();
        }
        try {
            List<coop.colony.CoopColonyBoard.Row> rows = supplier.get();
            return rows == null ? List.of() : List.copyOf(rows);
        } catch (RuntimeException | LinkageError ex) {
            return List.of();
        }
    }

    /** Presses one Colonies-section button. False when there is nothing that can take it. */
    public static boolean requestColonyAction(String marketId, String action) {
        CoopSessionIntelFeed feed = active;
        java.util.function.BiFunction<String, String, Boolean> handler =
                feed == null ? null : feed.colonyAction;
        if (handler == null || marketId == null || marketId.isEmpty() || action == null) {
            return false;
        }
        try {
            Boolean accepted = handler.apply(marketId, action);
            return Boolean.TRUE.equals(accepted);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** The partner's destructive proposal, or null when there is none. */
    public static coop.colony.CoopColonyVote.Proposal incomingColonyVote() {
        return vote(feedValue(true));
    }

    /** This player's own proposal waiting for an answer, or null. */
    public static coop.colony.CoopColonyVote.Proposal outgoingColonyVote() {
        return vote(feedValue(false));
    }

    private static java.util.function.Supplier<coop.colony.CoopColonyVote.Proposal> feedValue(
            boolean incoming) {
        CoopSessionIntelFeed feed = active;
        if (feed == null || feed.currentRole() == CoopConnectionRole.NONE) {
            return null;
        }
        return incoming ? feed.incomingVote : feed.outgoingVote;
    }

    private static coop.colony.CoopColonyVote.Proposal vote(
            java.util.function.Supplier<coop.colony.CoopColonyVote.Proposal> supplier) {
        if (supplier == null) {
            return null;
        }
        try {
            return supplier.get();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    // ---- publishing ------------------------------------------------------------------------------
    /** Role, session wording and partner name. Safe to call every frame; nothing accumulates. */
    public synchronized void publishSession(CoopConnectionRole role, String state, String partner) {
        if (role != null && role != CoopConnectionRole.NONE) {
            this.sessionEnded = false;
        }
        this.localRole = role == null ? CoopConnectionRole.NONE : role;
        this.sessionState = state == null ? "" : state;
        this.partnerName = partner == null ? "" : partner;
    }

    /**
     * One link sample. <b>Call this once per {@code LINK_STATUS} interval, not once per frame</b> -
     * it is what fills the history ring, and the ring's five-minute span is a consequence of that
     * cadence.
     */
    public void publishLink(Integer rttMillis, Integer p95RttMillis, int lossPercent,
                            boolean udpInboundOk, String transport, long tcpSilenceMillis) {
        publishLink(rttMillis, p95RttMillis, lossPercent, udpInboundOk, transport, tcpSilenceMillis,
                CoopSessionIntelModel.DEFAULT_CADENCE_HZ);
    }

    /** As above, carrying the Phase 29 M2 cadence tier this side's state streams are sending at. */
    public synchronized void publishLink(Integer rttMillis, Integer p95RttMillis, int lossPercent,
                                         boolean udpInboundOk, String transport,
                                         long tcpSilenceMillis, int cadenceHz) {
        this.localLink = new CoopSessionIntelModel.LinkSample(rttMillis, p95RttMillis, lossPercent,
                udpInboundOk, transport, tcpSilenceMillis, cadenceHz);
        history.addLast(new CoopSessionIntelModel.HistoryPoint(
                rttMillis == null || rttMillis < 0 ? null : rttMillis,
                lossPercent));
        while (history.size() > CoopSessionIntelModel.MAX_HISTORY) {
            history.removeFirst();
        }
    }

    /**
     * Adapter for the value the pump already has in hand when it composes {@code LINK_STATUS}. Reads
     * accessors only, so a field added to {@code CoopLinkQuality.Snapshot} does not break this.
     */
    public void publishLink(CoopLinkQuality.Snapshot snapshot, String transport) {
        publishLink(snapshot, transport, CoopSessionIntelModel.DEFAULT_CADENCE_HZ);
    }

    /** The same adapter, carrying the cadence tier the pump has applied to its state streams. */
    public void publishLink(CoopLinkQuality.Snapshot snapshot, String transport, int cadenceHz) {
        if (snapshot == null) {
            return;
        }
        publishLink(snapshot.rttMillis(), snapshot.p95RttMillis(), snapshot.lossPercent(),
                snapshot.udpInboundOk(), transport, snapshot.tcpSilenceMillis(), cadenceHz);
    }

    /**
     * The peer's mirrored reading. The {@code -1} sentinels the wire uses for "no sample yet" become
     * nulls here, because {@link CoopSessionIntelModel#formatRtt} has to be able to say so.
     */
    public void notePeerLink(CoopMessages.LinkStatus status) {
        if (status == null) {
            return;
        }
        notePeerLink(status.rttMillis() < 0 ? null : status.rttMillis(),
                status.p95RttMillis() < 0 ? null : status.p95RttMillis(),
                status.lossPercent(), status.udpInboundOk(), status.transport(),
                status.tcpSilenceMillis(), status.cadenceTier().hz());
    }

    /** The primitive form, for callers that have the numbers but not the message. */
    public void notePeerLink(Integer rttMillis, Integer p95RttMillis, int lossPercent,
                             boolean udpInboundOk, String transport, long tcpSilenceMillis) {
        notePeerLink(rttMillis, p95RttMillis, lossPercent, udpInboundOk, transport, tcpSilenceMillis,
                CoopSessionIntelModel.DEFAULT_CADENCE_HZ);
    }

    /** The primitive form carrying the cadence tier the peer announced. */
    public synchronized void notePeerLink(Integer rttMillis, Integer p95RttMillis, int lossPercent,
                                          boolean udpInboundOk, String transport,
                                          long tcpSilenceMillis, int cadenceHz) {
        this.peerLink = new CoopSessionIntelModel.LinkSample(rttMillis, p95RttMillis, lossPercent,
                udpInboundOk, transport, tcpSilenceMillis, cadenceHz);
        this.peerLinkAtMillis = now();
    }

    /**
     * The host's port-mapping verdict. Reads accessors only, for the same reason
     * {@link #publishLink(CoopLinkQuality.Snapshot, String)} does.
     */
    public void noteReachability(CoopPortMapper.Result result) {
        if (result == null) {
            return;
        }
        noteReachability(new CoopSessionIntelModel.Reachability(
                CoopSessionIntelModel.reachabilityTierText(result.tier() == null ? "" : result.tier().name(),
                        result.mapped(), result.finished(), result.cgnat(), result.failureText()),
                CoopSessionIntelModel.reachabilityEndpointText(result.externalEndpoint()),
                CoopSessionIntelModel.cgnatText(result.cgnat(), result.externalAddress())));
    }

    /** Already-formatted form, for tests and for a caller that has no mapper result. */
    public synchronized void noteReachability(CoopSessionIntelModel.Reachability value) {
        this.reachability = value;
    }

    /**
     * Appends one connection event: fallback entered/recovered, degraded/recovered, reconnect
     * wait/resume/expiry. Blank lines are dropped rather than recorded as empty rows.
     */
    public synchronized void noteEvent(String line) {
        noteEvent("", line, null);
    }

    /**
     * The form the pump calls, carrying the two things the page throws away and the bridge needs: the
     * rate-limit {@code kind} that names which transition this was, and the colour the line was drawn
     * in. Both go only into the bridge ring; the page's list is byte-for-byte what it was, so nothing
     * about what a player sees moved.
     */
    public synchronized void noteEvent(String kind, String line, Color color) {
        if (line == null) {
            return;
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        long at = now();
        events.addLast(new EventEntry(at, trimmed));
        while (events.size() > CoopSessionIntelModel.MAX_EVENTS) {
            events.removeFirst();
        }
        bridgeEvents.addLast(new BridgeEvent(at, kind == null ? "" : kind, trimmed, hex(color)));
        while (bridgeEvents.size() > MAX_BRIDGE_EVENTS) {
            bridgeEvents.removeFirst();
        }
    }

    /** {@code #RRGGBB}, or {@code ""} for the feed's own default colour. */
    private static String hex(Color color) {
        return color == null
                ? ""
                : String.format("#%02X%02X%02X", color.getRed(), color.getGreen(), color.getBlue());
    }

    /**
     * Session teardown. Events survive on purpose - the last thing that happened before a session
     * ended is exactly what a player opens this page to read - while every live reading is dropped so
     * a dead session cannot keep showing a stale RTT.
     */
    public synchronized void endSession() {
        this.sessionEnded = true;
        this.localRole = CoopConnectionRole.NONE;
        this.sessionState = "";
        this.partnerName = "";
        this.localLink = null;
        this.peerLink = null;
        this.peerLinkAtMillis = 0L;
        this.reachability = null;
        history.clear();
    }

    /** Full wipe, including the event log. */
    public synchronized void reset() {
        endSession();
        events.clear();
        bridgeEvents.clear();
        sessionEnded = false;
    }

    // ---- reading ---------------------------------------------------------------------------------

    /**
     * The last {@link #MAX_BRIDGE_EVENTS} feed lines, oldest first, capped at {@code limit}.
     *
     * <p>Survives {@link #endSession()} — only {@link #reset()} clears it — which is the point: "what
     * did the screen show when the session ended" is a question asked after the session ended.
     *
     * @param limit how many of the most recent lines to return; anything below 1 returns none
     */
    public synchronized List<BridgeEvent> bridgeEvents(int limit) {
        if (limit < 1) {
            return List.of();
        }
        List<BridgeEvent> all = new ArrayList<>(bridgeEvents);
        return new ArrayList<>(all.subList(Math.max(0, all.size() - limit), all.size()));
    }

    /**
     * True once a session this feed was publishing for has ended, until another one starts.
     * Deliberately not the same as {@code currentRole() == NONE}, which is also true before the first
     * session of the game — "there has never been one" and "there was one and it is over" are the two
     * answers a smoke run needs to tell apart.
     */
    public synchronized boolean sessionEnded() {
        return sessionEnded;
    }

    /** The role as last published; used by {@link #roleActive()} without building a whole model. */
    public synchronized CoopConnectionRole currentRole() {
        return localRole;
    }

    /** An immutable view of everything published so far. */
    public synchronized CoopSessionIntelModel snapshot() {
        long now = now();
        List<CoopSessionIntelModel.Event> eventList = new ArrayList<>(events.size());
        // Newest first: the page is read top-down and the newest event is the one that matters.
        for (EventEntry entry : events) {
            eventList.add(0, new CoopSessionIntelModel.Event(
                    CoopSessionIntelModel.formatAge(now - entry.atMillis()), entry.line()));
        }
        Long peerAge = peerLinkAtMillis == 0L ? null : Math.max(0L, now - peerLinkAtMillis);
        return new CoopSessionIntelModel(localRole, sessionState, partnerName, localLink, peerLink,
                peerAge, new ArrayList<>(history), reachability, eventList);
    }

    private long now() {
        try {
            return clock.getAsLong();
        } catch (RuntimeException ex) {
            return 0L;
        }
    }
}

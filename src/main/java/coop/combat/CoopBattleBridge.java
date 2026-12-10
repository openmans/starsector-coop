package coop.combat;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.live.CoopArenaGuard;
import coop.combat.live.CoopArenaMarker;
import coop.cell.CoopCellPolicy;
import coop.cell.CoopCellSnapshotCache;
import coop.combat.live.CoopCombatNetCodec;
import coop.config.CoopOptionsRegistry;
import coop.fleet.CoopFleetSnapshot;
import coop.fleet.CoopFleetSnapshotFactory;
import coop.fleet.CoopMirrorTags;
import coop.net.CoopConnectionRole;
import coop.net.CoopMessages;
import coop.net.CoopNetService;
import coop.session.CoopSessionState;
import coop.time.CoopSharedPauseCoordinator;
import coop.util.CoopLog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Phase 14 solo own-fleet combat bridge. Owns both halves of a coop battle:
 *
 * <ul>
 *   <li><b>Engaging side</b> — detects battle start/end, becomes that battle's authority, and streams
 *       {@code BATTLE_BEGIN} / {@code BATTLE_STATUS} / {@code BATTLE_END} over reliable TCP.</li>
 *   <li><b>Spectator side</b> — asserts the shared combat pause and posts campaign banners for the
 *       partner's battle beginning and ending.</li>
 * </ul>
 *
 * <h2>Spectator UX: banners, not a panel (revised 2026-08-19)</h2>
 * The original spectator was a live-refreshing {@code CoopBattleStatusPanel} interaction dialog. It
 * was cancelled by user decision: the redraw-on-change rebuild still blinked, and in practice
 * spectating happens out of band (Discord screen-share) where a full-screen dialog on the watching
 * client is in the way. The spectator now gets a {@code CampaignUIAPI.addMessage} banner on
 * {@code BATTLE_BEGIN} and another on {@code BATTLE_END}, and is held by the shared combat pause
 * exactly as before. The {@code BATTLE_STATUS} stream, codec and kill feed are deliberately kept —
 * they are cheap, they work, and they supply the battle-end survivor line; the spectator just logs
 * them at debug level now.
 *
 * <h2>Chosen detection seams (and why)</h2>
 * <ul>
 *   <li><b>Start = the combat plugin's first frame</b> ({@link #onCombatFrame}, driven by
 *       {@link CoopBattleStatusCombatPlugin}). The campaign-side alternatives do not work: campaign
 *       {@code EveryFrameScript}s do not advance in the {@code COMBAT} state, so a
 *       {@code Global.getCurrentState()} transition is unobservable from the pump; and
 *       {@code reportPlayerEngagement} fires inside {@code processEngagementResults}, i.e. <em>after</em>
 *       the battle, which is far too late to pause the partner. The combat plugin is the only seam
 *       that runs on the first frame of combat, and it hands over the {@code CombatEngineAPI} the
 *       status capture needs anyway. It is also the seam for the host-pushed {@code ENGAGE_GUEST}
 *       handoff, which since 2026-08-19 opens the <em>vanilla encounter dialog</em> rather than a
 *       battle ({@link #drivePendingEngage}): the guest may disengage or leave instead of fighting,
 *       so nothing can be announced until combat actually starts. Only the {@code startBattle}
 *       fallback, which forces a battle, still sends {@code BATTLE_BEGIN} up front.</li>
 *   <li><b>End = the first campaign frame after combat</b> ({@link #tickCampaign}), gated on having
 *       actually seen a combat frame. This catches every exit — victory, defeat, retreat, disengage —
 *       without depending on which engagement-result callback vanilla chose to fire.
 *       {@code reportBattleOccurred} / {@code reportPlayerEngagement} are wired in as
 *       <em>enrichment</em> (the outcome string in {@code BATTLE_END}), never as the trigger, because
 *       neither fires for a battle the player disengaged from before contact.</li>
 * </ul>
 *
 * <h2>Mid-combat send: flushable, and it is done here</h2>
 * The campaign pump does not advance during combat, so nothing would drain the outbound queue until
 * the battle ended (the spike observed exactly that backlog-flush on return). {@link #onCombatFrame}
 * therefore calls {@link CoopNetService#flushOutbound()} itself. That is safe rather than a thread
 * hack: combat plugin frames run on the same game thread as the campaign pump (the two states never
 * run concurrently), and independently of that {@code CoopNetService} is written for it — the
 * outbound queue is a {@code ConcurrentLinkedQueue} and every channel mutation is inside
 * {@code lifecycleLock} on non-blocking {@code java.nio} channels, so the call can neither block the
 * combat frame nor corrupt pump state. Inbound is deliberately <em>not</em> drained mid-combat: the
 * engaging client has no use for campaign traffic while fighting, and TCP holds it until return.
 *
 * <h2>Phase 15: the campaign result is built later than the battle ends, on purpose</h2>
 * {@code BATTLE_END} goes out the instant combat is over, because the spectator's banner and the
 * shared combat pause must not wait. The {@link CoopBattleResult} cannot be built there: on return
 * from combat the vanilla encounter dialog is still on screen (recovery, salvage, "engage again"),
 * and it is the dialog's <em>LEAVE</em> path that runs
 * {@code FleetEncounterContext.applyAfterBattleEffectsIfThereWasABattle} — the point where losing
 * fleets are actually despawned and rosters finalised. Reading the mirror before that reports a dead
 * fleet as a survivor. So {@link #endLocalBattle} parks a {@link PendingResult} and
 * {@link #drivePendingResult} builds and dispatches it on the first campaign frame with no dialog
 * open. <b>An open dialog is not a timeout condition:</b> a player picking through salvage and ship
 * recovery can hold the encounter dialog open for minutes, so while one is on screen the parked
 * result's clock is renewed every frame and {@link #notifyBattleConcluded} is re-fired on a
 * {@link #FREEZE_REFRESH_INTERVAL_MILLIS} cadence — keeping the guest's mirror freeze and the host's
 * engage cooldown alive for as long as the dialog actually lasts (otherwise the ~1 s
 * {@code NPC_FLEET_SET} stream would thaw and resurrect the kill mid-dialog, and the result built
 * afterwards would report it as a full-strength survivor). The
 * {@link #PENDING_ACTION_TIMEOUT_MILLIS} escape hatch therefore only measures the genuinely wedged
 * states — no dialog but the battle flag or game state never settled, or no sector to read. The
 * partner is held by the guest's screen-pause intent for that whole window, so nothing races it.
 *
 * <h2>Disconnect mid-combat</h2>
 * Finish locally, reconcile by authority. If the session dies while a local battle is running, the
 * {@code BATTLE_END} never sends; that is safe (the host's authoritative state resurrects whatever it
 * would have changed) and is logged loudly by {@link #discardedResultMessage}. The spectator gets the
 * "connection lost" banner. No freeze, no countdown, no rollback — the cancelled protocol depended on
 * programmatic save-loading that does not exist.
 */
public final class CoopBattleBridge {

    /** 5 Hz: BATTLE_STATUS cadence (inside the 100-200 ms spec window). */
    static final long STATUS_INTERVAL_MILLIS = 200L;
    /**
     * Hard cap on ships in one {@code BATTLE_STATUS}. A 200-ship line-item body is ~14 KB, well under
     * the 64 KB frame limit; anything past this is a runaway and is truncated rather than dropped.
     */
    static final int MAX_STATUS_SHIPS = 200;
    /**
     * How long the spectator side keeps believing in a battle it has heard nothing about (red-team
     * B3). 75x {@link #STATUS_INTERVAL_MILLIS}: the engaging client sends a status every 400 ms for
     * the whole fight, so 30 s of silence is not a slow frame, it is a peer that died mid-combat.
     *
     * <p>Without this {@code remoteBattleActive} is set by {@code BATTLE_BEGIN} and cleared only by
     * {@code BATTLE_END} — which never arrives when the link dies during the fight. The flag is
     * exemption (a) of the Phase 20.2 link-death rule <em>and</em> the host's combat pause intent, so
     * a mid-combat death left the host paused in a phantom battle, unable to ever declare the link
     * dead, for as long as the process ran.
     */
    static final long REMOTE_BATTLE_SILENCE_TIMEOUT_MILLIS = 30_000L;

    /**
     * The same limit while the TCP link is still up. A paused game sends nothing at all — the
     * combat plugin does not tick behind the escape menu, and the campaign pump does not run in the
     * combat state — so a partner who alt-tabs or opens the menu for a couple of minutes looks
     * exactly like a dead peer to a status-only watchdog. With the socket alive the honest reading
     * is "their game is stopped, not gone", and the failure the short timeout exists for (a link
     * that died mid-battle) is the case where {@code isConnected()} is false.
     */
    static final long REMOTE_BATTLE_SILENCE_TIMEOUT_CONNECTED_MILLIS = 600_000L;
    /** Kill-feed depth carried in every snapshot (it is stateless — the newest snapshot must stand alone). */
    static final int KILL_FEED_DEPTH = 12;
    /**
     * Safety valve: if a local battle is "begun" but no combat frame ever arrives, something rejected
     * the state transition. Give up, release the partner, and log — never leave the shared clock stuck.
     */
    static final long BATTLE_START_TIMEOUT_MILLIS = 15000L;
    /**
     * Banners waiting for a campaign frame with a live UI. Bounded because a client that never gets a
     * UI (title screen, teardown) must not accumulate them; the oldest are dropped.
     */
    static final int MAX_PENDING_BANNERS = 8;
    /** A queued host-pushed action that cannot be honoured for this long is dropped. */
    static final long PENDING_ACTION_TIMEOUT_MILLIS = 60000L;
    /**
     * How often the parked battle result re-fires {@link #notifyBattleConcluded} while the post-battle
     * dialog is open, keeping the mirror freeze and engage cooldown renewed (class doc, Phase 15).
     */
    static final long FREEZE_REFRESH_INTERVAL_MILLIS = 2000L;

    /**
     * P9: how often the authority refreshes the battle's cached cell state. One second is the
     * cadence of the status stream, and the TTL is ten minutes, so the refresh exists for the
     * timestamp (a live battle must never look expired), not for the content: the content is
     * rewritten immediately whenever the identity changes ({@link #maybeCacheCombatCell}).
     */
    static final long COMBAT_CELL_INTERVAL_MILLIS = 1000L;

    /**
     * One cache-served head start per battle and player. A late init that cannot be built from live
     * state is retried every authority frame; without the latch the same cached body would be sent
     * sixty times a second. Bounded like the cache itself, oldest first.
     */
    static final int MAX_COMBAT_CELL_SERVED_KEYS = 64;

    /** The geometry a cache-served init names; the live authority's own frame replaces it later. */
    static final float COMBAT_CELL_MAP_SIZE = 14_000f;

    private static final String NPC_MIRROR_TAG = CoopMirrorTags.NPC_MIRROR_TAG;

    /**
     * The bridge the in-combat plugin talks to. Static because {@link CoopBattleStatusCombatPlugin}
     * is instantiated by the engine per battle and has no other route back to the session. Replaced
     * whenever a new pump is built ({@code CoopModPlugin.onGameLoad}), so the last game load wins.
     */
    private static volatile CoopBattleBridge activeBridge;

    private final CoopNetService service;
    private final CoopSessionState session;
    private final LongSupplier clock;
    private final CoopSharedPauseCoordinator pauseCoordinator;
    private final CoopPreBattleAutosave autosave = new CoopPreBattleAutosave();

    /**
     * P9: the battle cell snapshots. Kept by the bridge rather than by the cache's market owner
     * because the battle id, the room and the init recipients are exactly what this object already
     * knows. A reconnect is a link event - the host's bridge survives it - so the store outlives the
     * drop it exists for. The body is an opaque {@link CoopCombatCellState}; see
     * {@link #noteCombatInitSent}, {@link #maybeCacheCombatCell} and {@link #answerLateInitFromCache}.
     */
    private final CoopCellSnapshotCache combatCells;

    /** Next periodic rewrite of the cell, in the authority-frame cadence of {@link #maybeCacheCombatCell}. */
    private long nextCombatCellStoreAtMillis;
    /** The identity last written, so a change is stored on the edge rather than after the interval. */
    private String lastCombatCellDigest = "";
    /** {@code battle|player} pairs already given a cache-served init; bounded by MAX_COMBAT_CELL_SERVED_KEYS. */
    private final java.util.Set<String> combatCellServed = new LinkedHashSet<>();

    // ---- engaging side ----
    private boolean localBattleActive;
    private boolean sawCombatFrame;
    private boolean localBattleEndSent;
    /**
     * True when the frame that announced this battle carried the arena's marker. In practice that
     * can only be false - {@link CoopArenaGuard} never announces an arena frame - so the two values
     * are an invariant the log states rather than a branch: {@code fromArena=true} on a
     * {@code BATTLE_BEGIN} line would mean the guard let an arena through.
     */
    private boolean localBattleFromArena;
    /** Last frame decision, so the one-line combat-frame log prints on the edge, not 60 times a second. */
    private CoopArenaGuard.Decision lastFrameDecision;
    private long ignoredFrameLogSkips;
    private String localBattleId = "";
    private String localEnemySummary = "";
    private long localBattleBeganAtMillis;
    private long localStatusSeq;
    private long nextStatusAtMillis;
    /** First BATTLE_STATUS written for the current battle, and the last one written at all. */
    private boolean statusSendLogged;
    private long lastStatusSentAtMillis;
    /** First BATTLE_STATUS received for the current battle, for the joiner's side of the story. */
    private boolean statusReceiveLogged;
    /** One warning when a live battle has produced no status stream within a few seconds. */
    private boolean statusStallWarned;
    private String pendingOutcome = "";
    /** Ships seen in the previous capture, so a vanished ship becomes a kill-feed entry. */
    private final Map<String, String> lastSeenShips = new LinkedHashMap<>();
    private final List<String> killFeed = new ArrayList<>();
    /** Host {@code coopFleetId}s this client is fighting, captured at battle start (Phase 15). */
    private final List<String> localBattleNpcFleetIds = new ArrayList<>();
    /** The finished battle whose campaign result is waiting for the encounter dialog to close. */
    private PendingResult pendingResult;
    /** Last {@link #notifyBattleConcluded} re-fire while the post-battle dialog held the result. */
    private long lastFreezeRefreshMillis;

    /**
     * Wall clock of the last battle end on either side; see {@link #lastCombatEndedAtMillis()}. Not
     * per side: what the link measurement needs is "when did a stopped pump last start running again",
     * and the later of the two ends is that answer.
     */
    private long lastCombatEndedAtMillis;

    // ---- spectator side ----
    private boolean remoteBattleActive;
    private String remoteBattleId = "";
    /**
     * R13 (0.6.6): the place name that rode the partner's {@code BATTLE_BEGIN}, kept so the standing
     * join banner can name the fight even when this client is in another system — the one case where
     * the local mirror scan has nothing to read. Empty when no remote battle is known.
     */
    private String remoteBattleLocationName = "";
    /** Host {@code coopFleetId}s the partner reported fighting, from its {@code BATTLE_BEGIN}. */
    private final List<String> remoteBattleNpcFleetIds = new ArrayList<>();
    private CoopBattleStatus remoteStatus;
    /** Wall clock of the newest BATTLE_BEGIN/BATTLE_STATUS; see the silence timeout above. */
    private long remoteBattleSignalAtMillis;
    /** Last logged status digest, so the debug line is change-detected rather than per snapshot. */
    private String remoteStatusDigest = "";
    private final Deque<String> pendingBanners = new ArrayDeque<>();

    // ---- host-pushed actions queued on the guest ----
    private PendingEngage pendingEngage;
    private PendingDialog pendingDialog;
    /**
     * The {@code coopFleetId} of an {@code ENGAGE_GUEST} encounter whose vanilla dialog is on screen
     * (or about to be), empty when none. It is the handoff's "in progress" marker: it suppresses a
     * second handoff while the guest is still choosing — the host's 15 s {@code HANDOFF_GRACE} window
     * is sized for the old fire-and-fight path and lapses while a player reads an encounter — and it
     * is what tags the resulting battle {@code ENGAGE_GUEST}.
     */
    private String engageDialogFleetId = "";
    private String engageDialogFleetName = "";
    /** Set on the combat frame that the encounter produced, so its close needs no "no battle" line. */
    private boolean engageDialogBecameBattle;
    /**
     * The {@code coopFleetId} of a staged {@code DIALOG_BEGIN} encounter whose engagement shield is
     * currently down, empty when none. {@link CoopCustomsDialogStaging#stage} has to clear
     * {@code FLEET_IGNORES_OTHER_FLEETS} for the patrol-stop rules to fire, and nothing else ever
     * puts it back on a live mirror, so this is what remembers to.
     */
    private String customsDialogFleetId = "";

    private boolean sessionWasActive;

    /**
     * Where a finished local battle's {@link CoopBattleResult} goes. Wired by the pump: the guest
     * sends it as {@code BATTLE_RESULT}, the host hands it straight to
     * {@link CoopBattleResultReconciler} (never a message to itself).
     */
    private Consumer<CoopBattleResult> battleResultSink;
    /** The battle-lifecycle listener the mirror layer and the threat watcher hang off. */
    private BattleFleetListener battleFleetSink;
    /** Phase 22: combat-frame inbound drain callback wired by CoopNetPump. */
    private Consumer<CombatEngineAPI> combatInboundDrainer;
    /**
     * R5: the PvP result screen. Null on every non-PvP session, and the pump installs it only for a
     * session that can hold a duel, so the bridge can draw and acknowledge the verdict without
     * knowing anything else about PvP.
     */
    private java.util.function.Supplier<coop.combat.live.CoopPvpCombatOverlay> pvpOverlaySource;
    /** R11: the sandbox panel's renderer, or null when this side has none. */
    private java.util.function.Supplier<coop.ui.CoopSandboxOverlay> sandboxOverlaySource;

    /**
     * Lifecycle of the host {@code coopFleetId}s a battle involves, so the rest of the mod can act on
     * them without knowing anything about battles.
     */
    public interface BattleFleetListener {

        /**
         * A battle this client is piloting has just started against these host fleets.
         *
         * <p><b>Start, not end, and that ordering is load-bearing on the guest.</b> The campaign pump
         * does not advance during combat, so TCP piles up a backlog of {@code NPC_FLEET_SET} messages
         * that {@code CoopNetPump.drainInbound} flushes on the first frame back — <em>before</em>
         * {@code tickBattleBridge} runs. Freezing the mirrors only at battle end would therefore let
         * that backlog recreate the fleet the guest just killed, at full roster, and the result built
         * moments later would read the resurrected mirror and report the kill as a survivor. The
         * freeze has to be in place before the client ever returns to the campaign.
         */
        void onLocalBattleBegun(List<String> coopFleetIds);

        /**
         * A battle has ended — {@code localBattle} distinguishes this client's from the partner's.
         * The host restarts those fleets' engage cooldowns whichever side fought; the guest refreshes
         * the freeze on its own battles so a long fight cannot outlive it.
         */
        void onBattleConcluded(List<String> coopFleetIds, boolean localBattle);
    }

    public CoopBattleBridge(CoopNetService service, CoopSessionState session, LongSupplier clock,
                            CoopSharedPauseCoordinator pauseCoordinator) {
        this(service, session, clock, pauseCoordinator, new CoopCellSnapshotCache());
    }

    /** P9: the same bridge over a caller-owned cell store; the tests inspect the entries here. */
    CoopBattleBridge(CoopNetService service, CoopSessionState session, LongSupplier clock,
                     CoopSharedPauseCoordinator pauseCoordinator, CoopCellSnapshotCache combatCells) {
        this.service = Objects.requireNonNull(service, "service");
        this.session = Objects.requireNonNull(session, "session");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pauseCoordinator = Objects.requireNonNull(pauseCoordinator, "pauseCoordinator");
        this.combatCells = combatCells == null ? new CoopCellSnapshotCache() : combatCells;
        activeBridge = this;
    }

    /** The bridge the in-combat plugin reports to, or null when no coop pump exists. */
    public static CoopBattleBridge active() {
        return activeBridge;
    }

    public void setBattleResultSink(Consumer<CoopBattleResult> sink) {
        this.battleResultSink = sink;
    }

    public void setBattleFleetSink(BattleFleetListener sink) {
        this.battleFleetSink = sink;
    }

    /** Phase 22: registers the pump's combat-frame inbound whitelist drainer. */
    public void setCombatInboundDrainer(Consumer<CombatEngineAPI> drainer) {
        this.combatInboundDrainer = drainer;
    }

    /** R5: registers the PvP result overlay, or null to remove it. */
    public void setPvpOverlaySource(
            java.util.function.Supplier<coop.combat.live.CoopPvpCombatOverlay> source) {
        this.pvpOverlaySource = source;
    }

    /** R11: registers the sandbox panel renderer. Pass null to draw none. */
    public void setSandboxOverlaySource(
            java.util.function.Supplier<coop.ui.CoopSandboxOverlay> source) {
        this.sandboxOverlaySource = source;
    }

    /** R11: draws the sandbox panel over the arena. Called from the combat plugin's UI pass. */
    public void renderSandboxOverlay(com.fs.starfarer.api.combat.ViewportAPI viewport) {
        java.util.function.Supplier<coop.ui.CoopSandboxOverlay> source = sandboxOverlaySource;
        if (source == null) {
            return;
        }
        try {
            coop.ui.CoopSandboxOverlay overlay = source.get();
            if (overlay != null) {
                overlay.render(viewport);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A cosmetic overlay never takes the battle down.
        }
    }

    /** The PvP result overlay, or null when this session has none. Never throws. */
    public coop.combat.live.CoopPvpCombatOverlay pvpOverlay() {
        java.util.function.Supplier<coop.combat.live.CoopPvpCombatOverlay> source = pvpOverlaySource;
        if (source == null) {
            return null;
        }
        try {
            return source.get();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** R5: true while the local side is in a training duel; false for every ordinary battle. */
    public boolean isTrainingBattle() {
        LiveCombatHook hook = liveCombatHook;
        if (hook == null) {
            return false;
        }
        try {
            return hook.isTrainingBattle();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** R5: draws the PvP result over the arena. Called from the combat plugin's UI pass. */
    public void renderPvpOverlay(com.fs.starfarer.api.combat.ViewportAPI viewport) {
        coop.combat.live.CoopPvpCombatOverlay overlay = pvpOverlay();
        if (overlay != null && overlay.isVisible()) {
            overlay.render(viewport);
        }
    }

    /**
     * Member ids of every remote player's mirror fleet, keyed by the player that owns it. The
     * mirror fleet is the only thing on side 0 that really belongs to a remote player: the fight
     * owner's own fleet is allied too, and using ally-ness as the test handed the owner's flagship
     * to the joiner.
     *
     * <p>R5-2 M3: one set per player, because with two guests a single set cannot say whose ship is
     * whose. The empty key is the pre-R5 anonymous slot the old single-partner call writes to, so a
     * 1:1 session keeps answering exactly as before.
     */
    private static volatile java.util.Map<String, java.util.Set<String>> partnerMirrorMemberIdsByPlayer =
            java.util.Map.of();

    /**
     * Per-player ship-count choice carried in by the accepted invitation: whether to deploy the
     * whole fleet or one ship, and for one ship the hull the guest said it was flying. It is
     * session/battle state, not a settings value: it arrives on {@code ALLY_JOIN_REPLY} and is
     * forgotten with the mirror membership when the battle ends or that guest leaves.
     */
    private static volatile java.util.Map<String, DeployRequest> deployRequestsByPlayer =
            java.util.Map.of();

    /** The invitation's deployment request for one player. */
    private record DeployRequest(CoopAllyDeployFilter.ShipScope scope, String flagshipHullId) {
        private DeployRequest {
            scope = scope == null ? CoopAllyDeployFilter.ShipScope.WHOLE_FLEET : scope;
            flagshipHullId = flagshipHullId == null ? "" : flagshipHullId.trim();
        }
    }

    /** Forgets every remote player's mirror membership; the battle is over. */
    public static void clearPartnerMirrorFleet() {
        partnerMirrorMemberIdsByPlayer = java.util.Map.of();
        deployGuard.reset();
        reinforcementLatch.reset();
        reinforcedMemberIds = java.util.Set.of();
        reportedDeployRefusals = java.util.Set.of();
        joinedDeployOffers = java.util.Set.of();
        deployRequestsByPlayer = java.util.Map.of();
    }

    /**
     * Forgets which mirror hulls this process has already spawned; a new battle deploys afresh.
     *
     * <p>Deliberately does <em>not</em> clear {@link CoopAuthoritySpawnGate}: that gate is keyed to
     * the authority's netId table (it is only useful while the engine still streams the hulls it
     * admitted), and clearing it on a begin edge is exactly the hole 0.5.2 left open - a spurious
     * begin/end edge reset the deploy latch while the engine still held the fleet, and the next
     * deploy pass spawned it a second time. The gate is reset by
     * {@code CoopLiveCombatAuthority.resetState()}, i.e. together with the netIds it describes.
     */
    public static void resetMirrorDeployLatch() {
        deployGuard.reset();
        reinforcementLatch.reset();
        reinforcedMemberIds = java.util.Set.of();
        reportedDeployRefusals = java.util.Set.of();
        joinedDeployOffers = java.util.Set.of();
    }

    /**
     * Records that this battle has already joined {@code playerId} off {@code offerId}.
     *
     * @return true the first time, false for a repeat of the same invitation. A second reply to one
     *         invitation (a retransmit, or a prompt answered twice while the first is in flight) must
     *         not restart the deployment: the fleet is already in the fight.
     */
    public static boolean noteDeployOfferJoined(String playerId, String offerId) {
        String offer = offerId == null ? "" : offerId.trim();
        if (offer.isEmpty()) {
            // An offer id that cannot be told apart from any other is not evidence of a repeat.
            return true;
        }
        String key = cleanPlayerId(playerId) + "|" + offer;
        java.util.Set<String> next = new java.util.LinkedHashSet<>(joinedDeployOffers);
        if (!next.add(key)) {
            return false;
        }
        joinedDeployOffers = java.util.Collections.unmodifiableSet(next);
        return true;
    }

    /** Whether this battle already joined {@code playerId} off {@code offerId}. */
    public static boolean hasDeployOfferJoined(String playerId, String offerId) {
        String offer = offerId == null ? "" : offerId.trim();
        return !offer.isEmpty() && joinedDeployOffers.contains(cleanPlayerId(playerId) + "|" + offer);
    }

    /** Forgets one player's mirror membership, e.g. when that guest leaves the session mid-battle. */
    public static void clearPartnerMirrorFleet(String playerId) {
        String key = cleanPlayerId(playerId);
        removeFromMirrorMap(key);
        forgetDeployRequest(key);
    }

    /**
     * Records the ship-count choice the accepted invitation carried: {@code FLAGSHIP_ONLY} with the
     * guest's flagship hull, or {@code WHOLE_FLEET}. Called by the fighting side's pump when the
     * reply lands, before any authority frame can deploy the mirror.
     */
    public static void notePartnerDeployRequest(String playerId, CoopAllyDeployFilter.ShipScope scope,
                                                String flagshipHullId) {
        String key = cleanPlayerId(playerId);
        java.util.Map<String, DeployRequest> next = new java.util.LinkedHashMap<>(deployRequestsByPlayer);
        next.put(key, new DeployRequest(scope, flagshipHullId));
        deployRequestsByPlayer = java.util.Collections.unmodifiableMap(next);
    }

    /**
     * The ship-count choice recorded for {@code playerId}. No request recorded reads as
     * {@link CoopAllyDeployFilter.ShipScope#WHOLE_FLEET}: an old peer sends no scope, and the
     * historical behaviour is the whole fleet.
     */
    public static CoopAllyDeployFilter.ShipScope deployScopeFor(String playerId) {
        DeployRequest request = deployRequestsByPlayer.get(cleanPlayerId(playerId));
        return request == null ? CoopAllyDeployFilter.ShipScope.WHOLE_FLEET : request.scope();
    }

    /** The guest's flagship hull from the invitation, or "" when it did not name one. */
    public static String deployFlagshipHullFor(String playerId) {
        DeployRequest request = deployRequestsByPlayer.get(cleanPlayerId(playerId));
        return request == null ? "" : request.flagshipHullId();
    }

    private static void forgetDeployRequest(String key) {
        if (!deployRequestsByPlayer.containsKey(key)) {
            return;
        }
        java.util.Map<String, DeployRequest> next = new java.util.LinkedHashMap<>(deployRequestsByPlayer);
        next.remove(key);
        deployRequestsByPlayer = java.util.Collections.unmodifiableMap(next);
    }

    private static void removeFromMirrorMap(String key) {
        java.util.Map<String, java.util.Set<String>> current = partnerMirrorMemberIdsByPlayer;
        if (!current.containsKey(key)) {
            return;
        }
        java.util.Map<String, java.util.Set<String>> next = new java.util.LinkedHashMap<>(current);
        next.remove(key);
        partnerMirrorMemberIdsByPlayer = java.util.Collections.unmodifiableMap(next);
    }

    /** Called when a partner's mirror fleet joins this battle; see joinMirrorIntoBattle. */
    public static void notePartnerMirrorFleet(com.fs.starfarer.api.campaign.CampaignFleetAPI fleet) {
        notePartnerMirrorFleet("", fleet);
    }

    /**
     * R5-2 M3: records one player's mirror membership. Named keys are what the live-combat
     * authority asks for per client; the empty id keeps the old single-partner semantics.
     */
    public static void notePartnerMirrorFleet(String playerId,
                                              com.fs.starfarer.api.campaign.CampaignFleetAPI fleet) {
        String key = cleanPlayerId(playerId);
        java.util.Set<String> ids = mirrorMemberIdsOf(fleet);
        java.util.Map<String, java.util.Set<String>> next =
                new java.util.LinkedHashMap<>(partnerMirrorMemberIdsByPlayer);
        next.put(key, ids);
        partnerMirrorMemberIdsByPlayer = java.util.Collections.unmodifiableMap(next);
        CoopLog.info(CoopBattleBridge.class,
                "Co-op live combat: partner mirror fleet for player="
                        + (key.isEmpty() ? "<1:1>" : key) + " has " + ids.size()
                        + " member(s) to pilot");
    }

    /**
     * The member ids of one player's mirror fleet, or an empty set when nothing is recorded for it.
     * A 1:1 session stores its single set in the anonymous slot and a request for any player id
     * resolves to it; a named request in a multi-client battle does not fall through to somebody
     * else's mirror.
     */
    public static java.util.Set<String> partnerMirrorMemberIds(String playerId) {
        return mirrorMemberIdsFor(playerId);
    }

    private static java.util.Set<String> mirrorMemberIdsFor(String playerId) {
        java.util.Map<String, java.util.Set<String>> byPlayer = partnerMirrorMemberIdsByPlayer;
        String key = cleanPlayerId(playerId);
        if (!key.isEmpty()) {
            java.util.Set<String> named = byPlayer.get(key);
            if (named != null) {
                return named;
            }
        }
        java.util.Set<String> anonymous = byPlayer.get("");
        if (anonymous != null) {
            return anonymous;
        }
        if (key.isEmpty()) {
            // A generic call ("every remote mirror in this battle") is the union of all of them,
            // never the fight owner's own fleet. One entry is the 1:1 answer; several are the
            // multi-client answer.
            if (byPlayer.size() == 1) {
                return byPlayer.values().iterator().next();
            }
            java.util.Set<String> union = new LinkedHashSet<>();
            for (java.util.Set<String> ids : byPlayer.values()) {
                if (ids != null) {
                    union.addAll(ids);
                }
            }
            return union;
        }
        return java.util.Set.of();
    }

    private static java.util.Set<String> mirrorMemberIdsOf(
            com.fs.starfarer.api.campaign.CampaignFleetAPI fleet) {
        java.util.Set<String> ids = new LinkedHashSet<>();
        try {
            if (fleet != null && fleet.getFleetData() != null) {
                for (com.fs.starfarer.api.fleet.FleetMemberAPI member : fleet.getFleetData().getMembersListCopy()) {
                    if (member != null && member.getId() != null && !member.getId().isEmpty()) {
                        ids.add(member.getId());
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // degraded mock fleet
        }
        return ids;
    }

    private static String cleanPlayerId(String playerId) {
        return playerId == null ? "" : playerId.trim();
    }

    /**
     * Every allied ship that belongs to a remote player. Without a player id it answers the 1:1
     * question ("the partner's mirror"); with one it answers "this client's mirror only", which is
     * what lets one authority seat two pilots on their own hulls.
     */
    static java.util.Set<String> collectAlliedShipIds(CombatEngineAPI engine) {
        return collectAlliedShipIds(engine, "");
    }

    static java.util.Set<String> collectAlliedShipIds(CombatEngineAPI engine, String playerId) {
        java.util.Set<String> ids = new LinkedHashSet<>();
        try {
            com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(0);
            if (fm == null || fm.getDeployedCopyDFM() == null) {
                return ids;
            }
            java.util.Set<String> mirror = mirrorMemberIdsFor(playerId);
            com.fs.starfarer.api.combat.ShipAPI local = engine.getPlayerShip();
            for (com.fs.starfarer.api.combat.DeployedFleetMemberAPI dfm : fm.getDeployedCopyDFM()) {
                if (dfm == null || !dfm.isAlly()) {
                    continue;
                }
                // Never the ship the local player is flying: it is not the partner's to control.
                if (dfm.getShip() != null && dfm.getShip() == local) {
                    continue;
                }
                boolean knownMirror = mirror.isEmpty();
                if (!knownMirror && dfm.getMember() != null && mirror.contains(dfm.getMember().getId())) {
                    knownMirror = true;
                }
                if (!knownMirror) {
                    continue;
                }
                if (dfm.getShip() != null && dfm.getShip().getId() != null) {
                    ids.add(dfm.getShip().getId());
                }
                if (dfm.getMember() != null && dfm.getMember().getId() != null) {
                    ids.add(dfm.getMember().getId());
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // degraded mock engine
        }
        return ids;
    }

    // ---- drop-in deployment: the mirror has to exist in THIS engine -------------------------------

    /**
     * Deploys at most this many of one player's mirror hulls per call. Same cap the mid-battle
     * hot-deploy used: a mirror is a fleet, not a fleet engagement, and a runaway roster must not
     * turn into a hundred ships appearing on the owner's side.
     */
    public static final int MAX_MIRROR_DEPLOY_PER_CALL = 10;

    /**
     * What this battle has already spawned, and why it refuses the rest. It is the idempotency
     * state, and it is deliberately <em>not</em> a set of member ids: a mirror roster is rebuilt
     * from its snapshots ({@code CoopFleetMirror.rebuildRoster}) and every rebuild hands the same
     * hull a brand new fleet member id, so an id-keyed latch (and the engine-side id check with it)
     * went blind on every rebuild and spawned the whole fleet a second time. The guard keeps a
     * per-owner, per-hull-id count that a rebuild cannot invalidate; see {@link CoopMirrorDeployGuard}.
     *
     * <p>A hull that died stays counted, which is deliberate — a dead mirror ship must not come
     * back. Cleared when the battle ends, so the next fight deploys afresh.
     */
    private static final CoopMirrorDeployGuard deployGuard = new CoopMirrorDeployGuard();

    /**
     * Fleet members this battle put in on a player's explicit reinforcement request
     * ({@code COMBAT_REINFORCE}). The one-ship latch below refuses to take them back into the
     * campaign again: a hull the player asked for is not a hull "left at home".
     */
    private static volatile java.util.Set<String> reinforcedMemberIds = java.util.Set.of();

    /**
     * The reinforcement ledger: which hull a player already added to this battle, and the ten-hull
     * cap. Its own object, not a flag on the deploy guard, because the grant is the game's memory
     * of a decision the deploy loop must never derive on its own.
     */
    private static final CoopReinforcement.Latch reinforcementLatch = new CoopReinforcement.Latch();

    /**
     * Refusals already reported, so the once-a-second retry logs a duplicate hull once instead of
     * every second. Keyed {@code owner|member|reason}; cleared with the rest of the battle state.
     */
    private static volatile java.util.Set<String> reportedDeployRefusals = java.util.Set.of();

    /**
     * Invitations this battle has already answered with a join, keyed {@code player|offerId}. A
     * repeated {@code ALLY_JOIN_REPLY} (a retransmit, or a second prompt answered while the first
     * one is still in flight) must not restart a deployment: the fleet is already in the fight.
     * Cleared with the mirror membership when the battle ends.
     */
    private static volatile java.util.Set<String> joinedDeployOffers = java.util.Set.of();

    /**
     * The id a {@link com.fs.starfarer.api.combat.ShipAPI} was spawned from.
     *
     * <p>{@code getFleetMemberId()} is the direct answer and the one the stream carries, but it is
     * null on a hull the engine never bound to a member and on every test proxy, so the member
     * itself is the fallback. Both the deployment idempotency check and the live-combat ownership
     * match use this, which is what makes "is this ship already here?" and "whose ship is this?"
     * agree.
     */
    static String memberIdOf(ShipAPI ship) {
        if (ship == null) {
            return "";
        }
        try {
            String direct = ship.getFleetMemberId();
            if (direct != null && !direct.isBlank()) {
                return direct.trim();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // fall through to the member
        }
        try {
            FleetMemberAPI member = ship.getFleetMember();
            if (member != null && member.getId() != null) {
                return member.getId().trim();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // no member either
        }
        return "";
    }

    private static String memberIdOf(FleetMemberAPI member) {
        try {
            return member == null || member.getId() == null ? "" : member.getId().trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** Member ids of every ship already in the engine, fighters and modules included. */
    public static java.util.Set<String> engineShipMemberIds(CombatEngineAPI engine) {
        java.util.Set<String> ids = new LinkedHashSet<>();
        if (engine == null) {
            return ids;
        }
        try {
            List<ShipAPI> ships = engine.getShips();
            if (ships == null) {
                return ids;
            }
            for (ShipAPI ship : ships) {
                String id = memberIdOf(ship);
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // degraded mock engine
        }
        return ids;
    }

    /**
     * Member ids of every hull this engine already holds: the {@code getShips()} list plus the
     * deployed member copies of both sides.
     *
     * <p>Two sources on purpose. {@code engine.getShips()} is what the battle simulation carries
     * right now; a side's {@code getDeployedCopyDFM()} is the fleet manager's own view of the same
     * hulls and names some of them (a station section, a returning reinforcement) that the ship list
     * does not. Asking both is what stops "the engine cannot name it back" from turning into a
     * second copy of the hull.
     */
    public static java.util.Set<String> engineDeployedMemberIds(CombatEngineAPI engine) {
        java.util.Set<String> ids = new LinkedHashSet<>(engineShipMemberIds(engine));
        if (engine == null) {
            return ids;
        }
        for (int side = 0; side <= 1; side++) {
            try {
                com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(side);
                if (fm == null || fm.getDeployedCopyDFM() == null) {
                    continue;
                }
                for (com.fs.starfarer.api.combat.DeployedFleetMemberAPI dfm : fm.getDeployedCopyDFM()) {
                    if (dfm == null) {
                        continue;
                    }
                    String id = memberIdOf(dfm.getMember());
                    if (!id.isEmpty()) {
                        ids.add(id);
                    }
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A fleet manager that cannot be read is not an error: getShips() already answered.
            }
        }
        return ids;
    }

    /**
     * The mirror members of {@code playerId} that are NOT in the engine yet. Empty means the drop-in
     * is complete: every hull of that player's mirror fleet exists in this simulation.
     *
     * <p>A hull this battle already spawned or deliberately left at home is not "missing" either,
     * even when the mirror hand it back under a new member id after a roster rebuild — otherwise the
     * retry loop would chase those hulls for the rest of the fight.
     */
    public static java.util.Set<String> missingPartnerMirrorMemberIds(CombatEngineAPI engine,
                                                                     String playerId) {
        java.util.Set<String> mirror = partnerMirrorMemberIds(playerId);
        if (mirror.isEmpty()) {
            return java.util.Set.of();
        }
        java.util.Set<String> missing = new LinkedHashSet<>(mirror);
        missing.removeAll(engineDeployedMemberIds(engine));
        for (String memberId : mirror) {
            if (deployGuard.hasSpawned(memberId) || deployGuard.isSkipped(memberId)) {
                missing.remove(memberId);
            }
        }
        return missing;
    }

    /** Every player id the bridge holds a mirror membership set for, anonymous slot included. */
    public static java.util.Set<String> partnerMirrorPlayerIds() {
        return new LinkedHashSet<>(partnerMirrorMemberIdsByPlayer.keySet());
    }

    /**
     * Who to deploy a mirror for on an authority combat frame.
     *
     * <p>The session roster is the answer whenever it has anybody in it (armed live-combat clients —
     * the 1:1 partner included). A pre-battle join that never armed live combat at all has an empty
     * roster but a recorded mirror, so the recorded owners are the answer then; and with nothing
     * recorded at all the anonymous 1:1 slot is asked, which is what resolves to "the partner's
     * mirror" for a pre-R5 session.
     */
    public static List<String> mirrorDeployTargets(java.util.Set<String> sessionClients) {
        java.util.Set<String> targets = new LinkedHashSet<>();
        if (sessionClients != null) {
            for (String client : sessionClients) {
                if (client != null && !client.isBlank()) {
                    targets.add(client.trim());
                }
            }
        }
        if (!targets.isEmpty()) {
            return List.copyOf(targets);
        }
        for (String key : partnerMirrorPlayerIds()) {
            if (key != null && !key.isBlank()) {
                targets.add(key);
            }
        }
        if (targets.isEmpty()) {
            targets.add("");
        }
        return List.copyOf(targets);
    }

    /**
     * Idempotent drop-in deployment: puts the hulls of {@code playerId}'s mirror fleet that this
     * battle is supposed to have into this engine, on side 0, allied.
     *
     * <p>The pre-battle ally-join path used to stop at {@code battle.join(mirror)} and trust vanilla
     * to deploy the fleet; it does not, and the fight then ran with the owner's ships only, the
     * authority found no {@code ownerPlayerId} hulls, {@code pilots} stayed empty and the guest was
     * left as a campaign observer. This is the mid-battle hot-deploy (which did work) lifted out of
     * the pump and made safe to call every second.
     *
     * <p><b>Idempotent on a key a mirror rebuild cannot invalidate.</b> A member id is not that key:
     * {@code CoopFleetMirror.rebuildRoster} recreates every member of a mirror from its snapshot, so
     * the same hull comes back under a new id while the engine still reports the old one — the exact
     * pair that made a rebuilt roster look entirely missing and get spawned a second time. The
     * decision therefore belongs to {@link CoopMirrorDeployGuard}, which refuses a hull when the
     * engine already holds it, when this battle already spawned its member id, or when this battle
     * already holds as many hulls of that type for that owner as the roster offers. Refusals are one
     * INFO line each, {@code duplicate deploy refused member=… hull=… reason=…}.
     *
     * <p>How many hulls that is comes from the invitation: {@code WHOLE_FLEET} is every deployable
     * ship, {@code FLAGSHIP_ONLY} is the guest's flagship (its hull id, then the mirror's flagship
     * flag, then the first deployable ship) and nothing else — the rest are latched away for this
     * battle so the retry cannot promote the next hull. With no request recorded (an old peer's
     * three-field reply) the historical whole-fleet behaviour stands.
     *
     * <p>Member objects come from the battle's side-0 reserves first and from the campaign mirror
     * fleets in the current location second — the reserves are the in-engine answer, the campaign
     * fleets are what the old hot-deploy used and still covers a mirror whose members were never
     * added to the reserves.
     *
     * <p>Not every member is spawned: a mothballed hull is skipped, and so is a civilian one
     * (freighter, tanker, {@link FleetMemberAPI#isCivilian()}) unless
     * {@code coop.allyDeployShips=all}. A skipped hull stays in the partner's campaign fleet, is
     * latched so this loop never revisits it in this battle, and is reported in one INFO line when
     * it is filtered.
     *
     * @return how many ships were actually spawned (0 when nothing was missing or nothing could be
     *         spawned); logs one INFO line with the count and the scope when it deployed something
     */
    public static int deployPartnerMirrorIfMissing(CombatEngineAPI engine, String playerId) {
        return deployPartnerMirrorIfMissing(engine, playerId, CoopAllyDeployFilter.configuredMode(),
                deployScopeFor(playerId), deployFlagshipHullFor(playerId));
    }

    /**
     * {@link #deployPartnerMirrorIfMissing(CombatEngineAPI, String)} on a named path: the per-second
     * drop-in retry passes {@link CoopAuthoritySpawnGate.Source#HOTDEPLOY}, the invitation's own
     * begin edge keeps {@code DEPLOY}. Diagnostic only - the one-hull rule is the same either way.
     */
    public static int deployPartnerMirrorIfMissing(CombatEngineAPI engine, String playerId,
                                                   CoopAuthoritySpawnGate.Source source) {
        return deployPartnerMirrorIfMissing(engine, playerId, CoopAllyDeployFilter.configuredMode(),
                deployScopeFor(playerId), deployFlagshipHullFor(playerId), source);
    }

    /**
     * {@link #deployPartnerMirrorIfMissing(CombatEngineAPI, String)} with the deployment mode handed
     * in: {@link CoopAllyDeployFilter.Mode#COMBAT} keeps the partner's civilian hulls (freighters,
     * tankers) in their campaign fleet, {@link CoopAllyDeployFilter.Mode#ALL} deploys the whole
     * fleet. This form deploys the whole fleet; package-private so the tests can drive the civilian
     * modes without a settings stack.
     */
    static int deployPartnerMirrorIfMissing(CombatEngineAPI engine, String playerId,
                                            CoopAllyDeployFilter.Mode mode) {
        return deployPartnerMirrorIfMissing(engine, playerId, mode,
                CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, "");
    }

    /**
     * The full form: {@code mode} is the local civilian policy, {@code scope} is the ship-count
     * choice the guest's reply carried, and {@code flagshipHullId} is the hull that guest said it
     * was flying (a hint; the mirror's own flagship flag and then the first deployable ship are the
     * fallbacks).
     *
     * <p>A {@link CoopAllyDeployFilter.ShipScope#FLAGSHIP_ONLY} request names exactly one hull of
     * the <em>whole</em> mirror roster, not of the missing set: after that hull is in the engine the
     * rest of the roster is deliberately latched away, so the once-a-second retry cannot promote
     * the next ship to "the one".
     */
    static int deployPartnerMirrorIfMissing(CombatEngineAPI engine, String playerId,
                                            CoopAllyDeployFilter.Mode mode,
                                            CoopAllyDeployFilter.ShipScope scope,
                                            String flagshipHullId) {
        return deployPartnerMirrorIfMissing(engine, playerId, mode, scope, flagshipHullId,
                CoopAuthoritySpawnGate.Source.DEPLOY);
    }

    /**
     * {@link #deployPartnerMirrorIfMissing(CombatEngineAPI, String, CoopAllyDeployFilter.Mode,
     * CoopAllyDeployFilter.ShipScope, String)} with the calling path named, so the authority's spawn
     * audit can tell an invitation's deploy ({@code deploy}) from the once-a-second drop-in retry
     * ({@code hotdeploy}).
     */
    static int deployPartnerMirrorIfMissing(CombatEngineAPI engine, String playerId,
                                            CoopAllyDeployFilter.Mode mode,
                                            CoopAllyDeployFilter.ShipScope scope,
                                            String flagshipHullId,
                                            CoopAuthoritySpawnGate.Source source) {
        if (engine == null) {
            return 0;
        }
        CoopAuthoritySpawnGate spawnGate = CoopAuthoritySpawnGate.instance();
        CoopAuthoritySpawnGate.Source from =
                source == null ? CoopAuthoritySpawnGate.Source.DEPLOY : source;
        CoopAllyDeployFilter.Mode effectiveMode =
                mode == null ? CoopAllyDeployFilter.Mode.COMBAT : mode;
        CoopAllyDeployFilter.ShipScope effectiveScope =
                scope == null ? CoopAllyDeployFilter.ShipScope.WHOLE_FLEET : scope;
        java.util.Set<String> mirror = partnerMirrorMemberIds(playerId);
        if (mirror.isEmpty()) {
            return 0;
        }
        Map<String, FleetMemberAPI> candidates = new LinkedHashMap<>();
        collectReserveMembers(engine, mirror, candidates);
        collectCampaignMirrorMembers(playerId, mirror, candidates);
        if (candidates.isEmpty()) {
            return 0;
        }
        List<CoopAllyDeployFilter.Candidate> roster = new ArrayList<>(candidates.size());
        for (FleetMemberAPI member : candidates.values()) {
            roster.add(CoopAllyDeployFilter.candidateOf(member));
        }
        String ownerKey = cleanPlayerId(playerId);
        // A freighter or tanker is not work to do in COMBAT mode: latch it now so the retry loop
        // does not walk it every second, and count only the hulls the latch actually took.
        int civiliansLeft = 0;
        if (CoopAllyDeployFilter.keepsCivilianHulls(effectiveMode)) {
            for (CoopAllyDeployFilter.Candidate candidate : roster) {
                if (!candidate.mothballed() && candidate.civilian()
                        && deployGuard.noteSkipped(ownerKey, roster, candidate.memberId())) {
                    civiliansLeft++;
                }
            }
        }
        List<String> selected = CoopAllyDeployFilter.selectForDeploy(
                roster, effectiveMode, effectiveScope, flagshipHullId);
        if (selected.isEmpty()) {
            return 0;
        }
        java.util.Set<String> present = engineDeployedMemberIds(engine);
        // The one-hull rule: a hull already in the engine, already spawned by this battle, or already
        // represented under a fresh member id after a mirror rebuild is refused here, with a reason
        // the log can print. This is the check that used to be a member-id set and went blind on
        // every roster rebuild.
        List<CoopMirrorDeployGuard.Decision> plan =
                deployGuard.plan(ownerKey, roster, selected, present);
        int limit = Math.min(MAX_MIRROR_DEPLOY_PER_CALL,
                CoopAllyDeployFilter.maxDeployCount(effectiveScope));
        int deployed = 0;
        try {
            com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(0);
            if (fm == null) {
                return 0;
            }
            float mapHeight = 14_000f;
            try {
                mapHeight = engine.getMapHeight();
            } catch (RuntimeException | LinkageError ignored) {
                // default geometry
            }
            float spawnY = -(mapHeight * 0.42f);
            for (CoopMirrorDeployGuard.Decision decision : plan) {
                if (!decision.deploy()) {
                    logDeployRefusalOnce(playerId, decision);
                    continue;
                }
                if (deployed >= limit) {
                    break;
                }
                FleetMemberAPI member = candidates.get(decision.memberId());
                if (member == null) {
                    continue;
                }
                // The second, reset-proof latch: has this fleet member already been announced into
                // this battle by ANY path (an earlier deploy, a vanilla join, a sandbox spawn)? The
                // deploy guard answers "did *I* spawn it under this owner key"; this gate answers
                // "is the hull in the fight", which survives `deployGuard.reset()` and a second
                // owner key. Refusing here is what stops the second copy from being spawned at all.
                // R13: this layer is handed an engine, not a battle id, so it reads the gate's
                // current-battle view - the authority names its battle on every frame. Threading a
                // battle id through CoopNetPump's retry would make it exact for two live battles.
                CoopAuthoritySpawnGate.Admission live =
                        spawnGate.refusalFor(decision.memberId(), 0, decision.hullId(), from);
                if (live != null) {
                    if (live.firstReport()) {
                        CoopLog.info(CoopBattleBridge.class, live.refusalLine()
                                + " reason=deploy-member-live");
                    }
                    // Count it so the once-a-second retry stops asking about a hull the battle has.
                    deployGuard.noteSpawned(ownerKey, decision);
                    continue;
                }
                float spawnX = (deployed - 2) * 320f;
                spawnGate.expect(decision.memberId(), from);
                ShipAPI spawned = fm.spawnFleetMember(member,
                        new org.lwjgl.util.vector.Vector2f(spawnX, spawnY), 90f, 0f);
                if (spawned != null) {
                    try {
                        spawned.setAlly(true);
                    } catch (RuntimeException | LinkageError ignored) {
                        // ally-ness is cosmetic here; the ship is in the sim either way
                    }
                    deployGuard.noteSpawned(ownerKey, decision);
                    deployed++;
                }
            }
            if (civiliansLeft > 0) {
                CoopLog.info(CoopBattleBridge.class, "Coop live combat: left " + civiliansLeft
                        + " civilian ship(s) of " + describePlayer(playerId) + "'s mirror in the"
                        + " campaign (" + CoopOptionsRegistry.ALLY_DEPLOY_SHIPS + "="
                        + effectiveMode.optionValue() + ")");
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class,
                    "Coop live combat: could not deploy partner mirror ships for "
                            + describePlayer(playerId), ex);
            return deployed;
        }
        if (effectiveScope == CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY) {
            String chosenId = selected.get(0);
            boolean chosenSettled = present.contains(chosenId)
                    || deployGuard.hasSpawned(chosenId)
                    || deployGuard.isSkipped(chosenId);
            if (chosenSettled) {
                int heldBack = 0;
                for (String eligibleId : CoopAllyDeployFilter.selectForDeploy(
                        roster, effectiveMode, CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, "")) {
                    if (!eligibleId.equals(chosenId)
                            && !reinforcedMemberIds.contains(eligibleId)
                            && deployGuard.noteSkipped(ownerKey, roster, eligibleId)) {
                        heldBack++;
                    }
                }
                if (heldBack > 0) {
                    CoopLog.info(CoopBattleBridge.class, "Coop live combat: kept " + heldBack
                            + " more deployable ship(s) of " + describePlayer(playerId)
                            + " in the campaign (scope=" + effectiveScope.name() + ")");
                }
            }
        }
        if (deployed > 0) {
            CoopLog.info(CoopBattleBridge.class, "Coop live combat: deployed " + deployed
                    + " ship(s) into this engine for " + describePlayer(playerId)
                    + " (scope=" + effectiveScope.name()
                    + ", mirror members=" + mirror.size()
                    + ", candidates=" + candidates.size()
                    + (playerId == null || playerId.isBlank() ? ", 1:1 slot" : "") + ")");
        }
        return deployed;
    }

    private static String describePlayer(String playerId) {
        return playerId == null || playerId.isBlank() ? "the partner" : "player=" + playerId;
    }

    /**
     * The mid-battle reinforcement: puts one hull of {@code playerId}'s mirror into this authority's
     * engine because that player asked for it.
     *
     * <p>This is the deliberate exception to the one-ship join, and it is the only path that may
     * undo the {@code FLAGSHIP_ONLY} latch for a hull: {@link CoopMirrorDeployGuard#releaseSkipped}
     * takes back "left at home", {@link #reinforcedMemberIds} keeps the per-second retry from
     * putting it back, and the hull is then spawned exactly as a deploy-pass hull is — so the
     * ordinary discovery gives it its netId and streams it as a normal puppet. Identity is the
     * fleet member: {@link CoopAuthoritySpawnGate} refuses a second ship of it, and the reply names
     * whichever member the request resolved to (a rebuilt roster may have handed the same hull a
     * new id; see {@link CoopReinforcement#resolve}).
     *
     * <p>Refusals are values, not exceptions: nothing in the mirror, already live, already added,
     * destroyed, mothballed, civilian under the current mode, past the ten-hull cap. The caller
     * logs one line and sends the verdict back.
     */
    public static CoopReinforcement.Result reinforcePartnerMirrorMember(
            CombatEngineAPI engine, String battleId, String playerId, String memberId, String hullId) {
        if (engine == null) {
            return CoopReinforcement.Result.refused(CoopReinforcement.Reason.NO_BATTLE,
                    memberId, hullId);
        }
        String ownerKey = cleanPlayerId(playerId);
        java.util.Set<String> mirror = partnerMirrorMemberIds(playerId);
        if (mirror.isEmpty()) {
            return CoopReinforcement.Result.refused(CoopReinforcement.Reason.NOT_IN_MIRROR,
                    memberId, hullId);
        }
        Map<String, FleetMemberAPI> candidates = new LinkedHashMap<>();
        collectReserveMembers(engine, mirror, candidates);
        collectCampaignMirrorMembers(playerId, mirror, candidates);
        if (candidates.isEmpty()) {
            return CoopReinforcement.Result.refused(CoopReinforcement.Reason.NOT_IN_MIRROR,
                    memberId, hullId);
        }
        java.util.Set<String> present = engineDeployedMemberIds(engine);
        CoopAllyDeployFilter.Mode mode = CoopAllyDeployFilter.configuredMode();
        List<CoopReinforcement.Candidate> roster = new ArrayList<>(candidates.size());
        for (FleetMemberAPI member : candidates.values()) {
            String id = memberIdOf(member);
            if (id.isEmpty()) {
                continue;
            }
            boolean live = present.contains(id)
                    || CoopAuthoritySpawnGate.instance().isLive(battleId, id);
            roster.add(new CoopReinforcement.Candidate(id, CoopAllyDeployFilter.hullIdOf(member),
                    CoopAllyDeployFilter.isFlagship(member),
                    CoopAllyDeployFilter.isMothballed(member),
                    CoopAllyDeployFilter.isCivilian(member), live, isHullDead(member)));
        }
        CoopReinforcement.Result decision = reinforcementLatch.admit(
                battleId, ownerKey, memberId, hullId, roster, mode);
        if (!decision.granted()) {
            return decision;
        }
        FleetMemberAPI member = candidates.get(decision.memberId());
        if (member == null) {
            reinforcementLatch.forget(battleId, ownerKey, decision.memberId());
            return CoopReinforcement.Result.refused(CoopReinforcement.Reason.NOT_IN_MIRROR,
                    decision.memberId(), decision.hullId());
        }
        deployed: {
            try {
                com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(0);
                if (fm == null) {
                    break deployed;
                }
                // The latch is released only for the hull the engine is about to take: a request
                // that cannot be spawned leaves the ship where it was.
                deployGuard.releaseSkipped(ownerKey, decision.memberId(), decision.hullId());
                float mapHeight = 14_000f;
                try {
                    mapHeight = engine.getMapHeight();
                } catch (RuntimeException | LinkageError ignored) {
                    // default geometry
                }
                int slot = reinforcementLatch.grantedCount(battleId, ownerKey);
                float spawnX = -640f + 320f * Math.max(0, slot - 1);
                float spawnY = -(mapHeight * 0.42f);
                CoopAuthoritySpawnGate.instance().expect(battleId, decision.memberId(),
                        CoopAuthoritySpawnGate.Source.REINFORCE);
                ShipAPI spawned = fm.spawnFleetMember(member,
                        new org.lwjgl.util.vector.Vector2f(spawnX, spawnY), 90f, 0f);
                if (spawned == null) {
                    break deployed;
                }
                try {
                    spawned.setAlly(true);
                } catch (RuntimeException | LinkageError ignored) {
                    // ally-ness is cosmetic here; the ship is in the sim either way
                }
                deployGuard.noteSpawned(ownerKey, new CoopMirrorDeployGuard.Decision(
                        decision.memberId(), decision.hullId(), CoopMirrorDeployGuard.Refusal.NONE));
                reinforcedMemberIds = unionWith(reinforcedMemberIds, decision.memberId());
                CoopLog.info(CoopBattleBridge.class, "Coop reinforcement: spawned member="
                        + decision.memberId() + " hull=" + describeHull(decision.hullId())
                        + " for " + describePlayer(playerId) + " battle=" + describeBattle(battleId));
                return decision;
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopBattleBridge.class,
                        "Coop reinforcement: could not spawn member=" + decision.memberId()
                                + " hull=" + describeHull(decision.hullId())
                                + " for " + describePlayer(playerId), ex);
            }
        }
        // The engine refused (null ship or a throw): the grant is forgotten so the next press retries.
        reinforcementLatch.forget(battleId, ownerKey, decision.memberId());
        return CoopReinforcement.Result.refused(CoopReinforcement.Reason.SPAWN_FAILED,
                decision.memberId(), decision.hullId());
    }

    private static java.util.Set<String> unionWith(java.util.Set<String> set, String value) {
        java.util.Set<String> next = new LinkedHashSet<>(set);
        if (value != null && !value.isBlank()) {
            next.add(value.trim());
        }
        return java.util.Collections.unmodifiableSet(next);
    }

    private static String describeHull(String hullId) {
        return hullId == null || hullId.isBlank() ? "<unknown>" : hullId;
    }

    private static String describeBattle(String battleId) {
        return battleId == null || battleId.isBlank() ? "-" : battleId;
    }

    /** A mirror member whose campaign status says it is destroyed is not a hull to send. */
    private static boolean isHullDead(FleetMemberAPI member) {
        try {
            return member != null && member.getStatus() != null
                    && member.getStatus().getHullFraction() <= 0f;
        } catch (RuntimeException | LinkageError ex) {
            // A status we cannot read is not a death sentence; the spawn gate still refuses a copy.
            return false;
        }
    }

    /**
     * One INFO line per hull this battle refuses to deploy twice, and only once per hull: the
     * deploy loop runs every second while anything looks missing, so an unlatched report would be a
     * log storm. The shape is fixed for grep:
     * {@code duplicate deploy refused member=… hull=… owner=… reason=…}.
     */
    private static void logDeployRefusalOnce(String playerId, CoopMirrorDeployGuard.Decision decision) {
        if (decision == null) {
            return;
        }
        String key = cleanPlayerId(playerId) + "|" + decision.memberId() + "|"
                + decision.refusal().logName();
        java.util.Set<String> next = new LinkedHashSet<>(reportedDeployRefusals);
        if (!next.add(key)) {
            return;
        }
        reportedDeployRefusals = java.util.Collections.unmodifiableSet(next);
        String ownerKey = cleanPlayerId(playerId);
        CoopLog.info(CoopBattleBridge.class, "Coop live combat: duplicate deploy refused member="
                + decision.memberId()
                + " hull=" + (decision.hullId().isEmpty() ? "<unknown>" : decision.hullId())
                + " owner=" + (ownerKey.isEmpty() ? "<1:1>" : ownerKey)
                + " reason=" + decision.refusal().logName()
                + " held=" + deployGuard.heldCount(ownerKey, decision.hullId()));
    }

    private static void collectReserveMembers(CombatEngineAPI engine, java.util.Set<String> wanted,
                                              Map<String, FleetMemberAPI> out) {
        try {
            com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(0);
            if (fm == null) {
                return;
            }
            List<FleetMemberAPI> reserves = fm.getReservesCopy();
            if (reserves == null) {
                return;
            }
            for (FleetMemberAPI member : reserves) {
                String id = memberIdOf(member);
                if (!id.isEmpty() && wanted.contains(id) && !out.containsKey(id)) {
                    out.put(id, member);
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A reserve list that cannot be read is not an error: the campaign scan may still answer.
        }
    }

    private static void collectCampaignMirrorMembers(String playerId, java.util.Set<String> wanted,
                                                     Map<String, FleetMemberAPI> out) {
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            LocationAPI location = player == null ? null : player.getContainingLocation();
            if (location == null || location.getFleets() == null) {
                return;
            }
            for (CampaignFleetAPI fleet : location.getFleets()) {
                if (fleet == null || fleet == player || fleet.getMemoryWithoutUpdate() == null) {
                    continue;
                }
                if (!fleet.getMemoryWithoutUpdate().getBoolean(CoopMirrorTags.PLAYER_MIRROR_TAG)) {
                    continue;
                }
                String ownerId = fleet.getMemoryWithoutUpdate().getString(
                        CoopMirrorTags.PLAYER_MIRROR_OWNER_ID);
                if (ownerId != null && !ownerId.isBlank()
                        && playerId != null && !playerId.isBlank()
                        && !ownerId.trim().equals(playerId.trim())) {
                    continue;
                }
                if (fleet.getFleetData() == null) {
                    continue;
                }
                List<FleetMemberAPI> members = fleet.getFleetData().getMembersListCopy();
                if (members == null) {
                    continue;
                }
                for (FleetMemberAPI member : members) {
                    String id = memberIdOf(member);
                    if (!id.isEmpty() && wanted.contains(id) && !out.containsKey(id)) {
                        out.put(id, member);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // No sector yet (title screen, teardown): the reserves were the only source.
        }
    }


    // ---- P9: the combat cell snapshot ------------------------------------------------------------

    /**
     * P9: records one {@code COMBAT_INIT} this battle just sent to {@code guestPlayerId}. Called by
     * {@code CoopLiveCombatAuthority} (an additive notification; the wire frame is unchanged) and
     * written immediately, because a client's first init is the moment a reconnect into this battle
     * becomes answerable from the cache.
     *
     * <p>The room and the host member are the bridge's own facts - {@code session.sessionId()} and
     * the local player id - so the authority only has to name the battle, the recipient and whether
     * that recipient got a cockpit or a camera.
     */
    public void noteCombatInitSent(String battleId, String guestPlayerId, boolean seat,
                                   long nowMillis) {
        String battle = cleanId(battleId);
        if (battle.isEmpty()) {
            return;
        }
        String guest = cleanId(guestPlayerId);
        CoopCombatCellState state = new CoopCombatCellState(battle, session.sessionId(),
                session.localPlayerId(), guest, seat);
        storeCombatCell(state, guest, nowMillis);
    }

    /**
     * P9: refreshes the cached identity of the battle from one authority frame. First frame writes
     * it; while the identity is unchanged the body is rewritten at most once per
     * {@link #COMBAT_CELL_INTERVAL_MILLIS} (which keeps the entry's age fresh for the TTL check),
     * and a changed identity - a new participant, a new room - is written on the edge.
     *
     * <p>Package-private: the only production caller is the authority branch of
     * {@link #onCombatFrame}; the tests drive it directly.
     */
    void maybeCacheCombatCell(String battleId, String partnerPlayerId, long nowMillis) {
        String battle = cleanId(battleId);
        if (battle.isEmpty() || !isSessionActive()) {
            return;
        }
        String guest = cleanId(partnerPlayerId);
        if (guest.isEmpty()) {
            guest = cleanId(session.remotePlayerId());
        }
        CoopCombatCellState state = new CoopCombatCellState(battle, session.sessionId(),
                session.localPlayerId(), guest, true);
        String digest = digestOf(state);
        boolean changed = !digest.equals(lastCombatCellDigest);
        if (!changed && nowMillis < nextCombatCellStoreAtMillis) {
            return;
        }
        nextCombatCellStoreAtMillis = nowMillis + COMBAT_CELL_INTERVAL_MILLIS;
        storeCombatCell(state, guest, nowMillis);
    }

    /**
     * P9: the cached combat cell of {@code battleId} for one late init target, or null when it is
     * absent, expired, of another battle or from another room. A player-specific entry is preferred;
     * the battle-wide one (stored with a blank part) is the fallback.
     */
    public CoopCombatCellState cachedCombatCell(String battleId, String playerId, long nowMillis) {
        CoopCellSnapshotCache.Entry entry = combatCellEntry(battleId, playerId, nowMillis);
        if (entry == null) {
            return null;
        }
        CoopCombatCellState state = CoopCombatCellState.decode(entry.bytes());
        if (state == null || !state.battleId().equals(cleanId(battleId))) {
            return null;
        }
        String player = cleanId(playerId);
        return !player.isEmpty() && !state.guestMemberId().isEmpty()
                && !state.guestMemberId().equals(player) ? null : state;
    }

    /**
     * P9: answers a late init for {@code playerId} from the battle's cached cell state - the client
     * is sent a {@code COMBAT_INIT} naming the cached battle, room and seat, so its arena is opened
     * now instead of waiting for the live authority to rebuild one. Called by
     * {@code CoopLiveCombatAuthority} exactly where it would otherwise hold or refuse the init.
     *
     * <p>The frame is deliberately minimal (default geometry, no objectives, seat netId 0): the
     * cache knows the battle identity, not the live arena, and a pilot's seat is upgraded by the
     * authority's own later init the moment its hull exists. It is <b>once per battle and player</b>;
     * a repeated request is answered false so the per-frame retry cannot spam the wire.
     *
     * @return true when a cache-served {@code COMBAT_INIT} was queued for that player
     */
    public boolean answerLateInitFromCache(String battleId, String playerId, long nowMillis) {
        String battle = cleanId(battleId);
        String player = cleanId(playerId);
        if (battle.isEmpty() || player.isEmpty() || !service.isConnected()) {
            return false;
        }
        CoopCellSnapshotCache.Entry entry = combatCellEntry(battle, player, nowMillis);
        if (entry == null) {
            CoopLog.debug(CoopBattleBridge.class, "Coop combat cell: no fresh state for a late init"
                    + " battle=" + battle + " player=" + player + " (cold path)");
            return false;
        }
        CoopCombatCellState state = CoopCombatCellState.decode(entry.bytes());
        if (state == null || !state.battleId().equals(battle)) {
            return false;
        }
        if (!state.guestMemberId().isEmpty() && !state.guestMemberId().equals(player)) {
            return false;
        }
        // A cell remembered from another room is a battle this session does not have: the envelope
        // would carry a session id the peer no longer accepts, so it is the cold path, not an init.
        String room = cleanId(session.sessionId());
        if (room.isEmpty() || !state.matchesRoom(room)) {
            CoopLog.debug(CoopBattleBridge.class, "Coop combat cell: cached battle=" + battle
                    + " belongs to room=" + (state.room().isEmpty() ? "-" : state.room())
                    + ", not " + (room.isEmpty() ? "-" : room) + " (cold path)");
            return false;
        }
        String key = battle + "|" + player;
        if (combatCellServed.contains(key)) {
            return false;
        }
        CoopCombatNetCodec.CombatInit init = new CoopCombatNetCodec.CombatInit(
                battle, COMBAT_CELL_MAP_SIZE, COMBAT_CELL_MAP_SIZE, session.localName(), player,
                0, List.of(), !state.seat(), null, null);
        String body = CoopCombatNetCodec.encodeInit(init);
        service.sendTo(player, CoopMessages.combatInit(room, service.nextSeq(), nowMillis, body));
        service.flushOutbound();
        rememberCombatCellServed(key);
        CoopLog.info(CoopBattleBridge.class, "Coop combat cell: served late init from cache battle="
                + battle + " room=" + room + " player=" + player + " seat=" + state.seat()
                + " ageMs=" + Math.max(0L, nowMillis - entry.atMillis()));
        return true;
    }

    /** Stores one battle identity under {@code Kind.COMBAT_STATE}, keyed by battle id and part. */
    private void storeCombatCell(CoopCombatCellState state, String part, long nowMillis) {
        if (state == null || !state.complete()) {
            return;
        }
        String battle = state.battleId();
        String partKey = cleanId(part);
        combatCells.putBytes(CoopCellPolicy.Kind.COMBAT_STATE, battle, partKey, state.encode(), 1,
                nowMillis);
        lastCombatCellDigest = digestOf(state);
    }

    /** The newest usable entry for one player, falling back to the battle-wide part. */
    private CoopCellSnapshotCache.Entry combatCellEntry(String battleId, String playerId,
                                                        long nowMillis) {
        String battle = cleanId(battleId);
        if (battle.isEmpty()) {
            return null;
        }
        String player = cleanId(playerId);
        if (!player.isEmpty()) {
            CoopCellSnapshotCache.Entry named = combatCells.get(
                    CoopCellPolicy.Kind.COMBAT_STATE, battle, player, nowMillis);
            if (named != null) {
                return named;
            }
        }
        return combatCells.get(CoopCellPolicy.Kind.COMBAT_STATE, battle, "", nowMillis);
    }

    private void rememberCombatCellServed(String key) {
        combatCellServed.add(key);
        while (combatCellServed.size() > MAX_COMBAT_CELL_SERVED_KEYS) {
            java.util.Iterator<String> oldest = combatCellServed.iterator();
            if (!oldest.hasNext()) {
                return;
            }
            oldest.next();
            oldest.remove();
        }
    }

    private static String digestOf(CoopCombatCellState state) {
        return state.battleId() + "|" + state.room() + "|" + state.hostMemberId() + "|"
                + state.guestMemberId() + "|" + state.seat();
    }

    private static String cleanId(String value) {
        return value == null ? "" : value.trim();
    }

    // ---- pure decision helpers (unit-tested) -----------------------------------------------------

    /** The shared-pause combat intent: either side fighting holds both clocks. */
    public static boolean combatPauseIntent(boolean localBattleActive, boolean remoteBattleActive) {
        return localBattleActive || remoteBattleActive;
    }

    /** The loud log line for a battle result that can never be sent because the session died. */
    public static String discardedResultMessage(String battleId, String enemySummary) {
        return "Coop DISCARDED battle result: connection lost while battle " + battleId
                + " (" + (enemySummary == null || enemySummary.isEmpty() ? "unknown enemy" : enemySummary)
                + ") was still running. BATTLE_END was never sent; the battle finishes locally and the"
                + " host's authoritative state reconciles it on the next session (Phase 15).";
    }

    /** A local battle that never reached a combat frame within the timeout was rejected by the engine. */
    public static boolean isStartTimedOut(boolean sawCombatFrame, long ageMillis) {
        return !sawCombatFrame && ageMillis > BATTLE_START_TIMEOUT_MILLIS;
    }

    /**
     * The engaging client's battle ends on the first campaign frame after combat — but only once a
     * real combat frame has been seen, because {@code startBattle} queues the state transition and the
     * campaign pump can run one more frame first (observed in the Phase 14 spike).
     */
    public static boolean isLocalBattleOver(boolean localBattleActive, boolean sawCombatFrame,
                                            boolean inCampaignState) {
        return localBattleActive && sawCombatFrame && inCampaignState;
    }

    /** What {@code drivePendingResult} does with the parked result this frame (Phase 15). */
    enum PendingResultAction { HOLD_AND_RENEW, WAIT, BUILD, BUILD_TIMED_OUT }

    /**
     * Pure wait/build decision for the parked battle result, split out for tests. An open dialog
     * always holds-and-renews — it is never a timeout condition (class doc); the timeout only expires
     * against the genuinely wedged states (battle flag stuck, game state never back to campaign).
     */
    static PendingResultAction pendingResultAction(boolean dialogOpen, boolean battleActive,
                                                   boolean inCampaign, long queuedAtMillis,
                                                   long nowMillis) {
        if (dialogOpen) {
            return PendingResultAction.HOLD_AND_RENEW;
        }
        boolean timedOut = nowMillis - queuedAtMillis > PENDING_ACTION_TIMEOUT_MILLIS;
        if (!timedOut && (battleActive || !inCampaign)) {
            return PendingResultAction.WAIT;
        }
        return timedOut ? PendingResultAction.BUILD_TIMED_OUT : PendingResultAction.BUILD;
    }

    // ---- combat-thread entry point ---------------------------------------------------------------

    /** Hook for built-in real-time co-op physical combat (Authority streaming & Puppet Client). */
    public interface LiveCombatHook {
        boolean isClientArenaActive();

        void onClientCombatFrame(CombatEngineAPI engine, float dt,
                                 List<com.fs.starfarer.api.input.InputEventAPI> events, long nowMillis);

        void onAuthorityCombatFrame(CombatEngineAPI engine, String battleId,
                                    java.util.Set<String> partnerMemberIds, long nowMillis);

        void onAuthorityBattleEnded();

        /**
         * R5: true while the local side is fighting a training duel. A training battle is a real
         * engine battle whose fleets were never in the campaign, so the bridge's campaign half must
         * stay out of it: no BATTLE_BEGIN, no status stream, no parked result, no pause intent. The
         * live-combat half still runs - that is the arena itself.
         */
        default boolean isTrainingBattle() {
            return false;
        }

        /**
         * R5: the battle id a training arena's {@code COMBAT_INIT} names. Only read when
         * {@link #isTrainingBattle()} is true, because a campaign battle has its own captured id.
         */
        default String trainingBattleId() {
            return "";
        }

        /**
         * The frame's real input events, before vanilla's core controls look at them. The live
         * client takes the pilot hull's RMB here so vanilla cannot toggle the same shield the
         * co-op intent owns. A no-op by default: an implementation that does not care about input
         * (and every test double written before this hook) keeps compiling and behaving.
         */
        default void onClientPreCoreInput(List<com.fs.starfarer.api.input.InputEventAPI> events) {
        }

        /**
         * The battle id of the arena this side started, kept after the session that launched it is
         * closed. Read only by the combat-frame diagnostic line, which otherwise has no name for a
         * battle it is refusing to announce. Empty by default.
         */
        default String lastArenaBattleId() {
            return "";
        }
    }

    private LiveCombatHook liveCombatHook;
    /** R11.3: the sandbox panel's own input, independent of who is piloting. */
    private SandboxInputHook sandboxInputHook;

    /** Claims sandbox panel keys and clicks; returns true when it consumed something. */
    @FunctionalInterface
    public interface SandboxInputHook {
        boolean handle(List<com.fs.starfarer.api.input.InputEventAPI> events);
    }

    public void setSandboxInputHook(SandboxInputHook hook) {
        this.sandboxInputHook = hook;
    }
    /** R9.3: the ally-battle poll, forwarded from the combat frame; see {@link #setAllyBattlePoller}. */
    private Runnable allyBattlePoller;

    public void setLiveCombatHook(LiveCombatHook hook) {
        this.liveCombatHook = hook;
    }

    /**
     * R9.3: the ally-battle poll, called on every combat frame.
     *
     * <p>The partner mirror's {@code getBattle()} can only change while this client is inside a
     * battle, and that is exactly the stretch during which the campaign pump does not tick: an
     * {@code EveryFrameScript} does not advance in the {@code COMBAT} state. Polling the mirror from
     * the campaign tick alone therefore reported the join only after the fight was over - the
     * ally-loss feature worked, but a battle late and a battle wide. The combat plugin is the one
     * hook that does run there, so the bridge forwards its frame to the pump's poll.
     *
     * <p>Deliberately a {@link Runnable} and not an engine call: the pump owns the mirror, the
     * message codecs and the session gate, and this class must stay a router. Never throws - a
     * poll that failed must not take the player's battle down with it.
     */
    public void setAllyBattlePoller(Runnable poller) {
        this.allyBattlePoller = poller;
    }

    private void runAllyBattlePoller() {
        Runnable poller = allyBattlePoller;
        if (poller == null) {
            return;
        }
        try {
            poller.run();
        } catch (RuntimeException | LinkageError ignored) {
            // The pump's own poll is already guarded; this is the second belt for the frame.
        }
    }

    /**
     * One combat frame on the engaging client (or live co-op puppet client). Begins the coop battle
     * on the first frame and then captures/sends {@code BATTLE_STATUS} and live combat streams.
     */
    public void onCombatFrame(CombatEngineAPI engine, long nowMillis) {
        onCombatFrame(engine, 1f / 60f, List.of(), nowMillis);
    }

    /**
     * The frame's input events, before vanilla's core controls see them. Forwarded only: the live
     * client decides which press belongs to the co-op cockpit, and this class must stay a router.
     */
    public void preCoreInput(List<com.fs.starfarer.api.input.InputEventAPI> events) {
        if (events == null || events.isEmpty() || !isSessionActive()) {
            return;
        }
        // R11.3 (live test: the invited guest could not do anything in the sandbox): the panel's keys
        // and clicks used to be reachable only through the live-combat hook, which exists while a
        // player is piloting. A guest who is not seated never got one, so the sandbox UI was drawn and
        // dead. This hook is installed for the whole session and answers for itself.
        SandboxInputHook sandboxInput = sandboxInputHook;
        if (sandboxInput != null) {
            try {
                if (sandboxInput.handle(events)) {
                    return;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A panel that cannot claim a key must not take the battle down with it.
            }
        }
        // R5: while the PvP verdict is up, Enter/a click belongs to the result screen - it must not
        // also fire a weapon under it.
        coop.combat.live.CoopPvpCombatOverlay overlay = pvpOverlay();
        if (overlay != null && overlay.isVisible()
                && overlay.noteInput(events, System.currentTimeMillis())) {
            return;
        }
        LiveCombatHook hook = liveCombatHook;
        if (hook == null) {
            return;
        }
        try {
            hook.onClientPreCoreInput(events);
        } catch (RuntimeException | LinkageError ignored) {
            // A plugin that cannot claim a key must not take the battle down with it.
        }
    }

    public void onCombatFrame(CombatEngineAPI engine, float dt,
                              List<com.fs.starfarer.api.input.InputEventAPI> events, long nowMillis) {
        if (engine == null || !isSessionActive()) {
            return;
        }
        try {
            // Native real-time co-op client puppet arena: never classify as a local campaign battle.
            // It keeps ticking even when the link is down: otherwise the arena froze silently with no
            // watchdog, no notice and no way out but the menu. The client itself decides when the
            // stall is long enough to leave.
            LiveCombatHook hook = liveCombatHook;
            if (hook != null && hook.isClientArenaActive()) {
                if (service.isConnected()) {
                    service.beginFrame();
                    Consumer<CombatEngineAPI> drainer = combatInboundDrainer;
                    if (drainer != null) {
                        drainer.accept(engine);
                    }
                }
                hook.onClientCombatFrame(engine, dt, events, nowMillis);
                if (service.isConnected()) {
                    service.flushOutbound();
                }
                return;
            }
            if (!service.isConnected()) {
                return;
            }
            // R5: a training duel is a real engine battle over throwaway fleets. Its campaign half
            // must never run - no BATTLE_BEGIN, no status, no parked result, no shared pause - while
            // the live-combat authority (the arena itself) must keep running, because that is what
            // streams the duel and decides when it is over.
            if (hook != null && hook.isTrainingBattle()) {
                service.beginFrame();
                Consumer<CombatEngineAPI> trainingDrainer = combatInboundDrainer;
                if (trainingDrainer != null) {
                    trainingDrainer.accept(engine);
                }
                hook.onAuthorityCombatFrame(engine, hook.trainingBattleId(),
                        collectAlliedShipIds(engine), nowMillis);
                service.flushOutbound();
                return;
            }
            // The engine side of the arena, independent of the session that launched it: both
            // throwaway fleets carry CoopArenaMarker's tag, and the engine's battle context still
            // names them after the session is gone (an inbound BATTLE_END arriving mid-combat, a
            // dead link, the arena watchdog). Whatever closed the session, an arena frame is not a
            // campaign battle of this client's and must not be announced as one. The same read also
            // answers the old isCampaignBattle() question - refit simulator, mission sim, title
            // screen - so it is asked once per frame, here.
            EngineFrame frame = EngineFrame.read(engine);
            CoopArenaGuard.Decision decision = CoopArenaGuard.shouldAnnounceLocalBattle(
                    frame.arenaTagged(), frame.arenaNamed(), localBattleActive, frame.campaignBattle());
            boolean fromHandoff = !engageDialogFleetId.isEmpty();
            List<String> opponents = null;
            if (!localBattleActive) {
                logCombatFrameDecision(frame, decision);
                if (!decision.announces()) {
                    return;
                }
                // The kind cannot be read off the engine — a handoff battle and a right-click battle
                // enter combat through the identical dialog seam — so it is carried in from the
                // encounter this client was pushed into, if any.
                String enemy = describeEnemy(engine);
                // Phase 15: the opposing host-owned fleets have to be identified now, while the
                // battle still exists. After it, a destroyed fleet is simply gone and there is
                // nothing left to name.
                if (opponents == null) {
                    opponents = opponentCoopFleetIds(engine,
                            service.role() == CoopConnectionRole.HOST);
                }
                if (opponents.isEmpty() && fromHandoff) {
                    opponents = List.of(engageDialogFleetId);
                }
                beginLocalBattle(engine,
                        fromHandoff ? CoopMessages.BattleKind.ENGAGE_GUEST : CoopMessages.BattleKind.PLAYER,
                        enemy.isEmpty() ? engageDialogFleetName : enemy,
                        opponents,
                        frame.arenaTaggedOrNamed(), frame.otherFleetId(), frame.inCampaign());
                engageDialogBecameBattle |= fromHandoff;
            }
            // R9.3: the ally poll goes here, right behind the battle's own begin edge and before
            // anything that can fail on this frame. The partner's mirror joining this same battle is
            // an event of the battle that just started, and the campaign pump that used to report it
            // is stopped for as long as that battle lasts. Ahead of the status/stream work, so a
            // later engine read that throws does not swallow the one message the owner acts on.
            runAllyBattlePoller();
            sawCombatFrame = true;
            // P9: keep this battle's cell snapshot fresh for a reconnect. First frame writes it,
            // then at most once per interval, and immediately whenever the identity changes.
            maybeCacheCombatCell(localBattleId, session.remotePlayerId(), nowMillis);
            // Phase 22: reset the transport's per-frame inbound budget (latent long-battle bug)
            // and drain the live-combat stream, a mid-battle join reply, PING and PONG.
            service.beginFrame();
            Consumer<CombatEngineAPI> drainer = combatInboundDrainer;
            if (drainer != null) {
                drainer.accept(engine);
            }
            if (hook != null) {
                hook.onAuthorityCombatFrame(engine, localBattleId, collectAlliedShipIds(engine), nowMillis);
                service.flushOutbound();
            }
            if (nowMillis < nextStatusAtMillis) {
                return;
            }
            nextStatusAtMillis = nowMillis + STATUS_INTERVAL_MILLIS;
            sendStatus(engine);
            maybeWarnStatusStall(engine, nowMillis);
            // Keep the guest's mirror freeze alive for the whole fight. Its timeout is wall-clock and
            // the campaign pump is not running to refresh it, so a battle longer than the timeout
            // would come back to an already-thawed mirror and the inbound set backlog would resurrect
            // the fleet before the result could be built. Re-marking is an idempotent map write.
            // Only the ids need re-marking here — the begin edge itself already fired from
            // beginLocalBattle, empty list included.
            if (!localBattleNpcFleetIds.isEmpty()) {
                notifyBattleBegun(localBattleNpcFleetIds);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop battle status capture failed", ex);
        }
    }

    /** Real campaign engagement only: never the refit simulator, mission sim, or title screen. */
    private static boolean isCampaignBattle(CombatEngineAPI engine) {
        try {
            return engine.isInCampaign() && !engine.isInCampaignSim() && !engine.isSimulation();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * What one combat frame says about itself: the engine's state flags kept apart (the diagnostic
     * line names each), the opposing fleet it names, and whether the engine itself calls this battle
     * an arena. Read once per frame - every read is an engine call and every one of them can throw.
     */
    private record EngineFrame(boolean inCampaign, boolean inCampaignSim, boolean simulation,
                               String otherFleetId, String otherFleetName,
                               boolean arenaTagged, boolean arenaNamed) {

        boolean campaignBattle() {
            return inCampaign && !inCampaignSim && !simulation;
        }

        boolean arenaTaggedOrNamed() {
            return arenaTagged || arenaNamed;
        }

        static EngineFrame read(CombatEngineAPI engine) {
            boolean inCampaign = false;
            boolean inCampaignSim = false;
            boolean simulation = false;
            try {
                inCampaign = engine.isInCampaign();
                inCampaignSim = engine.isInCampaignSim();
                simulation = engine.isSimulation();
            } catch (RuntimeException | LinkageError ex) {
                // Unreadable engine state counts as "not a campaign battle", exactly as
                // isCampaignBattle answers it: no announcement is safer than a phantom one.
            }
            String otherFleetId = "";
            String otherFleetName = "";
            try {
                BattleCreationContext context = engine.getContext();
                CampaignFleetAPI other = context == null ? null : context.getOtherFleet();
                if (other != null) {
                    otherFleetId = safeId(other);
                    otherFleetName = safeName(other);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Diagnostic only; the arena check below reads the context on its own.
            }
            return new EngineFrame(inCampaign, inCampaignSim, simulation, otherFleetId, otherFleetName,
                    CoopArenaMarker.isArenaBattle(engine), CoopArenaMarker.isArenaBattleByName(engine));
        }
    }

    /**
     * The one line a post-mortem greps: which frame, what the engine said, and whether it became a
     * battle. Printed on the decision edge, then once every five seconds while the frame keeps being
     * refused (a closed arena leaves a handful of frames; a simulator can leave hundreds).
     */
    private void logCombatFrameDecision(EngineFrame frame, CoopArenaGuard.Decision decision) {
        if (decision == lastFrameDecision && !decision.announces()
                && ++ignoredFrameLogSkips % 300 != 0) {
            return;
        }
        ignoredFrameLogSkips = 0L;
        lastFrameDecision = decision;
        LiveCombatHook hook = liveCombatHook;
        String battle = !localBattleId.isEmpty() ? localBattleId
                : hook == null ? "" : hook.lastArenaBattleId();
        CoopLog.info(CoopBattleBridge.class, "Coop combat frame: localBattleActive=" + localBattleActive
                + " arenaGuard=" + (decision != CoopArenaGuard.Decision.ANNOUNCE)
                + " arenaTag=" + frame.arenaTagged()
                + " inCampaign=" + frame.inCampaign()
                + " inCampaignSim=" + frame.inCampaignSim()
                + " isSim=" + frame.simulation()
                + " ctxOther=" + (frame.otherFleetName().isEmpty() ? "-" : frame.otherFleetName())
                + " battle=" + (battle == null || battle.isEmpty() ? "-" : battle)
                + " -> " + decision.outcome());
    }

    // ---- campaign-thread entry point -------------------------------------------------------------

    /** Called once per pump frame (including while paused). Never throws. */
    public void tickCampaign(SectorAPI sector, boolean sessionActive, long nowMillis) {
        try {
            if (!sessionActive) {
                // Not a pure edge: a battle can be opened from the combat frame without this method
                // ever having seen an active session, and that battle still has to be released.
                if (sessionWasActive || localBattleActive || remoteBattleActive
                        || pendingEngage != null || pendingDialog != null || pendingResult != null
                        || !engageDialogFleetId.isEmpty() || !customsDialogFleetId.isEmpty()) {
                    onSessionEnded(sector);
                    sessionWasActive = false;
                }
                flushBanners(sector);
                return;
            }
            sessionWasActive = true;
            autosave.tick(sector);
            // Before the combat-intent write below, so a battle that timed out this frame releases
            // the shared pause on the same frame rather than one later.
            maybeExpireRemoteBattle(nowMillis);
            maybeEndLocalBattle(nowMillis);
            drivePendingResult(sector, nowMillis);
            driveEngageDialog(sector);
            driveCustomsDialog(sector);
            drivePendingEngage(sector, nowMillis);
            drivePendingDialog(sector, nowMillis);
            flushBanners(sector);
            if (service.role() == CoopConnectionRole.HOST) {
                pauseCoordinator.setEitherInCombat(combatPauseIntent(localBattleActive, remoteBattleActive));
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop battle bridge tick failed", ex);
        }
    }

    /** {@link #REMOTE_BATTLE_SILENCE_TIMEOUT_MILLIS}, widened while the socket is still alive. */
    private long remoteBattleSilenceLimitMillis() {
        try {
            if (service.isConnected()) {
                return REMOTE_BATTLE_SILENCE_TIMEOUT_CONNECTED_MILLIS;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A transport that cannot answer is treated as down: the short limit applies.
        }
        return REMOTE_BATTLE_SILENCE_TIMEOUT_MILLIS;
    }

    /**
     * Red-team B3: drops a remote battle nobody has said anything about for
     * {@link #REMOTE_BATTLE_SILENCE_TIMEOUT_MILLIS}. Clearing the flag clears both things it feeds —
     * the link-death exemption and (via the caller, one statement later) the shared combat pause
     * intent — so the link is free to be declared dead and the world free to run.
     */
    /**
     * One warning per battle when the fighting side has been in combat for five seconds without a
     * single BATTLE_STATUS leaving it. The joiner's map is empty without that stream and the
     * silence timeout will eventually release the shared pause under a fight that is still running,
     * so this line is the difference between "the partner saw nothing" and a log that says why.
     */
    private void maybeWarnStatusStall(CombatEngineAPI engine, long nowMillis) {
        if (statusStallWarned || statusSendLogged || !localBattleActive) {
            return;
        }
        if (nowMillis - localBattleBeganAtMillis < 5_000L) {
            return;
        }
        statusStallWarned = true;
        int ships = 0;
        boolean campaign = false;
        try {
            ships = engine == null || engine.getShips() == null ? 0 : engine.getShips().size();
            campaign = isCampaignBattle(engine);
        } catch (RuntimeException | LinkageError ignored) {
            // The numbers are diagnostic only.
        }
        CoopLog.warn(CoopBattleBridge.class, "Coop battle " + localBattleId + " has sent no"
                + " BATTLE_STATUS in " + (nowMillis - localBattleBeganAtMillis) + " ms"
                + " (campaignBattle=" + campaign + " ships=" + ships
                + " lastStatusSent=" + lastStatusSentAtMillis
                + "); the partner's status stream is silent");
    }

    private void maybeExpireRemoteBattle(long nowMillis) {
        if (!remoteBattleActive) {
            return;
        }
        long silence = nowMillis - remoteBattleSignalAtMillis;
        long limit = remoteBattleSilenceLimitMillis();
        if (silence < limit) {
            return;
        }
        String battleId = remoteBattleId;
        remoteBattleActive = false;
        lastCombatEndedAtMillis = nowMillis;
        remoteBattleSignalAtMillis = 0L;
        remoteStatus = null;
        remoteStatusDigest = "";
        remoteBattleId = "";
        remoteBattleLocationName = "";
        List<String> concluded = List.copyOf(remoteBattleNpcFleetIds);
        remoteBattleNpcFleetIds.clear();
        notifyBattleConcluded(concluded, false);
        CoopLog.warn(CoopBattleBridge.class, "Coop no BATTLE_STATUS for " + silence
                + " ms (limit " + limit + " ms, link " + (service.isConnected() ? "up" : "down") + ")"
                + " ms on battleId=" + battleId + "; treating the partner's battle as over."
                + " The link-death exemption and the shared combat pause are released;"
                + " the host's authoritative state reconciles the fight itself.");
    }

    /** True while this client is piloting a coop battle (used by the threat watcher's gate). */
    /**
     * True while this client is inside (or about to enter) its live-combat puppet arena. Read by
     * {@link CoopBattleStatusCombatPlugin#init} to suppress vanilla's deployment dialog: the arena's
     * synthetic fleets exist only to give the engine something to start with, so the screen it would
     * otherwise show lists one marker frigate and zero command points.
     */
    public boolean clientArenaActive() {
        LiveCombatHook hook = liveCombatHook;
        return hook != null && hook.isClientArenaActive();
    }

    public boolean isAnyCoopBattleActive() {
        return localBattleActive || remoteBattleActive;
    }

    /**
     * True while <em>this</em> client is fighting a real campaign battle. R8.9 reads it to keep a
     * post-reconnect reentry from opening a puppet arena over a fight the player is actually in:
     * {@link #isAnyCoopBattleActive()} cannot answer that, because the peer's battle counts the same
     * there.
     */
    public boolean isLocalBattleActive() {
        return localBattleActive;
    }

    /**
     * Wall clock the most recent battle on either side ended at, or 0 when none has since this
     * process started. Read by the link measurement (S5-A): a PING sent at or before this stamp was
     * answered by a pump that had been stopped, so its round trip describes the battle rather than the
     * network and cannot become an RTT sample.
     */
    public long lastCombatEndedAtMillis() {
        return lastCombatEndedAtMillis;
    }

    /**
     * True while the <em>remote</em> player is in a battle, as last reported by
     * {@code BATTLE_BEGIN}/{@code BATTLE_END}. This is the truth source for "the peer's campaign pump
     * is legitimately stopped", which is exemption (a) of the Phase 20.2 link-death rule — the shared
     * combat pause intent is host-only and so cannot answer the same question on the guest.
     *
     * <p>Deliberately sticky across a dead link: the last thing a peer says before it goes quiet for a
     * battle is {@code BATTLE_BEGIN}, and that is exactly the state that must survive the silence it
     * explains.
     */
    public boolean isRemoteBattleActive() {
        return remoteBattleActive;
    }

    /**
     * R13 (0.6.6): the place name the partner's {@code BATTLE_BEGIN} carried, or {@code ""} when no
     * remote battle is known. This is the only thing that can name a fight in a system this client is
     * not in — the local mirror scan sees nothing there, so the join banner has nothing else to say.
     */
    public String remoteBattleLocationName() {
        return remoteBattleLocationName == null ? "" : remoteBattleLocationName;
    }

    // ---- inbound -------------------------------------------------------------------------------

    /** Dispatches one Phase 14 message. The caller has already checked the session is active. */
    public void handle(CoopMessages.Message message) {
        switch (message.type()) {
            case BATTLE_BEGIN -> handleBattleBegin(message);
            case BATTLE_STATUS -> handleBattleStatus(message);
            case BATTLE_END -> handleBattleEnd(message);
            case ENGAGE_GUEST -> handleEngageGuest(message);
            case DIALOG_BEGIN -> handleDialogBegin(message);
            default -> {
                // not ours
            }
        }
    }

    private void handleBattleBegin(CoopMessages.Message message) {
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String battleId = payload.requiredString("battleId");
        String enemy = payload.requiredString("enemySummary");
        String location = payload.requiredString("locationName");
        remoteBattleActive = true;
        remoteBattleSignalAtMillis = clock.getAsLong();
        remoteBattleId = battleId;
        // R13 (0.6.6): kept so the standing join banner can name a fight this client cannot see.
        remoteBattleLocationName = location;
        statusReceiveLogged = false;
        remoteBattleNpcFleetIds.clear();
        remoteBattleNpcFleetIds.addAll(
                splitIds(payload.requiredString("npcFleetIds")));
        remoteStatus = null;
        remoteStatusDigest = "";
        queueBanner(battleBeginBanner(partnerName(), enemy, location));
        CoopLog.info(CoopBattleBridge.class, "Coop BATTLE_BEGIN received battleId=" + battleId
                + " enemy=" + enemy + " location=" + location);
    }

    private void handleBattleStatus(CoopMessages.Message message) {
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String battleId = payload.requiredString("battleId");
        long statusSeq = payload.requiredLong("statusSeq");
        if (!CoopBattleStatus.isNewer(battleId, statusSeq, remoteStatus)) {
            return;
        }
        remoteBattleSignalAtMillis = clock.getAsLong();
        if (!statusReceiveLogged) {
            statusReceiveLogged = true;
            CoopLog.info(CoopBattleBridge.class, "Coop BATTLE_STATUS stream received battleId="
                    + battleId + " seq=" + statusSeq);
        }
        remoteStatus = CoopBattleStatus.decode(battleId, statusSeq,
                payload.requiredLong("elapsedMillis"),
                payload.requiredString("ships"));
        if (!remoteBattleActive) {
            // Defensive: status without a begin (should be impossible over TCP) still counts as a
            // battle in progress, so the shared combat pause is asserted.
            remoteBattleActive = true;
            remoteBattleId = battleId;
        }
        logStatusIfChanged(remoteStatus);
    }

    /**
     * The stream is kept for the battle survivor line and the debug log, but has no tactical UI any
     * more, so it lands as a change-detected debug line. Never per snapshot: 2.5 Hz of unchanged
     * lines is noise.
     */
    private void logStatusIfChanged(CoopBattleStatus status) {
        String digest = statusDigest(status);
        if (digest.equals(remoteStatusDigest)) {
            return;
        }
        remoteStatusDigest = digest;
        CoopLog.debug(CoopBattleBridge.class, "Coop BATTLE_STATUS " + digest);
    }

    /** Package-private + pure: the one-line summary of a snapshot ("partner 3/4 alive, enemy 1/5"). */
    static String statusDigest(CoopBattleStatus status) {
        if (status == null) {
            return "";
        }
        return "battleId=" + status.battleId()
                + " partner " + aliveCount(status.ownShips()) + "/" + status.ownShips().size()
                + " enemy " + aliveCount(status.enemyShips()) + "/" + status.enemyShips().size();
    }

    private static int aliveCount(List<CoopBattleStatus.ShipRecord> ships) {
        int alive = 0;
        for (CoopBattleStatus.ShipRecord ship : ships) {
            if (ship.state() == CoopBattleStatus.ShipState.ALIVE) {
                alive++;
            }
        }
        return alive;
    }

    private void handleBattleEnd(CoopMessages.Message message) {
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String battleId = payload.requiredString("battleId");
        String outcome = payload.requiredString("outcome");
        // The survivor line rides on the last status that arrived — no new message fields.
        queueBanner(battleEndBanner(partnerName(), outcome, survivorSummary(remoteStatus)));
        remoteBattleActive = false;
        lastCombatEndedAtMillis = clock.getAsLong();
        remoteBattleSignalAtMillis = 0L;
        remoteStatus = null;
        remoteStatusDigest = "";
        remoteBattleId = "";
        remoteBattleLocationName = "";
        // Phase 15 fold-in: restart those fleets' engage cooldowns (host) / freeze their mirrors
        // (guest) at battle END, not at BATTLE_RESULT time. The result waits for the partner's
        // encounter dialog to close, and a just-beaten fleet must not re-fire ENGAGE_GUEST into that
        // gap while reconciliation is still in flight.
        List<String> concluded = List.copyOf(remoteBattleNpcFleetIds);
        remoteBattleNpcFleetIds.clear();
        notifyBattleConcluded(concluded, false);
        CoopLog.info(CoopBattleBridge.class, "Coop BATTLE_END received battleId=" + battleId
                + " outcome=" + outcome + " npcFleetIds=" + joinIds(concluded));
    }

    private void handleEngageGuest(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String coopFleetId = payload.requiredString("coopFleetId");
        String fleetName = payload.requiredString("fleetName");
        if (localBattleActive || pendingEngage != null || !engageDialogFleetId.isEmpty()) {
            CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST ignored (battle already pending/active,"
                    + " or an earlier handoff's encounter is still open) coopFleetId=" + coopFleetId);
            return;
        }
        pendingEngage = new PendingEngage(coopFleetId, fleetName, clock.getAsLong());
        autosave.request("ENGAGE_GUEST vs " + fleetName);
        CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST queued coopFleetId=" + coopFleetId
                + " fleet=" + fleetName);
    }

    private void handleDialogBegin(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String coopFleetId = payload.requiredString("coopFleetId");
        CoopMessages.DialogKind kind = CoopMessages.DialogKind.valueOf(
                payload.requiredString("kind"));
        if (pendingDialog != null) {
            return;
        }
        pendingDialog = new PendingDialog(coopFleetId, kind, clock.getAsLong());
        CoopLog.info(CoopBattleBridge.class, "Coop DIALOG_BEGIN queued coopFleetId=" + coopFleetId
                + " kind=" + kind);
    }

    // ---- engaging side ---------------------------------------------------------------------------

    private void beginLocalBattle(CombatEngineAPI engine, CoopMessages.BattleKind kind,
                                  String enemySummary, List<String> npcFleetIds,
                                  boolean fromArena, String ctxOtherFleetId,
                                  boolean engineIsInCampaign) {
        sessionWasActive = true;
        localBattleActive = true;
        localBattleEndSent = false;
        localBattleFromArena = fromArena;
        sawCombatFrame = engine != null;
        // A new fight deploys the mirrors afresh: the previous battle's "already spawned" latch must
        // not suppress a hull that is legitimately in this one too.
        resetMirrorDeployLatch();
        localBattleId = session.sessionId() + "-" + service.nextSeq();
        localEnemySummary = enemySummary == null ? "" : enemySummary;
        localBattleBeganAtMillis = clock.getAsLong();
        localStatusSeq = 0L;
        nextStatusAtMillis = 0L;
        statusSendLogged = false;
        lastStatusSentAtMillis = 0L;
        statusStallWarned = false;
        pendingOutcome = "";
        lastSeenShips.clear();
        killFeed.clear();
        localBattleNpcFleetIds.clear();
        if (npcFleetIds != null) {
            localBattleNpcFleetIds.addAll(npcFleetIds);
        }
        CoopMessages.Message message = CoopMessages.battleBegin(
                session.sessionId(), service.nextSeq(), clock.getAsLong(),
                localBattleId, session.localPlayerId(), currentLocationName(),
                localEnemySummary, joinIds(localBattleNpcFleetIds), kind);
        service.send(message);
        service.flushOutbound();
        if (service.role() == CoopConnectionRole.HOST) {
            // Assert the combat pause immediately: the host pump is about to stop advancing, so the
            // frame that would otherwise compute it may never run.
            pauseCoordinator.setEitherInCombat(true);
        }
        CoopLog.info(CoopBattleBridge.class, "Coop BATTLE_BEGIN sent battleId=" + localBattleId
                + " kind=" + kind + " enemy=" + localEnemySummary
                + " npcFleetIds=" + joinIds(localBattleNpcFleetIds)
                + " fromArena=" + fromArena
                + " ctxOtherFleetId=" + (ctxOtherFleetId == null || ctxOtherFleetId.isEmpty()
                        ? "-" : ctxOtherFleetId)
                + " engineIsInCampaign=" + engineIsInCampaign);
        // Phase 15: freeze the guest's mirrors of these fleets now — see BattleFleetListener for why
        // waiting until battle end loses the race against the inbound NPC_FLEET_SET backlog.
        notifyBattleBegun(List.copyOf(localBattleNpcFleetIds));
    }

    private void maybeEndLocalBattle(long nowMillis) {
        if (!localBattleActive) {
            return;
        }
        long age = nowMillis - localBattleBeganAtMillis;
        boolean inCampaign = currentGameState() == GameState.CAMPAIGN;
        if (isStartTimedOut(sawCombatFrame, age)) {
            CoopLog.warn(CoopBattleBridge.class, "Coop battle " + localBattleId
                    + " never reached a combat frame within " + BATTLE_START_TIMEOUT_MILLIS
                    + "ms; releasing the shared combat pause");
            endLocalBattle("NOT_STARTED");
            return;
        }
        if (isLocalBattleOver(true, sawCombatFrame, inCampaign)) {
            endLocalBattle(pendingOutcome.isEmpty() ? "UNKNOWN" : pendingOutcome);
        }
    }

    private void endLocalBattle(String outcome) {
        String battleId = localBattleId;
        List<String> npcFleetIds = List.copyOf(localBattleNpcFleetIds);
        localBattleActive = false;
        lastCombatEndedAtMillis = clock.getAsLong();
        sawCombatFrame = false;
        if (liveCombatHook != null) {
            liveCombatHook.onAuthorityBattleEnded();
        }
        lastSeenShips.clear();
        localBattleNpcFleetIds.clear();
        clearPartnerMirrorFleet();
        if (service.role() == CoopConnectionRole.HOST) {
            pauseCoordinator.setEitherInCombat(combatPauseIntent(false, remoteBattleActive));
        }
        if (!isSessionActive() || !service.isConnected()) {
            CoopLog.warn(CoopBattleBridge.class, discardedResultMessage(battleId, localEnemySummary));
            return;
        }
        CoopMessages.Message message = CoopMessages.battleEnd(
                session.sessionId(), service.nextSeq(), clock.getAsLong(),
                battleId, session.localPlayerId(), outcome);
        service.send(message);
        service.flushOutbound();
        localBattleEndSent = true;
        CoopLog.info(CoopBattleBridge.class, "Coop BATTLE_END sent battleId=" + battleId
                + " outcome=" + outcome + " fromArena=" + localBattleFromArena);
        // Phase 15: tell the world the fight is over now (cooldowns / mirror freeze), and park the
        // campaign result until vanilla has finished applying it behind the encounter dialog.
        notifyBattleConcluded(npcFleetIds, true);
        lastFreezeRefreshMillis = clock.getAsLong();
        pendingResult = new PendingResult(battleId, outcome, npcFleetIds, clock.getAsLong());
    }

    /**
     * Builds and dispatches the parked {@link CoopBattleResult} once the encounter dialog that
     * finalises the battle has closed. See the class doc for why this cannot happen at
     * {@code BATTLE_END} time.
     */
    private void drivePendingResult(SectorAPI sector, long nowMillis) {
        if (pendingResult == null) {
            return;
        }
        if (sector == null) {
            // No world to read. Never build on the timeout path here: every fleet would look missing
            // and the host would despawn a set of live fleets on the strength of a null sector.
            if (nowMillis - pendingResult.queuedAtMillis() > PENDING_ACTION_TIMEOUT_MILLIS) {
                CoopLog.warn(CoopBattleBridge.class, "Coop discarded the battle result for battleId="
                        + pendingResult.battleId() + ": no sector to read the outcome from");
                pendingResult = null;
            }
            return;
        }
        PendingResultAction action = pendingResultAction(isDialogOpen(sector), localBattleActive,
                currentGameState() == GameState.CAMPAIGN, pendingResult.queuedAtMillis(), nowMillis);
        switch (action) {
            case HOLD_AND_RENEW:
                // The post-battle dialog is on screen — not a stuck state, however long the player
                // browses salvage. Renew the parked clock so the timeout only measures what happens
                // after the dialog closes, and keep the freeze/cooldown alive (class doc).
                pendingResult = new PendingResult(pendingResult.battleId(), pendingResult.outcome(),
                        pendingResult.npcFleetIds(), nowMillis);
                if (nowMillis - lastFreezeRefreshMillis >= FREEZE_REFRESH_INTERVAL_MILLIS) {
                    lastFreezeRefreshMillis = nowMillis;
                    notifyBattleConcluded(pendingResult.npcFleetIds(), true);
                }
                return;
            case WAIT:
                return;
            case BUILD_TIMED_OUT:
                CoopLog.warn(CoopBattleBridge.class, "Coop building the battle result for battleId="
                        + pendingResult.battleId() + " on the timeout path (no dialog open, but the"
                        + " battle flag or game state never settled); the reported rosters may be"
                        + " pre-finalisation");
                break;
            case BUILD:
                break;
        }
        PendingResult parked = pendingResult;
        pendingResult = null;
        CoopBattleResult result = buildResult(sector, parked);
        CoopLog.info(CoopBattleBridge.class, "Coop battle result ready battleId=" + result.battleId()
                + " destroyed=" + result.destroyedFleetIds().size()
                + " survivors=" + result.survivingFleets().size()
                + (result.isEmpty() ? " (nothing changed; sent anyway so pacing restarts)" : ""));
        Consumer<CoopBattleResult> sink = battleResultSink;
        if (sink == null) {
            CoopLog.warn(CoopBattleBridge.class, "Coop battle result for battleId=" + result.battleId()
                    + " has nowhere to go (no result sink wired); it is discarded");
            return;
        }
        sink.accept(result);
    }

    /**
     * Reads the post-battle state of every host fleet this battle involved.
     *
     * <p><b>Destroyed vs survived is read off the world, not off the fight.</b> A fleet that can no
     * longer be found, is not alive, or has no members left is destroyed; anything else is a survivor
     * reported with the roster it has right now, which is what makes a partial outcome (escape,
     * disengage, a fight broken off after two kills) reconcile correctly.
     *
     * <p><b>"Unreadable" is neither.</b> A fleet whose lookup or roster read threw is dropped from the
     * result entirely rather than reported as destroyed: the receiver despawns what this list names
     * ({@link CoopBattleResultReconciler}), so an engine hiccup on this side would delete a live
     * authoritative fleet. Same reasoning as {@link #isAlive} and the null-sector guard in
     * {@link #drivePendingResult} — every unknown resolves away from destruction.
     */
    private CoopBattleResult buildResult(SectorAPI sector, PendingResult parked) {
        List<String> destroyed = new ArrayList<>();
        List<CoopBattleResult.SurvivingFleet> survivors = new ArrayList<>();
        for (String coopFleetId : parked.npcFleetIds()) {
            if (coopFleetId == null || coopFleetId.isEmpty()) {
                continue;
            }
            FleetLookup lookup = lookUpBattleFleet(sector, coopFleetId);
            if (lookup.unreadable()) {
                CoopLog.warn(CoopBattleBridge.class, "Coop omitted coopFleetId=" + coopFleetId
                        + " from the battle result: the world could not be read, and an unreadable"
                        + " fleet must not be reported as destroyed");
                continue;
            }
            CampaignFleetAPI fleet = lookup.fleet();
            if (fleet == null || !isAlive(fleet)) {
                destroyed.add(coopFleetId);
                continue;
            }
            List<CoopFleetSnapshot.Member> members = safeMembers(fleet);
            if (members == null) {
                CoopLog.warn(CoopBattleBridge.class, "Coop omitted coopFleetId=" + coopFleetId
                        + " from the battle result: its roster could not be read in full off a fleet"
                        + " that is still alive (the read threw, came back empty, or came back"
                        + " short of the ships the engine lists)");
                continue;
            }
            if (members.isEmpty()) {
                destroyed.add(coopFleetId);
            } else {
                survivors.add(new CoopBattleResult.SurvivingFleet(coopFleetId, members));
            }
        }
        if (destroyed.isEmpty() && !survivors.isEmpty() && !parked.npcFleetIds().isEmpty()
                && "WIN".equalsIgnoreCase(parked.outcome())) {
            // The resurrection shape, caught at the sender. A win that names no killed fleet while
            // naming survivors is either a bloodless disengage or — the live 2026-12-10 failure — a
            // mirror that came back at full strength before this read, so the host despawns nothing
            // and the next set hands the partner back the fleet it just destroyed. Reported rather
            // than guessed at: nothing here may turn a real survivor into a kill.
            CoopLog.warn(CoopBattleBridge.class, "Coop battle result for battleId="
                    + parked.battleId() + " names no destroyed fleet after a WIN although it involved"
                    + " " + parked.npcFleetIds().size() + " host fleet(s) and reports "
                    + survivors.size() + " survivor(s): if a hostile was killed here, its kill was"
                    + " read as a survivor and the host will keep the fleet alive. See"
                    + " CoopFleetMirrorRegistry's post-battle freeze");
        }
        return new CoopBattleResult(parked.battleId(), session.localPlayerId(), parked.outcome(),
                localFleetSize(sector), destroyed, survivors);
    }

    /**
     * Fires on every battle, including one whose opponents resolved to no coop fleet ids at all (an
     * untagged fleet, a context with no other fleet). The listener does role-independent per-battle
     * work — the pre-battle roster capture the ship-loss stats diff against — that an empty list must
     * not skip; its per-id loops are already no-ops on one.
     */
    private void notifyBattleBegun(List<String> coopFleetIds) {
        BattleFleetListener sink = battleFleetSink;
        if (sink == null) {
            return;
        }
        try {
            sink.onLocalBattleBegun(coopFleetIds == null ? List.of() : coopFleetIds);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop battle-begun notification failed", ex);
        }
    }

    /** See {@link #notifyBattleBegun}: an empty id list is a battle too, and the sink knows it. */
    private void notifyBattleConcluded(List<String> coopFleetIds, boolean localBattle) {
        BattleFleetListener sink = battleFleetSink;
        if (sink == null) {
            return;
        }
        try {
            sink.onBattleConcluded(coopFleetIds == null ? List.of() : coopFleetIds, localBattle);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop battle-concluded notification failed", ex);
        }
    }

    /**
     * Campaign-event enrichment (never the trigger): records the outcome so the {@code BATTLE_END} the
     * next campaign frame sends carries something better than {@code UNKNOWN}.
     */
    public void onBattleOccurred(boolean playerWon) {
        if (localBattleActive) {
            pendingOutcome = playerWon ? "WIN" : "LOSS";
        }
    }

    /** Same, from {@code reportPlayerEngagement}: the engagement ran to a result. */
    public void onPlayerEngagement(String outcome) {
        if (localBattleActive && outcome != null && !outcome.isEmpty()) {
            pendingOutcome = outcome;
        }
    }

    private void sendStatus(CombatEngineAPI engine) {
        List<CoopBattleStatus.ShipRecord> ships = new ArrayList<>();
        Map<String, String> seen = new LinkedHashMap<>();
        boolean truncated = false;
        com.fs.starfarer.api.combat.FogOfWarAPI fog = safeFogOfWar(engine);
        com.fs.starfarer.api.combat.CombatTaskManagerAPI allyTasks = safeAllyTaskManager(engine);
        for (ShipAPI ship : engine.getShips()) {
            if (ship == null || ship.isFighter() || ship.isDrone() || ship.isShuttlePod()) {
                continue;
            }
            if (ships.size() >= MAX_STATUS_SHIPS) {
                truncated = true;
                break;
            }
            boolean enemy = ship.getOwner() != 0;
            // Phase 22: filter enemies through the fighting side's fog of war.
            if (enemy && fog != null && !safeFogVisible(fog, ship)) {
                continue;
            }
            String name = shipDisplayName(ship);
            String id = safeShipId(ship);
            seen.put(id, (enemy ? "Enemy " : "") + name);
            org.lwjgl.util.vector.Vector2f loc = safeShipLocation(ship);
            boolean ally = !enemy && safeIsAlly(ship);
            String assignment = ally && allyTasks != null ? safeAssignmentName(allyTasks, ship) : "";
            ships.add(new CoopBattleStatus.ShipRecord(
                    id,
                    hullIdOf(ship),
                    name,
                    enemy,
                    safeHullLevel(ship),
                    safeFluxLevel(ship),
                    stateOf(ship),
                    loc == null ? 0f : loc.x,
                    loc == null ? 0f : loc.y,
                    safeFacing(ship),
                    safeCr(ship),
                    ally,
                    assignment,
                    safeRetreating(ship)));
        }
        if (truncated) {
            CoopLog.warn(CoopBattleBridge.class, "Coop BATTLE_STATUS truncated at "
                    + MAX_STATUS_SHIPS + " ships");
        }
        updateKillFeed(seen);

        CoopBattleStatus status = new CoopBattleStatus(localBattleId, ++localStatusSeq,
                elapsedMillis(engine), ships, tailOfKillFeed(),
                captureObjectives(engine), captureBounds(engine));
        service.send(CoopMessages.battleStatus(session.sessionId(), service.nextSeq(), clock.getAsLong(),
                status.battleId(), status.statusSeq(), status.elapsedMillis(), status.encodeBody()));
        // The pump is frozen for the whole battle, so nothing else will push these bytes out.
        service.flushOutbound();
        lastStatusSentAtMillis = clock.getAsLong();
        if (!statusSendLogged) {
            statusSendLogged = true;
            CoopLog.info(CoopBattleBridge.class, "Coop BATTLE_STATUS stream started battleId="
                    + localBattleId + " ships=" + ships.size() + " seq=" + status.statusSeq());
        }
    }

    private static com.fs.starfarer.api.combat.FogOfWarAPI safeFogOfWar(CombatEngineAPI engine) {
        try {
            return engine.getFogOfWar(0);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static boolean safeFogVisible(com.fs.starfarer.api.combat.FogOfWarAPI fog, ShipAPI ship) {
        try {
            return fog.isVisible(ship);
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    private static com.fs.starfarer.api.combat.CombatTaskManagerAPI safeAllyTaskManager(CombatEngineAPI engine) {
        try {
            com.fs.starfarer.api.combat.CombatFleetManagerAPI fm = engine.getFleetManager(0);
            return fm == null ? null : fm.getTaskManager(true);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static org.lwjgl.util.vector.Vector2f safeShipLocation(ShipAPI ship) {
        try {
            return ship.getLocation();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static float safeFacing(ShipAPI ship) {
        try {
            return ship.getFacing();
        } catch (RuntimeException | LinkageError ex) {
            return 0f;
        }
    }

    private static float safeCr(ShipAPI ship) {
        try {
            return ship.getCurrentCR();
        } catch (RuntimeException | LinkageError ex) {
            return 1f;
        }
    }

    private static boolean safeIsAlly(ShipAPI ship) {
        try {
            return ship.isAlly();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static boolean safeRetreating(ShipAPI ship) {
        try {
            return ship.isRetreating();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static String safeAssignmentName(com.fs.starfarer.api.combat.CombatTaskManagerAPI tasks, ShipAPI ship) {
        try {
            com.fs.starfarer.api.combat.CombatFleetManagerAPI.AssignmentInfo info = tasks.getAssignmentFor(ship);
            return info == null || info.getType() == null ? "" : info.getType().name();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static List<CoopBattleStatus.ObjectiveRecord> captureObjectives(CombatEngineAPI engine) {
        try {
            List<com.fs.starfarer.api.combat.BattleObjectiveAPI> objectives = engine.getObjectives();
            if (objectives == null || objectives.isEmpty()) {
                return List.of();
            }
            List<CoopBattleStatus.ObjectiveRecord> out = new ArrayList<>(objectives.size());
            int idx = 0;
            for (com.fs.starfarer.api.combat.BattleObjectiveAPI obj : objectives) {
                if (obj == null) {
                    continue;
                }
                org.lwjgl.util.vector.Vector2f loc = obj.getLocation();
                String type = obj.getType() == null ? "obj" : obj.getType();
                out.add(new CoopBattleStatus.ObjectiveRecord(
                        type + "#" + idx++,
                        obj.getType(),
                        obj.getDisplayName(),
                        obj.getOwner(),
                        loc == null ? 0f : loc.x,
                        loc == null ? 0f : loc.y));
            }
            return out;
        } catch (RuntimeException | LinkageError ex) {
            return List.of();
        }
    }

    private static CoopBattleStatus.MapBounds captureBounds(CombatEngineAPI engine) {
        try {
            return new CoopBattleStatus.MapBounds(
                    engine.getMapWidth(), engine.getMapHeight(), engine.isPaused());
        } catch (RuntimeException | LinkageError ex) {
            return CoopBattleStatus.MapBounds.DEFAULT;
        }
    }

    /**
     * Destroyed ships leave {@code engine.getShips()} entirely, so the kill feed is the set difference
     * against the previous capture rather than a state read.
     */
    private void updateKillFeed(Map<String, String> seen) {
        if (!lastSeenShips.isEmpty()) {
            for (Map.Entry<String, String> previous : lastSeenShips.entrySet()) {
                if (!seen.containsKey(previous.getKey())) {
                    killFeed.add(previous.getValue() + " destroyed");
                }
            }
        }
        lastSeenShips.clear();
        lastSeenShips.putAll(seen);
    }

    private List<String> tailOfKillFeed() {
        int from = Math.max(0, killFeed.size() - KILL_FEED_DEPTH);
        return new ArrayList<>(killFeed.subList(from, killFeed.size()));
    }

    // ---- host-pushed guest actions ---------------------------------------------------------------

    /**
     * The host-pushed handoff opens the <b>vanilla encounter dialog</b> against the guest's local
     * mirror, not a battle (revised 2026-08-19). Being caught by a pirate is a conversation in
     * vanilla — "the fleet moves to engage", then engage / attempt to disengage / the story-point
     * clean getaway / comm link — and the previous {@code startBattle} call skipped all of it and
     * dropped the guest onto the deployment screen with no choice, which is not the same game.
     *
     * <p>{@code showInteractionDialog(SectorEntityToken)} runs the plugin picker, which lands a plain
     * {@code CampaignFleetAPI} on {@code FleetInteractionDialogPluginImpl}
     * ({@code CoreCampaignPluginImpl}:109-111) — the same one-argument overload the customs path has
     * used in production since the Phase 14 spike. Posture staging is
     * {@link CoopEngageDialogStaging}; from there every option, every disengage roll and the pursuit
     * round are vanilla's, in vanilla's own dialog instance.
     *
     * <p><b>The engagement shield needs nothing here.</b> The pump re-asserts it the moment any
     * dialog owns the screen ({@code CoopNetPump.playerEngagementTargetOrNull} returns null), and
     * that is fine: {@code FleetInteractionDialogPluginImpl} never calls {@code canBeEngaged()} or
     * reads the {@code noCombat} fader anywhere, and its disengage/pursuit rounds are option-panel
     * swaps inside the same plugin instance ({@code ATTEMPT_TO_DISENGAGE} flips the fleet goals and
     * falls through to {@code CONTINUE_INTO_BATTLE} &rarr; {@code dialog.startBattle}) — the dialog
     * never closes and re-enters through {@code BaseLocation}'s gated initiation block. This is the
     * identical path the guest's own right-click engagement already takes in production.
     *
     * <p><b>No {@code BATTLE_BEGIN} is sent here</b>, unlike the fallback: the guest may well not
     * fight. The combat plugin's first frame sends it if a battle happens, tagged
     * {@code ENGAGE_GUEST} via {@link #engageDialogFleetId}. That also means the 15 s
     * {@link #BATTLE_START_TIMEOUT_MILLIS} watchdog cannot fire spuriously while the guest reads the
     * encounter — no local battle is open to time out. The host is held throughout by the guest's
     * screen-pause intent (an interaction dialog is a blocking screen), and if the guest fights, the
     * combat intent takes over on the same {@code BATTLE_BEGIN}.
     */
    private void drivePendingEngage(SectorAPI sector, long nowMillis) {
        if (pendingEngage == null || sector == null) {
            return;
        }
        if (isCampaignPaused(sector)) {
            // Nothing engages a paused player (2026-09-06 smoke). The host's watcher holds its own
            // handoffs while the shared clock is stopped, but the guest's key press reaches the host
            // a round trip late, so a handoff already in flight can land on a guest that has just
            // stopped its world. Park it — with the clock renewed, exactly like an open dialog above,
            // because a pause is not a wedged state however long the guest sits in it — and open the
            // encounter on the first running frame, when the chaser is still exactly where it was.
            pendingEngage = new PendingEngage(pendingEngage.coopFleetId(), pendingEngage.fleetName(),
                    nowMillis);
            return;
        }
        if (nowMillis - pendingEngage.queuedAtMillis() > PENDING_ACTION_TIMEOUT_MILLIS) {
            CoopLog.warn(CoopBattleBridge.class, "Coop ENGAGE_GUEST dropped (timed out waiting for a"
                    + " clear campaign frame) coopFleetId=" + pendingEngage.coopFleetId());
            pendingEngage = null;
            autosave.cancel();
            return;
        }
        if (localBattleActive || isDialogOpen(sector) || currentGameState() != GameState.CAMPAIGN) {
            return;
        }
        // The pre-battle autosave is silently skipped while a dialog is open, so it runs here (the
        // frame we already know is dialog-free) and the battle waits one more frame for it.
        if (autosave.isPending()) {
            autosave.tick(sector);
            return;
        }
        CampaignFleetAPI mirror = findNpcMirror(sector, pendingEngage.coopFleetId());
        CampaignFleetAPI player = playerFleetOrNull(sector);
        if (mirror == null || player == null) {
            CoopLog.warn(CoopBattleBridge.class, "Coop ENGAGE_GUEST dropped: no local mirror for"
                    + " coopFleetId=" + pendingEngage.coopFleetId());
            pendingEngage = null;
            // Nothing to insure any more: a dropped handoff must not leave a save queued for the next
            // dialog-free frame (same reasoning as the timeout path above).
            autosave.cancel();
            return;
        }
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) {
            return;
        }
        String fleetName = pendingEngage.fleetName();
        String coopFleetId = pendingEngage.coopFleetId();
        pendingEngage = null;

        // A fleet already fighting somebody else gives the vanilla dialog a battle with no player
        // side: CampaignState.startBattle then reads context.getPlayerFleet() == null and throws.
        // Joining first is what vanilla does for its own engagements; if the join is refused there is
        // no dialog to open, because every option in it leads to that crash.
        if (!joinPlayerToStagedBattle(mirror, player)) {
            CoopLog.warn(CoopBattleBridge.class, "Coop ENGAGE_GUEST dropped: the fleet is in a"
                    + " battle the player cannot join (coopFleetId=" + coopFleetId + ")");
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                    "Co-op: the allied fleet is in a fight you cannot join.",
                    "Кооп: союзный флот в бою, к которому нельзя присоединиться."),
                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
            autosave.cancel();
            return;
        }
        String staged = CoopEngageDialogStaging.stage(mirror);
        CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST staging "
                + CoopEngageDialogStaging.describePreconditions(mirror, player)
                + " flags: " + staged);
        boolean shown = false;
        String failure = "showInteractionDialog returned false";
        try {
            shown = ui.showInteractionDialog(mirror);
        } catch (RuntimeException | LinkageError ex) {
            failure = "showInteractionDialog threw: " + ex;
            CoopLog.warn(CoopBattleBridge.class, "Coop ENGAGE_GUEST showInteractionDialog threw", ex);
        }
        if (shown) {
            engageDialogFleetId = coopFleetId;
            engageDialogFleetName = fleetName;
            engageDialogBecameBattle = false;
            CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST opened the vanilla encounter dialog"
                    + " vs " + fleetName + " coopFleetId=" + coopFleetId
                    + "; the guest chooses from here (no battle is forced)");
            return;
        }
        startBattleFallback(ui, player, mirror, fleetName, coopFleetId, failure);
    }

    /**
     * Explicit, loud fallback for a handoff whose encounter dialog will not open. It is the pre-2026-08-19
     * behaviour — a direct {@code startBattle} onto the deployment screen — kept precisely so the
     * handoff never dies silently: the host has already decided this fleet caught the guest, and a
     * dropped handoff would leave a hostile sitting on top of the guest with nothing happening.
     */

    /**
     * Makes sure the player is on a side of {@code other}'s battle before a dialog is opened for it.
     *
     * <p>Opening the vanilla fleet dialog against a fleet that is already engaged produces a
     * {@code FleetEncounterContext} whose battle has no player side; the "engage" option then calls
     * {@code startBattle} with {@code getPlayerCombined() == null} and vanilla throws an NPE on
     * {@code playerFleetForBattle.getFleetData()}. Joining up front is the difference between an
     * ordinary encounter and a crash.
     *
     * @return true when there is nothing to do (no battle, or the player is already in it) or the
     *         join succeeded; false only when a battle exists that refused the player.
     */
    static boolean joinPlayerToStagedBattle(CampaignFleetAPI other, CampaignFleetAPI player) {
        if (other == null || player == null) {
            return true;
        }
        BattleAPI battle;
        boolean involved;
        try {
            battle = other.getBattle();
            involved = battle != null && battle.isPlayerInvolved();
        } catch (RuntimeException | LinkageError ex) {
            // A fleet that cannot even answer "are you in a battle" is not a reason to withhold the
            // dialog: leave vanilla's own path exactly as it was.
            return true;
        }
        if (battle == null || involved) {
            return true;
        }
        try {
            boolean joined = battle.join(player);
            if (joined) {
                CoopLog.info(CoopBattleBridge.class, "Coop joined the player to "
                        + other.getName() + "'s running battle before opening its dialog");
            }
            return joined;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class,
                    "Coop could not join the player to a running battle", ex);
            return false;
        }
    }

    private void startBattleFallback(CampaignUIAPI ui, CampaignFleetAPI player, CampaignFleetAPI mirror,
                                     String fleetName, String coopFleetId, String failure) {
        CoopLog.warn(CoopBattleBridge.class, "Coop ENGAGE_GUEST could not open the vanilla encounter"
                + " dialog vs " + fleetName + " (" + failure + "); falling back to a direct startBattle"
                + " — the guest gets the deployment screen with no encounter options");
        // On this path BATTLE_BEGIN goes out (and is flushed) BEFORE the state transition, so the
        // partner is paused and watching for the whole battle rather than from the moment it ends.
        // No combat frame exists yet: the fleets are real campaign fleets, so this is never an arena.
        beginLocalBattle(null, CoopMessages.BattleKind.ENGAGE_GUEST, fleetName, List.of(coopFleetId),
                false, safeId(mirror), false);
        try {
            ui.startBattle(new BattleCreationContext(player, FleetGoal.ATTACK, mirror, FleetGoal.ATTACK));
            CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST startBattle issued vs " + fleetName);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop ENGAGE_GUEST startBattle threw", ex);
            endLocalBattle("START_FAILED");
        }
    }

    /**
     * Watches the handoff encounter to its end. There are only two outcomes and neither needs a
     * message of its own: the guest fought (the combat seam already sent
     * {@code BATTLE_BEGIN}/{@code BATTLE_END} and tagged them {@code ENGAGE_GUEST}), or it did not —
     * it disengaged cleanly, was let go, or picked Leave. The second case resolves the handoff
     * silently, which is correct: the host sent an invitation, not an order, and its per-fleet 120 s
     * cooldown re-arms on its own so the same hostile can catch the guest again later.
     */
    private void driveEngageDialog(SectorAPI sector) {
        if (engageDialogFleetId.isEmpty()) {
            return;
        }
        if (localBattleActive || isDialogOpen(sector) || currentGameState() != GameState.CAMPAIGN) {
            // Still on screen, or the battle it produced is running / about to run.
            return;
        }
        if (engageDialogBecameBattle) {
            CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST encounter resolved into a battle"
                    + " coopFleetId=" + engageDialogFleetId);
        } else {
            String cleared = CoopEngageDialogStaging.clear(findNpcMirror(sector, engageDialogFleetId));
            CoopLog.info(CoopBattleBridge.class, "Coop ENGAGE_GUEST handoff resolved without a battle"
                    + " (disengaged or left) coopFleetId=" + engageDialogFleetId
                    + " fleet=" + engageDialogFleetName + "; no battle messages were sent, posture"
                    + " cleared: " + cleared);
        }
        engageDialogFleetId = "";
        engageDialogFleetName = "";
        engageDialogBecameBattle = false;
    }

    private void drivePendingDialog(SectorAPI sector, long nowMillis) {
        if (pendingDialog == null || sector == null) {
            return;
        }
        if (isCampaignPaused(sector)) {
            // Same rule as the handoff above: a synthesized patrol stop is an encounter the guest did
            // not ask for, and it waits for a world that is actually running. Renewed, not aged out.
            pendingDialog = new PendingDialog(pendingDialog.coopFleetId(), pendingDialog.kind(),
                    nowMillis);
            return;
        }
        if (nowMillis - pendingDialog.queuedAtMillis() > PENDING_ACTION_TIMEOUT_MILLIS) {
            CoopLog.warn(CoopBattleBridge.class, "Coop DIALOG_BEGIN dropped (timed out waiting for a"
                    + " clear campaign frame) coopFleetId=" + pendingDialog.coopFleetId());
            pendingDialog = null;
            return;
        }
        if (localBattleActive || remoteBattleActive || isDialogOpen(sector)
                || currentGameState() != GameState.CAMPAIGN) {
            return;
        }
        CampaignFleetAPI mirror = findNpcMirror(sector, pendingDialog.coopFleetId());
        CampaignUIAPI ui = sector.getCampaignUI();
        if (mirror == null || ui == null) {
            CoopLog.warn(CoopBattleBridge.class, "Coop DIALOG_BEGIN dropped: no local mirror for"
                    + " coopFleetId=" + pendingDialog.coopFleetId());
            pendingDialog = null;
            return;
        }
        CoopMessages.DialogKind kind = pendingDialog.kind();
        String coopFleetId = pendingDialog.coopFleetId();
        pendingDialog = null;
        String staged = CoopCustomsDialogStaging.stage(sector, mirror, kind);
        // Staging just took the mirror's engagement shield down; own that until the encounter closes.
        customsDialogFleetId = coopFleetId;
        CoopLog.info(CoopBattleBridge.class, "Coop DIALOG_BEGIN staging kind=" + kind
                + " " + CoopCustomsDialogStaging.describePreconditions(mirror) + " flags: " + staged);
        boolean shown = false;
        try {
            shown = ui.showInteractionDialog(mirror);
            CoopLog.info(CoopBattleBridge.class, "Coop DIALOG_BEGIN showInteractionDialog returned="
                    + shown + " target=" + safeName(mirror));
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop DIALOG_BEGIN showInteractionDialog threw", ex);
        }
        if (!shown) {
            // No encounter to protect: put the shield back on the same frame rather than leaving the
            // mirror eligible for battle pull-in until some later dialog-free frame.
            restoreCustomsShield(sector);
        }
    }

    /**
     * Puts back the engagement shield {@link CoopCustomsDialogStaging#stage} had to clear, once the
     * encounter it staged is off screen (whether it ended in a fight, a scan, or nothing).
     *
     * <p>Without this the mirror carries {@code FLEET_IGNORES_OTHER_FLEETS} cleared for the rest of
     * its life — {@code CoopFleetMirror} only sets that flag on the frame it creates the fleet, and a
     * live mirror takes the refresh-identity early return — so vanilla's
     * {@code FleetInteractionDialogPluginImpl.pullInNearbyFleets} would drag it into the guest's next
     * unrelated battle and the resulting {@code BATTLE_RESULT} would apply losses to a host fleet that
     * never fought. Same shape as {@link #driveEngageDialog}'s posture clear.
     */
    private void driveCustomsDialog(SectorAPI sector) {
        if (customsDialogFleetId.isEmpty() || sector == null) {
            return;
        }
        if (localBattleActive || isDialogOpen(sector) || currentGameState() != GameState.CAMPAIGN) {
            return;
        }
        restoreCustomsShield(sector);
    }

    /** Best-effort re-assert of the staged mirror's shield; clears the marker either way. */
    private void restoreCustomsShield(SectorAPI sector) {
        if (customsDialogFleetId.isEmpty()) {
            return;
        }
        String coopFleetId = customsDialogFleetId;
        customsDialogFleetId = "";
        String restored = CoopCustomsDialogStaging.restoreEngagementShield(
                sector == null ? null : findNpcMirror(sector, coopFleetId));
        CoopLog.info(CoopBattleBridge.class, "Coop DIALOG_BEGIN encounter resolved coopFleetId="
                + coopFleetId + "; engagement shield restored: " + restored);
    }

    // ---- spectator banners -----------------------------------------------------------------------

    /**
     * Posts every queued banner as soon as a campaign UI exists. Banners are queued rather than sent
     * from the inbound handler because messages arrive on pump frames that may have no sector yet
     * (load, teardown), and {@code addMessage} on a half-built UI is not worth the risk.
     */
    private void flushBanners(SectorAPI sector) {
        if (pendingBanners.isEmpty() || sector == null) {
            return;
        }
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) {
            return;
        }
        String banner;
        while ((banner = pendingBanners.poll()) != null) {
            addMessage(ui, banner);
        }
    }

    private void queueBanner(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        while (pendingBanners.size() >= MAX_PENDING_BANNERS) {
            pendingBanners.poll();
        }
        pendingBanners.add(text);
    }

    /** "Coop: Ayo is fighting Pirate Raiders in Corvus." */
    static String battleBeginBanner(String partnerName, String enemySummary, String locationName) {
        String enemy = enemySummary == null || enemySummary.isEmpty() ? "an enemy fleet" : enemySummary;
        String location = locationName == null || locationName.isEmpty() ? "" : " in " + locationName;
        return "Coop: " + partnerName + " is fighting " + enemy + location + ".";
    }

    /** "Coop: Ayo won the battle (last report: 3 of 4 ships standing)." */
    static String battleEndBanner(String partnerName, String outcome, String survivorSummary) {
        String tail = survivorSummary == null || survivorSummary.isEmpty()
                ? "" : " (last report: " + survivorSummary + ")";
        return "Coop: " + partnerName + " " + outcomePhrase(outcome) + tail + ".";
    }

    /**
     * The outcome string is whatever vanilla's engagement callbacks produced ({@code WIN} /
     * {@code LOSS} from {@code reportBattleOccurred}, an {@code EngagementOutcome} name from
     * {@code reportPlayerEngagement}) or one of the bridge's own fallbacks; anything unrecognised
     * degrades to a neutral phrase rather than printing an enum at the player.
     */
    private static String outcomePhrase(String outcome) {
        String normalized = outcome == null ? "" : outcome.trim().toUpperCase(Locale.ROOT);
        if (normalized.contains("DISENGAGE")) {
            return "disengaged";
        }
        if (normalized.contains("WIN") || normalized.contains("VICTOR")) {
            return "won the battle";
        }
        if (normalized.contains("LOSS") || normalized.contains("LOSE") || normalized.contains("DEFEAT")) {
            return "lost the battle";
        }
        return "finished the battle";
    }

    /**
     * Partner-fleet survivors as of the newest {@code BATTLE_STATUS} that arrived — deliberately
     * approximate (the last snapshot is up to {@link #STATUS_INTERVAL_MILLIS} old and destroyed ships
     * leave the capture entirely), which is why the banner labels it "last report". Empty when no
     * status ever arrived.
     */
    static String survivorSummary(CoopBattleStatus status) {
        if (status == null || status.ownShips().isEmpty()) {
            return "";
        }
        List<CoopBattleStatus.ShipRecord> own = status.ownShips();
        return aliveCount(own) + " of " + own.size() + " ships standing";
    }

    private String partnerName() {
        String name = session.remoteName();
        return name == null || name.isEmpty() ? "Your partner" : name;
    }

    private static void addMessage(CampaignUIAPI ui, String text) {
        try {
            ui.addMessage(text);
        } catch (RuntimeException | LinkageError ignored) {
            // banner is best-effort
        }
    }

    // ---- session lifecycle -----------------------------------------------------------------------

    private void onSessionEnded(SectorAPI sector) {
        if (localBattleActive && !localBattleEndSent) {
            CoopLog.warn(CoopBattleBridge.class, discardedResultMessage(localBattleId, localEnemySummary));
        }
        if (localBattleActive || remoteBattleActive) {
            // The session edge closes the combat window too, so the RTT filter stops holding it open.
            lastCombatEndedAtMillis = clock.getAsLong();
        }
        localBattleActive = false;
        sawCombatFrame = false;
        lastSeenShips.clear();
        killFeed.clear();
        localBattleNpcFleetIds.clear();
        remoteBattleNpcFleetIds.clear();
        if (pendingResult != null) {
            CoopLog.warn(CoopBattleBridge.class, discardedResultMessage(
                    pendingResult.battleId(), localEnemySummary));
            pendingResult = null;
        }
        pendingEngage = null;
        pendingDialog = null;
        // The handoff that queued this save is gone with the session; without the cancel the request
        // survives into the next one and lands a multi-second "pre-battle" save with no battle
        // anywhere — and burns the throttle the next real handoff needs.
        autosave.cancel();
        engageDialogFleetId = "";
        engageDialogFleetName = "";
        engageDialogBecameBattle = false;
        restoreCustomsShield(sector);
        if (remoteBattleActive) {
            remoteBattleActive = false;
            remoteBattleSignalAtMillis = 0L;
            remoteStatus = null;
            remoteStatusDigest = "";
            queueBanner("Coop: connection lost. Your partner's battle finishes on their machine;"
                    + " the host's authoritative state reconciles it next session.");
            CoopLog.warn(CoopBattleBridge.class, "Coop session lost while the partner was fighting"
                    + " battleId=" + remoteBattleId + "; spectator released");
        }
        pauseCoordinator.setEitherInCombat(false);
        // P9: a new session is a new room. The cached bodies stay (the TTL governs them), but the
        // "already served" latch does not: a player is owed a fresh head start in the next battle.
        combatCellServed.clear();
        lastCombatCellDigest = "";
        nextCombatCellStoreAtMillis = 0L;
    }

    // ---- Phase 15 helpers ------------------------------------------------------------------------

    /** Comma-joined for the flat envelope (it has no arrays). Empty ids are dropped. */
    static String joinIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        StringBuilder joined = new StringBuilder();
        for (String id : ids) {
            if (id == null || id.isEmpty()) {
                continue;
            }
            if (joined.length() > 0) {
                joined.append(',');
            }
            joined.append(id);
        }
        return joined.toString();
    }

    /** Reverses {@link #joinIds}, de-duplicating and dropping blanks. */
    static List<String> splitIds(String joined) {
        List<String> ids = new ArrayList<>();
        if (joined == null || joined.isEmpty()) {
            return ids;
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String raw : joined.split(",", -1)) {
            String id = raw.trim();
            if (!id.isEmpty()) {
                unique.add(id);
            }
        }
        ids.addAll(unique);
        return ids;
    }

    /**
     * The host {@code coopFleetId}s on the other side of this battle.
     *
     * <p>{@code BattleAPI.getNonPlayerSide()} is the authoritative list when the campaign battle
     * exists (it covers fleets that joined the engagement, not just the one the player clicked);
     * {@code BattleCreationContext.getOtherFleet()} is the fallback, which is what the
     * {@code startBattle} path produces.
     *
     * <p><b>The guest only ever reports mirror-tagged ids.</b> A guest-side fleet that is not a
     * mirror has a locally minted id that means nothing to the host, and reporting it could name an
     * unrelated host fleet. The host has no such problem: its fleets' engine ids <em>are</em> the
     * {@code coopFleetId}s the Phase 9 set is keyed on.
     */
    static List<String> opponentCoopFleetIds(CombatEngineAPI engine, boolean isHost) {
        List<CampaignFleetAPI> side = new ArrayList<>();
        try {
            BattleCreationContext context = engine.getContext();
            CampaignFleetAPI other = context == null ? null : context.getOtherFleet();
            if (other == null) {
                return List.of();
            }
            BattleAPI battle = null;
            try {
                battle = other.getBattle();
            } catch (RuntimeException | LinkageError ignored) {
                // fall through to the single-fleet context
            }
            List<CampaignFleetAPI> nonPlayer = battle == null ? null : battle.getNonPlayerSide();
            if (nonPlayer != null && !nonPlayer.isEmpty()) {
                side.addAll(nonPlayer);
            } else {
                side.add(other);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop could not enumerate the battle's opposing"
                    + " fleets; its campaign result will report nothing", ex);
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (CampaignFleetAPI fleet : side) {
            if (fleet == null) {
                continue;
            }
            if (coop.ambient.CoopLightBridge.isEncounterFleet(fleet)) {
                continue;
            }
            String mirrorId = mirrorCoopFleetId(fleet);
            if (!mirrorId.isEmpty()) {
                ids.add(mirrorId);
            } else if (isHost) {
                String id = safeId(fleet);
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
        }
        return new ArrayList<>(ids);
    }

    /**
     * The outcome of one fleet lookup. {@code unreadable} is the third state the caller needs:
     * "the scan threw" is not the same answer as "this fleet is gone".
     */
    record FleetLookup(CampaignFleetAPI fleet, boolean unreadable) {
    }

    /** A host fleet by {@code coopFleetId}: the guest's mirror tag first, then a raw engine id. */
    static FleetLookup lookUpBattleFleet(SectorAPI sector, String coopFleetId) {
        if (sector == null || coopFleetId == null || coopFleetId.isEmpty()) {
            return new FleetLookup(null, false);
        }
        CampaignFleetAPI mirror = findNpcMirror(sector, coopFleetId);
        if (mirror != null) {
            return new FleetLookup(mirror, false);
        }
        try {
            for (LocationAPI location : sector.getAllLocations()) {
                if (location == null) {
                    continue;
                }
                for (CampaignFleetAPI fleet : location.getFleets()) {
                    if (fleet != null && coopFleetId.equals(safeId(fleet))) {
                        return new FleetLookup(fleet, false);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop fleet lookup failed for " + coopFleetId, ex);
            return new FleetLookup(null, true);
        }
        return new FleetLookup(null, false);
    }

    /**
     * This fleet's replicable roster, or {@code null} when reading it failed.
     *
     * <p>The distinction is load-bearing. {@code CoopFleetSnapshotFactory.captureMembers} answers both
     * "this fleet has no ships left" and "I could not read this fleet" with an empty list, and
     * {@link #buildResult} turns the first into a destruction report — so without the engine roster
     * cross-check below, one throw on this side despawns a live fleet on the other. A roster the
     * engine says is non-empty but that captured nothing is reported as unreadable, not as a loss.
     *
     * <p>Same reasoning one step further (2026-09-04): a roster that captured <em>some</em> of its
     * ships is short by the rest, and {@code CoopBattleResultReconciler.applySurvivingRoster} deletes
     * every ship the survivor list does not name. A partial read is therefore unreadable here too —
     * the omission costs one unreconciled fleet, the alternative costs real ships.
     */
    private static List<CoopFleetSnapshot.Member> safeMembers(CampaignFleetAPI fleet) {
        List<FleetMemberAPI> engineRoster;
        try {
            engineRoster = fleet.getFleetData().getMembersListCopy();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        CoopFleetSnapshotFactory.Capture capture;
        try {
            capture = CoopFleetSnapshotFactory.captureRoster(fleet);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        if (capture.partial()) {
            return null;
        }
        List<CoopFleetSnapshot.Member> members = capture.members();
        return members.isEmpty() && engineRoster != null && !engineRoster.isEmpty() ? null : members;
    }

    private static boolean isAlive(CampaignFleetAPI fleet) {
        try {
            return fleet.isAlive();
        } catch (RuntimeException | LinkageError ex) {
            // Unknown liveness must not report a live fleet as destroyed: the host would despawn it.
            return true;
        }
    }

    /**
     * Informational only — the partner's mirror of this fleet is refreshed by the 10 Hz Phase 8
     * {@code FLEET_SNAPSHOT} stream, which already carries the full roster. See
     * {@link CoopBattleResult} for why no own-roster payload is duplicated here.
     */
    private static int localFleetSize(SectorAPI sector) {
        try {
            CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
            return player == null ? 0 : player.getFleetData().getMembersListCopy().size();
        } catch (RuntimeException | LinkageError ex) {
            return 0;
        }
    }

    private static String safeId(CampaignFleetAPI fleet) {
        try {
            String id = fleet.getId();
            return id == null ? "" : id;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    // ---- engine helpers (all best-effort) --------------------------------------------------------

    private boolean isSessionActive() {
        return session.handshakeValidated() && session.seedLong() != null && session.sessionId() != null;
    }

    private static GameState currentGameState() {
        try {
            return Global.getCurrentState();
        } catch (RuntimeException | LinkageError ex) {
            return GameState.CAMPAIGN;
        }
    }

    /**
     * Is this client's own campaign clock stopped? Read live off the sector rather than off the
     * shared-pause coordinator on purpose: what matters to a host-pushed encounter is whether the
     * world the guest is looking at is moving, and on the guest that is the applied host snapshot
     * (the guest never drives {@code setPaused} from its own intent). An unreadable clock counts as
     * paused, so the failure is a late encounter rather than an unasked-for one.
     */
    private static boolean isCampaignPaused(SectorAPI sector) {
        try {
            return sector.isPaused();
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    private static boolean isDialogOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            return ui != null && (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static CampaignFleetAPI playerFleetOrNull(SectorAPI sector) {
        try {
            return sector.getPlayerFleet();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static String currentLocationName() {
        try {
            CampaignFleetAPI player = Global.getSector().getPlayerFleet();
            LocationAPI location = player == null ? null : player.getContainingLocation();
            return location == null || location.getName() == null ? "" : location.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String describeEnemy(CombatEngineAPI engine) {
        try {
            BattleCreationContext context = engine.getContext();
            CampaignFleetAPI other = context == null ? null : context.getOtherFleet();
            if (other == null) {
                return "";
            }
            String name = safeName(other);
            String faction = other.getFaction() == null ? "" : other.getFaction().getDisplayName();
            return faction == null || faction.isEmpty() ? name : faction + " " + name;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String safeName(CampaignFleetAPI fleet) {
        try {
            String name = fleet.getName();
            return name == null ? "" : name;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** The guest's local mirror of a host fleet, matched on the {@code $coopNpcFleetId} tag. */
    static CampaignFleetAPI findNpcMirror(SectorAPI sector, String coopFleetId) {
        if (coopFleetId == null || coopFleetId.isEmpty()) {
            return null;
        }
        try {
            for (LocationAPI location : sector.getAllLocations()) {
                if (location == null) {
                    continue;
                }
                for (CampaignFleetAPI fleet : location.getFleets()) {
                    if (fleet != null && coopFleetId.equals(mirrorCoopFleetId(fleet))) {
                        return fleet;
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopBattleBridge.class, "Coop mirror lookup failed for " + coopFleetId, ex);
        }
        return null;
    }

    private static String mirrorCoopFleetId(CampaignFleetAPI fleet) {
        try {
            MemoryAPI memory = fleet.getMemoryWithoutUpdate();
            if (memory == null || !memory.contains(NPC_MIRROR_TAG)) {
                return "";
            }
            Object value = memory.get(NPC_MIRROR_TAG);
            return value == null ? "" : String.valueOf(value);
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static long elapsedMillis(CombatEngineAPI engine) {
        try {
            return (long) (engine.getTotalElapsedTime(false) * 1000f);
        } catch (RuntimeException | LinkageError ex) {
            return 0L;
        }
    }

    private static CoopBattleStatus.ShipState stateOf(ShipAPI ship) {
        try {
            if (!ship.isAlive()) {
                return CoopBattleStatus.ShipState.DESTROYED;
            }
            if (ship.isHulk()) {
                return CoopBattleStatus.ShipState.DISABLED;
            }
        } catch (RuntimeException | LinkageError ex) {
            return CoopBattleStatus.ShipState.ALIVE;
        }
        return CoopBattleStatus.ShipState.ALIVE;
    }

    private static String safeShipId(ShipAPI ship) {
        try {
            String id = ship.getId();
            return id == null ? "" : id;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String shipDisplayName(ShipAPI ship) {
        try {
            String name = ship.getName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        } catch (RuntimeException | LinkageError ex) {
            // fall through to the hull id
        }
        return hullIdOf(ship);
    }

    private static String hullIdOf(ShipAPI ship) {
        try {
            return ship.getHullSpec() == null || ship.getHullSpec().getHullId() == null
                    ? "" : ship.getHullSpec().getHullId();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static float safeHullLevel(ShipAPI ship) {
        try {
            return ship.getHullLevel();
        } catch (RuntimeException | LinkageError ex) {
            return 0f;
        }
    }

    private static float safeFluxLevel(ShipAPI ship) {
        try {
            return ship.getFluxLevel();
        } catch (RuntimeException | LinkageError ex) {
            return 0f;
        }
    }

    private record PendingEngage(String coopFleetId, String fleetName, long queuedAtMillis) {
    }

    private record PendingDialog(String coopFleetId, CoopMessages.DialogKind kind, long queuedAtMillis) {
    }

    /** A finished battle whose campaign result is waiting for vanilla to finalise it (Phase 15). */
    private record PendingResult(String battleId, String outcome, List<String> npcFleetIds,
                                 long queuedAtMillis) {
    }
}

package coop.net;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import coop.campaign.CoopBarGenerationSuppressor;
import coop.campaign.CoopBaseAuthority;
import coop.campaign.CoopSlipstreamAuthority;
import coop.campaign.CoopEncounterAuthority;
import coop.campaign.CoopGuestEncounterTrigger;
import coop.campaign.CoopLightAuthority;
import coop.campaign.CoopLightWorld;
import coop.campaign.CoopStormAuthority;
import coop.campaign.CoopStormWorld;
import coop.campaign.CoopSlipstreamWorld;
import coop.campaign.CoopWreckAuthority;
import coop.ambient.CoopWreckBridge;
import coop.campaign.CoopCampaignReplicator;
import coop.combat.CoopBattleBridge;
import coop.combat.CoopBattleResult;
import coop.combat.CoopBattleResultReconciler;
import coop.combat.CoopNpcThreatWatcher;
import coop.config.CoopOptionsRegistry;
import coop.debug.CoopLightMessageHold;
import coop.desync.CoopWorldFingerprint;
import coop.desync.CoopWorldFingerprintMonitor;
import coop.desync.CoopWorldFingerprintReport;
import coop.desync.CoopWorldSnapshot;
import coop.fleet.CoopFleetMirror;
import coop.fleet.CoopFleetMirrorRegistry;
import coop.fleet.CoopFleetSnapshot;
import coop.fleet.CoopFleetSnapshotFactory;
import coop.fleet.CoopFleetVisibilityProbe;
import coop.fleet.CoopLocations;
import coop.fleet.CoopNpcFleetMotion;
import coop.fleet.CoopNpcFleetReplicator;
import coop.fleet.CoopNpcFleetSetSnapshot;
import coop.fleet.CoopNpcFleetSuppressor;
import coop.fleet.CoopRespawnNotifier;
import coop.handshake.CoopHandshakeDiff;
import coop.handshake.CoopHandshakeManifest;
import coop.interaction.CoopInteractionClaim;
import coop.interaction.CoopInteractionGate;
import coop.interaction.CoopRejectTracker;
import coop.save.CoopGuestSnapshot;
import coop.save.CoopGuestSnapshotFactory;
import coop.save.CoopGuestSnapshotStore;
import coop.save.CoopSaveCheckpoint;
import coop.seed.CoopSeedSync;
import coop.session.CoopIronModeGuard;
import coop.session.CoopLobbyState;
import coop.session.CoopPlayerIdentity;
import coop.session.CoopPlayerInfo;
import coop.session.CoopSessionState;
import coop.time.CoopClockReconciler;
import coop.time.CoopFastForwardLock;
import coop.time.CoopSharedPauseCoordinator;
import coop.time.CoopTimeLock;
import coop.ui.CoopIntelPages;
import coop.ui.CoopCampaignNotice;
import coop.ui.CoopFeed;
import coop.ui.CoopHudState;
import coop.ui.CoopPausePlace;
import coop.ui.CoopSessionStatus;
import coop.ui.CoopUiLang;
import coop.util.CoopDebug;
import coop.util.CoopFrameProfiler;
import coop.util.CoopLog;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class CoopNetPump implements EveryFrameScript {
    private static final long PING_INTERVAL_MILLIS = 3000L;
    // Campaign fleet snapshots stream at 10 Hz over UDP (COOP_MP_DESIGN.md section 8.4). Since
    // Phase 29 M2 the rate is one of CoopCadenceTier's certified tiers rather than a fixed constant;
    // this is the tier every session starts and re-starts at.
    private static final long FLEET_SNAPSHOT_INTERVAL_MILLIS =
            CoopCadenceTier.DEFAULT.intervalMillis();
    /**
     * How long a chosen interpolation delay is held before another change is allowed. Five seconds is
     * one {@code LINK_STATUS} interval: long enough that the delay is a setting rather than a signal
     * the cursor is chasing, short enough that a link that genuinely turned jittery is accommodated
     * inside the first few seconds of it.
     */
    private static final long INTERP_DELAY_HOLD_MILLIS = 5_000L;
    /**
     * Smallest change in the interpolation delay worth applying: a quarter of the default tier's send
     * interval. The delay is sized from an estimator whose own output moves a few milliseconds either
     * way on a link that is doing nothing unusual, and every applied change moves the timeline's
     * target; a step below this is estimator noise, not a link that changed.
     */
    private static final long INTERP_DELAY_STEP_MILLIS = 25L;
    /** How often each side reports what it is receiving. */
    private static final long LINK_STATUS_INTERVAL_MILLIS = 5_000L;
    /** How often the fallback/degraded rules are evaluated. Cheap; the rules are all time thresholds. */
    private static final long LINK_EVAL_INTERVAL_MILLIS = 1_000L;
    /**
     * How long after a battle ends the discarded-sample tally is held before it is logged (S5-A): two
     * PING intervals, which is longer than it takes the answers to PINGs sent during the fight to come
     * back and be dropped.
     */
    private static final long COMBAT_SAMPLE_SETTLE_MILLIS = 2L * PING_INTERVAL_MILLIS;
    /** A peer LINK_STATUS older than this is no longer evidence about the peer's UDP path. */
    private static final long PEER_LINK_STATUS_FRESH_MILLIS = 10_000L;
    /** The guest logs its connection doctor block this long after session start even if no UDP came. */
    private static final long GUEST_DOCTOR_DEADLINE_MILLIS = 15_000L;
    /** Per-kind rate limit for the campaign-feed connection notices. */
    private static final long FEED_MIN_INTERVAL_MILLIS = 30_000L;
    private static final String FEED_FALLBACK = "fallback";
    private static final String FEED_CADENCE_DOWN = "cadenceDown";
    private static final String FEED_CADENCE_UP = "cadenceUp";
    private static final String FEED_FALLBACK_RECOVERED = "fallbackRecovered";
    private static final String FEED_DEGRADED = "degraded";
    private static final String FEED_DEGRADED_RECOVERED = "degradedRecovered";
    private static final String FEED_RECONNECT_WAIT = "reconnectWait";
    private static final String FEED_RECONNECT_RESUMED = "reconnectResumed";
    private static final String FEED_RECONNECT_ENDED = "reconnectEnded";
    private static final String FEED_RECONNECT_EXTENDED = "reconnectExtended";
    private static final String FEED_RECONNECT_RELAUNCHED = "reconnectRelaunched";
    /** R8.9: a guest that came back into the battle it dropped out of, and the attempt that failed. */
    private static final String FEED_BATTLE_REENTRY = "battleReentry";
    private static final String FEED_BATTLE_REENTRY_LOST = "battleReentryLost";

    /** 0.1.1: reliable one-shots that reached a socket but were never acknowledged; see endSessionAfterDrop. */
    private static final String FEED_RELIABLE_LOST = "reliableLost";
    /**
     * 0.1.1: the {@code netfault} debug outage going live, and ending.
     *
     * <p>Both kinds are suffixed with the fault's own {@code endsAtMillis} at the call site, the way
     * {@link #FEED_OPTIONS} is suffixed with the option it carries. {@link #postFeed} dedupes per
     * kind for 30 s, and a tester firing three short faults in a row would otherwise see one banner
     * and find one line in the {@code feed} verb's record — which is the exact opposite of what these
     * lines exist for.
     */
    private static final String FEED_NET_FAULT_ACTIVE = "netFaultActive";
    private static final String FEED_NET_FAULT_ENDED = "netFaultEnded";
    /**
     * How long a guest that has just sent a deterministic reject holds its socket open so the reject
     * can leave it. Two seconds is far past any local flush and still short enough that a player
     * staring at the failure dialog never notices it; the ordinary case exits in the same frame.
     */
    private static final long TERMINAL_STOP_LINGER_MILLIS = 2_000L;
    private static final String FEED_LOBBY_JOINED = "lobbyJoined";
    private static final String FEED_LOBBY_LEFT = "lobbyLeft";
    private static final String FEED_LOBBY_READY = "lobbyReady";
    private static final String FEED_LOBBY_UNREADY = "lobbyUnready";
    private static final String FEED_LOBBY_RESET = "lobbyReset";
    private static final String FEED_LOBBY_COUNTDOWN = "lobbyCountdown";
    private static final String FEED_LOBBY_CANCELLED = "lobbyCancelled";
    private static final String FEED_LOBBY_STARTED = "lobbyStarted";
    private static final String FEED_LOBBY_CANCELLED_JOIN = "lobbyCancelledJoin";
    private static final String FEED_SAVE_DEFERRED = "saveDeferred";
    private static final String FEED_SAVE_CAUGHT_UP = "saveCaughtUp";
    /** A guest's stored fleet: restored, absent, or refused because it belonged to somebody else. */
    private static final String FEED_GUEST_FLEET = "guestFleet";
    private static final String FEED_SAVE_ABANDONED = "saveAbandoned";
    private static final String FEED_PARTNER_LEFT = "partnerLeft";
    /** R2: a guest the host removed, seen from either side. */
    private static final String FEED_KICKED = "kicked";
    private static final String FEED_DESYNC = "desync";
    /** R2b: consecutive frames from the partner that would not decrypt. Once per session. */
    private static final String FEED_ENCRYPTION_MISMATCH = "encryptionMismatch";
    /** R2c: the guest was told which campaign the host loaded and has not loaded its own save. */
    private static final String FEED_SESSION_LOAD = "sessionLoad";
    private static final String FEED_OPTIONS = "options";
    private static final java.awt.Color FEED_WARN_COLOR = new java.awt.Color(255, 220, 120);
    private static final java.awt.Color FEED_BAD_COLOR = new java.awt.Color(255, 170, 90);
    private static final java.awt.Color FEED_GOOD_COLOR = new java.awt.Color(150, 230, 150);
    /**
     * Phase 16: how often the guest ships its save-recovery snapshot to the host. It only has to be
     * fresher than the host's save cadence, and it carries the whole cargo manifest, so it is a slow
     * timer rather than a stream.
     */
    private static final long GUEST_SNAPSHOT_INTERVAL_MILLIS = 30_000L;
    private static final String DEFAULT_PLAYER_FACTION_ID = "player";
    /**
     * Ceiling on the Phase 18 debug delay queue. Only reachable with the lever on and a peer
     * spamming claims; past it the host arbitrates immediately rather than growing without bound.
     */
    private static final int MAX_DELAYED_INTERACTION_CLAIMS = 256;
    /**
     * Synthetic claim id for the colony-management core tab (Phase 24 / the gate's blind spot). Not
     * an entity id: it is prefixed so it can never collide with one, and both players claim the same
     * one so the second player into the colony editor is refused the way a dialog race is.
     */
    static final String COLONY_MANAGEMENT_ENTITY_ID = "coop:colony-management";
    /** What the banners call {@link #COLONY_MANAGEMENT_ENTITY_ID}. */
    static final String COLONY_MANAGEMENT_ENTITY_NAME = "colony management";
    private static final String HOST_PORT_FLAG = CoopOptionsRegistry.HOST_PORT;
    private static final String CONNECT_HOST_FLAG = CoopOptionsRegistry.CONNECT_HOST;
    private static final String CONNECT_PORT_FLAG = CoopOptionsRegistry.CONNECT_PORT;
    private static final String PLAYER_NAME_PROPERTY = CoopOptionsRegistry.PLAYER_NAME;
    /** Explicit-consent override: adopt the host's campaign id over a mismatching stored one (6b). */
    static final String ADOPT_CAMPAIGN_ID_PROPERTY = CoopOptionsRegistry.ADOPT_CAMPAIGN_ID;

    // CoopFrameProfiler section keys. Compile-time constants so the hot path never builds a string.
    private static final String SECTION_CFG_PROPERTIES = "cfg.systemProperties";
    private static final String SECTION_CFG_MEMORY_FLAGS = "cfg.memoryFlags";
    private static final String SECTION_FLUSH_OUTBOUND_PRE = "net.flushOutbound.pre";
    private static final String SECTION_DETECT_DISCONNECT = "net.detectPeerDisconnect";
    private static final String SECTION_GUEST_INPUT_BLOCKER = "input.guestBlocker";
    private static final String SECTION_LOBBY_HELLO = "lobby.hello";
    private static final String SECTION_DRAIN_INBOUND = "net.drainInbound";
    private static final String SECTION_MIRROR_SHIELDS = "fleet.mirrorShields";
    private static final String SECTION_HANDSHAKE_MANIFEST = "handshake.manifest";
    private static final String SECTION_SEED_LOCK_REQUEST = "seed.lockRequest";
    private static final String SECTION_HOLD_PAUSED = "session.holdPaused";
    private static final String SECTION_LOBBY = "session.lobby";
    private static final String SECTION_OPTIONS_POLICY = "session.optionsPolicy";
    private static final String SECTION_BATTLE_BRIDGE = "battle.bridge";
    private static final String SECTION_SHARED_PAUSE = "time.sharedPause";
    private static final String SECTION_TIME_APPLY = "time.applySnapshot";
    private static final String SECTION_TIME_FAST_FORWARD = "time.fastForwardLock";
    private static final String SECTION_TIME_CLOCK_RECONCILE = "time.clockReconcile";
    private static final String SECTION_TIME_SEND = "time.sendSnapshot";
    private static final String SECTION_FLEET_MIRROR = "fleet.syncMirror";
    private static final String SECTION_FLEET_DATAGRAMS = "fleet.drainDatagrams";
    private static final String SECTION_FLEET_SNAPSHOT_SEND = "fleet.sendSnapshot";
    private static final String SECTION_RESPAWN_NOTIFIER = "fleet.respawnNotifier";
    private static final String SECTION_GUEST_SNAPSHOT_SEND = "save.sendGuestSnapshot";
    private static final String SECTION_SAVE_CHECKPOINT = "save.tickCheckpoint";
    /**
     * The whole NPC replication step. Its components are timed separately: the guest's sweep as
     * {@link #SECTION_NPC_SUPPRESSOR} here, the host's four steps from inside
     * {@link CoopNpcFleetReplicator} through the profiler's static seam.
     */
    private static final String SECTION_NPC_REPLICATION = "npc.syncReplication";
    private static final String SECTION_NPC_SUPPRESSOR = "npc.suppressor";
    private static final String SECTION_NPC_THREAT_WATCHER = "npc.threatWatcher";
    private static final String SECTION_BASE_REPLICATION = "base.syncReplication";
    private static final String SECTION_BAR_SUPPRESSOR = "bar.suppressGeneration";
    private static final String SECTION_INTERACTION_GATE = "interaction.gate";
    private static final String SECTION_DEBUG_DIALOG_STATE = "debug.dialogState";
    private static final String SECTION_REPLICATOR_SYNC = "replicator.sync";
    private static final String SECTION_REPLICATOR_WORLD_DELTAS = "replicator.worldDeltas";
    private static final String SECTION_REPLICATOR_ORBIT_SYNC = "replicator.orbitSync";
    private static final String SECTION_REPLICATOR_REP_SYNC = "replicator.playerRepSync";
    private static final String SECTION_REPLICATOR_BAR_POOL = "replicator.barPool";
    private static final String SECTION_REPLICATOR_CONTACTS = "replicator.contacts";
    private static final String SECTION_REPLICATOR_BAR_ACCEPT = "replicator.barAccept";
    private static final String SECTION_REPLICATOR_COLONY = "replicator.colonyLifecycle";
    private static final String SECTION_REPLICATOR_COLONY_MGMT = "replicator.colonyManagement";
    private static final String SECTION_REPLICATOR_COLONY_INCOME = "replicator.colonyIncome";
    private static final String SECTION_REPLICATOR_EXPEDITIONS = "replicator.expeditionWarnings";
    private static final String SECTION_REPLICATOR_MARKET_GATE = "replicator.marketSyncGate";
    private static final String SECTION_PING = "net.sendPing";
    private static final String SECTION_LINK_SUPERVISION = "net.linkSupervision";
    private static final String SECTION_RECONNECT = "net.reconnectGrace";
    private static final String SECTION_PORT_MAPPER = "net.portMapper";
    private static final String SECTION_FLUSH_OUTBOUND_POST = "net.flushOutbound.post";
    /**
     * Per-message-type section keys, precomputed so the inbound drain never concatenates a string:
     * indexed by {@link CoopMessages.Type#ordinal()}.
     */
    private static final String[] SECTION_BY_MESSAGE_TYPE = buildMessageTypeSections();

    private static String[] buildMessageTypeSections() {
        CoopMessages.Type[] types = CoopMessages.Type.values();
        String[] names = new String[types.length];
        for (int i = 0; i < types.length; i++) {
            names[i] = "msg." + types[i].name();
        }
        return names;
    }

    private final CoopNetService service;
    private final CoopSessionState sessionState;
    private final LongSupplier clockMillis;
    private long nextPingAtMillis;
    private boolean startupConfigChecked;
    /** Phase 31: whether the game-version refusal has already produced its marker and dialog. */
    private boolean gameVersionRefusalRaised;
    private boolean memoryConfigWarningLogged;
    private boolean lobbyHelloSent;
    /**
     * R2b: the encryption-mismatch feed line and doctor marker have been written for this launch.
     * The transport's flag is latched for the launch too, but the pump also needs a one-shot guard
     * across the frames between the flag being set and the box it rides on being re-armed.
     */
    private boolean encryptionMismatchReported;
    /** 0.4.1: one line per session when a guest shows up wearing this install's player id. */
    private boolean guestIdentityCollisionLogged;
    private boolean handshakeManifestSent;
    private boolean seedLockRequestSent;
    private boolean channelWasConnected;
    /**
     * Phase 20.6 HUD only. True when the last transport drop happened while a gameplay session was
     * live, i.e. we are in a 12b reconnect hold rather than a first connect. Set on the disconnect
     * edge and read nowhere else; no replication decision depends on it.
     */
    private boolean peerDroppedAfterLiveSession;
    /**
     * Host: the guest accepted this session's seed lock, i.e. it reached
     * {@link coop.session.CoopJoinPhase#SEED_LOCKED}. The host's own
     * {@link #isGameplaySessionActive()} cannot answer that question - it goes true when the host
     * records its own seed at {@code SEED_LOCK_REQUEST} time, several round trips earlier.
     */
    private boolean guestSeedLockAcked;
    /** Guest: the reject reason a terminal stop is waiting to send; null when none. See tickTerminalStop. */
    private String pendingTerminalStopReason;
    /** When that wait gives up and closes the loop regardless. */
    private long terminalStopDeadlineMillis;
    // ---- Phase 20 red-team state -----------------------------------------------------------------
    /** Shared throttle for every "this could be a packet flood" log line below. */
    private static final long FAILURE_LOG_INTERVAL_MILLIS = 10_000L;
    /** A. A14: frames that threw out of the body, and the next frame one may be logged. */
    private long frameFailureCount;
    private long nextFrameFailureLogAtMillis;
    /** A11: state datagrams that failed to parse/apply, and the next frame one may be logged. */
    private long datagramDecodeFailureCount;
    private long nextDatagramDecodeLogAtMillis;
    /** A6/A9: datagrams whose senderId was not the remote coop player's token. */
    private long datagramSenderMismatchCount;
    private long nextSenderMismatchLogAtMillis;
    private long nextStormSyncWarnAtMillis;
    /**
     * A8: the newest accepted sender stream-time stamp, in the sender's own milliseconds.
     * {@link Long#MIN_VALUE} means "nothing accepted yet", which is the one sample that cannot be
     * bounded -- the two processes' stream clocks start at their own process starts and have no
     * agreed origin, so the first stamp from a peer is definitionally arbitrary.
     */
    private long latestAcceptedSampleMillis = Long.MIN_VALUE;
    private long rejectedSampleStampCount;
    private long nextSampleStampLogAtMillis;
    /** A4: messages refused because the sender had neither a session nor a grace window. */
    private long unprovenPeerAnswersRefused;
    private boolean unprovenPeerRefusalLogged;
    /** B2/C1: the transport's attach counter as of the last frame. */
    private long lastConnectionGeneration;
    private boolean connectionGenerationInitialized;
    /**
     * The generation {@link #consumeConnectionReplaced()} saw replaced this frame, or
     * {@link #NO_CONNECTION_GENERATION} when nothing was. Set only for the frame it happens on.
     */
    private long replacedConnectionGeneration = NO_CONNECTION_GENERATION;
    /**
     * The connection that carried the live session up to the most recent drop edge (net-fix-5), or
     * {@link #NO_CONNECTION_GENERATION}. A message stamped with this generation is the departing
     * partner's last word; a message stamped with anything else came from whoever holds the slot now,
     * which during a reconnect grace window is a socket that has proved nothing.
     *
     * <p>Never cleared once set, and it does not need to be: generations are monotonic, so a value
     * belonging to a dead socket can never match a live one again.
     */
    private long preDropConnectionGeneration = NO_CONNECTION_GENERATION;
    /** B5: the port mapper result version last published to the log and the intel page. */
    private long lastPublishedPortMapperVersion = -1L;
    /** C6: next frame a FLEET_ROSTER_REQUEST may go out. */
    private long nextRosterRequestAtMillis;
    /** C10: wireToken caches, re-derived whenever the id behind them changes. */
    private String cachedSessionId;
    private String cachedSessionToken = "";
    private String cachedLocalPlayerId;
    private String cachedLocalSenderToken = "";
    private String cachedRemotePlayerId;
    private String cachedRemoteSenderToken = "";
    private boolean preSessionCampaignDropWarned;
    private long nextTimeSnapshotAtMillis;
    /**
     * Phase 29 line item (landed with 7b): the FLEET_SNAPSHOT stream is stamped with stream time and
     * consumed by the interpolation buffer, so its cadence is measured in game time — under 2x
     * fast-forward the wall send rate doubles and the buffer keeps the same sample depth.
     */
    private final CoopStreamCadence fleetSnapshotCadence =
            new CoopStreamCadence(FLEET_SNAPSHOT_INTERVAL_MILLIS);
    private long nextGuestSnapshotAtMillis;

    /** Item 2.3: guest whose fleet restore is owed once the session is live, or null. */
    private String pendingGuestRestorePlayerId;
    /**
     * The snapshot that restore refers to, pinned when the guest is accepted. Re-resolving it on the
     * live-session frame would let a different guest's snapshot land if the store moved in between.
     */
    private coop.save.CoopGuestSnapshot pendingGuestRestoreSnapshot;
    /** Guest: this launch adopted the host campaign, so a restore is welcome; cleared on apply. */
    private boolean guestFreshlyAdoptedCampaign;
    private static final int LIVE_SAVE_SYNC_CHUNK_BYTES = 32 * 1024;
    private static final int LIVE_SAVE_SYNC_CHUNKS_PER_FRAME = 2;
    private static final int LIVE_SAVE_SYNC_MAX_CHUNKS = 1024;
    private byte[] outboundSaveSyncZip;
    private String outboundSaveSyncName = "";
    private long outboundSaveSyncTransferId;
    private int outboundSaveSyncNextChunk;
    private int outboundSaveSyncTotalChunks;
    private long nextSaveSyncTransferId = 1L;
    private final java.util.Map<String, IncomingSaveSync> inboundSaveSyncs = new java.util.HashMap<>();

    private static final class IncomingSaveSync {
        final String playerName;
        final long transferId;
        final byte[][] chunks;
        int received;

        IncomingSaveSync(String playerName, long transferId, int totalChunks) {
            this.playerName = playerName;
            this.transferId = transferId;
            this.chunks = new byte[totalChunks][];
        }
    }

    private CoopTimeLock.TimeSnapshot latestTimeSnapshot;
    private final CoopSaveCheckpoint saveCheckpoint = new CoopSaveCheckpoint();
    /**
     * R8.3: which side has saved in the current round, fed by {@code SAVE_STATUS} in both directions.
     * Nothing here touches the coordinated-save protocol — {@code CoopSaveCheckpoint} still orders the
     * guest's autosave; this only makes the fact visible to both players.
     */
    private final CoopSaveStatus saveStatusModel = new CoopSaveStatus();
    /**
     * Phase 29 M1 wire prerequisite: outbound stream stamping, sender-side redundancy, and the
     * receive-side epoch watermark for the UDP state streams. The stream clock advances by campaign
     * dt (0 while paused) at the top of every frame; the watermark and redundancy reset on the
     * session edges in {@link #syncNpcReplication} so a new session's restarted epochs are accepted
     * and no stale section leaks across sessions.
     */
    private final CoopStreamClock streamClock = new CoopStreamClock();
    private final CoopDatagramRedundancy datagramRedundancy = new CoopDatagramRedundancy();
    private final CoopDatagramWatermark datagramWatermark = new CoopDatagramWatermark();
    /**
     * Phase 29 M1: the remote peer's render cursor, shared by the player mirror and every NPC mirror.
     * Fed by every accepted datagram section and set stamp; advanced by campaign dt each frame in
     * {@link #advanceMirrorMotion}; reset on the session edges beside the watermark.
     */
    private final coop.fleet.CoopMotionTimeline motionTimeline = new coop.fleet.CoopMotionTimeline();
    private CoopFleetMirror fleetMirror = new CoopFleetMirror();
    /**
     * Phase 20 M4 roster split: the remote player's last {@code FLEET_ROSTER}, recombined with each
     * UDP tick into the full snapshot the mirror consumes. See {@link coop.fleet.CoopRosterCache}.
     */
    private final coop.fleet.CoopRosterCache rosterCache = new coop.fleet.CoopRosterCache();
    /** Phase 27: additional player mirrors and roster caches keyed by playerId (2nd/3rd guests). */
    private final java.util.Map<String, CoopFleetMirror> extraPlayerMirrors = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, coop.fleet.CoopRosterCache> extraRosterCaches = new java.util.LinkedHashMap<>();
    /** Phase 27: host-cached raw FLEET_ROSTER payloads per guest, replayed to newly joining guests. */
    private final java.util.Map<String, String> lastGuestRosterPayloads = new java.util.LinkedHashMap<>();
    /** Phase 27: known peer names keyed by playerId (populated from LOBBY_STATUS on guests). */
    private final java.util.Map<String, String> peerPlayerNames = new java.util.LinkedHashMap<>();
    /** Phase 27: per-guest reported join phase and ready state on the host. */
    private final java.util.Map<String, coop.session.CoopJoinPhase> guestReportedPhases = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, Boolean> guestReportedReadies = new java.util.LinkedHashMap<>();
    private final java.util.Set<String> guestReadyPendingIds = new java.util.LinkedHashSet<>();
    /** The 16-hex fleet hash of the last roster this side put on the wire; "" means "send one". */
    private String lastSentRosterHash = "";
    /** Types already warned about for exceeding the UDP budget; a 10 Hz stream may log once. */
    private final java.util.EnumSet<CoopMessages.Type> escalationLoggedTypes =
            java.util.EnumSet.noneOf(CoopMessages.Type.class);
    /**
     * Phase 20.1 M2 link supervision: RTT/loss/silence measurement and the UDP-blocked decision. It
     * only ever measures and reports — the TCP socket closing stays the sole disconnect trigger,
     * because a peer in combat or writing a coordinated autosave is legitimately silent for minutes
     * (its pump is not running) and no silence threshold can tell that apart from a dead link.
     */
    private final CoopLinkQuality linkQuality = new CoopLinkQuality();
    /** True once a gameplay session has armed the supervision; drives the session-edge reset. */
    private boolean linkSupervisionArmed;
    /** Whether the state streams are currently wrapped in {@code STATE_DATAGRAM} TCP messages. */
    private boolean stateStreamFallbackActive;
    /**
     * Phase 29 M2 adaptive cadence. The host runs the controller and announces its answer on
     * {@code LINK_STATUS}; the guest never evaluates one and applies what it is told, except that
     * its own TCP fallback pins the floor locally. One decision-maker per link is what keeps both
     * ends sending at the same rate, which is what makes an interpolation delay measured in send
     * intervals mean the same thing on both sides.
     */
    private final CoopCadenceController cadenceController = new CoopCadenceController();
    /** The tier this side's UDP state streams are sending at right now. */
    private CoopCadenceTier stateStreamTier = CoopCadenceTier.DEFAULT;
    /** The tier the peer last announced; the receive-side interval the interpolation delay is sized in. */
    private CoopCadenceTier peerCadenceTier = CoopCadenceTier.DEFAULT;
    /** The interpolation delay currently pushed into {@link #motionTimeline}, in milliseconds. */
    private long interpolationDelayMillis =
            Math.round(coop.fleet.CoopMotionTimeline.DELAY_SECONDS * 1000.0);
    /** Wall clock of the last delay change; the hold half of the delay hysteresis. */
    private long interpolationDelayChangedAtMillis;
    private long nextLinkStatusAtMillis;
    private long nextLinkEvalAtMillis;
    /** The peer's latest {@code LINK_STATUS}; the other half of the UDP-blocked evidence. */
    private CoopMessages.LinkStatus peerLinkStatus;
    private long peerLinkStatusAtMillis;
    private boolean guestDoctorLogged;
    /** Per-kind next-allowed stamp for the campaign feed notices (see {@link #postFeed}). */
    private final java.util.Map<String, Long> feedNextAtMillis = new java.util.HashMap<>();
    /**
     * R2c: the guest's fallback nudge for a {@code SESSION_LOAD} it did not act on. Armed at the
     * message, posted from {@link #advanceFrame} once the player has had time to load.
     */
    private final coop.save.CoopSessionLoadReminder sessionLoadReminder =
            new coop.save.CoopSessionLoadReminder();

    // ---- Phase 20.2 reconnect grace / 20.3 port mapper ------------------------------------------
    private final CoopReconnectCoordinator reconnect;
    private final coop.ui.CoopDialogController reconnectDialogs =
            new coop.ui.CoopDialogController("reconnect", this::nowMillis);

    // ---- Phase 21 lobby --------------------------------------------------------------------------
    /** How often the host re-sends {@code LOBBY_STATUS} even when nothing changed. */
    private static final long LOBBY_STATUS_INTERVAL_MILLIS = 1_000L;
    /**
     * Consecutive frames with no campaign UI before the lobby gate gives up and releases itself.
     * Sixty frames is about a second at the engine's frame rate, which is long enough that a load
     * frame or a between-screens null read cannot trip it.
     */
    private static final int LOBBY_NO_UI_RELEASE_FRAMES = 60;
    /** Host-authoritative roster; on the guest, the mirror of the host's. */
    private final coop.session.CoopLobbyRoster lobbyRoster = new coop.session.CoopLobbyRoster();
    /** Inbound messages the pre-drain pulled off the transport but left for {@link #drainInbound()}. */
    private final java.util.ArrayDeque<DeferredInbound> deferredInbound = new java.util.ArrayDeque<>();
    /**
     * "No connection generation". Deliberately not 0: the transport's counter starts there, and a
     * sentinel a real value can equal is a comparison that silently passes.
     */
    private static final long NO_CONNECTION_GENERATION = Long.MIN_VALUE;
    /** net-fix-2 counters: pre-drop messages the grace window let through, and ones it discarded. */
    private long preDropMessagesApplied;
    private long preDropMessagesDiscarded;
    /**
     * S4-I (2026-09-14): reliable one-shots that reached the grace gate from the connection that has
     * not proved itself yet, held rather than dropped until that same connection completes a resume.
     *
     * <p>The live failure: the host queues {@code SESSION_RESUME_ACCEPT}, resumes, and replays what
     * the guest never acknowledged — and the replay reached the guest one millisecond <em>before</em>
     * the accept, so the gate below dropped a {@code CREDITS_GRANT} as unproven-peer traffic. Nothing
     * retried it while the link was up and the host's unacked entry never cleared. The sender-side
     * ordering fix ({@code CoopPeerLink#enqueueAheadOfSessionTraffic}) is what stops that particular
     * ordering; this buffer is what makes the gate stop <em>losing facts</em> for every other
     * ordering, including held session traffic the write gate flushes behind the accept.
     *
     * <p>Not a security hole: an entry is dispatched only if the exact connection generation it
     * arrived on goes on to complete the resume exchange — which runs the host's password gate and
     * the guest's session-id check. Anything else is discarded, loudly. Bounded by
     * {@link #MAX_GRACE_BUFFERED_INBOUND} so a stranger hammering the socket cannot grow the heap.
     */
    private final java.util.ArrayDeque<DeferredInbound> graceBufferedInbound =
            new java.util.ArrayDeque<>();
    /**
     * Cap on {@link #graceBufferedInbound}. Newest-refused rather than oldest-evicted: the entries
     * already held came in first and are the likelier partner traffic, so a flood must not be able to
     * push them out.
     */
    static final int MAX_GRACE_BUFFERED_INBOUND = 256;
    /** How many buffered-at-the-gate messages were released by a resume this session (S4-I). */
    private long graceBufferedReleased;
    /** How many were thrown away instead: cap, foreign generation, or a window that never resumed. */
    private long graceBufferedDiscarded;
    /**
     * The connection generation of the message {@link #dispatchOneInbound} is currently running, so a
     * handler can ask "which socket am I answering" without every handler signature growing a
     * parameter it does not use. Valid only inside a dispatch; {@link #NO_CONNECTION_GENERATION}
     * outside one.
     */
    private long dispatchingConnectionGeneration = NO_CONNECTION_GENERATION;
    /**
     * 0.1.1 reliable delivery, receiver half: the envelope seqs of reliable one-shots this side has
     * applied, per sender. The sender replays anything it has not heard about after a resume, so a
     * message that <em>did</em> land before the socket died arrives a second time; without this set
     * that replay pays a gift twice or books a purchase twice.
     *
     * <p>Session-scoped: cleared by {@link #endSessionAfterDrop()} and nowhere else, so a resume —
     * which is the same session, and whose whole point is that these ids still mean something —
     * keeps them.
     */
    private final java.util.Map<String, java.util.LinkedHashSet<Long>> appliedReliableSeqs =
            new java.util.LinkedHashMap<>();
    /**
     * Per-sender cap on {@link #appliedReliableSeqs}, oldest evicted first. Generous: the window a
     * duplicate can arrive in is one resume replay, which is bounded by
     * {@code CoopPeerLink.MAX_UNACKED_MESSAGES}, so this is twice the worst case the sender can
     * produce.
     */
    private static final int MAX_APPLIED_RELIABLE_SEQS = 2048;
    /** Seqs acknowledged at the end of this frame's drain, per sender; see {@link #flushReliableAcks}. */
    private final java.util.Map<String, java.util.List<Long>> pendingReliableAcks =
            new java.util.LinkedHashMap<>();
    /** How many replayed reliable messages the dedup above has swallowed this session. */
    private long reliableDuplicatesDropped;
    /**
     * net-fix-7: every snapshot type this pump has forced a producer to re-send after the transport's
     * queue cap discarded one. Bounded by the number of message types, and read by tests — the forced
     * resend itself is a hash reset inside a producer and has no other observable edge.
     */
    private final java.util.EnumSet<CoopMessages.Type> overflowSnapshotResendsForced =
            java.util.EnumSet.noneOf(CoopMessages.Type.class);
    private final coop.ui.CoopDialogController lobbyDialogs =
            new coop.ui.CoopDialogController("lobby", this::nowMillis);
    private final coop.ui.CoopDialogController connectingDialogs =
            new coop.ui.CoopDialogController("connecting", this::nowMillis);
    private coop.ui.CoopLobbyDialog lobbyDialog;
    private coop.ui.CoopConnectingDialog connectingDialog;
    /** Wall clock of the frame this client's lobby opened; the "released after n s" log reads it. */
    private long lobbyOpenedAtMillis;
    private boolean lobbyOpenLogged;
    /** True when the release that is running came from the host's confirm-guarded override. */
    private boolean lobbyStartAnyway;
    /** Host: coalescing key for {@code LOBBY_STATUS}; a frame that changes nothing sends nothing. */
    private String lastLobbyStatusKey;
    private long nextLobbyStatusAtMillis;
    /** Host: the phase the guest last reported over {@code READY_STATE}. */
    private coop.session.CoopJoinPhase guestReportedPhase;
    /** Host: the ready value that came with it, and whether it still has to be applied. */
    private boolean guestReportedReady;
    private boolean guestReadyStatePending;
    /** Guest: the local Ready toggle. Revocable at any time before release. */
    private boolean guestReadyRequested;
    /** Guest: change detection for {@code READY_STATE}; cleared on every disconnect edge. */
    private coop.session.CoopJoinPhase lastSentJoinPhase;
    private Boolean lastSentReady;
    /** Guest: when the current connect attempt started, for the elapsed counter and the timeout. */
    private long guestConnectStartedAtMillis;
    /** Guest: the player pressed Cancel on the connecting dialog; no more join UI this connection. */
    private boolean guestJoinCancelled;
    /**
     * Seam for the Phase 21 desync dialogs: when one of them owns the failure — seed lock, mod
     * mismatch, resume reject — the connecting dialog steps aside instead of showing a second,
     * weaker version of the same message. Always the pump's own live predicate
     * ({@link #desyncOwnsReason}); the field exists so the check reads as one seam.
     */
    private java.util.function.Predicate<String> desyncOwnsFailure = this::desyncOwnsReason;

    // ---- Phase 21 desync dialogs ------------------------------------------------------------------
    /**
     * The one that outranks the lobby and the connecting screen and yields only to reconnect
     * (see {@link coop.ui.CoopDialogArbiter}).
     */
    private final coop.ui.CoopDialogController desyncDialogs =
            new coop.ui.CoopDialogController("desync", this::nowMillis);
    /**
     * The classified reason the dialog on screen is about, or null when none is up. Also what the HUD
     * reads to say the {@code COOP-*} code out loud, and what {@link #desyncOwnsReason} matches the
     * connecting dialog's raw failure text against.
     */
    private coop.ui.CoopDesyncReason desyncReason;

    // ---- in-game log markers ----------------------------------------------------------------------
    /**
     * The note box for a log marker: the lowest-ranked coop dialog, and the only one that is safe to
     * simply never show. The marker line is already in the log by the time this is asked for.
     */
    private final coop.ui.CoopDialogController markDialogs =
            new coop.ui.CoopDialogController("mark", this::nowMillis);
    /** Interactive partner battle reinforcement prompt (up to coop.allyJoinRange su). */
    /** Item 2.5: the post-battle wreck-recovery prompt, ranked just under the marker dialog. */
    private final coop.ui.CoopDialogController allyRecoveryDialogs =
            new coop.ui.CoopDialogController("ally-recovery");
    /** Armed when a battle result names recoverable wrecks; shown on the first frame the arbiter allows. */
    private coop.ui.CoopAllyRecoveryDialogPlugin pendingWreckRecovery;
    private final coop.ui.CoopDialogController allyJoinDialogs =
            new coop.ui.CoopDialogController("allyJoin", this::nowMillis);
    private final coop.ui.CoopDialogController chatDialogs =
            new coop.ui.CoopDialogController("chat", this::nowMillis);
    private final coop.ui.CoopDialogController tradeDialogs =
            new coop.ui.CoopDialogController("trade", this::nowMillis);
    /**
     * R5: the two halves of a PvP duel invitation - the host's hull picker and the guest's
     * accept/decline prompt. Separate controllers because they are two different questions asked on
     * two different machines, and they rank next to the ally join they resemble.
     */
    private final coop.ui.CoopDialogController pvpSetupDialogs =
            new coop.ui.CoopDialogController("pvpSetup", this::nowMillis);
    private final coop.ui.CoopDialogController pvpInviteDialogs =
            new coop.ui.CoopDialogController("pvpInvite", this::nowMillis);
    /** The host's outstanding offer, and the guest's pending one, with their expiry. */
    private final coop.pvp.CoopPvpInviteLedger pvpInvites = new coop.pvp.CoopPvpInviteLedger();
    /** The host's two hull picks, held for the launch that happens after the guest accepts. */
    private String pvpHostMemberId = "";
    private String pvpGuestMemberId = "";
    /** Offer ids are per session; a counter keeps two offers in one session distinct. */
    private long pvpInviteSeq;
    /** One feed line when an outstanding offer expires, not one per frame. */
    private boolean pvpExpiryNotified;
    /** R5: the duel's result screen, drawn over the arena by the combat plugin. */
    private final coop.combat.live.CoopPvpCombatOverlay pvpOverlay =
            new coop.combat.live.CoopPvpCombatOverlay();
    /** True once a training duel has shown a combat frame; the campaign frame is then the return. */
    private boolean pvpAuthoritySawCombatFrame;
    /** When the session was armed for a duel that has not produced a battle yet; 0 when none. */
    private long pvpArmedAtMillis;
    /** How long an armed duel may wait for its combat frame before the arm is released. */
    private static final long PVP_ARM_TIMEOUT_MILLIS = 15_000L;
    /** Baldur's Gate 3-style live dialog spectator window (auto-pulls partner into Host/Guest dialogs). */
    private final coop.ui.CoopDialogController dialogSpectatorDialogs =
            new coop.ui.CoopDialogController("dialogSpectator", this::nowMillis);
    /**
     * R6.4: the partner fleet cards window. A controller rather than a direct
     * {@code showInteractionDialog} because the observer's own window has to be torn down first and
     * the engine may refuse the new dialog for a frame while it does.
     */
    private final coop.ui.CoopDialogController partnerFleetCardsDialogs =
            new coop.ui.CoopDialogController("partnerFleetCards", this::nowMillis);
    private final coop.ui.CoopDialogSpectatorState dialogSpectatorState =
            new coop.ui.CoopDialogSpectatorState();
    private Object localSpectatedDialogRef;
    private String localSpectatedDialogId = "";
    private long localSpectatedDialogSeq;
    private String lastDialogSyncStructuralKey = "";
    private String lastDialogSyncWireKey = "";
    private long nextDialogSyncAtMillis;
    private long nextDialogHeartbeatAtMillis;
    /**
     * R6.1: the native read-only observation window, or null when the reproduced window owns the
     * slot. Tracked separately from {@link #dialogSpectatorDialogs} because the native window is not
     * our plugin in the slot the engine picked — it is the engine's own plugin wearing our wrapper —
     * so the controller's "is it still the plugin we asked for" test cannot drive it.
     */
    private coop.ui.CoopDialogSpectatorNativePlugin nativeWatchDialog;
    /** The last remote dialog we told the feed had no native target, so it is said once per dialog. */
    private String nativeWatchFallbackNotedFor = "";
    /**
     * A remote dialog the engine opened and then took away on its own. Not retried: a plugin that
     * dismisses itself on open would otherwise be reopened — and its rules re-fired — every frame.
     */
    private String nativeWatchRefusedDialog = "";
    private final coop.combat.CoopAllyReinforceCoordinator allyReinforce =
            new coop.combat.CoopAllyReinforceCoordinator();
    private final coop.combat.live.CoopLiveCombatSession liveCombatSession =
            new coop.combat.live.CoopLiveCombatSession();
    private coop.combat.live.CoopLiveCombatAuthority liveCombatAuthority;
    private coop.combat.live.CoopLiveCombatClient liveCombatClient;
    private long liveCombatUdpEpoch;
    private boolean liveCombatClientSawCombatFrame;
    private com.fs.starfarer.api.campaign.BattleAPI lastOfferedBattle;
    /**
     * R5-2 M3: the battle each mirror owner was last offered, keyed by that owner. The pre-R5
     * single field stopped the whole scan after the first battle, so with two guests the first
     * mirror consumed the only invitation; a per-player gate asks each of them once.
     */
    private final java.util.Map<String, com.fs.starfarer.api.campaign.BattleAPI>
            lastOfferedBattleByPlayer = new java.util.LinkedHashMap<>();
    /**
     * Host side drop-in: when the next attempt to put a partner mirror's hulls into the local
     * simulation is allowed. Once a second, never once a frame — the spawn itself is idempotent, but
     * walking the reserves and the location on every 60 Hz frame is not free.
     */
    static final long MIRROR_DEPLOY_RETRY_MILLIS = 1000L;
    private long nextMirrorDeployAtMillis;
    /** One INFO line per battle saying what the first deploy attempt saw, so a silent no-op shows. */
    private boolean mirrorDeployAttemptLogged;
    /**
     * The invitation the local player last answered. An {@code ALLY_JOIN_RESULT} quoting a different
     * offer is a leftover from an earlier battle and must not close the current prompt or overwrite
     * the line the player is reading.
     */
    private String lastAllyJoinOfferId = "";
    private coop.trade.CoopTradeSession activeTradeSession;
    /**
     * The engine half of {@link #activeTradeSession}: validates and applies this client's side and
     * journals it for a rollback. Rebuilt with the session, because the journal must never straddle
     * two trades.
     */
    private coop.trade.CoopTradeTransfer activeTradeBridge;
    /**
     * Sessions a new trade replaced whose ABORT the partner has not acknowledged yet. They no longer
     * own the dialog, but their abort frame is still owed, so the retransmission tick keeps repeating
     * it for them (bounded: see {@link coop.trade.CoopTradeSession#MAX_PHASE_REPEATS}).
     */
    private final java.util.List<coop.trade.CoopTradeSession> retiredTradeSessions = new java.util.ArrayList<>();
    /** How often an unacknowledged trade phase frame is repeated while the partner stays silent. */
    static final long TRADE_RESEND_INTERVAL_MILLIS = 1_500L;
    /** How long the pump waits between "anything to repeat?" checks when nothing is owed. */
    static final long TRADE_IDLE_POLL_MILLIS = 500L;
    private long nextTradeResendAtMillis;
    /**
     * The marker itself: the per-session counter, both log lines, the partner's copy and the HUD
     * acknowledgement. Every seam is a bound {@code this::} reference rather than a lambda over a
     * field, because the fields below it are not assigned yet when this initialiser runs.
     */
    private final coop.mark.CoopMarkService markService = new coop.mark.CoopMarkService(
            this::markRole,
            this::markSessionId,
            this::markSeq,
            this::nowMillis,
            this::markSend,
            this::markWorld,
            coop.ui.CoopHudNotice::show,
            this::requestMarkNoteBox);
    /** The session the marker counter is counting for; a new one resets it. */
    private String markSessionKey = "";

    // ---- Phase 21 session stats -------------------------------------------------------------------
    /** Host broadcast cadence; the same 30 s the guest snapshot uses, for the same reason. */
    private static final long STATS_BROADCAST_INTERVAL_MILLIS = 30_000L;
    /** How often the host samples positions, systems and the day count. Once a second is free. */
    private static final long STATS_SAMPLE_INTERVAL_MILLIS = 1_000L;
    private static final long STATS_NET_WORTH_INTERVAL_MILLIS = 30_000L;
    /** The live tally; loaded from the save on first use. See {@link #sessionStats()}. */
    private coop.stats.CoopSessionStats sessionStats;
    private long nextStatsSampleAtMillis;
    private long nextStatsBroadcastAtMillis;
    private long nextStatsNetWorthAtMillis;

    // ---- R4-2 world fingerprint -------------------------------------------------------------------
    /**
     * How often each side samples the shared campaign and sends {@code WORLD_FINGERPRINT}. Long
     * enough that NPC population churn is the only noisy input, short enough that a missing colony
     * is found in the same play session.
     */
    private static final long WORLD_FINGERPRINT_INTERVAL_MILLIS =
            coop.desync.CoopWorldSnapshot.CAPTURE_INTERVAL_MILLIS;
    private long nextWorldFingerprintAtMillis;
    /** The session the monitor's three-strike latch belongs to; a new session starts clean. */
    private String worldFingerprintSessionId;
    private final coop.desync.CoopWorldFingerprintMonitor worldFingerprintMonitor =
            new coop.desync.CoopWorldFingerprintMonitor();
    /**
     * R8.8: the component of the last reported divergence, or {@code ""} once a matching sample has
     * healed it. The Coop Session page shows its repair button only while this is set; the monitor's
     * own throttle decides what goes to the log, not whether the button exists.
     */
    private volatile String lastDesyncComponent = "";
    /** Wall clock of that report, for the page's "how long ago" and for the log. */
    private volatile long lastDesyncAtMillis;

    // ---- ally economy panel -----------------------------------------------------------------------
    /**
     * How often each side samples its own fleet for the partner's panel. Two seconds is the rate the
     * panel was asked for: fast enough that a purchase shows up while the player is still looking at
     * the trade screen, slow enough that the message is lost in the noise of the state streams.
     */
    private static final long ALLY_ECONOMY_INTERVAL_MILLIS = 2_000L;
    private long nextAllyEconomySendAtMillis;
    /**
     * The partner's last sample, already formatted into the panel record (name, readings, local
     * arrival clock). Null outside a session, and reset by {@link #tickAllyEconomy} whenever the
     * session goes away — the next sample describes a different fleet.
     */
    private coop.ui.CoopAllyEconomy partnerEconomy;

    // ---- R8.1 / R8.2: the partner's mark and the partner's whereabouts ---------------------------

    /** How long a {@link #partnerWhere()} answer is reused by the HUD's 10 Hz tick. */
    private static final long PARTNER_WHERE_REFRESH_MILLIS = 1_000L;

    /**
     * The last spot the partner marked, or null. Kept until {@link coop.ui.CoopMapMark#TTL_MILLIS}
     * runs out and cleared on a session change - a mark from the previous session points at a place
     * the next partner has never been.
     */
    private CoopMessages.MapMark partnerMark;
    private long partnerMarkReceivedAtMillis;
    /** Cached {@link #partnerWhere()}: the HUD asks ten times a second, the mirror is read once. */
    private coop.ui.CoopPartnerWhere partnerWhereCache;
    private long partnerWhereComputedAtMillis;
    /** The one-time F10 hint; a feature a player cannot discover is a feature they report as broken. */
    private boolean mapMarkHotkeyHintPosted;

    /** Day count carried out of the save, so a reload does not freeze the monotonic gauge. */
    private float statsDayOffset;
    /** {@code getTimestamp()} at the first sample after a load; 0 means "not taken yet". */
    private long statsBaseTimestamp;
    /** Distance anchors: {x, y, valid}. Primitive arrays because there are exactly two of them. */
    private final float[] hostTrack = new float[3];
    private final float[] guestTrack = new float[3];
    /** Last containing-location id per player, so a jump resets the anchor instead of counting. */
    private final java.util.Map<String, String> lastLocationIds = new java.util.HashMap<>();
    /** Campaign day the colonies-held gauge was last taken on; negative means never. */
    private float lastColonyCountDay = -1f;
    /** The peer's id, remembered across the disconnect that clears it; drives the "away" column. */
    private String lastRemotePlayerId = "";
    /** Fleet-member id to {@code name|hullClass}, captured when a coop battle starts. */
    private final java.util.Map<String, Hull> preBattleRoster = new java.util.LinkedHashMap<>();
    /** True between a battle concluding and the first frame with no screen open to diff on. */
    private boolean shipLossDiffPending;
    /**
     * R9.4: the engaged fleets' hulls at battle start - fleet id to member id to the hull's base
     * value - so the ordinary-loot split can price what the battle destroyed. Empty outside a battle.
     */
    private final java.util.Map<String, java.util.Map<String, Long>> preBattleEnemyHulls =
            new java.util.LinkedHashMap<>();
    /**
     * R9.4: the partner's fleet was pulled into <em>this</em> client's battle as an ally, so the loot
     * policy applies to it. Set when {@code ALLY_BATTLE_JOIN} goes out, consumed at the battle's end.
     */
    private boolean allyJoinedLocalBattle;
    /** R9.4: the loot split armed by a concluded local battle, waiting for the salvage UI to close. */
    private boolean lootSplitPending;
    private boolean lobbyNoUiReleaseLogged;
    /** Consecutive lobby frames with no campaign UI to show the gate on; see {@link #tickLobby()}. */
    private int lobbyNoUiFrames;
    /** Wall clock of the last SAVE_CHECKPOINT sent or received; exemption (b) of the death rule. */
    private long lastSaveCheckpointAtMillis;
    /**
     * 0.1.1: the thread that notices this player quitting to the menu, or null while no gameplay
     * session is live. Started and stopped on the session-active edge in
     * {@link #tickSessionLeaveWatchdog()} rather than being kept alive for the process: there is
     * nothing to report outside a session, and a thread polling the engine's state for a mod that
     * currently has no partner is a thread that exists for no reason.
     */
    private CoopSessionLeaveWatchdog leaveWatchdog;
    /** Mirrors the watchdog's lifetime so the edge is one boolean rather than a null check. */
    private boolean leaveWatchdogArmed;
    /**
     * 0.1.1: the partner said {@code SESSION_LEAVE}, so the next drop edge owes no grace window.
     * Consumed at that edge — it describes one departure and must never survive into a later
     * session's link blip, where refusing the grace would end a session the players could have kept.
     */
    private boolean partnerLeftDeliberately;
    /**
     * R2: guests the host has just kicked, by player id, until the drop edge that reports them.
     *
     * <p>The transport reports every proven link that went away through the same queue, so without
     * this a kick in a multi-guest session opened a per-peer reconnect grace for the guest it had just
     * thrown out and let their resume walk straight back into the held slot. Concurrent because the
     * kick runs on the intel screen's thread and the drain on the campaign thread.
     */
    private final java.util.Set<String> kickedPeerIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 0.1.1: one leave per process; the watchdog latches too, this covers the onGameLoad path. */
    private boolean sessionLeaveSent;
    /** Log-once flag for traffic dropped while an unproven peer is on the line during a grace window. */
    private boolean graceTrafficDropWarned;
    /** Host: the router mapping negotiated for this session's port, or null when not hosting. */
    private CoopPortMapper portMapper;
    private boolean portMapperReportLogged;
    private java.util.function.IntFunction<CoopPortMapper> portMapperFactory;
    /** Guest: what it dialled, so the connection-doctor block can name it. */
    private String guestConnectHost = "";
    private int guestConnectPort;

    // ---- Phase 20.4 lobby password ---------------------------------------------------------------
    /**
     * Reject text for a failed password. Deliberately says nothing about which half was wrong and
     * never quotes the attempt: the log line and the wire both carry the same three words.
     */
    static final String LOBBY_REJECT_PASSWORD = "password rejected";
    /**
     * What the guest's HUD says after that reject (F4). The wire reason plus the only thing the
     * player can actually do about it, because the password is fixed at launch.
     */
    static final String LOBBY_REJECT_PASSWORD_HELP =
            LOBBY_REJECT_PASSWORD + ", relaunch with the host's password";
    /**
     * The configured lobby password, "" for none. Read once per pump: it is a launch-time setting,
     * and re-reading it mid-session would let a property change split the two ends of a live lobby.
     */
    private String lobbyPassword = readLobbyPassword();
    /** Host: the nonce of the challenge currently outstanding, or null. No session slot is held. */
    private String pendingLobbyNonce;
    /** Guest: whether this connection was ever challenged, so a password with no gate is reported. */
    private boolean lobbyChallengeSeen;
    /** Guest: one warning per pump for "you set a password and the host does not want one". */
    private boolean lobbyPasswordUnusedWarned;
    /** Source of the challenge nonces; the same 64-bit width the UDP path challenge uses. */
    private final java.security.SecureRandom lobbyNonceSource = new java.security.SecureRandom();

    /** This save's stable player id; see {@link #adoptStableLocalPlayerId()}. */
    private Supplier<String> storedLocalPlayerIdSupplier = CoopSeedSync::currentLocalPlayerId;
    private Consumer<String> localPlayerIdStore = CoopSeedSync::storeLocalPlayerId;
    /**
     * This <em>install's</em> id — the one that decides identity (0.4.1). A seam like the save's pair
     * so a headless test can drive both launches of "the same install" without an engine.
     */
    private Supplier<String> installPlayerIdSupplier = CoopPlayerIdentity::readStored;
    private Consumer<String> installPlayerIdStore = CoopPlayerIdentity::store;

    // ---- Phase 20.6 session intel ----------------------------------------------------------------
    /**
     * Feed behind the "Coop Session" intel page. Owned by the pump because everything the page shows
     * is something the pump already computes for {@code LINK_STATUS}, the connection doctor or the
     * feed banners; the page itself holds no state (see {@link coop.ui.CoopSessionIntel}).
     */
    private final coop.ui.CoopSessionIntelFeed intelFeed = new coop.ui.CoopSessionIntelFeed();
    /**
     * Phase 28 milestone 2: this campaign's host-authoritative policy. The lambda reads the role
     * live rather than capturing it, because a pump is built before the role is decided (a host
     * started from the sector-memory flags is {@code NONE} for its first frames).
     */
    private final coop.config.CoopOptionsPolicy optionsPolicy =
            new coop.config.CoopOptionsPolicy(this::isPolicyAuthority);
    /**
     * The policy version the peer has been told about, or -1 when it has been told nothing on this
     * session. Reset on both session edges and on a resume, which is what makes the establish and
     * resume broadcasts fall out of the same one comparison instead of needing their own call sites.
     */
    private int lastSentOptionsVersion = -1;
    /** The policy version this client last posted a feed line for; -1 before the first read. */
    private int lastAnnouncedOptionsVersion = -1;
    /**
     * Guest: the policy version this client has already acknowledged with {@code OPTIONS_APPLIED},
     * or -1 when it has acknowledged nothing on this session. Reset on the session edge so a
     * returning guest re-acknowledges rather than leaving the host pending forever.
     */
    private int lastSentOptionsAppliedVersion = -1;
    /**
     * Assigned in the constructor rather than inline so it shares the pump's injected clock: the
     * Phase 15 mirror freeze compares a mark stamped with {@code clockMillis} against a timeout
     * measured inside {@code applySet}, and two different clocks there would silently break it.
     */
    private CoopFleetMirrorRegistry npcFleetRegistry;
    private final CoopNpcFleetSuppressor npcFleetSuppressor = new CoopNpcFleetSuppressor();
    private final CoopBarGenerationSuppressor barGenerationSuppressor = new CoopBarGenerationSuppressor();
    private final CoopNpcFleetReplicator npcFleetReplicator;
    private final CoopBaseAuthority baseAuthority;
    private CoopSlipstreamAuthority slipstreamAuthority;
    private CoopWreckAuthority wreckAuthority;
    private CoopEncounterAuthority encounterAuthority;
    private CoopGuestEncounterTrigger guestEncounterTrigger = new CoopGuestEncounterTrigger();
    private final CoopLightWorld lightWorld;
    private final CoopStormWorld stormWorld;
    private CoopStormAuthority stormAuthority;
    private String stormBridgeSessionId;
    private String stormReplicationSessionId;
    private java.util.function.Predicate<String> lightClaimAvailable;
    private String lightBridgeSessionId;
    private Object lightBridgeOwner;
    private final CoopLightMessageHold lightMessageHold = new CoopLightMessageHold();
    private CoopLightAuthority lightAuthority;
    /**
     * Session-scoped, not link-scoped: true from the first connect of a co-op session until that
     * session is really over, <em>through</em> a reconnect grace window. See
     * {@link #syncNpcReplication()} for why a held drop is not a session edge.
     */
    private boolean npcReplicationStreaming;
    /** Link-scoped twin of {@link #npcReplicationStreaming}: true exactly while the link is up. */
    private boolean npcLinkStreaming;
    private boolean baseReplicationStreaming;
    private boolean slipstreamReplicationStreaming;
    private boolean wreckReplicationStreaming;
    private boolean encounterReplicationStreaming;
    private boolean lightReplicationStreaming;
    private boolean stormReplicationStreaming;
    private boolean barSuppressionArmed;
    private String lastNpcDebug;
    /** Guest-side pre-check for the diagnostics dump: -1 means "nothing seen yet, always build". */
    private int lastNpcMirrorCount = -1;
    private int lastNpcMirrorIdsHash;
    private long nextNpcProbeAtMillis;
    private final CoopInteractionGate interactionGate = new CoopInteractionGate();
    private final CoopBattleBridge battleBridge;
    private coop.campaign.CoopBountyAuthority bountyAuthority;
    private boolean bountyReplicationStreaming;
    private coop.campaign.CoopStorySyncAuthority storyAuthority;
    private boolean storyReplicationStreaming;
    private final CoopNpcThreatWatcher npcThreatWatcher;
    private final CoopBattleResultReconciler battleResultReconciler;
    /**
     * Phase 33: {@code ALLY_BATTLE_RESULT} ledger ids already applied to the local fleet, oldest
     * first. {@link coop.combat.CoopAllyLossApplier} is idempotent on its own - a second pass finds
     * the destroyed ships gone and the survivors already at the reported numbers - but idempotent is
     * not the same as free: the second pass would still post a second banner and a second feed line
     * naming losses the player already read about. The ledger stops it a step earlier.
     *
     * <p>A duplicate can only arrive inside one session, so this is not saved, and the ring is the
     * same shape and size as the credit ledger's for the same reason.
     */
    private final java.util.Set<String> appliedAllyLedgerIds = new java.util.LinkedHashSet<>();
    /** How many applied ally ledger ids to remember; see {@link #appliedAllyLedgerIds}. */
    static final int ALLY_LEDGER_CAPACITY = 512;
    /**
     * Phase 33 test seam: the owner's real fleet as {@link coop.combat.CoopAllyLossApplier} needs it.
     * The production value reads {@code Global.getSector().getPlayerFleet()}; a test hands in a fake
     * so the real applier still runs and the assertions are about what it was asked to do.
     */
    private Supplier<coop.combat.CoopAllyLossApplier.PlayerFleetOps> allyFleetOps =
            CoopNetPump::localPlayerFleetOps;
    private final CoopCampaignReplicator campaignReplicator;
    /** Phase 17: watches the local player fleet for the vanilla wipe respawn's object swap. */
    private final CoopRespawnNotifier respawnNotifier = new CoopRespawnNotifier();
    private String localInteractionEntityId;
    /** Native light dialogs wait for a claim before opening; ordinary dialogs remain optimistic. */
    private String lightPreclaimEntityId;
    private String lightPreclaimToken;
    private String localLightInteractionToken;
    private long lightPreclaimTouchedAt;
    private long lightPreclaimNextSendAt;
    private String lastBlockedEntityName;
    /** Phase 30 bridge lever: a guest-side screen-level pause intent asserted by the agent bridge. */
    private boolean bridgePauseIntent;
    /** Phase 18: the local claim the host rejected, until its dialog is actually closed. */
    private final CoopRejectTracker rejectTracker = new CoopRejectTracker();
    /** Phase 20 M6: the guest's own unanswered-claim timer (the "waiting for the host" notice). */
    private final coop.interaction.CoopClaimWaitTracker claimWaitTracker =
            new coop.interaction.CoopClaimWaitTracker();
    /**
     * Phase 18 debug lever ({@link CoopDebug#INTERACTION_DELAY_PROPERTY}): inbound claims held on
     * the host until their release stamp. Empty and untouched unless the property is set.
     */
    private final ArrayDeque<DelayedInteractionClaim> delayedInteractionClaims = new ArrayDeque<>();
    private final Supplier<CoopHandshakeManifest> manifestSupplier;
    private final BooleanSupplier ironModeSupplier;
    private final Supplier<CoopSeedSync.SeedData> hostSeedSupplier;
    private final Supplier<String> sectorFingerprintSupplier;
    private final Supplier<String> sectorSeedStringSupplier;
    private final Supplier<String> storedCampaignIdSupplier;
    private final Consumer<String> campaignIdStore;
    private final BooleanSupplier adoptCampaignIdSupplier;
    /**
     * Burns the adopt-campaign consent at the moment it is acted on (net-fix-10). The gesture is a
     * system property, and a new pump is built on every game load, so without this one
     * {@code -Dcoop.adoptCampaignId=true} silently re-adopted the host's campaign id onto every
     * further save loaded from the main menu in the same process.
     */
    private final Runnable adoptCampaignIdConsumer;
    private final Supplier<String> canonicalFingerprintSupplier;
    private final BooleanSupplier priorCoopSessionSupplier;
    private final CoopTimeLock timeLock;
    private final CoopSharedPauseCoordinator pauseCoordinator = new CoopSharedPauseCoordinator();
    /**
     * The last pause banner this client posted to the feed. A repeated guest screen heartbeat carries
     * the same description, so the signature being unchanged is exactly "nothing new to say".
     */
    private String lastPostedPauseBanner = "";
    /** Amber, the same colour the HUD uses for a paused world: the feed line explains that colour. */
    private static final java.awt.Color PAUSE_FEED_COLOR = new java.awt.Color(255, 215, 120);
    /**
     * Phase 7b: forces vanilla's toggle fast-forward mode + the shared 2x multiplier for the life of
     * the session, and owns the field write that mirrors the host's fast-forward onto the guest.
     * Constructing it touches no engine state; it resolves its handles lazily on first enforcement.
     */
    private final CoopFastForwardLock fastForwardLock = new CoopFastForwardLock();
    /**
     * Phase 7c: guest-side campaign-clock drift reconciler. Owns every write to the campaign clock
     * (cal + the cached timestamp field) and nothing else — in particular it never touches the dt
     * handed to {@code streamClock.advance} or {@link #advanceMirrorMotion}, which would couple it to
     * the Phase 29 M1 motion pipeline. Constructing it touches no engine state; the timestamp handle
     * resolves lazily on the first guest snapshot. No-op for the host role (never ticked below).
     */
    private final CoopClockReconciler clockReconciler = new CoopClockReconciler();
    /** Session edge for the reconciler's sample ring: pre-session samples are meaningless. */
    private boolean clockReconcilerArmed;
    /** True once session-start clock alignment (>48h check) has run for the current session. */
    private boolean clockSessionAligned;
    /** Guest dialog-open edge; the ring is cleared on open -> closed (pre-dialog samples are stale). */
    private boolean clockReconcilerDialogWasOpen;
    /** The snapshot object last fed to the reconciler; each TIME_SNAPSHOT message is one sample. */
    private CoopTimeLock.TimeSnapshot lastReconciledTimeSnapshot;
    // Host: the effective pause we applied last frame, used to detect vanilla auto-pause edges (the
    // host pause key itself is captured by CoopHostPauseInputListener, not here).
    private boolean hostEffectivePauseApplied;
    private boolean hostSharedPauseInitialized;
    private com.fs.starfarer.api.campaign.CoreUITabId hostPrevStandaloneCoreTab;
    private boolean hostMapOpenedDirectly;
    // Solo and LIVE_WORLD_IN_COMBAT guest tracker: suppresses vanilla's auto-pause on CoreUITabId.MAP
    // and preserves any manual pause/unpause edge that happened while the map was open.
    private boolean localMapTrackerInitialized;
    private boolean localPrevPaused;
    private com.fs.starfarer.api.campaign.CoreUITabId localPrevStandaloneCoreTab;
    private boolean localMapOpenedDirectly;
    /**
     * Phase 20 live QA (F2/F3): true while the pause currently on this client's clock is one the pump
     * itself applied because no gameplay session was active. It is the difference between "coop is
     * holding the world" and "the player pressed pause", and only the first is coop's to release.
     */
    private boolean coopHoldPaused;
    /**
     * Frame profiler (diagnostic only, dormant unless {@code coop.debug.frameProfile} is on). Freshly
     * installed per pump so a game reload starts from clean accumulators rather than folding a dead
     * session's numbers into the new one.
     */
    private final CoopFrameProfiler profiler = CoopFrameProfiler.installFresh();
    /**
     * Dev wiretap (diagnostic only, dormant unless {@code coop.debug.wiretap} is on). Freshly
     * installed per pump for the same reason the profiler is; assigned in the constructor because it
     * rides the pump's injected clock.
     */
    private final CoopWiretap wiretap;
    /**
     * Local character name for {@link #localPlayerName(CoopConnectionRole)}. A field rather than a
     * constructor parameter so the existing eight constructor overloads stay as they are; tests
     * replace it through {@link #setCharacterNameSupplier(Supplier)}.
     */
    private Supplier<String> characterNameSupplier = CoopNetPump::characterNameFromSector;

    public CoopNetPump(CoopNetService service) {
        this(service, System::currentTimeMillis);
    }

    public CoopNetPump(CoopNetService service, LongSupplier clockMillis) {
        this(service, new CoopSessionState(), clockMillis);
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis) {
        this(service, sessionState, clockMillis, CoopHandshakeManifest::capture, CoopIronModeGuard::isIronModeActive);
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis,
                       Supplier<CoopHandshakeManifest> manifestSupplier, BooleanSupplier ironModeSupplier) {
        this(service, sessionState, clockMillis, manifestSupplier, ironModeSupplier,
                CoopSeedSync::seedForLoadedSector,
                CoopSeedSync::currentSectorFingerprint,
                CoopSeedSync::currentSectorSeedString);
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis,
                       Supplier<CoopHandshakeManifest> manifestSupplier, BooleanSupplier ironModeSupplier,
                       Supplier<CoopSeedSync.SeedData> hostSeedSupplier, Supplier<String> sectorFingerprintSupplier) {
        this(service, sessionState, clockMillis, manifestSupplier, ironModeSupplier,
                hostSeedSupplier, sectorFingerprintSupplier, CoopSeedSync::currentSectorSeedString);
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis,
                       Supplier<CoopHandshakeManifest> manifestSupplier, BooleanSupplier ironModeSupplier,
                       Supplier<CoopSeedSync.SeedData> hostSeedSupplier,
                       Supplier<String> sectorFingerprintSupplier,
                       Supplier<String> sectorSeedStringSupplier) {
        this(service, sessionState, clockMillis, manifestSupplier, ironModeSupplier,
                hostSeedSupplier, sectorFingerprintSupplier, sectorSeedStringSupplier, new CoopTimeLock());
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis,
                       Supplier<CoopHandshakeManifest> manifestSupplier, BooleanSupplier ironModeSupplier,
                       Supplier<CoopSeedSync.SeedData> hostSeedSupplier,
                       Supplier<String> sectorFingerprintSupplier,
                       Supplier<String> sectorSeedStringSupplier,
                       CoopTimeLock timeLock) {
        this(service, sessionState, clockMillis, manifestSupplier, ironModeSupplier,
                hostSeedSupplier, sectorFingerprintSupplier, sectorSeedStringSupplier, timeLock,
                CoopSeedSync::currentCampaignId,
                CoopSeedSync::storeCampaignId,
                () -> Boolean.parseBoolean(System.getProperty(ADOPT_CAMPAIGN_ID_PROPERTY)),
                CoopSeedSync::currentSectorFingerprintCanonical,
                CoopSeedSync::hasStoredSeedData);
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis,
                       Supplier<CoopHandshakeManifest> manifestSupplier, BooleanSupplier ironModeSupplier,
                       Supplier<CoopSeedSync.SeedData> hostSeedSupplier,
                       Supplier<String> sectorFingerprintSupplier,
                       Supplier<String> sectorSeedStringSupplier,
                       CoopTimeLock timeLock,
                       Supplier<String> storedCampaignIdSupplier,
                       Consumer<String> campaignIdStore,
                       BooleanSupplier adoptCampaignIdSupplier,
                       Supplier<String> canonicalFingerprintSupplier,
                       BooleanSupplier priorCoopSessionSupplier) {
        this(service, sessionState, clockMillis, manifestSupplier, ironModeSupplier,
                hostSeedSupplier, sectorFingerprintSupplier, sectorSeedStringSupplier, timeLock,
                storedCampaignIdSupplier, campaignIdStore, adoptCampaignIdSupplier,
                canonicalFingerprintSupplier, priorCoopSessionSupplier,
                () -> System.clearProperty(ADOPT_CAMPAIGN_ID_PROPERTY));
    }

    public CoopNetPump(CoopNetService service, CoopSessionState sessionState, LongSupplier clockMillis,
                       Supplier<CoopHandshakeManifest> manifestSupplier, BooleanSupplier ironModeSupplier,
                       Supplier<CoopSeedSync.SeedData> hostSeedSupplier,
                       Supplier<String> sectorFingerprintSupplier,
                       Supplier<String> sectorSeedStringSupplier,
                       CoopTimeLock timeLock,
                       Supplier<String> storedCampaignIdSupplier,
                       Consumer<String> campaignIdStore,
                       BooleanSupplier adoptCampaignIdSupplier,
                       Supplier<String> canonicalFingerprintSupplier,
                       BooleanSupplier priorCoopSessionSupplier,
                       Runnable adoptCampaignIdConsumer) {
        this.service = Objects.requireNonNull(service, "service");
        this.sessionState = Objects.requireNonNull(sessionState, "sessionState");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.manifestSupplier = Objects.requireNonNull(manifestSupplier, "manifestSupplier");
        this.ironModeSupplier = Objects.requireNonNull(ironModeSupplier, "ironModeSupplier");
        this.hostSeedSupplier = Objects.requireNonNull(hostSeedSupplier, "hostSeedSupplier");
        this.sectorFingerprintSupplier = Objects.requireNonNull(sectorFingerprintSupplier, "sectorFingerprintSupplier");
        this.sectorSeedStringSupplier = Objects.requireNonNull(sectorSeedStringSupplier, "sectorSeedStringSupplier");
        this.storedCampaignIdSupplier = Objects.requireNonNull(storedCampaignIdSupplier, "storedCampaignIdSupplier");
        this.campaignIdStore = Objects.requireNonNull(campaignIdStore, "campaignIdStore");
        this.adoptCampaignIdSupplier = Objects.requireNonNull(adoptCampaignIdSupplier, "adoptCampaignIdSupplier");
        this.adoptCampaignIdConsumer = Objects.requireNonNull(adoptCampaignIdConsumer, "adoptCampaignIdConsumer");
        this.canonicalFingerprintSupplier = Objects.requireNonNull(canonicalFingerprintSupplier, "canonicalFingerprintSupplier");
        this.priorCoopSessionSupplier = Objects.requireNonNull(priorCoopSessionSupplier, "priorCoopSessionSupplier");
        this.timeLock = Objects.requireNonNull(timeLock, "timeLock");
        this.timeLock.setPauseCoordinator(pauseCoordinator);
        this.timeLock.setFastForwardLock(fastForwardLock);
        this.npcFleetRegistry = new CoopFleetMirrorRegistry(CoopFleetMirror::new, clockMillis);
        this.campaignReplicator = new CoopCampaignReplicator(service, sessionState, clockMillis);
        this.battleBridge = new CoopBattleBridge(service, sessionState, clockMillis, pauseCoordinator);
        this.battleBridge.setCombatInboundDrainer(this::drainCombatInbound);
        // R9.3: the ally battle's join/result used to be polled only from the campaign tick, which is
        // stopped for the duration of the battle it is supposed to describe. The combat frame is the
        // one tick that runs there, so the bridge forwards its frame to the same poll.
        this.battleBridge.setAllyBattlePoller(this::tickAllyBattle);
        this.battleBridge.setLiveCombatHook(new CoopBattleBridge.LiveCombatHook() {
            @Override
            public boolean isClientArenaActive() {
                return liveCombatSession.isClientArenaActive();
            }

            @Override
            public void onClientCombatFrame(com.fs.starfarer.api.combat.CombatEngineAPI engine,
                                            float dt,
                                            java.util.List<com.fs.starfarer.api.input.InputEventAPI> events,
                                            long nowMillis) {
                liveCombatClientSawCombatFrame = true;
                ensureLiveCombatClient().onFrame(engine, dt, events, nowMillis);
                // R5: the guest's result screen. The verdict arrived as an EVT_PVP_RESULT on the
                // stream and the client recorded it in the session; showing it here (and not inside
                // the client) keeps one owner for the overlay on both sides.
                coop.pvp.CoopPvpResult pvpResult = liveCombatSession.pvpResult();
                if (pvpResult != null) {
                    pvpOverlay.show(pvpResult, liveCombatSession.pvpLocalTeam(), nowMillis);
                }
                // Once the player has read it (or the overlay timed out), leave the arena the same
                // way EVT_COMBAT_END would have.
                if (pvpOverlay.isVisible() && pvpOverlay.consumeAcknowledged(nowMillis)) {
                    pvpOverlay.reset();
                    liveCombatSession.acknowledgePvpResult();
                    try {
                        engine.endCombat(0f);
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                }
            }

            @Override
            public boolean isTrainingBattle() {
                return liveCombatSession.isTrainingBattle();
            }

            @Override
            public String trainingBattleId() {
                coop.pvp.CoopPvpSetup setup = liveCombatSession.pvpSetup();
                return setup == null ? "" : setup.arenaId();
            }

            @Override
            public void onClientPreCoreInput(
                    java.util.List<com.fs.starfarer.api.input.InputEventAPI> events) {
                // Only an arena that already exists can claim a key: building the client here would
                // arm a live combat role from a plain right click in a solo battle.
                coop.combat.live.CoopLiveCombatClient client = liveCombatClient;
                if (client != null) {
                    client.preCoreInput(events);
                }
            }

            @Override
            public void onAuthorityCombatFrame(com.fs.starfarer.api.combat.CombatEngineAPI engine,
                                               String battleId,
                                               java.util.Set<String> partnerMemberIds,
                                               long nowMillis) {
                // Drop-in deployment, before the live-combat role gate: a partner that accepted a
                // pre-battle invitation has to exist in THIS simulation whether or not it also
                // armed live piloting (an AI-ally observer arms the stream but is never seated).
                // Vanilla's battle.join() does not deploy an allied mirror fleet, so without this
                // the fight runs with the owner's ships only and the authority finds nothing to seat.
                // R5: never in a training duel — the guest's campaign fleet is not part of it, and a
                // leftover mirror would be deployed as an ALLY on the host's side of a PvP arena.
                if (!liveCombatSession.isTrainingBattle()) {
                    ensurePartnerMirrorsSpawned(engine, nowMillis);
                } else {
                    pvpAuthoritySawCombatFrame = true;
                }
                if (liveCombatSession.role() != coop.combat.live.CoopLiveCombatSession.Role.AUTHORITY) {
                    if (!liveCombatSession.isAuthorityArmed()) {
                        return;
                    }
                    liveCombatSession.beginAuthorityBattle(battleId);
                    ensureLiveCombatAuthority().resetState();
                }
                // One client takes the pre-R5 single-partner path verbatim; several need to be told
                // apart, so each client's own mirror fleet supplies its member ids.
                java.util.Map<String, java.util.Set<String>> memberIdsByPlayer =
                        liveCombatMemberIdsByPlayer();
                if (memberIdsByPlayer == null) {
                    // 1:1 (or no client armed): ask the bridge for THAT partner's set. It is the
                    // same set the collected argument carries in a normal 1:1 battle, and it stays
                    // correct if a second mirror's leftovers have not been cleared yet.
                    java.util.Set<String> scoped = partnerMemberIds;
                    String partnerId = liveCombatSession.partnerPlayerId();
                    if (!partnerId.isEmpty()) {
                        java.util.Set<String> recorded =
                                coop.combat.CoopBattleBridge.partnerMirrorMemberIds(partnerId);
                        if (!recorded.isEmpty()) {
                            scoped = recorded;
                        }
                    }
                    ensureLiveCombatAuthority().onFrame(engine, scoped, nowMillis);
                } else {
                    ensureLiveCombatAuthority().onFrame(engine, memberIdsByPlayer, nowMillis);
                }
                // R5: the host's own result screen. The authority records the verdict in the session;
                // this is the one place that can put it on the host's screen and end the arena.
                if (liveCombatSession.isTrainingBattle()) {
                    coop.pvp.CoopPvpResult result = liveCombatSession.pvpResult();
                    if (result != null) {
                        pvpOverlay.show(result, liveCombatSession.pvpLocalTeam(), nowMillis);
                    }
                    if (pvpOverlay.isVisible() && pvpOverlay.consumeAcknowledged(nowMillis)) {
                        pvpOverlay.reset();
                        liveCombatSession.acknowledgePvpResult();
                        try {
                            engine.endCombat(0f);
                        } catch (RuntimeException | LinkageError ignored) {
                        }
                    }
                }
            }

            @Override
            public void onAuthorityBattleEnded() {
                if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.AUTHORITY) {
                    if (liveCombatAuthority != null) {
                        liveCombatAuthority.finishBattle();
                    }
                    liveCombatSession.endBattle();
                    coop.combat.CoopBattleBridge.clearPartnerMirrorFleet();
                }
            }
        });
        // S5-A: a PING answered across a battle times a stopped pump, not the link. The bridge is the
        // only thing that knows a battle is open on either side, so it supplies that state here rather
        // than the measurement reaching into it.
        this.linkQuality.setCombatWindow(CoopLinkQuality.CombatWindow.of(
                this::eitherSideInCombat, battleBridge::lastCombatEndedAtMillis));
        // The own-fleet probe's battle flag reads the same truth source, not "a combat engine exists"
        // (which stays true after a load).
        coop.debug.CoopOwnFleetProbe.setBattleSource(battleBridge::isAnyCoopBattleActive);
        // Phase 20 M6: the pre-contact handoff band is derived against the measured link, so the
        // watcher reads p95 RTT from the same place the HUD does. Null (no PONG yet) maps to 0, which
        // the watcher treats as "unmeasured" and answers with Phase 14's flat loopback geometry.
        this.npcThreatWatcher = new CoopNpcThreatWatcher(service, sessionState,
                this::p95RttMillisOrZero);
        // Phase 14: vanilla's battle-result callbacks only enrich the outcome string; the coop battle
        // window itself is opened/closed by the bridge's combat-frame and campaign-resume seams.
        this.campaignReplicator.setBattleObserver(new CoopCampaignReplicator.BattleObserver() {
            @Override
            public void onBattleOccurred(boolean playerWon) {
                battleBridge.onBattleOccurred(playerWon);
            }

            @Override
            public void onPlayerEngagement(String outcome) {
                battleBridge.onPlayerEngagement(outcome);
            }
        });
        // Phase 18: vanilla's market-close callback, forwarded so a rejected claim stops being
        // tracked once the screen it referred to is confirmed gone.
        this.campaignReplicator.setMarketCloseObserver(this::onLocalMarketClosed);
        // Phase 21: the trade / mission / salvage / colony tallies. The replicator owns those
        // handlers and their de-duplication ledgers; the pump owns the counters they feed.
        this.campaignReplicator.setStatsSink(new StatsSink());
        this.npcFleetReplicator = new CoopNpcFleetReplicator(service, sessionState, clockMillis,
                streamClock, this::sendStateDatagram);
        // Phase 32 addition A: the base authority is the only writer of the hidden-base market-id
        // table and the replicator the only reader, so they share the replicator's instance.
        this.baseAuthority = new CoopBaseAuthority(service, sessionState, clockMillis,
                campaignReplicator.marketIds());
        this.slipstreamAuthority = new CoopSlipstreamAuthority(service, sessionState, clockMillis);
        this.wreckAuthority = new CoopWreckAuthority(service, sessionState, clockMillis);
        this.encounterAuthority = new CoopEncounterAuthority(service, sessionState, clockMillis);
        this.lightWorld = new CoopLightWorld();
        this.lightWorld.setDwellerClaimPolicy((lightId, actorId) -> {
            String holder = interactionGate.holderOf(lightId);
            return holder == null || holder.equals(actorId);
        });
        this.lightClaimAvailable = lightWorld::isAvailable;
        this.lightAuthority = new CoopLightAuthority(service, sessionState, clockMillis, lightWorld);
        this.stormWorld = new CoopStormWorld(CoopNetPump::sectorOrNull);
        this.stormAuthority = new CoopStormAuthority(service, sessionState, clockMillis, stormWorld);
        // Phase 15: the host integrates every battle's campaign deltas through this one reconciler,
        // whether they arrived as a guest BATTLE_RESULT or came from the host's own battle bridge.
        this.battleResultReconciler = new CoopBattleResultReconciler(
                new CoopBattleResultReconciler.EngineFleets(
                        CoopNetPump::sectorOrNull,
                        npcFleetReplicator::forceResendSet,
                        coopFleetId -> npcThreatWatcher.noteBattleConcluded(
                                coopFleetId, clockMillis.getAsLong())));
        this.battleBridge.setBattleResultSink(this::onLocalBattleResult);
        this.battleBridge.setBattleFleetSink(new CoopBattleBridge.BattleFleetListener() {
            @Override
            public void onLocalBattleBegun(List<String> coopFleetIds) {
                CoopNetPump.this.onLocalBattleBegun(coopFleetIds);
            }

            @Override
            public void onBattleConcluded(List<String> coopFleetIds, boolean localBattle) {
                CoopNetPump.this.onBattleConcluded(coopFleetIds, localBattle);
            }
        });
        // Phase 16: the host's save callbacks arrive through the ModPlugin, which has no handle on
        // this pump; the static registration is how they reach it. The newest pump wins, so a game
        // load replaces the previous session's instance.
        this.saveCheckpoint.setSender(this::sendSaveCheckpoint);
        // 0.1.1: and the answer, so a host that ordered a save learns whether it happened.
        this.saveCheckpoint.setResultReporter(this::sendSaveCheckpointResult);
        CoopSaveCheckpoint.setActive(this.saveCheckpoint);
        // Red-team B4: the other half of the save exemption, which both roles send.
        CoopStallNotice.setActive(this::sendStallNotice);
        // Same static-seam deal as the profiler: the transport's send hook has no handle on the pump.
        this.wiretap = CoopWiretap.installFresh(clockMillis);
        // Phase 20.2. Built here (not lazily on the first drop) so the configured window is parsed and
        // logged while a bad property is still a startup problem rather than a mid-session surprise.
        this.reconnect = new CoopReconnectCoordinator(configuredReconnectGraceMillis(),
                new ReconnectListener());
        // Phase 20.6: the intel page is constructed by XStream on load and holds no state, so the
        // static handle is how it reaches this pump's feed. Newest pump wins, exactly like the save
        // checkpoint above — a game load replaces the previous session's feed.
        this.intelFeed.setCommsHooks(this::requestChatDialog,
                (java.util.function.Consumer<String>) this::requestTradeDialog);
        // R5: the host's PvP button. Availability is read live (a session that entered a battle must
        // grey it out on the same frame), and the press opens the hull picker.
        this.intelFeed.setPvpHook(this::isPvpAvailable, this::requestPvpSetupDialog);
        // R5: the duel's result screen is drawn by the combat plugin; the pump owns what it says.
        this.battleBridge.setPvpOverlaySource(() -> pvpOverlay);
        this.intelFeed.setDialogSpectatorHook(this::isDialogSpectatorRejoinAvailable,
                this::dialogSpectatorRejoinLabel,
                this::requestReopenDialogSpectator);
        // R2: the host's Players list and its Kick rows. A supplier rather than published data: the
        // list is what the host clicks on, so a row older than the frame it is drawn on is a row the
        // host aims at the wrong guest.
        this.intelFeed.setPlayerHooks(this::intelPlayerRows, this::kickGuest);
        // Phase 31: the manual escape hatch for a pause the other side is holding. Its availability is
        // read live, like the Players list, because a button that is one frame stale is a button the
        // player presses for nothing.
        this.intelFeed.setPauseReleaseHook(this::isPauseHeldByPartner, this::releasePartnerPause);
        // R6.4: the "Partner's Fleet" row. Availability is read live (a mirror that jumped away must
        // grey the button on the same frame), and the press is the same entry point as F9.
        this.intelFeed.setPartnerFleetHook(this::isPartnerFleetInfoAvailable, this::showPartnerFleetInfo);
        // R8.4: the "copy report" button's text, built once per press from the handshake manifest,
        // the live session reading and CoopLog's own ring.
        this.intelFeed.setReportHook(this::buildSessionReport);
        // R8.8: the repair control behind a COOP-DESYNC line. Availability is read live so the
        // section disappears on the first matching sample; the press re-sends or asks the host.
        this.intelFeed.setDesyncRepairHook(this::isDesyncRepairAvailable,
                this::desyncRepairComponent, this::requestCanonicalResend);
        // R10.4: the Colonies section. Rows are read live from the engine and the session (a colony
        // list that is one frame stale is a list a player clicks at the wrong colony), and every
        // button funnels through one dispatcher so the action set stays a single switch.
        this.intelFeed.setColonyHooks(this::colonyRows, this::handleColonyAction,
                campaignReplicator::incomingColonyVoteForUi,
                campaignReplicator::outgoingColonyVoteForUi);
        this.sessionState.setMaxGuests(this.service.peerCapacity());
        coop.ui.CoopSessionIntelFeed.install(this.intelFeed);
        // Phase 28: same static-handle argument. The options page is constructed by the intel screen
        // and has no way to be handed this pump's policy, so the newest pump publishes it.
        coop.config.CoopOptionsPolicy.install(this.optionsPolicy);
        long now = clockMillis.getAsLong();
        this.nextPingAtMillis = now + PING_INTERVAL_MILLIS;
        this.nextLinkStatusAtMillis = now + LINK_STATUS_INTERVAL_MILLIS;
        this.nextLinkEvalAtMillis = now + LINK_EVAL_INTERVAL_MILLIS;
        this.linkQuality.reset(now);
        this.nextTimeSnapshotAtMillis = now + CoopTimeLock.SNAPSHOT_INTERVAL_MILLIS;
        this.nextGuestSnapshotAtMillis = now;
        installPreGameDropInResponder();
        // A full interval out, not zero: the one send that belongs at the start of a session is the
        // forced one behind the lobby release (releaseLobbyNow), and letting the periodic timer also
        // fire on the first frame would put two identical payloads on the wire back to back.
        this.nextStatsBroadcastAtMillis = now + STATS_BROADCAST_INTERVAL_MILLIS;
        // R4-2: first sample as soon as the lobby releases, so a drift that predates the session is
        // named in the first minute rather than after two 30 s intervals.
        this.nextWorldFingerprintAtMillis = now;
        // net-fix-1: the outbound twin of dispatchInbound's grace whitelist, installed on the
        // transport itself. Last, so every field the two predicates read is assigned. Semantic
        // traffic written onto an unproven socket during a grace window is not delivered - the
        // receiver's own whitelist drops it - so it has to stay queued rather than be written.
        service.setOutboundWriteGate(
                type -> peerProvenForOutbound() || allowedDuringReconnectGrace(type));
        // R9: the chat is a HUD window now, not a dialog. The window reads this pump's service and
        // sends through this pump's sender, so what is typed in the window and what the old F8
        // dialog would have sent are the same message down the same path.
        coop.chat.CoopChatService.install(chatService);
        coop.ui.CoopChatWindow.install(chatService, this::sendLocalChatMessage);
    }

    /**
     * The configured grace window, defaulting when the property is unusable. Bad networking
     * properties already log once from {@code maybeStartFromSystemProperties}; a pump that refused to
     * construct over one would take the whole mod down instead.
     */
    private static long configuredReconnectGraceMillis() {
        try {
            return CoopNetStartupConfig.fromSystemProperties().reconnectGraceMillis();
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Unusable "
                    + CoopNetStartupConfig.RECONNECT_GRACE_PROPERTY + "; using the "
                    + CoopNetStartupConfig.DEFAULT_RECONNECT_GRACE_SECONDS + " s default", ex);
            return CoopNetStartupConfig.DEFAULT_RECONNECT_GRACE_SECONDS * 1000L;
        }
    }

    /** Test-only read of the grace state machine. */
    CoopReconnectCoordinator reconnectCoordinatorForTest() {
        return reconnect;
    }

    /** Test-only read of the NPC fleet replicator, e.g. to observe the guest presence pass. */
    CoopNpcFleetReplicator npcFleetReplicatorForTest() {
        return npcFleetReplicator;
    }

    /** Test read: pre-drop messages applied after a grace window opened; see {@link #survivesTheDropEdge}. */
    long preDropMessagesAppliedForTest() {
        return preDropMessagesApplied;
    }

    /** Test read: pre-drop messages the drop edge had already invalidated. */
    long preDropMessagesDiscardedForTest() {
        return preDropMessagesDiscarded;
    }

    /**
     * Replayed reliable messages this side had already applied; see {@link #appliedReliableSeqs}.
     *
     * <p>Not a test-only read: the bridge's {@code status} verb reports it, because the number that
     * tells a link-drop smoke run the replay worked is "the peer re-sent and we recognised it", and
     * that fact exists nowhere else. Named plainly rather than {@code …ForTest} for the same reason.
     */
    public long reliableDuplicatesDropped() {
        return reliableDuplicatesDropped;
    }

    /** How many applied reliable seqs are remembered for {@code senderId}. */
    public int appliedReliableSeqCount(String senderId) {
        java.util.LinkedHashSet<Long> applied = appliedReliableSeqs.get(reliableSenderKey(senderId));
        return applied == null ? 0 : applied.size();
    }

    /** The same count across every sender, which is what {@code status} reports. */
    public int appliedReliableSeqTotal() {
        int total = 0;
        for (java.util.LinkedHashSet<Long> applied : appliedReliableSeqs.values()) {
            if (applied != null) {
                total += applied.size();
            }
        }
        return total;
    }

    /** Test read: snapshot types re-sent after a queue-cap drop; see {@link #resendSnapshotsDroppedByQueueOverflow}. */
    java.util.Set<CoopMessages.Type> overflowSnapshotResendsForcedForTest() {
        return java.util.Collections.unmodifiableSet(overflowSnapshotResendsForced);
    }

    // ---- Phase 30 agent-bridge accessors (dev tooling) -----------------------------------------
    //
    // The dormant agent bridge (coop.debug.CoopAgentBridge, -Dcoop.debug.bridge=<port>) is installed
    // as its own transient script, deliberately outside this pump's session lifecycle: it has to
    // answer before and without an active coop session. When a session *is* up it still needs the
    // pump's collaborators to answer queries through the replication code rather than a parallel set
    // of readers, and it finds this pump by scanning the sector's transient scripts. These are plain
    // getters; nothing here mutates pump state.

    /** Bridge-only: the live session record (role, handshake, seed). */
    public CoopSessionState sessionStateForBridge() {
        return sessionState;
    }

    /** Bridge-only: the installed light adapter, including its opt-in grant fault instrument. */
    public CoopLightWorld lightWorldForBridge() {
        return lightWorld;
    }

    /** Read-only storm diagnostics use the installed adapter without capturing a new revision. */
    public CoopStormWorld stormWorldForBridge() {
        return stormWorld;
    }

    /** Pure observation: unlike the native permission gate, this cannot send or renew a claim. */
    public String lightClaimTokenForProbe(String lightId) {
        if (Objects.equals(lightId, localInteractionEntityId) && localLightInteractionToken != null)
            return localLightInteractionToken;
        return Objects.equals(lightId, lightPreclaimEntityId) ? lightPreclaimToken : null;
    }

    public java.util.Map<String, Object> lightClaimDiagnosticsForBridge(String lightId) {
        if (lightId != null) coop.campaign.CoopLightRecord.canonicalId(lightId);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("diagnosticsEnabled", CoopDebug.diagnosticsEnabled());
        out.put("sessionId", nullToEmpty(sessionState.sessionId()));
        out.put("actorId", nullToEmpty(sessionState.localPlayerId()));
        out.put("ownerIdentity", lightBridgeOwner == null ? "" : Integer.toHexString(System.identityHashCode(lightBridgeOwner)));
        Object currentOwner = coop.ambient.CoopLightBridge.interactionOwner();
        out.put("globalOwnerIdentity", currentOwner == null ? "" : Integer.toHexString(System.identityHashCode(currentOwner)));
        out.put("ownerMatches", lightBridgeOwner != null && lightBridgeOwner == currentOwner);
        out.put("manualLightId", nullToEmpty(localInteractionEntityId));
        out.put("manualToken", nullToEmpty(localLightInteractionToken));
        out.put("preclaimLightId", nullToEmpty(lightPreclaimEntityId));
        out.put("preclaimToken", nullToEmpty(lightPreclaimToken));
        out.put("selectedLightId", nullToEmpty(lightId));
        out.put("selectedToken", lightId == null ? "" : nullToEmpty(lightClaimTokenForProbe(lightId)));
        out.put("holderPlayerId", lightId == null ? "" : nullToEmpty(interactionGate.holderOf(lightId)));
        out.putAll(lightMessageHold.claimObservations());
        return java.util.Map.copyOf(out);
    }

    public java.util.Map<String, Object> armLightMessageHoldForBridge(String stage, String lightId, String action, int seconds) {
        if (coop.debug.CoopAgentBridge.configuredPort() == 0)
            throw new IllegalStateException("Light message hold requires the opt-in agent bridge");
        CoopLightMessageHold.Context context = lightMessageHoldContext();
        if (context == null) throw new IllegalStateException("Light message hold requires the installed active Host session");
        if (!((SectorAPI) context.sector()).isPaused()) throw new IllegalStateException("Arm light message hold while paused");
        return lightMessageHold.arm(context, stage, lightId, action, seconds, clockMillis.getAsLong());
    }

    public java.util.Map<String, Object> lightMessageHoldStatusForBridge() {
        return lightMessageHold.status(lightMessageHoldContext(), clockMillis.getAsLong());
    }

    public java.util.Map<String, Object> dropLightMessageHoldForBridge(String reason) {
        return lightMessageHold.drop(reason, clockMillis.getAsLong());
    }

    public java.util.Map<String, Object> releaseLightMessageHoldForBridge() {
        CoopLightMessageHold.Context context = lightMessageHoldContext();
        if (context != null && !((SectorAPI) context.sector()).isPaused())
            throw new IllegalStateException("Release light message hold while paused");
        CoopLightMessageHold.Held held = lightMessageHold.release(context, clockMillis.getAsLong());
        try {
            if ("claim_reply".equals(held.stage())) {
                service.sendTo(held.peerId(), held.message());
                log("outbound", held.message());
                observeLightClaimReply("outbound_released", held.message(), true);
                lightMessageHold.released("original_reply_enqueued", clockMillis.getAsLong());
            } else {
                // LIGHT_REQUEST has no reliable-one-shot dedup. Consume the instrument first,
                // then use the same session/role/reconnect dispatch path as the original envelope.
                if (held.message().senderId() != null
                        && !held.message().senderId().equals(sessionState.remotePlayerId()))
                    throw new IllegalStateException("Held light request no longer belongs to the connected Guest");
                dispatchOneInbound(held.message(), held.connectionGeneration());
                lightMessageHold.released("original_request_dispatched", clockMillis.getAsLong());
            }
        } catch (RuntimeException | LinkageError failure) {
            lightMessageHold.released("release_failed:" + failure.getClass().getSimpleName(), clockMillis.getAsLong());
            throw failure;
        }
        return lightMessageHoldStatusForBridge();
    }

    private CoopLightMessageHold.Context lightMessageHoldContext() {
        SectorAPI sector = sectorOrNull();
        if (service.role() != CoopConnectionRole.HOST || !service.isConnected() || !isGameplaySessionActive()
                || reconnect.active() || sector == null || lightBridgeOwner == null
                || coop.ambient.CoopLightBridge.interactionOwner() != lightBridgeOwner
                || !Objects.equals(lightBridgeSessionId, sessionState.sessionId())) return null;
        return new CoopLightMessageHold.Context(sector, lightBridgeOwner, sessionState.sessionId(),
                sessionState.localPlayerId(), sessionState.remotePlayerId(), service.connectionGeneration());
    }

    private void observeLightClaimReply(String direction, CoopMessages.Message message, boolean matched) {
        if (!CoopDebug.diagnosticsEnabled()) return;
        String entityId = CoopMessages.requiredPayloadString(message, "entityId");
        if (!coop.ambient.CoopLightBridge.isCanonicalId(entityId)) return;
        lightMessageHold.observeClaimReply(direction, message, matched,
                lightClaimTokenForProbe(entityId), clockMillis.getAsLong());
    }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }

    /** Bridge-only observation of the production claim ledger; no claim is requested or renewed. */
    public String interactionHolderForBridge(String entityId) {
        return interactionGate.holderOf(entityId);
    }

    /** Bridge-only: the transport, for its connection role. */
    public CoopNetService netServiceForBridge() {
        return service;
    }

    /** Bridge-only: the owner of the market/survey/objective capture and apply facades. */
    public CoopCampaignReplicator campaignReplicatorForBridge() {
        return campaignReplicator;
    }

    /** Bridge-only: the shared pause coordinator behind the bridge's {@code pause} verb. */
    public CoopSharedPauseCoordinator pauseCoordinatorForBridge() {
        return pauseCoordinator;
    }

    /**
     * Bridge-only: the feed the campaign notices are written into, for the {@code feed} verb.
     *
     * <p>This pump's own instance rather than {@code CoopSessionIntelFeed.active()}: the static
     * handle is uninstalled at session teardown, and the transcript of a session that just ended is
     * exactly what the verb is for.
     */
    public coop.ui.CoopSessionIntelFeed intelFeedForBridge() {
        return intelFeed;
    }

    /**
     * Bridge-only: the coop dialog controllers, in the precedence order {@code CoopDialogArbiter}
     * gives them, so the {@code screen} verb can report the one that would actually be on screen.
     */
    public java.util.List<coop.ui.CoopDialogController> coopDialogsForBridge() {
        return java.util.List.of(reconnectDialogs, desyncDialogs, lobbyDialogs, connectingDialogs,
                markDialogs, allyRecoveryDialogs, pvpSetupDialogs, pvpInviteDialogs, allyJoinDialogs,
                chatDialogs,
                tradeDialogs,
                dialogSpectatorDialogs);
    }

    /** Bridge-only: the same predicate the pump gates gameplay replication on. */
    public boolean gameplaySessionActiveForBridge() {
        return isGameplaySessionActive();
    }

    /**
     * Bridge-only guest pause lever (Phase 30). The guest has no authority over the clock, so the
     * only honest thing its {@code pause} verb can do is raise the same screen-level intent an open
     * blocking screen raises and let the host decide — which means the intent has to live somewhere
     * the pump's own per-frame recompute ORs in, not in the coordinator's latch that recompute
     * overwrites.
     *
     * @return true when the lever moved (nothing is sent for a repeat of the level it already held)
     */
    public boolean setBridgePauseIntent(boolean on) {
        if (bridgePauseIntent == on) {
            return false;
        }
        bridgePauseIntent = on;
        return true;
    }

    /** Bridge-only: the lever's current level, for {@code status} and for tests. */
    public boolean bridgePauseIntent() {
        return bridgePauseIntent;
    }

    /**
     * Bridge-only: the very predicate the guest's screen-pause intent is driven by, so the bridge's
     * {@code status} verb reports the screen state that actually holds the shared clock rather than a
     * second opinion about what counts as a blocking screen.
     */
    public static boolean blockingScreenOpenForBridge(SectorAPI sector) {
        return sector != null && isVanillaBlockingScreenOpen(sector);
    }

    // ---- Phase 21: in-campaign lobby --------------------------------------------------------------

    /**
     * The predicate the campaign clock is gated on: a session that exists <em>and</em> that both
     * players have agreed to start.
     *
     * <p>Used in exactly two places - the early return of {@link #maybeHoldPausedUntilSessionReady()}
     * and the top of {@link #syncSharedPause()} - and nowhere else. Every other
     * {@link #isGameplaySessionActive()} caller keeps the old predicate, because the state streams
     * are what carry the guest from "seed locked" to "snapshot applied", and gating them behind the
     * lobby would make the ready gate unreachable.
     */
    private boolean isSessionPlayable() {
        return isGameplaySessionActive() && sessionState.lobbyReleased();
    }

    /**
     * The outbound twin of {@link #dispatchInbound}'s grace whitelist (Phase 20.2).
     *
     * <p>During a reconnect grace window the session record is deliberately still live, so every
     * "is there a session?" gate stays true — while the socket in the peer slot may belong to
     * anybody, the transport having freed the slot on the drop. Inbound has always been filtered
     * down to the messages that can prove identity; outbound was not, so a stranger who dialled the
     * freed slot was handed the campaign's options policy and a {@code TIME_SNAPSHOT} stamped with
     * the held session id before saying a word. Nothing but the challenge/resume exchange leaves
     * this client until the window closes on an accepted resume.
     */
    private boolean peerProvenForOutbound() {
        return !reconnect.active();
    }

    /**
     * The pump's own wall clock, as an instance method so the dialog controllers can be handed it
     * from their field initialisers (a lambda over the final field cannot be, it is not assigned yet).
     */
    private long nowMillis() {
        return clockMillis.getAsLong();
    }

    /** Test/bridge read: the lobby roster this client is rendering. */
    coop.session.CoopLobbyRoster lobbyRosterForTest() {
        return lobbyRoster;
    }

    /** Test read: whether the lobby dialog is being asked for. */
    boolean lobbyDialogRequestedForTest() {
        return lobbyDialogs.isRequested();
    }

    /** Test read: whether the connecting dialog is being asked for. */
    coop.ui.CoopConnectingDialog.View connectingViewForTest() {
        return connectingView();
    }

    /** Test read: the guest's coordinated-save checkpoint state. */
    coop.save.CoopSaveCheckpoint saveCheckpointForTest() {
        return saveCheckpoint;
    }

    boolean connectingDialogRequestedForTest() {
        return connectingDialogs.isRequested();
    }

    /** Test read: whether a desync dialog is being asked for. */
    boolean desyncDialogRequestedForTest() {
        return desyncDialogs.isRequested();
    }

    /** Test read: the classified reason behind the desync dialog, or null. */
    coop.ui.CoopDesyncReason desyncReasonForTest() {
        return desyncReason;
    }

    /** Test seam: the player pressed Close on the desync dialog. */
    void desyncCloseForTest() {
        onDesyncDialogClosed();
    }

    /** Test seam: the player pressed the reconnect dialog's give-up option. */
    void endReconnectWaitForTest() {
        reconnect.end(CoopReconnectCoordinator.REASON_ENDED_BY_PLAYER);
    }

    /** Test seam: the player pressed the reconnect dialog's "wait longer" option. */
    void extendReconnectWaitForTest() {
        extendReconnectWait();
    }

    // ---- Phase 21 desync dialogs -------------------------------------------------------------------

    /**
     * The single funnel every loud failure goes through: classify, write the {@code [COOP-DOCTOR]}
     * marker, post the feed line, and ask for the dialog.
     *
     * <p><b>Why one funnel and not a call at each of the eight reject sites.</b> The sites differ in
     * exactly two things — the raw text and which {@link coop.ui.CoopDesyncReason.Source} it came
     * from — and everything after that must be identical on both machines or the two marker lines
     * cannot be matched up in a support thread. Eight copies of the same six calls is eight chances
     * for one of them to drift.
     *
     * <p><b>{@code sessionIdAtReject} is a parameter, not a read.</b> Every reject site calls
     * {@code sessionState.rejectHandshake} or ends the reconnect window, and both of those clear the
     * canonical session — including the id. The correlation id has to be captured <em>before</em>
     * that, so the caller passes it in. For a lobby-stage reject there is no session id yet (the
     * handshake is what mints it), and the callers pass the provisional lobby id instead; it is
     * host-minted and therefore also the same string on both machines, which is the only property
     * the correlation actually needs.
     *
     * @param rawReason        the producer's exact text
     * @param source           where it came from; decides the fallback kind and the phrasing
     * @param sessionIdAtReject the session id captured before the state cleared it
     */
    /**
     * The correlation id the marker line carries, read <em>before</em> the reject clears it.
     *
     * <p>{@code rejectHandshake} and every reconnect terminal end run
     * {@code clearCanonicalSession()}, which drops the session id. Reading it afterwards yields
     * {@code <none>} on both machines, which is exactly the field a support thread needs to match
     * two pastes. Hence the read-first rule, and hence this being a separate method the reject sites
     * call on their first line.
     *
     * <p>Lobby-stage rejects (a mod mismatch, a seed mismatch) happen before the handshake mints a
     * session id at all. Those fall back to the provisional lobby id, which is host-minted and echoed
     * to the guest in {@code LOBBY_ACCEPT} — so it is the same string on both machines, which is the
     * only property the correlation actually needs.
     */
    private String desyncCorrelationId() {
        String sessionId = sessionState.sessionId();
        if (sessionId != null && !sessionId.trim().isEmpty()) {
            return sessionId;
        }
        return sessionState.provisionalLobbyId();
    }

    /**
     * What a reject site calls once it has finished doing its own work: stop a guest that would
     * otherwise loop on a deterministic reject, then classify, log the marker, post the feed line and
     * ask for the dialog.
     *
     * <p>Called <em>after</em> the site's wire reply and log line, not before. Everything in here is
     * total — {@link coop.ui.CoopDoctorMarker#log} and {@link coop.ui.CoopFeed#post} both swallow —
     * but the reject the peer is waiting for still belongs on the socket first.
     */
    private void noteDesync(String rawReason, coop.ui.CoopDesyncReason.Source source,
                            String correlationId) {
        if (source != coop.ui.CoopDesyncReason.Source.SESSION_RESUME) {
            // Seed and mod rejects only: a resume reject leaves the guest's connect loop alone on
            // purpose, because a fresh lobby round is the documented way back in after a grace expiry.
            goTerminalOnGuestReject(rawReason);
        }
        raiseDesyncDialog(rawReason, source, correlationId);
    }

    /**
     * Marker and feed line without the dialog, for the host's side of a resume reject.
     *
     * <p>The host turning a resume request away is not a session ending for the host: its grace window
     * is still running and the real guest may still come back, and the reconnect dialog explaining
     * that is already the right thing on its screen. What the host owes the support thread is the
     * matching {@code [COOP-DOCTOR]} line, so the two logs can be lined up on the same id — and that
     * is all this writes.
     */
    private void noteDesyncMarkerOnly(String rawReason, coop.ui.CoopDesyncReason.Source source,
                                      String correlationId) {
        coop.ui.CoopDesyncReason reason;
        try {
            reason = withWindowSeconds(coop.ui.CoopDesyncReason.classify(rawReason, source));
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not classify a desync reason: " + rawReason, ex);
            return;
        }
        coop.ui.CoopDoctorMarker.log(reason, correlationId, service.role(),
                sessionState.localName(), sessionState.remoteName());
    }

    /**
     * Stamps the window length the dialog prints. The coordinator's reason strings are bare phrases
     * and this is the only place that knows the number.
     *
     * <p>For a window that ran out, the number is how long it was actually open: "wait longer" moves
     * the deadline without changing the configured length, so a world held for three minutes used to
     * be reported to the player as the sixty seconds it was launched with. Everything else still
     * reports the configured length, which is all there is to say about a window that has not run.
     */
    private coop.ui.CoopDesyncReason withWindowSeconds(coop.ui.CoopDesyncReason reason) {
        long millis = reconnect.graceMillis();
        if (reason.sessionCause() == coop.ui.CoopDesyncReason.SessionCause.GRACE_EXPIRED
                && reconnect.expiredWindowMillis() >= 0L) {
            millis = reconnect.expiredWindowMillis();
        }
        return reason.withGraceSeconds((int) (millis / 1000L));
    }

    private void raiseDesyncDialog(String rawReason, coop.ui.CoopDesyncReason.Source source,
                                   String sessionIdAtReject) {
        coop.ui.CoopDesyncReason reason;
        try {
            reason = coop.ui.CoopDesyncReason.classify(rawReason, source);
            if (source == coop.ui.CoopDesyncReason.Source.SESSION_RESUME) {
                reason = withWindowSeconds(reason);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not classify a desync reason: " + rawReason, ex);
            return;
        }
        desyncReason = reason;
        // The marker first, before anything that touches the UI: it is the artifact a support thread
        // is built on, and it has to be in the log even on a frame where every dialog call throws.
        coop.ui.CoopDoctorMarker.log(reason, sessionIdAtReject, service.role(),
                sessionState.localName(), sessionState.remoteName());
        // postFeed also records the line on the intel page's event log (see postFeed), so the page
        // still names the code after the banner has scrolled away and the dialog has been dismissed.
        postFeed(FEED_DESYNC, clockMillis.getAsLong(), coop.ui.CoopDesyncDialog.feedLine(reason),
                FEED_WARN_COLOR);
        requestDesyncDialog(reason);
    }

    /**
     * Guest half of the no-auto-retry rule. The three deterministic rejects cannot become acceptable
     * without a relaunch on one side or the other, so the retry loop is stopped and the reject is
     * marked terminal — otherwise the guest reconnects every 5 s, earns the identical reject, and
     * buries its own dialog under a stream of new ones. Exactly the brake the wrong-password path
     * already applies (see {@link #handleLobbyReject}).
     *
     * <p>The host is deliberately untouched: it rewinds to {@code HOST_WAITING} on the drop and keeps
     * its lobby open for a corrected guest, which is the pre-Phase-21 behaviour and the right one.
     */
    private void goTerminalOnGuestReject(String rawReason) {
        if (service.role() != CoopConnectionRole.GUEST || pendingTerminalStopReason != null) {
            return;
        }
        // Armed, not executed. See tickTerminalStop.
        pendingTerminalStopReason = rawReason == null ? "" : rawReason;
        terminalStopDeadlineMillis = clockMillis.getAsLong() + TERMINAL_STOP_LINGER_MILLIS;
    }

    /**
     * Closes the guest's connect loop once the reject that ended it has actually left the socket
     * (Phase 21 live smoke, wrong-seed guest).
     *
     * <p><b>The defect.</b> {@code stopReconnecting} closes every link, and a link closing drops
     * whatever is still queued on it. The rejects are queued by {@code sendTo} from inside an inbound
     * handler and only reach the wire on the frame's closing {@code flushOutbound}, so calling
     * {@code stopReconnecting} from the same handler threw the reject away before it was ever
     * written. The host then saw a bare disconnect: no {@code SEED_LOCK_REJECT}, no matching
     * {@code [COOP-DOCTOR]} line, and - until the eligibility rule below - a 60 s reconnect grace for
     * a session the guest had just refused.
     *
     * <p><b>The linger.</b> Called immediately after the frame's closing flush, so in the ordinary
     * case the wait is a few microseconds: the flush hands the bytes to the kernel, the queue reads
     * empty, and the loop stops on the same frame the reject was queued. The deadline is the backstop
     * for a socket that is not draining ({@link #TERMINAL_STOP_LINGER_MILLIS}), and a peer that
     * closed first needs no linger at all - there is nothing left to write to.
     *
     * <p>Deliberately not a "wait N frames" counter: frames are however long the game makes them, and
     * what this is waiting for is the queue, which the transport can already answer.
     */
    private void tickTerminalStop() {
        if (pendingTerminalStopReason == null) {
            return;
        }
        long now = clockMillis.getAsLong();
        // Idle, not depth-zero: a reject the kernel took only the first bytes of sits in the peer's
        // pendingWrite, where the depth cannot see it, and closing on that frame truncates the very
        // frame the linger exists to deliver.
        boolean queueEmpty = service.outboundIdle();
        boolean expired = now >= terminalStopDeadlineMillis;
        boolean linkAlreadyGone = !service.isConnected();
        if (!queueEmpty && !expired && !linkAlreadyGone) {
            return;
        }
        String reason = pendingTerminalStopReason;
        pendingTerminalStopReason = null;
        if (expired && !queueEmpty) {
            CoopLog.warn(CoopNetPump.class, "Coop could not flush the reject to the host within "
                    + (TERMINAL_STOP_LINGER_MILLIS / 1000L) + " s; closing the connect loop anyway."
                    + " The host will see a bare disconnect rather than the reason.");
        }
        try {
            service.stopReconnecting(reason);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not stop the connect loop after a reject", ex);
        }
    }

    private void requestDesyncDialog(coop.ui.CoopDesyncReason reason) {
        if (!coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.DESYNC,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null)) {
            // Only reconnect outranks this, and it is on screen exactly while the link might still
            // come back. The reason is kept, so the next tick re-offers the dialog once it is gone.
            return;
        }
        // The two lower-ranked screens are asking about a join that has already failed.
        lobbyDialogs.close();
        lobbyDialog = null;
        connectingDialogs.close();
        connectingDialog = null;
        desyncDialogs.request(coop.ui.CoopDesyncDialog.forReason(reason, service.role(),
                this::onDesyncDialogClosed, desyncRetryAction(reason)));
    }

    /**
     * What "Try again" does. Always null today, and the reason is worth writing down rather than
     * rediscovering.
     *
     * <p>{@link coop.ui.CoopDesyncReason#retryable()} is false for every seed and mod reason by
     * construction, so the only candidate is a transient session cause —
     * {@link coop.ui.CoopDesyncReason.SessionCause#HOST_IN_GRACE}, the host being mid-grace for
     * somebody else. And that is exactly the case where nothing needs re-arming: this path never
     * calls {@link #goTerminalOnGuestReject}, so the guest's TCP connect loop was never stopped, it
     * is still dialling every few seconds, and {@link #tickDesyncDialog()} drops this dialog by
     * itself the moment a fresh handshake validates. A button labelled "Try again" that starts
     * nothing is worse than no button: it invites the player to press it and conclude the mod is
     * broken when nothing visibly happens.
     *
     * <p>The one re-arm the transport does offer, {@code CoopNetService.connect}, is not usable here:
     * it runs a full {@code shutdownLocked} first, which would tear down a link that may already be
     * back up by the time the player reads the dialog.
     */
    private Runnable desyncRetryAction(coop.ui.CoopDesyncReason reason) {
        return null;
    }

    /** Close: log it and drop the dialog. Nothing else — the session ended when the reject landed. */
    private void onDesyncDialogClosed() {
        if (desyncReason != null) {
            CoopLog.info(CoopNetPump.class, "Coop desync dialog closed (" + desyncReason.code() + ")");
        }
        desyncReason = null;
        desyncDialogs.close();
    }

    /**
     * The HUD line for {@link CoopLobbyState#REJECTED}.
     *
     * <p>Two different rejects land in that state and only one of them used to be readable.
     * {@code guestRejectLobby} stores {@link coop.session.CoopSessionState#rejectReason()}, which the
     * HUD has always printed. {@code rejectHandshake} — every mod mismatch, every seed and campaign
     * mismatch — stores its text in a different field, so the HUD fell back to a bare "connection
     * rejected" for precisely the failures that need the most explaining.
     *
     * <p>So: the lobby reason when there is one, otherwise the desync code and its three-word cause,
     * which is what the dialog and the feed banner beside it are both already saying. The player ends
     * up with "rejected: COOP-SEED, seed mismatch" on the HUD after the dialog has been dismissed,
     * which is enough to find the {@code [COOP-DOCTOR]} line in the log.
     */
    private String rejectedHudStatus() {
        String lobbyReason = sessionState.rejectReason();
        if (lobbyReason != null && !lobbyReason.trim().isEmpty()) {
            return CoopHudState.rejectedStatus(lobbyReason);
        }
        coop.ui.CoopDesyncReason reason = desyncReason;
        if (reason == null) {
            String raw = sessionState.handshakeRejectReason();
            if (raw == null || raw.trim().isEmpty()) {
                return CoopHudState.rejectedStatus(null);
            }
            // No classified reason yet (the HUD can render on the same frame the reject lands, before
            // the funnel has run): classify defensively rather than print the raw diff, which is a
            // multi-line developer artifact and would run off the HUD line.
            reason = coop.ui.CoopDesyncReason.classify(raw, coop.ui.CoopDesyncReason.Source.OTHER);
        }
        return CoopHudState.rejectedStatus(
                reason.code() + ", " + coop.ui.CoopDesyncDialog.shortCause(reason));
    }

    /** True when a desync dialog already owns this exact failure text; see {@link #desyncOwnsFailure}. */
    private boolean desyncOwnsReason(String rawReason) {
        coop.ui.CoopDesyncReason current = desyncReason;
        if (current == null || rawReason == null) {
            return false;
        }
        return current.rawReason().equals(rawReason.trim());
    }

    /**
     * Frame tick, run before {@link #tickLobby()} so the lower-ranked controllers see this one's
     * request on the same frame. Outside {@code tickLobby} on purpose: that method returns early for
     * a released lobby and for {@code role == NONE}, and both are states a desync dialog has to
     * survive — a resume reject arrives precisely when the session is being torn down.
     */
    private void tickDesyncDialog() {
        if (desyncReason != null && sessionState.handshakeValidated()) {
            // A later handshake succeeded, so whatever this dialog is about has been superseded. Only
            // reachable on the host, which stays in its lobby and can admit a corrected guest.
            onDesyncDialogClosed();
            return;
        }
        if (desyncReason != null && !desyncDialogs.isRequested()) {
            // Held back by the reconnect dialog on an earlier frame; re-offer now that it is gone.
            requestDesyncDialog(desyncReason);
        }
        desyncDialogs.tick();
    }

    // ---- Phase 21 session stats --------------------------------------------------------------------

    /**
     * The live tally, loaded from the save on first use.
     *
     * <p>Lazily rather than in the constructor: the pump is built during {@code onGameLoad}, and
     * reading {@code getPersistentData()} there would race the engine's own restore on some paths.
     * The first frame that asks is always after the sector is fully up.
     *
     * <p>Installing the intel page's source here rather than at construction is the same idea — the
     * page renders from whatever this returns, and a page pointed at a tally that was about to be
     * replaced by the saved one would show zeroes for a frame.
     */
    private coop.stats.CoopSessionStats sessionStats() {
        if (sessionStats == null) {
            coop.stats.CoopSessionStats loaded = coop.stats.CoopSessionStatsStore.readFromCurrentSector();
            sessionStats = loaded == null ? new coop.stats.CoopSessionStats() : loaded;
            // Carry the saved day count forward: noteDaysElapsed is a monotonic gauge, so a reload
            // that restarted the base timestamp would otherwise freeze the counter at its old value
            // for however long the session had already run.
            statsDayOffset = sessionStats.daysElapsed();
            statsBaseTimestamp = 0L;
            coop.stats.CoopSessionStatsStore.publish(sessionStats);
            coop.ui.CoopSessionStatsIntel.setSource(() -> sessionStats, this::awayPlayerIds);
        }
        return sessionStats;
    }

    /**
     * Whose column renders as "away": the peer, while it is disconnected or inside a reconnect grace
     * window. Read from a remembered id because {@code sessionState.remotePlayerId()} is cleared by
     * the very disconnect that makes the peer away, so reading it live would always answer "nobody".
     */
    private java.util.Set<String> awayPlayerIds() {
        String remote = lastRemotePlayerId;
        if (remote == null || remote.isEmpty()) {
            return java.util.Set.of();
        }
        boolean present = service.isConnected() && !reconnect.active();
        return present ? java.util.Set.of() : java.util.Set.of(remote);
    }

    /**
     * Campaign days since this tally started, on the one scale everything in {@link
     * coop.stats.CoopSessionStats} shares (the days-elapsed gauge and every ship-loss entry's day).
     *
     * <p>Built from a base {@code getTimestamp()} plus the offset carried out of the save rather than
     * from an absolute campaign day, because there is no absolute-day API that survives a cycle
     * rollover without hand-rolling the calendar arithmetic.
     */
    private float statsDay() {
        try {
            SectorAPI sector = sectorOrNull();
            if (sector == null || sector.getClock() == null) {
                return statsDayOffset;
            }
            if (statsBaseTimestamp == 0L) {
                statsBaseTimestamp = sector.getClock().getTimestamp();
                return statsDayOffset;
            }
            return statsDayOffset + Math.max(0f, sector.getClock().getElapsedDaysSince(statsBaseTimestamp));
        } catch (RuntimeException | LinkageError ex) {
            return statsDayOffset;
        }
    }

    /**
     * Frame entry for the tally. Both roles run it — the guest needs the intel page's source
     * installed and its own received copy stored — but only the host samples and broadcasts.
     */
    private void tickSessionStats(long now) {
        if (service.role() == CoopConnectionRole.NONE && sessionStats == null) {
            // Solo, or a campaign that has not started coop yet. The stats page hides itself while no
            // source is installed, and that is the whole solo-load answer -- creating the tally here
            // would put an empty "Coop Stats" entry in the intel screen of a campaign that has never
            // had a session. Once a role exists the tally stays for the life of the pump, so an ended
            // session keeps its counters and its page.
            return;
        }
        coop.stats.CoopSessionStats stats = sessionStats();
        String remote = sessionState.remotePlayerId();
        if (remote != null && !remote.isEmpty()) {
            lastRemotePlayerId = remote;
        }
        if (now >= nextStatsSampleAtMillis) {
            nextStatsSampleAtMillis = now + STATS_SAMPLE_INTERVAL_MILLIS;
            // Ahead of the playable gate, because the failure this covers is a save, not a session:
            // both intel entries are removed by beforeGameSave and re-added by afterGameSave, so a
            // throw in between leaves the player with no coop pages at all until the next load. Two
            // map lookups a second, and the registration itself only runs when one is missing.
            reRegisterMissingIntelPages();
            if (isSessionPlayable()) {
                if (service.role() == CoopConnectionRole.HOST) {
                    sampleHostStats(stats, now);
                } else {
                    // Phase 21 red-team item 10. The guest tallies nothing -- the host owns the
                    // numbers -- but its own hulls still have to be *reported*, and sendShipLost is
                    // only reachable from the settle. Behind the HOST gate it was unreachable, so a
                    // guest could lose a fleet and the losses page would never hear about it.
                    settleGuestShipLosses(stats);
                }
            }
        }
        if (isSessionPlayable()) {
            maybeSendSessionStats(now, false);
        }
    }

    /** Guest half of the ship-loss diff; the host does this inside {@link #sampleHostStats}. */
    private void settleGuestShipLosses(coop.stats.CoopSessionStats stats) {
        try {
            SectorAPI sector = sectorOrNull();
            if (sector == null) {
                return;
            }
            maybeSettleShipLosses(stats, sector, statsDay());
            maybeSettleLootSplit(sector, clockMillis.getAsLong());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not settle the guest's hull losses", ex);
        }
    }

    /**
     * Re-adds either coop intel entry if it is not on the intel manager. A map lookup per entry per
     * second; the registration itself only runs when something is actually missing.
     */
    private void reRegisterMissingIntelPages() {
        try {
            SectorAPI sector = sectorOrNull();
            if (sector == null) {
                return;
            }
            com.fs.starfarer.api.campaign.comm.IntelManagerAPI manager = sector.getIntelManager();
            if (manager == null) {
                return;
            }
            if (isIntelMissing(manager, coop.ui.CoopSessionIntel.class)) {
                coop.ui.CoopSessionIntel.ensureRegistered(sector);
            }
            if (isIntelMissing(manager, coop.ui.CoopSessionStatsIntel.class)) {
                coop.ui.CoopSessionStatsIntel.ensureRegistered(sector);
            }
        } catch (RuntimeException | LinkageError ex) {
            // An intel manager that will not answer is not a reason to lose the frame.
        }
    }

    private static boolean isIntelMissing(com.fs.starfarer.api.campaign.comm.IntelManagerAPI manager,
                                          Class<?> type) {
        java.util.List<com.fs.starfarer.api.campaign.comm.IntelInfoPlugin> found = manager.getIntel(type);
        return found == null || found.isEmpty();
    }

    /**
     * The once-per-second host sample: the gauges and the two per-frame-shaped counters (distance,
     * systems, time flown together) that would cost a frame's work to measure at 60 Hz and cost
     * nothing at 1 Hz. Every engine call is wrapped; a sample that fails is skipped, not retried.
     */
    private void sampleHostStats(coop.stats.CoopSessionStats stats, long now) {
        try {
            // The roster. notePlayer is add-or-rename, so calling it every second is idempotent by
            // construction, and doing it here rather than at session start is what makes the columns
            // survive a reload with no separate restore step.
            String hostId = sessionState.localPlayerId();
            if (hostId != null && !hostId.isEmpty()) {
                stats.notePlayer(hostId, sessionState.localName());
            }
            String guestId = sessionState.remotePlayerId();
            if (guestId != null && !guestId.isEmpty()) {
                stats.notePlayer(guestId, sessionState.remoteName());
            }

            stats.noteDaysElapsed(statsDay());

            SectorAPI sector = sectorOrNull();
            if (sector == null) {
                return;
            }
            com.fs.starfarer.api.campaign.CampaignFleetAPI hostFleet = sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.CampaignFleetAPI guestMirror =
                    coop.fleet.CoopGuestMirrorHandle.current();

            String hostLocation = sampleFleet(stats, hostId, hostFleet, hostTrack);
            String guestLocation = sampleFleet(stats, guestId, guestMirror, guestTrack);

            // "Together" = the same containing location, for v1. The spec allows "or within mutual
            // sensor range"; same-location is the half that needs no per-frame range maths and no
            // agreement about whose sensor strength counts, and in a game where a system is the unit
            // of shared activity it is also the half a player would recognise. Mutual-sensor-range is
            // recorded as the refinement, not built.
            //
            // The credit is a wall second of *flying*, so a stopped clock earns nothing: the sample
            // is on a wall-clock cadence, and without this gate twenty minutes parked in a market
            // screen (shared pause, both fleets frozen in the same system) added twenty minutes of
            // "flown together" to a stat whose own card reads as time in flight.
            if (hostLocation != null && hostLocation.equals(guestLocation) && !sector.isPaused()) {
                stats.noteTogether(STATS_SAMPLE_INTERVAL_MILLIS / 1000f);
            }

            if (now >= nextStatsNetWorthAtMillis) {
                nextStatsNetWorthAtMillis = now + STATS_NET_WORTH_INTERVAL_MILLIS;
                sampleHostNetWorth(stats, hostId, sector);
            }

            float day = statsDay();
            if (lastColonyCountDay < 0f || day - lastColonyCountDay >= 1f) {
                lastColonyCountDay = day;
                stats.noteColoniesHeld(countPlayerFactionMarkets(sector));
            }

            maybeSettleShipLosses(stats, sector, day);
            maybeSettleLootSplit(sector, now);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop session stats sample failed", ex);
        }
    }

    /**
     * Distance and systems-visited for one fleet. Returns the fleet's containing-location id, or null
     * when there is no fleet to sample.
     *
     * <p>The distance anchor is reset (not differenced) whenever the containing location changes: a
     * jump into hyperspace moves a fleet thousands of units in one frame in a different coordinate
     * space, and counting that as travel would make the number meaningless.
     */
    private String sampleFleet(coop.stats.CoopSessionStats stats, String playerId,
                               com.fs.starfarer.api.campaign.CampaignFleetAPI fleet,
                               float[] anchor) {
        if (fleet == null || playerId == null || playerId.isEmpty()) {
            return null;
        }
        com.fs.starfarer.api.campaign.LocationAPI location = fleet.getContainingLocation();
        String locationId = CoopLocations.keyOf(location);
        if (locationId != null && !locationId.isEmpty()) {
            stats.noteSystemVisited(playerId, locationId);
        }
        org.lwjgl.util.vector.Vector2f position = fleet.getLocation();
        if (position == null) {
            return locationId;
        }
        boolean sameLocation = locationId != null && locationId.equals(lastLocationIds.get(playerId));
        if (sameLocation && anchor[2] != 0f) {
            float dx = position.x - anchor[0];
            float dy = position.y - anchor[1];
            stats.noteDistance(playerId, (float) Math.sqrt(dx * dx + dy * dy));
        }
        anchor[0] = position.x;
        anchor[1] = position.y;
        anchor[2] = 1f;
        lastLocationIds.put(playerId, locationId == null ? "" : locationId);
        return locationId;
    }

    /**
     * Net worth, as liquid credits, for both players.
     *
     * <p>There is no net-worth API in 0.98a, and the two obvious extensions — summing
     * {@code FleetMemberAPI.getBaseValue()} and cargo base values — are only available for the host's
     * own fleet: the guest half arrives as {@code GUEST_SNAPSHOT}, which carries credits and hull ids
     * but no valuations. Measuring the two columns differently would be worse than measuring both
     * narrowly, so both are credits and the page's footer says so.
     */
    private void sampleHostNetWorth(coop.stats.CoopSessionStats stats, String hostId, SectorAPI sector) {
        if (hostId == null || hostId.isEmpty()) {
            return;
        }
        try {
            if (sector.getPlayerFleet() != null && sector.getPlayerFleet().getCargo() != null
                    && sector.getPlayerFleet().getCargo().getCredits() != null) {
                stats.noteNetWorth(hostId,
                        (long) sector.getPlayerFleet().getCargo().getCredits().get());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not read the host's credits for the stats page", ex);
        }
    }

    /** How many markets the shared player faction holds right now; the colonies-held gauge. */
    private int countPlayerFactionMarkets(SectorAPI sector) {
        try {
            if (sector.getEconomy() == null) {
                return 0;
            }
            int held = 0;
            for (com.fs.starfarer.api.campaign.econ.MarketAPI market : sector.getEconomy().getMarketsCopy()) {
                if (market != null && market.isPlayerOwned()) {
                    held++;
                }
            }
            return held;
        } catch (RuntimeException | LinkageError ex) {
            return (int) sessionStats().coloniesHeldTeam();
        }
    }

    /**
     * Host broadcast of the whole tally on the {@code GUEST_SNAPSHOT} cadence, plus one immediately
     * after the lobby releases so the page is populated from the first minute of play rather than
     * from the first 30-second boundary.
     *
     * @param force true for the post-release send, which ignores the interval
     */
    private void maybeSendSessionStats(long now, boolean force) {
        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                || !peerProvenForOutbound()
                || !isGameplaySessionActive() || sessionState.sessionId() == null) {
            return;
        }
        if (!force && now < nextStatsBroadcastAtMillis) {
            return;
        }
        nextStatsBroadcastAtMillis = now + STATS_BROADCAST_INTERVAL_MILLIS;
        try {
            CoopMessages.Message message = CoopMessages.sessionStats(sessionState.sessionId(),
                    service.nextSeq(), now,
                    coop.stats.CoopSessionStatsCodec.encodePayload(sessionStats()));
            service.send(message);
            log("outbound", message);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not send SESSION_STATS", ex);
        }
    }

    /**
     * Guest: replace the local copy with the host's. Wholesale, not merged — the host is the only
     * tallier, so anything the guest holds is a strictly older copy of the same thing.
     */
    private void handleSessionStats(CoopMessages.Message message) {
        // net-fix-4: the session gate the default dispatch arm applies to every other campaign
        // message. SESSION_STATS and SHIP_LOST are routed around it by their own switch arms, so
        // they have to carry it themselves.
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        try {
            coop.stats.CoopSessionStats received =
                    coop.stats.CoopSessionStatsCodec.decodePayload(message.payloadJson());
            sessionStats = received;
            statsDayOffset = received.daysElapsed();
            statsBaseTimestamp = 0L;
            coop.stats.CoopSessionStatsStore.publish(received);
            coop.ui.CoopSessionStatsIntel.setSource(() -> sessionStats, this::awayPlayerIds);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply SESSION_STATS", ex);
        }
    }

    // ---- R4-2 world fingerprint -------------------------------------------------------------------

    /**
     * Both roles, once every {@link #WORLD_FINGERPRINT_INTERVAL_MILLIS}: sample the shared campaign,
     * send the digest, and let the peer compare it with its own. This side does its comparing on the
     * <em>receive</em> side only, so two peers on opposite 30 s phases still produce exactly one
     * comparison per received sample rather than two.
     *
     * <p>A new session id resets the monitor: the three-strike latch and the two-minute throttle are
     * per-session facts, and carrying them into a fresh session would suppress the first divergence
     * of a campaign that has only just loaded.
     */
    private void tickWorldFingerprint(long now) {
        String sessionId = sessionState.sessionId();
        if (!Objects.equals(worldFingerprintSessionId, sessionId)) {
            worldFingerprintSessionId = sessionId;
            worldFingerprintMonitor.reset();
            nextWorldFingerprintAtMillis = now;
            // R8.8: a divergence belongs to the session that reported it.
            lastDesyncComponent = "";
            lastDesyncAtMillis = 0L;
        }
        if (sessionId == null || !isSessionPlayable() || !service.isConnected()
                || !peerProvenForOutbound()) {
            return;
        }
        if (now < nextWorldFingerprintAtMillis) {
            return;
        }
        nextWorldFingerprintAtMillis = now + WORLD_FINGERPRINT_INTERVAL_MILLIS;
        try {
            CoopWorldSnapshot.Capture capture = CoopWorldSnapshot.capture(sectorOrNull());
            if (capture == null) {
                return;
            }
            CoopMessages.Message message = CoopMessages.worldFingerprint(sessionId,
                    service.nextSeq(), now, capture.fingerprint(), capture.systemId());
            service.send(message);
            log("outbound", message);
        } catch (RuntimeException | LinkageError ex) {
            // A diagnostic must never be the reason a campaign frame fails.
            CoopLog.warn(CoopNetPump.class, "Coop could not send WORLD_FINGERPRINT", ex);
        }
    }

    /**
     * Compares the peer's sample with a fresh local one and reports the first difference, subject to
     * {@link CoopWorldFingerprintMonitor}'s throttle.
     *
     * <p>The local capture is taken here rather than reused from the last outbound sample: the two
     * peers' 30 s phases are independent, so the peer's sample may be almost a full interval old. A
     * fresh read narrows the NPC-count skew to the network hop.
     */
    private void handleWorldFingerprint(CoopMessages.Message message) {
        if (!isSessionPlayable()) {
            return;
        }
        try {
            CoopMessages.WorldFingerprint received = CoopMessages.parseWorldFingerprint(message);
            CoopWorldSnapshot.Capture local = CoopWorldSnapshot.capture(sectorOrNull());
            if (local == null) {
                return;
            }
            CoopWorldFingerprintMonitor.Decision decision = worldFingerprintMonitor.observe(
                    local.fingerprint(), local.systemId(),
                    received.fingerprint(), received.systemId(),
                    clockMillis.getAsLong());
            if (!decision.reported()) {
                // R8.8: a sample that agrees is what closes the repair section. A suppressed
                // non-match leaves the previous component standing, which is correct - the worlds
                // are still apart even if the log is being spared another line.
                if (decision.status() == CoopWorldFingerprintMonitor.Status.MATCH) {
                    lastDesyncComponent = "";
                    lastDesyncAtMillis = 0L;
                }
                return;
            }
            reportWorldDivergence(decision);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not compare WORLD_FINGERPRINT", ex);
        }
    }

    /**
     * The one report a divergence produces: WARN, then the marker line, then the feed line. No dialog
     * and no repair - the detector's whole contract is to make a silently diverged world visible
     * without touching either copy of it.
     */
    private void reportWorldDivergence(CoopWorldFingerprintMonitor.Decision decision) {
        String component = decision.component();
        lastDesyncComponent = component == null ? "" : component;
        lastDesyncAtMillis = clockMillis.getAsLong();
        CoopLog.warn(CoopNetPump.class, CoopWorldFingerprintReport.warnLine(component,
                decision.localHash(), decision.remoteHash()));
        CoopLog.warn(CoopNetPump.class, CoopWorldFingerprintReport.markerLine(
                desyncCorrelationId(), service.role(), sessionState.localName(),
                sessionState.remoteName(), component, decision.localHash(), decision.remoteHash()));
        postFeed(FEED_DESYNC, clockMillis.getAsLong(), CoopWorldFingerprintReport.feedLine(
                CoopUiLang.isRussian(), component, decision.localHash(), decision.remoteHash()),
                FEED_WARN_COLOR);
    }

    // ---- R8.8: re-send the canonical state --------------------------------------------------------

    /**
     * Whether the Coop Session page should draw the repair control. A divergence the page can act on
     * is one that is still open (no matching sample since) in a playable session; the component is
     * whatever the detector blamed last.
     */
    public boolean isDesyncRepairAvailable() {
        return isSessionPlayable() && service.isConnected()
                && lastDesyncComponent != null && !lastDesyncComponent.isEmpty();
    }

    /** The open divergence's component token, or {@code ""}. Read by the page and its test seam. */
    public String desyncRepairComponent() {
        String component = lastDesyncComponent;
        return component == null ? "" : component;
    }

    /** Wall clock of the last reported divergence; 0 when there is none. */
    public long lastDesyncAtMillis() {
        return lastDesyncAtMillis;
    }

    /**
     * The repair press. On the host it re-sends directly; on a guest it asks the host, because the
     * canonical copy is the host's. Everything else about the request - which component, which
     * channel, what the words say - is the same on both sides.
     *
     * @return true when a request was actually put on the wire
     */
    public boolean requestCanonicalResend() {
        if (!isDesyncRepairAvailable()) {
            return false;
        }
        String component = desyncRepairComponent();
        try {
            if (service.role() == CoopConnectionRole.HOST) {
                boolean sent = resendCanonicalState(component);
                if (sent) {
                    // Ask for a fresh sample on the next tick instead of waiting up to 30 s: the
                    // whole point of the press is to find out whether it was enough.
                    nextWorldFingerprintAtMillis = 0L;
                    CoopLog.info(CoopNetPump.class, "Coop R8.8: host re-sent canonical component="
                            + component);
                    postFeed(FEED_DESYNC, clockMillis.getAsLong(),
                            CoopUiLang.tr("Co-op: re-sent the canonical " + component + ".",
                                    "Кооп: каноническое состояние отправлено заново (" + component + ")."),
                            FEED_WARN_COLOR);
                }
                return sent;
            }
            CoopMessages.Message request = CoopMessages.canonicalRequest(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), component);
            service.send(request);
            log("outbound", request);
            CoopLog.info(CoopNetPump.class, "Coop R8.8: guest asked the host for canonical component="
                    + component);
            postFeed(FEED_DESYNC, clockMillis.getAsLong(),
                    CoopUiLang.tr("Co-op: asked the host to re-send the canonical " + component + ".",
                            "Кооп: попросили хоста переслать каноническое состояние (" + component + ")."),
                    FEED_WARN_COLOR);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop R8.8 could not request a canonical re-send", ex);
            return false;
        }
    }

    /**
     * Host: re-send one component through the channel that already owns it.
     *
     * <p>No new repair message and no merging: the colony manager re-captures each player-owned
     * market and sends it as a canonical {@code COLONY_MGMT}, the reputation sync sends a fresh
     * {@code PLAYER_REP_SNAPSHOT}, the clock sends a {@code TIME_SNAPSHOT} and the NPC replicator
     * forgets its hash so the next tick sends the full set. The next fingerprint sample then says
     * whether that was enough.
     */
    private boolean resendCanonicalState(String component) {
        if (service.role() != CoopConnectionRole.HOST || !isSessionPlayable()) {
            return false;
        }
        switch (component == null ? "" : component) {
            case coop.desync.CoopWorldFingerprint.COMPONENT_COLONIES -> {
                int sent = campaignReplicator.resendCanonicalColonies();
                CoopLog.info(CoopNetPump.class, "Coop R8.8: canonical colonies sent for " + sent
                        + " market(s)");
                return true;
            }
            case coop.desync.CoopWorldFingerprint.COMPONENT_REPUTATION -> {
                return campaignReplicator.resendCanonicalReputation();
            }
            case coop.desync.CoopWorldFingerprint.COMPONENT_DAY -> {
                nextTimeSnapshotAtMillis = 0L;
                return true;
            }
            case coop.desync.CoopWorldFingerprint.COMPONENT_NPC -> {
                npcFleetReplicator.forceResendSet();
                return true;
            }
            default -> {
                CoopLog.warn(CoopNetPump.class, "Coop R8.8 ignoring a canonical re-send for unknown"
                        + " component=" + component);
                return false;
            }
        }
    }

    /**
     * Host: a guest pressed the repair button. The component is validated against the four names
     * the fingerprint can blame, so a stranger's frame cannot make this host walk its economy for an
     * arbitrary string.
     */
    private void handleCanonicalRequest(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.CanonicalRequest request = CoopMessages.parseCanonicalRequest(message);
            String component = request.component();
            if (!coop.desync.CoopWorldFingerprint.isComponent(component)) {
                CoopLog.warn(CoopNetPump.class, "Coop ignoring CANONICAL_REQUEST for component="
                        + component + ": not a fingerprint component");
                return;
            }
            resendCanonicalState(component);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle CANONICAL_REQUEST", ex);
        }
    }

    /** Test seam: the monitor behind the three-strike and throttle rules. */
    CoopWorldFingerprintMonitor worldFingerprintMonitorForTest() {
        return worldFingerprintMonitor;
    }

    /** Test seam: pretend the last sample reported this component, without a socket or a sector. */
    void noteWorldDivergenceForTest(String component) {
        lastDesyncComponent = component == null ? "" : component;
        lastDesyncAtMillis = component == null || component.isEmpty() ? 0L : clockMillis.getAsLong();
    }

    /** Test seam: when the next outbound sample is due. */
    long nextWorldFingerprintAtMillisForTest() {
        return nextWorldFingerprintAtMillis;
    }

    /** Test seam: forces the next sample due, so a pump test does not have to advance 30 s. */
    void forceWorldFingerprintNowForTest() {
        nextWorldFingerprintAtMillis = 0L;
    }

    /**
     * Test seam: the monitor decision for one pair of live captures, without a socket. Kept here
     * because the pump owns the per-session monitor; the comparison itself is pure.
     */
    CoopWorldFingerprintMonitor.Decision observeWorldFingerprintForTest(
            CoopWorldFingerprint.Fingerprint local, String localSystemId,
            CoopWorldFingerprint.Fingerprint remote, String remoteSystemId, long now) {
        return worldFingerprintMonitor.observe(local, localSystemId, remote, remoteSystemId, now);
    }

    /**
     * Host: one hull the guest reported losing.
     *
     * <p>net-fix-4: gated three ways, because this arm of the dispatch switch bypasses the default
     * arm's {@code isGameplaySessionActive()} check and the host's listener is open to the Internet.
     * Any client that completes a TCP connect could otherwise send a well-formed SHIP_LOST and have
     * {@code CoopSessionStats.player(id)} mint a column for a name it chose, indefinitely.
     */
    private void handleShipLost(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.ShipLost loss = CoopMessages.parseShipLost(message);
            if (!isKnownSessionPlayerId(loss.playerId())) {
                CoopLog.warn(CoopNetPump.class, "Coop ignoring SHIP_LOST for playerId="
                        + loss.playerId() + ": not a player in this session");
                return;
            }
            // Dedup guarantee: the guest sends exactly one SHIP_LOST per hull it detected missing,
            // from a roster diff it then clears (see settleShipLosses). There is no rebroadcast and
            // no echo path, so the host counts what arrives.
            sessionStats().noteShipLost(loss.playerId(), loss.hullName(), loss.hullClass(),
                    loss.systemName(), loss.day(), loss.cause());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply SHIP_LOST", ex);
        }
    }

    /** The two ids this session knows about; anything else is a stranger naming itself. */
    private boolean isKnownSessionPlayerId(String playerId) {
        if (playerId == null || playerId.trim().isEmpty()) {
            return false;
        }
        String id = playerId.trim();
        return id.equals(sessionState.localPlayerId()) || id.equals(sessionState.remotePlayerId());
    }

    // ---- Phase 21 ship-loss detection --------------------------------------------------------------

    /**
     * Roster snapshot taken when a coop battle starts, so the hulls that are gone when it settles can
     * be named.
     *
     * <p><b>Why a battle-scoped diff and not a continuous one.</b> A fleet loses members for half a
     * dozen reasons that are not losses — sold, stored, mothballed, scuttled, transferred — and a
     * continuous watcher would have to tell them apart. Between "a battle began" and "the battle
     * settled" there is only one reason a hull can vanish, and the bridge already tells both roles
     * when those two moments are ({@code CoopBattleBridge.BattleFleetListener}).
     */
    private void captureRosterBeforeBattle() {
        try {
            SectorAPI sector = sectorOrNull();
            if (sector == null || sector.getPlayerFleet() == null
                    || sector.getPlayerFleet().getFleetData() == null) {
                return;
            }
            if (shipLossDiffPending) {
                // A second battle beginning before the first one settled (a chained engagement, or a
                // recovery screen that outlived the arming frame). Settling first is what keeps the
                // first battle's losses; the old unconditional clear threw them away.
                shipLossDiffPending = false;
                settleShipLosses(sessionStats(), sector, statsDay());
            }
            preBattleRoster.clear();
            for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                    : sector.getPlayerFleet().getFleetData().getMembersListCopy()) {
                if (member == null || member.getId() == null) {
                    continue;
                }
                preBattleRoster.put(member.getId(), describeHull(member));
            }
            shipLossDiffPending = false;
        } catch (RuntimeException | LinkageError ex) {
            preBattleRoster.clear();
        }
    }

    /** Arms the diff; the settle itself waits for a frame with no screen open (see below). */
    private void armShipLossDiff() {
        shipLossDiffPending = !preBattleRoster.isEmpty();
    }

    /**
     * Takes the diff, but only on a frame where no blocking screen is open.
     *
     * <p>Post-battle salvage <em>recovers</em> hulls, and the recovery screen is the player deciding
     * which ones. Diffing while it is up would report every recoverable hull as lost and then never
     * take it back. Waiting for the screen to close costs a second of latency on a cosmetic counter
     * and removes the whole class of false positives.
     */
    private void maybeSettleShipLosses(coop.stats.CoopSessionStats stats, SectorAPI sector, float day) {
        if (!shipLossDiffPending || isVanillaBlockingScreenOpen(sector)) {
            return;
        }
        shipLossDiffPending = false;
        settleShipLosses(stats, sector, day);
    }

    private void settleShipLosses(coop.stats.CoopSessionStats stats, SectorAPI sector, float day) {
        try {
            if (preBattleRoster.isEmpty() || sector.getPlayerFleet() == null
                    || sector.getPlayerFleet().getFleetData() == null) {
                return;
            }
            java.util.Set<String> survivors = new java.util.HashSet<>();
            for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                    : sector.getPlayerFleet().getFleetData().getMembersListCopy()) {
                if (member != null && member.getId() != null) {
                    survivors.add(member.getId());
                }
            }
            String playerId = sessionState.localPlayerId();
            com.fs.starfarer.api.campaign.LocationAPI location =
                    sector.getPlayerFleet().getContainingLocation();
            String systemName = location == null ? "" : location.getName();
            for (java.util.Map.Entry<String, Hull> entry : preBattleRoster.entrySet()) {
                if (survivors.contains(entry.getKey())) {
                    continue;
                }
                String hullName = entry.getValue().name();
                String hullClass = entry.getValue().hullClass();
                if (service.role() == CoopConnectionRole.HOST) {
                    // Dedup guarantee: the roster map is cleared below, so each captured member can
                    // be reported at most once per battle.
                    stats.noteShipLost(playerId, hullName, hullClass, systemName, day, "battle");
                } else {
                    sendShipLost(playerId, hullName, hullClass, systemName, day);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not settle the post-battle hull losses", ex);
        } finally {
            preBattleRoster.clear();
        }
    }

    // ---- R9.4: ordinary post-battle loot split ---------------------------------------------------

    /**
     * R9.4: prices the fleets this client is about to fight, so the ordinary loot the battle destroys
     * can be shared when it ends.
     *
     * <p>Read at battle start because that is the last moment the other side's roster exists: vanilla
     * removes the wrecked members as the engagement is resolved, and a fleet that is destroyed
     * outright leaves the sector entirely. Each member is priced at its hull's
     * {@code getBaseValue()} - the same figure the wreck-recovery split has always used for "salvage
     * credit value" - so both halves of {@code coop.lootSplit} price loot the same way.
     */
    private void captureEnemyHullsForLoot(List<String> coopFleetIds) {
        preBattleEnemyHulls.clear();
        if (coopFleetIds == null || coopFleetIds.isEmpty()) {
            return;
        }
        try {
            SectorAPI sector = sectorOrNull();
            if (sector == null) {
                return;
            }
            java.util.Set<String> wanted = new java.util.HashSet<>(coopFleetIds);
            java.util.Map<String, CampaignFleetAPI> fleets = enemyFleetsById(sector, wanted);
            for (java.util.Map.Entry<String, CampaignFleetAPI> entry : fleets.entrySet()) {
                java.util.Map<String, Long> members = new java.util.LinkedHashMap<>();
                java.util.List<com.fs.starfarer.api.fleet.FleetMemberAPI> roster =
                        entry.getValue().getFleetData() == null ? null
                                : entry.getValue().getFleetData().getMembersListCopy();
                if (roster == null) {
                    continue;
                }
                for (com.fs.starfarer.api.fleet.FleetMemberAPI member : roster) {
                    if (member == null || member.getId() == null) {
                        continue;
                    }
                    members.put(member.getId(), hullBaseValueOf(member));
                }
                preBattleEnemyHulls.put(entry.getKey(), members);
            }
            if (!preBattleEnemyHulls.isEmpty()) {
                CoopLog.info(CoopNetPump.class, "Coop loot split: priced "
                        + preBattleEnemyHulls.size() + " engaged fleet(s) before the battle");
            }
        } catch (RuntimeException | LinkageError ex) {
            preBattleEnemyHulls.clear();
            CoopLog.warn(CoopNetPump.class,
                    "Coop could not price the engaged fleets for the loot split", ex);
        }
    }

    /**
     * R9.4: settles the ordinary-loot split of a battle the partner's fleet fought in.
     *
     * <p>Same gate as the hull-loss diff and for the same reason: the post-battle salvage and recovery
     * screens are what the player uses to take (and reclaim) the aftermath, so the diff is taken on
     * the first frame where none of them is open. Under {@code coop.lootSplit=equal} the fighting
     * player pays the partner their share of the destroyed hulls' base value through the ordinary
     * credit transfer; under {@code pilot-keeps} nothing moves.
     */
    private void maybeSettleLootSplit(SectorAPI sector, long nowMillis) {
        if (!lootSplitPending || isVanillaBlockingScreenOpen(sector)) {
            return;
        }
        lootSplitPending = false;
        try {
            long lootValue = destroyedEnemyHullValue(sector);
            preBattleEnemyHulls.clear();
            if (lootValue <= 0L) {
                return;
            }
            String policy = coop.rewards.CoopLootShare.policyName(
                    optionsPolicy.applied(CoopOptionsRegistry.LOOT_SPLIT));
            coop.rewards.CoopLootShare.Share share = coop.rewards.CoopLootShare.split(
                    lootValue, participantCount(), policy);
            int amount = coop.rewards.CoopLootShare.grantAmount(share.partnerShare(),
                    coop.campaign.CoopCreditTransfer.MAX_AMOUNT);
            if (amount <= 0) {
                CoopLog.info(CoopNetPump.class, "Coop loot split: ordinary battle loot value="
                        + lootValue + " credits policy=" + policy
                        + " partner share=0; nothing to send");
                return;
            }
            coop.campaign.CoopCreditTransfer transfer = coop.campaign.CoopCreditTransfer.active();
            if (transfer == null) {
                CoopLog.warn(CoopNetPump.class, "Coop loot split: " + amount
                        + " credits are owed to the partner but no credit transfer is installed");
                return;
            }
            coop.campaign.CoopCreditTransfer.Result result = transfer.send(amount);
            CoopLog.info(CoopNetPump.class, "Coop loot split: ordinary battle loot value=" + lootValue
                    + " credits policy=" + policy + " sent=" + amount
                    + " (fighting share=" + share.fightingShare() + ") result=" + result);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class,
                    "Coop could not settle the ordinary-loot split of a battle", ex);
        }
    }

    /**
     * The base value of every engaged member the battle did not leave alive. A fleet that is no longer
     * in the sector contributes all of its priced members: a destroyed fleet is removed outright.
     */
    private long destroyedEnemyHullValue(SectorAPI sector) {
        if (preBattleEnemyHulls.isEmpty()) {
            return 0L;
        }
        java.util.Map<String, CampaignFleetAPI> fleets =
                enemyFleetsById(sector, preBattleEnemyHulls.keySet());
        java.util.List<Long> destroyed = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, java.util.Map<String, Long>> entry
                : preBattleEnemyHulls.entrySet()) {
            CampaignFleetAPI fleet = fleets.get(entry.getKey());
            java.util.Set<String> survivors = new java.util.HashSet<>();
            if (fleet != null && fleet.getFleetData() != null) {
                java.util.List<com.fs.starfarer.api.fleet.FleetMemberAPI> roster =
                        fleet.getFleetData().getMembersListCopy();
                if (roster != null) {
                    for (com.fs.starfarer.api.fleet.FleetMemberAPI member : roster) {
                        if (member != null && member.getId() != null) {
                            survivors.add(member.getId());
                        }
                    }
                }
            }
            for (java.util.Map.Entry<String, Long> hull : entry.getValue().entrySet()) {
                if (!survivors.contains(hull.getKey())) {
                    destroyed.add(hull.getValue());
                }
            }
        }
        return coop.rewards.CoopLootShare.totalValue(destroyed);
    }

    /** The engaged fleets that are still in the sector, by engine id. */
    private java.util.Map<String, CampaignFleetAPI> enemyFleetsById(SectorAPI sector,
                                                                    java.util.Set<String> wanted) {
        java.util.Map<String, CampaignFleetAPI> out = new java.util.LinkedHashMap<>();
        if (sector == null || wanted == null || wanted.isEmpty()) {
            return out;
        }
        coop.fleet.CoopLocations.forEach(sector, location -> {
            java.util.List<CampaignFleetAPI> fleets = location == null ? null : location.getFleets();
            if (fleets == null) {
                return;
            }
            for (CampaignFleetAPI fleet : fleets) {
                if (fleet != null && fleet.getId() != null && wanted.contains(fleet.getId())) {
                    out.put(fleet.getId(), fleet);
                }
            }
        });
        return out;
    }

    /** A member's hull base value in credits, or 0 when the engine will not price it. */
    private static long hullBaseValueOf(com.fs.starfarer.api.fleet.FleetMemberAPI member) {
        try {
            if (member.getHullSpec() != null) {
                return Math.max(0L, Math.round(member.getHullSpec().getBaseValue()));
            }
        } catch (RuntimeException | LinkageError ignored) {
            // An unpriceable hull contributes nothing: the split must not invent credits.
        }
        return 0L;
    }

    private void sendShipLost(String playerId, String hullName, String hullClass, String systemName,
                              float day) {
        if (!service.isConnected() || sessionState.sessionId() == null) {
            return;
        }
        try {
            CoopMessages.Message message = CoopMessages.shipLost(sessionState.sessionId(),
                    service.nextSeq(), clockMillis.getAsLong(), playerId, hullName, hullClass,
                    systemName, day, "battle");
            service.send(message);
            log("outbound", message);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not send SHIP_LOST", ex);
        }
    }

    /**
     * One captured hull, as two fields.
     *
     * <p>Two fields and not one {@code "name|class"} string: a player is perfectly entitled to name a
     * ship {@code ISS Bar|Baz}, and the old join-then-split reported that as the hull class "Baz".
     */
    private record Hull(String name, String hullClass) {
        private Hull {
            name = name == null ? "" : name;
            hullClass = hullClass == null ? "" : hullClass;
        }
    }

    private static Hull describeHull(com.fs.starfarer.api.fleet.FleetMemberAPI member) {
        String name = "";
        String hullClass = "";
        try {
            name = member.getShipName() == null ? "" : member.getShipName();
            if (member.getHullSpec() != null) {
                hullClass = member.getHullSpec().getHullName() == null
                        ? "" : member.getHullSpec().getHullName();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A member the engine will not describe still counts as a hull; it just goes unnamed.
        }
        return new Hull(name, hullClass);
    }

    /**
     * Host: one finished battle, from either engine.
     *
     * <p>Dedup guarantee: called only when {@code battleResultReconciler.apply} returned true, and
     * that method is the mod's battle-id ledger — a repeat of the same {@code battleId} (a resend, a
     * host applying its own result twice) returns false and never reaches here.
     */
    private void noteBattleForStats(CoopBattleResult result) {
        try {
            String outcome = result.outcome() == null
                    ? "" : result.outcome().toUpperCase(java.util.Locale.ROOT);
            boolean won = outcome.contains("WIN") || outcome.contains("VICTOR");
            sessionStats().noteBattle(result.engagingPlayerId(), won);
            sessionStats().noteFleetsDestroyed(result.destroyedFleetIds().size());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not tally a battle result", ex);
        }
    }

    /** The replicator's tally hooks; see {@link coop.campaign.CoopCampaignReplicator.StatsSink}. */
    private final class StatsSink implements coop.campaign.CoopCampaignReplicator.StatsSink {

        @Override
        public void onTrade(String playerId, String marketId, long netCredits) {
            hostTally(stats -> stats.noteTrade(playerId, marketId, netCredits));
        }

        @Override
        public void onMissionClaimed(String playerId) {
            hostTally(stats -> stats.noteMissionClaimed(playerId));
        }

        @Override
        public void onSalvageConsumed() {
            hostTally(coop.stats.CoopSessionStats::noteSalvage);
        }

        @Override
        public void onColonyFounded(String playerId) {
            hostTally(stats -> stats.noteColonyFounded(playerId));
        }
    }

    /** Runs a tally on the host only, wrapped: a cosmetic counter must never fail a frame. */
    private void hostTally(java.util.function.Consumer<coop.stats.CoopSessionStats> tally) {
        if (service.role() != CoopConnectionRole.HOST) {
            return;
        }
        try {
            tally.accept(sessionStats());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop session stats tally failed", ex);
        }
    }

    /** Test read: the live tally. */
    coop.stats.CoopSessionStats sessionStatsForTest() {
        return sessionStats();
    }

    // Test seams for the lobby's option callbacks. In play these are Runnables the dialog holds;
    // a unit test has no engine to press an option on, so it presses them here instead.

    void lobbyStartForTest() {
        onLobbyStartPressed();
    }

    void lobbyStartAnywayForTest() {
        onLobbyStartAnyway();
    }

    void lobbyCancelCountdownForTest() {
        onLobbyCancelCountdown();
    }

    void lobbyReadyToggleForTest(boolean ready) {
        onLobbyReadyToggled(ready);
    }

    void connectingCancelForTest() {
        onConnectingCancelled();
    }

    // Test seams for the battle bridge's two edges. In play these arrive from
    // CoopBattleBridge.BattleFleetListener; a unit test has no engine to fight a battle in.

    void battleBegunForTest() {
        onLocalBattleBegun(java.util.List.of());
    }

    void battleConcludedForTest() {
        onBattleConcluded(java.util.List.of(), true);
    }

    /**
     * Frame entry for the lobby. Runs after the inbound drain and before the pause hold, so a release
     * decided on this frame is applied by this frame's {@code syncHostSharedPause}.
     */
    private void tickLobby() {
        CoopConnectionRole role = service.role();
        long now = clockMillis.getAsLong();
        if (role == CoopConnectionRole.NONE) {
            closeLobbyUi();
            resetLobbyState();
            return;
        }
        if (sessionState.lobbyReleased()) {
            // Playing. Nothing to render, and the roster is dropped so a later handshake starts clean.
            if (lobbyOpenLogged || lobbyRoster.size() > 0) {
                closeLobbyUi();
                resetLobbyState();
            }
            return;
        }
        if (!lobbyOpenLogged) {
            lobbyOpenLogged = true;
            lobbyOpenedAtMillis = now;
            lobbyRoster.open(now);
            CoopLog.info(CoopNetPump.class, "Coop lobby opened as " + role);
        }

        // Safety valve, evaluated before anything else can hold the clock for a lobby that has no
        // surface: without a campaign UI there is nothing to show, and holding a world paused with no
        // way to release it is strictly worse than falling back to the pre-lobby behaviour. In a
        // loaded campaign the UI is always there, so this never fires in play.
        //
        // Phase 21 red-team: a *single* null-UI frame used to be enough, and a null read is exactly
        // what the engine hands back on a load frame, between screens, or on any frame the getter
        // throws. Releasing the gate on one of those would start the session behind the players'
        // backs. A whole second of them is a UI that is genuinely not coming.
        if (isGameplaySessionActive() && !campaignUiAvailable()) {
            lobbyNoUiFrames++;
            if (lobbyNoUiFrames >= LOBBY_NO_UI_RELEASE_FRAMES && sessionState.releaseLobby()
                    && !lobbyNoUiReleaseLogged) {
                lobbyNoUiReleaseLogged = true;
                CoopLog.warn(CoopNetPump.class, "Coop lobby released without opening: no campaign UI"
                        + " to show it on for " + lobbyNoUiFrames + " consecutive frames");
            }
            closeLobbyUi();
            return;
        }
        lobbyNoUiFrames = 0;

        if (role == CoopConnectionRole.HOST) {
            tickHostLobby(now);
        } else {
            tickGuestLobby(now);
        }

        // Precedence: reconnect > desync (future) > lobby > connecting. A controller never requests
        // while a higher-ranked one is on screen, so two coop dialogs can never fight for the slot.
        lobbyDialogs.tick();
        connectingDialogs.tick();
    }

    /** True when there is a campaign UI to put a dialog on. */
    private static boolean campaignUiAvailable() {
        try {
            SectorAPI sector = Global.getSector();
            return sector != null && sector.getCampaignUI() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private void resetLobbyState() {
        lobbyRoster.clear();
        lobbyOpenLogged = false;
        lobbyStartAnyway = false;
        lastLobbyStatusKey = null;
        nextLobbyStatusAtMillis = 0L;
        lobbyNoUiFrames = 0;
        guestReportedPhase = null;
        guestReportedReady = false;
        guestReadyStatePending = false;
        guestReadyRequested = false;
        lastSentJoinPhase = null;
        lastSentReady = null;
        guestConnectStartedAtMillis = 0L;
        guestJoinCancelled = false;
    }

    private void closeLobbyUi() {
        lobbyDialogs.close();
        connectingDialogs.close();
        lobbyDialog = null;
        connectingDialog = null;
    }

    // ---- host side ---------------------------------------------------------------------------------

    private void tickHostLobby(long now) {
        String hostId = sessionState.localPlayerId();
        if (hostId == null) {
            return;
        }
        lobbyRoster.setHost(hostId, sessionState.localName(), now);

        java.util.List<coop.session.CoopSessionState.PeerSession> activeGuests = sessionState.guests();
        if (!activeGuests.isEmpty()) {
            for (coop.session.CoopSessionState.PeerSession peer : activeGuests) {
                String guestId = peer.playerId();
                boolean fresh = lobbyRoster.row(guestId) == null;
                if (lobbyRoster.admit(guestId, peer.name(), now) && fresh) {
                    postFeed(FEED_LOBBY_JOINED, now,
                            "Co-op: " + peer.name() + " joined the lobby.", FEED_GOOD_COLOR);
                }
                applyDerivedGuestPhase(guestId, now);
                applyReportedGuestReady(guestId, now);
                if (reconnect.hostWaiting() && guestId.equals(sessionState.remotePlayerId())) {
                    if (lobbyRoster.cancelCountdown()) {
                        CoopLog.info(CoopNetPump.class, "Coop lobby countdown cancelled: "
                                + peer.name() + " dropped mid-countdown");
                        postFeed(FEED_LOBBY_CANCELLED, now, "Co-op: countdown cancelled - "
                                + peer.name() + " dropped.", FEED_WARN_COLOR);
                    }
                    lobbyStartAnyway = false;
                    lobbyRoster.markReconnecting(guestId, now, reconnect.remainingMillis(now));
                } else {
                    lobbyRoster.markReconnected(guestId, now);
                }
            }
        } else {
            dropDepartedGuestRows(now);
        }

        // Never while a grace window is open: the guest cannot be told about a release it is not
        // connected to hear, and the whole point of the window is that it is coming back.
        if (!reconnect.active() && lobbyRoster.countdownElapsed(now)) {
            releaseLobbyNow(now, lobbyStartAnyway);
            return;
        }

        // Players already readied up and pressed Start in the Title Screen Pre-Game Lobby:
        // skip the duplicate in-save CoopLobbyDialog completely and release straight into gameplay.
        if (coop.ui.CoopInGameLauncherSession.shared().wasLaunchedFromPreGameLobby()) {
            closeLobbyUi();
            if (!reconnect.active() && (lobbyRoster.allReady() || activeGuests.isEmpty())) {
                releaseLobbyNow(now, activeGuests.isEmpty());
                return;
            }
            maybeSendLobbyStatus(now, false);
            return;
        }

        maybeSendLobbyStatus(now, false);
        requestLobbyDialog();
    }

    /**
     * The phase the host can work out on its own (link, handshake, seed lock), merged with whatever
     * the guest reported. A guest on an older build that never sends {@code READY_STATE} still shows
     * real progress up to {@link coop.session.CoopJoinPhase#SEED_LOCKED} this way.
     *
     * <p>Only ever moves forward: a derived floor must never demote a row that has already readied.
     */
    private void applyDerivedGuestPhase(String guestId, long now) {
        coop.session.CoopJoinPhase derived = coop.session.CoopJoinPhase.LINK_ESTABLISHED;
        coop.session.CoopSessionState.PeerSession peer = sessionState.guest(guestId);
        boolean peerHandshake = peer != null ? peer.handshakeValidated() : sessionState.handshakeValidated();
        boolean peerSeedLocked = peer != null ? peer.seedLocked() : sessionState.seedLong() != null;
        if (peerHandshake) {
            derived = coop.session.CoopJoinPhase.VERSIONS_MATCHED;
        }
        if (peerSeedLocked || (sessionState.seedLong() != null && guestId.equals(sessionState.remotePlayerId()))) {
            derived = coop.session.CoopJoinPhase.SEED_LOCKED;
        }
        coop.session.CoopJoinPhase reported = guestReportedPhases.getOrDefault(guestId,
                guestId.equals(sessionState.remotePlayerId())
                        ? guestReportedPhase : coop.session.CoopJoinPhase.LINK_ESTABLISHED);
        coop.session.CoopJoinPhase target = coop.session.CoopJoinPhase.max(derived, reported);
        if (target == coop.session.CoopJoinPhase.READY) {
            target = coop.session.CoopJoinPhase.SNAPSHOT_APPLIED;
        }
        coop.session.CoopLobbyRoster.Row row = lobbyRoster.row(guestId);
        if (row == null || row.phase().atLeast(target)) {
            return;
        }
        lobbyRoster.setPhase(guestId, target, now);
    }

    private void applyReportedGuestReady(String guestId, long now) {
        boolean pending = guestReadyPendingIds.contains(guestId)
                || (guestReadyStatePending && guestId.equals(sessionState.remotePlayerId()));
        if (!pending) {
            return;
        }
        coop.session.CoopLobbyRoster.Row row = lobbyRoster.row(guestId);
        if (row == null) {
            return;
        }
        if (!row.phase().atLeast(coop.session.CoopJoinPhase.SNAPSHOT_APPLIED)) {
            return;
        }
        guestReadyPendingIds.remove(guestId);
        if (guestId.equals(sessionState.remotePlayerId())) {
            guestReadyStatePending = false;
        }
        boolean ready = guestReportedReadies.getOrDefault(guestId, guestReportedReady);
        boolean changed = lobbyRoster.setReady(guestId, ready, now);
        String name = sessionState.guestDisplayName(guestId);
        if (!ready && lobbyRoster.cancelCountdown()) {
            lobbyStartAnyway = false;
            CoopLog.info(CoopNetPump.class, "Coop lobby countdown cancelled by " + name);
            postFeed(FEED_LOBBY_CANCELLED, now, "Co-op: countdown cancelled by " + name + ".",
                    FEED_WARN_COLOR);
        }
        if (!changed) {
            return;
        }
        if (ready) {
            postFeed(FEED_LOBBY_READY, now, "Co-op: " + name + " is ready.", FEED_GOOD_COLOR);
        } else {
            postFeed(FEED_LOBBY_UNREADY, now, "Co-op: " + name + " is no longer ready.",
                    FEED_WARN_COLOR);
        }
    }

    /**
     * The guest is gone from the session record. A join that never reached
     * {@link coop.session.CoopJoinPhase#SNAPSHOT_APPLIED} leaves no partial state and no stuck row;
     * anything later has already had its chance at the reconnect grace by the time we get here.
     */
    private void dropDepartedGuestRows(long now) {
        for (coop.session.CoopLobbyRoster.Row row : lobbyRoster.rows()) {
            if (row.host()) {
                continue;
            }
            boolean partial = !row.phase().atLeast(coop.session.CoopJoinPhase.SNAPSHOT_APPLIED);
            String name = row.name();
            if (lobbyRoster.dropPartial(row.playerId()) || lobbyRoster.remove(row.playerId())) {
                lobbyRoster.cancelCountdown();
                postFeed(FEED_LOBBY_LEFT, now, "Co-op: " + name
                        + (partial ? " dropped during the handshake." : " left the lobby."),
                        FEED_WARN_COLOR);
            }
        }
    }

    /**
     * Clears out what a departed partner left in the lobby (Phase 21 live smoke, second finding).
     *
     * <p><b>The bug.</b> The countdown-cancel path keeps the lobby open with the dropped player's row
     * in its reconnecting state, which is right while the wait is running and wrong the moment it
     * stops. Nothing removed that row when the wait ended, and {@link #dropDepartedGuestRows} could
     * not: it only runs while the session record has no guest at all, and a relaunch rejoin fills
     * that slot on the same frame the wait ends. The host lobby then showed three rows - the host,
     * the ghost of the old connection still counting, and the real returning guest - so
     * {@code allReady()} was false and the host was offered "Start anyway" for a partner who was
     * ready.
     *
     * <p>Also drops the phase and ready the departed guest last reported. Those describe a player who
     * is gone; carried into the next round they show the newcomer further along than it is, and a
     * still-pending ready would apply to it the moment its row reached SNAPSHOT_APPLIED.
     *
     * @param keepPlayerId the one guest allowed to stay (the peer being admitted), or null to drop
     *                     every guest row; v1 has exactly one guest slot, so two guest rows is always
     *                     wrong and the survivor is whoever this side is actually talking to
     * @return true when anything was dropped
     */
    private boolean forgetDepartedGuestLobbyRows(String keepPlayerId, String why) {
        boolean dropped = false;
        for (coop.session.CoopLobbyRoster.Row row : lobbyRoster.rows()) {
            if (row.host() || (keepPlayerId != null && keepPlayerId.equals(row.playerId()))) {
                continue;
            }
            String name = row.name();
            String id = row.playerId();
            if (lobbyRoster.remove(id)) {
                dropped = true;
                CoopLog.info(CoopNetPump.class, "Coop lobby row dropped for " + name
                        + " (playerId=" + id + "): " + why);
            }
        }
        if (!dropped) {
            return false;
        }
        // The countdown belonged to a roster that no longer exists, and so did the override the host
        // may have armed against it.
        lobbyRoster.cancelCountdown();
        lobbyStartAnyway = false;
        guestReportedPhase = null;
        guestReportedReady = false;
        guestReadyStatePending = false;
        return true;
    }

    /** Host: the roster on the wire, in the fixed order the lobby renders it. */
    private java.util.List<CoopMessages.LobbyPlayer> lobbyWirePlayers(long now) {
        java.util.List<CoopMessages.LobbyPlayer> players = new java.util.ArrayList<>();
        for (coop.session.CoopLobbyRoster.Row row : lobbyRoster.rows()) {
            // Remaining grace, not elapsed-since-drop: the guest renders the same countdown the
            // host does, off the same coordinator, without either side trusting the other's clock.
            long reconnecting = row.reconnectingUntilMillis() == null
                    ? -1L
                    : Math.max(0L, row.reconnectingUntilMillis() - now);
            players.add(new CoopMessages.LobbyPlayer(row.playerId(), row.name(), row.phase().name(),
                    row.ready(), reconnecting, row.reason()));
        }
        return players;
    }

    /**
     * Host: broadcasts the roster on every change and at least once a second while the lobby is open.
     * The countdown's remaining milliseconds are deliberately left out of the coalescing key - they
     * change every frame, and including them would turn a three-second countdown into a per-frame
     * broadcast for no extra information.
     */
    private void maybeSendLobbyStatus(long now, boolean released) {
        if (!isGameplaySessionActive() || !service.isConnected() || !peerProvenForOutbound()
                || sessionState.remotePlayerId() == null || sessionState.sessionId() == null) {
            return;
        }
        java.util.List<CoopMessages.LobbyPlayer> players = lobbyWirePlayers(now);
        String resetReason = lobbyRoster.lastResetReason();
        String key = CoopMessages.encodeLobbyPlayers(players) + "|" + lobbyRoster.countdownActive()
                + "|" + released + "|" + resetReason;
        if (!released && key.equals(lastLobbyStatusKey) && now < nextLobbyStatusAtMillis) {
            return;
        }
        lastLobbyStatusKey = key;
        nextLobbyStatusAtMillis = now + LOBBY_STATUS_INTERVAL_MILLIS;
        CoopMessages.Message message = CoopMessages.lobbyStatus(
                sessionState.sessionId(), service.nextSeq(), now, players,
                lobbyRoster.countdownRemainingMillis(now), released, resetReason,
                lobbyRoster.elapsedMillis(now));
        service.send(message);
        log("outbound", message);
        lobbyRoster.clearResetReason();
    }

    // ---- Phase 28 milestone 2: host policy options -------------------------------------------------

    /** Test/page read: this campaign's policy, as this client sees it. */
    public coop.config.CoopOptionsPolicy optionsPolicy() {
        return optionsPolicy;
    }

    /**
     * Who owns this campaign's policy: everyone except a guest.
     *
     * <p>Not "is the host", deliberately. A client that has not started hosting yet is
     * {@link CoopConnectionRole#NONE} - which is precisely when a player sets the rules for the
     * session they are about to open - and its campaign's rules are nobody else's. A guest is the
     * one role whose policy comes off the wire, and it is the one role refused here.
     */
    private boolean isPolicyAuthority() {
        return service.role() != CoopConnectionRole.GUEST;
    }

    /**
     * One frame of the policy layer, host side only: seed the campaign if it has never been seeded,
     * advance the boundary of the one key that has a consumer, announce a local change, and send the
     * snapshot the guest is owed.
     *
     * <p>The guest half is not here - it is two lines in {@link #syncGuestSharedPauseIntent()} and
     * the {@code OPTIONS_SNAPSHOT} handler - because there is nothing for a guest to decide.
     */
    private void tickOptionsPolicy() {
        if (!isPolicyAuthority()) {
            // The guest half runs after syncSharedPause (see advanceFrame): that is where its
            // boundary is crossed, and acknowledging from here would report it a frame late.
            return;
        }
        optionsPolicy.ensureSeeded(coop.config.CoopOptionsStore.system());
        // The host's pending means "sent, not yet acknowledged", and the acknowledgement is the
        // guest's OPTIONS_APPLIED (see handleOptionsApplied). With nobody to acknowledge - no guest
        // connected, or the session not playable - there is no boundary to wait for and a pending
        // change would hang on the page forever, so it promotes on the spot.
        //
        // This used to be an advanceBoundary gated on !guestScreenPauseIntent(), which read "the
        // guest has nothing open". It is degenerate whenever the option is already off: the guest
        // then holds no screen pause even while it sits in a core tab, so turning the option back ON
        // promoted the host's applied value immediately while the guest - correctly - stayed
        // pending, and the two disagreed about the rule in force.
        if (!hasAcknowledgingGuest()) {
            optionsPolicy.acknowledgeAllApplied();
        }
        announceLocalPolicyChange();
        maybeSendOptionsSnapshot();
    }

    /** True when there is a guest that owes this host an {@code OPTIONS_APPLIED}. */
    private boolean hasAcknowledgingGuest() {
        return service.role() == CoopConnectionRole.HOST && service.isConnected()
                && isSessionPlayable();
    }

    /**
     * Guest: tell the host once per version that every boundary has been crossed here.
     *
     * <p>Sent only when nothing is pending locally, which is the whole content of the message: the
     * guest's own {@code advanceBoundary} calls (see {@link #syncGuestSharedPauseIntent()}) are what
     * clear the pending state, and this is the report that they have.
     */
    private void maybeSendOptionsApplied() {
        if (service.role() != CoopConnectionRole.GUEST || !service.isConnected()
                || !isGameplaySessionActive()) {
            // A guest that drops re-acknowledges on the way back in; the host's own no-guest rule
            // above has already promoted anything that was pending while it was gone.
            lastSentOptionsAppliedVersion = -1;
            return;
        }
        int version = optionsPolicy.version();
        if (version <= 0 || version == lastSentOptionsAppliedVersion
                || optionsPolicy.hasPendingChanges()) {
            return;
        }
        String sessionId = sessionState.sessionId();
        if (sessionId == null || sessionId.trim().isEmpty()) {
            return;
        }
        CoopMessages.Message message = CoopMessages.optionsApplied(sessionId, service.nextSeq(),
                clockMillis.getAsLong(), version);
        service.send(message);
        log("outbound", message);
        lastSentOptionsAppliedVersion = version;
    }

    /**
     * Host: the guest has crossed its boundaries for {@code policyVersion}, so the host's pending
     * values may promote.
     *
     * <p>An acknowledgement of an older version is ignored rather than applied: the host has changed
     * something since, and that newer change is still owed its own boundary.
     */
    private void handleOptionsApplied(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        int version;
        try {
            version = CoopMessages.parseOptionsApplied(message).policyVersion();
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not read an OPTIONS_APPLIED", ex);
            return;
        }
        optionsPolicy.acknowledgeApplied(version);
    }

    /**
     * The host's own banner for a change it just made. Version-driven rather than called from the
     * options page, so a change made from anywhere - the page today, a console command later -
     * announces itself exactly once.
     */
    private void announceLocalPolicyChange() {
        int version = optionsPolicy.version();
        if (lastAnnouncedOptionsVersion < 0) {
            // First read of this campaign's policy: seeding is not a change and gets no banner.
            lastAnnouncedOptionsVersion = version;
            return;
        }
        if (version <= lastAnnouncedOptionsVersion) {
            return;
        }
        lastAnnouncedOptionsVersion = version;
        String key = optionsPolicy.lastChangedKey();
        if (coop.config.CoopOptionsPolicy.RESET_MARKER.equals(key)) {
            // A reset moves several keys at once and so names none of them. Without this the one
            // player action on the page that changes the most produced the only silence.
            postOptionsResetFeedLine(version);
            return;
        }
        if (key.isEmpty() || !coop.config.CoopOptionsPolicy.isPolicyKey(key)) {
            return;
        }
        postOptionsFeedLine(key, optionsPolicy.effective(key), true);
    }

    /**
     * Host: the whole policy, whenever the guest's copy could be behind ours.
     *
     * <p>One comparison covers all three cases the plan names - the send behind the lobby release,
     * the re-send on a resume, and the send after a change - because each of them either bumps the
     * version or resets {@link #lastSentOptionsVersion} to -1.
     */
    private void maybeSendOptionsSnapshot() {
        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                || !peerProvenForOutbound() || !isSessionPlayable()) {
            return;
        }
        int version = optionsPolicy.version();
        if (version == lastSentOptionsVersion) {
            return;
        }
        String sessionId = sessionState.sessionId();
        if (sessionId == null || sessionId.trim().isEmpty()) {
            return;
        }
        CoopMessages.Message message = CoopMessages.optionsSnapshot(sessionId, service.nextSeq(),
                clockMillis.getAsLong(), optionsPolicy.values(), version,
                optionsPolicy.lastChangedKey());
        service.send(message);
        log("outbound", message);
        lastSentOptionsVersion = version;
    }

    /**
     * Guest: adopt the host's policy wholesale.
     *
     * <p>Session-gated like every other campaign message: a snapshot that arrives before the
     * lobby/handshake/seed-lock pipeline has run on this connection would be a stranger setting the
     * rules of a campaign it has not joined.
     */
    private void handleOptionsSnapshot(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        CoopMessages.OptionsSnapshot snapshot;
        try {
            snapshot = CoopMessages.parseOptionsSnapshot(message);
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not read an OPTIONS_SNAPSHOT", ex);
            return;
        }
        coop.config.CoopOptionsPolicy.SnapshotResult result = optionsPolicy.applySnapshot(
                snapshot.values(), snapshot.policyVersion(), snapshot.changedKey());
        if (result.stale()) {
            return;
        }
        String changed = snapshot.changedKey();
        if (coop.config.CoopOptionsPolicy.RESET_MARKER.equals(changed)) {
            // Gated on something having actually moved here, which is also what keeps the resume
            // re-send quiet: it carries the same marker, but by then this client already holds the
            // reset values and changedKeys() is empty.
            if (!result.changedKeys().isEmpty()) {
                postOptionsResetFeedLine(result.version());
            }
            return;
        }
        if (changed.isEmpty() || !result.changedKeys().contains(changed)) {
            // An establish/resume broadcast, or a re-send of something we already hold: the values
            // are now right either way, and there is no event to narrate.
            return;
        }
        postOptionsFeedLine(changed, optionsPolicy.effective(changed), false);
    }

    /**
     * One banner and one intel-page event for a policy change.
     *
     * <p>Throttled per key <em>and value</em>: a player flipping a toggle back and forth gets both
     * lines, while a peer that alternates a value at wire speed gets one line per direction per 30 s
     * instead of a scrolling wall. Feed lines are the one part of this that a remote peer can drive.
     */
    private void postOptionsFeedLine(String key, String value, boolean local) {
        postFeed(FEED_OPTIONS + ":" + key + "=" + value, clockMillis.getAsLong(),
                coop.ui.CoopOptionsView.changeLine(key, value, local), FEED_WARN_COLOR);
    }

    /**
     * The one line a whole-policy reset gets, identical on both sides. Keyed by version rather than
     * by key/value so two resets in a row are two lines instead of one throttled away.
     */
    private void postOptionsResetFeedLine(int version) {
        postFeed(FEED_OPTIONS + ":reset=" + version, clockMillis.getAsLong(),
                coop.ui.CoopOptionsView.RESET_LINE, FEED_WARN_COLOR);
    }

    /** Host: the countdown ran out, so the session starts. */
    private void releaseLobbyNow(long now, boolean startAnyway) {
        long seconds = Math.max(0L, now - lobbyOpenedAtMillis) / 1000L;
        lobbyRoster.cancelCountdown();
        sessionState.releaseLobby();
        CoopLog.info(CoopNetPump.class, "Coop lobby released (start anyway=" + startAnyway
                + ") after " + seconds + " s");
        postFeed(FEED_LOBBY_STARTED, now, startAnyway
                        ? "Co-op: session started without every player ready."
                        : "Co-op: session started.",
                FEED_GOOD_COLOR);
        // Told to the guest before the roster is dropped; the release flag is what closes its lobby.
        maybeSendLobbyStatus(now, true);
        // Phase 21: one stats broadcast right behind the release, so the page is populated from the
        // first minute rather than from the first 30-second boundary after it.
        maybeSendSessionStats(now, true);
        closeLobbyUi();
        resetLobbyState();
        // Solo host chose "Start anyway" with no guest connected yet: release our pause hold now so
        // the host can unpause and fly freely while waiting for guests to join later.
        if (service.role() == CoopConnectionRole.HOST && !isGameplaySessionActive() && coopHoldPaused) {
            coopHoldPaused = false;
            try {
                SectorAPI sector = Global.getSector();
                if (sector != null) {
                    sector.setPaused(false);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
            CoopLog.info(CoopNetPump.class,
                    "Coop HOST released solo pause hold after lobby Start anyway");
        }
    }

    private void requestLobbyDialog() {
        if (!coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.LOBBY,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null)) {
            // Precedence lives in CoopDialogArbiter: reconnect and desync both outrank the lobby. The
            // host case is the one this exists for — a rejected guest leaves the host in its lobby, so
            // without this the lobby would immediately take the slot back off the desync dialog that
            // is the only thing telling the host why the guest never arrived.
            lobbyDialogs.close();
            lobbyDialog = null;
            return;
        }
        connectingDialogs.close();
        connectingDialog = null;
        if (lobbyDialog == null || !lobbyDialogs.isRequested()) {
            lobbyDialog = new coop.ui.CoopLobbyDialog(this::lobbyView, clockMillis::getAsLong,
                    this::onLobbyStartPressed, this::onLobbyCancelCountdown,
                    this::onLobbyStartAnyway, this::onLobbyReadyToggled);
            lobbyDialogs.request(lobbyDialog);
        }
    }

    // ---- lobby option callbacks ---------------------------------------------------------------------

    private void onLobbyStartPressed() {
        long now = clockMillis.getAsLong();
        if (!lobbyRoster.allReady() || !lobbyRoster.startCountdown(now)) {
            return;
        }
        lobbyStartAnyway = false;
        CoopLog.info(CoopNetPump.class, "Coop lobby countdown started by " + sessionState.localName());
        postFeed(FEED_LOBBY_COUNTDOWN, now, "Co-op: starting in "
                + (coop.session.CoopLobbyRoster.COUNTDOWN_MILLIS / 1000L) + "s.", FEED_GOOD_COLOR);
    }

    private void onLobbyStartAnyway() {
        long now = clockMillis.getAsLong();
        if (!lobbyRoster.startCountdown(now)) {
            return;
        }
        lobbyStartAnyway = true;
        CoopLog.info(CoopNetPump.class, "Coop lobby countdown started by " + sessionState.localName()
                + " (start anyway)");
        postFeed(FEED_LOBBY_COUNTDOWN, now, "Co-op: starting without every player ready.",
                FEED_WARN_COLOR);
    }

    private void onLobbyCancelCountdown() {
        long now = clockMillis.getAsLong();
        if (service.role() == CoopConnectionRole.GUEST) {
            // The guest cancels by taking its ready back; the host treats that as both.
            guestReadyRequested = false;
            lobbyRoster.cancelCountdown();
            // A "start anyway" countdown runs over a guest that is already not ready, so taking a
            // ready back changes nothing maybeSendReadyState would notice and the press reached the
            // host as silence: the local mirror flipped for one status interval and the next
            // LOBBY_STATUS put the countdown straight back. Clearing the change-detection state is
            // what turns the press into a READY_STATE the host's cancel path actually runs on.
            lastSentJoinPhase = null;
            lastSentReady = null;
            return;
        }
        if (!lobbyRoster.cancelCountdown()) {
            return;
        }
        lobbyStartAnyway = false;
        CoopLog.info(CoopNetPump.class, "Coop lobby countdown cancelled by " + sessionState.localName());
        postFeed(FEED_LOBBY_CANCELLED, now, "Co-op: countdown cancelled.", FEED_WARN_COLOR);
    }

    private void onLobbyReadyToggled(Boolean ready) {
        guestReadyRequested = Boolean.TRUE.equals(ready);
        if (!guestReadyRequested) {
            lobbyRoster.cancelCountdown();
        }
    }

    // ---- guest side --------------------------------------------------------------------------------

    private void tickGuestLobby(long now) {
        if (!service.isConnected()) {
            guestConnectStartedAtMillis = 0L;
            lastSentJoinPhase = null;
            lastSentReady = null;
            closeLobbyUi();
            return;
        }
        if (guestConnectStartedAtMillis == 0L) {
            guestConnectStartedAtMillis = now;
        }
        boolean fromPreGameLobby = coop.ui.CoopInGameLauncherSession.shared().wasLaunchedFromPreGameLobby();
        if (fromPreGameLobby) {
            guestReadyRequested = true;
        }
        coop.session.CoopJoinPhase phase = guestJoinPhase();
        maybeSendReadyState(now, phase);

        if (guestJoinCancelled) {
            closeLobbyUi();
            return;
        }
        coop.ui.CoopConnectingDialog.Failure failure = guestJoinFailure(now);
        if (failure == null && phase != null
                && phase.atLeast(coop.session.CoopJoinPhase.SNAPSHOT_APPLIED)) {
            if (fromPreGameLobby) {
                // Already readied in the Title Screen lobby: never pop a duplicate lobby dialog in-save
                closeLobbyUi();
                return;
            }
            requestLobbyDialog();
            return;
        }
        if (fromPreGameLobby && failure == null) {
            // Keep screen unobstructed while handshake/snapshot finishes quietly behind the scenes
            closeLobbyUi();
            return;
        }
        requestConnectingDialog(failure);
    }

    /**
     * How far this guest has got. {@code SNAPSHOT_APPLIED} is "the host's world clock has arrived":
     * see {@link coop.session.CoopJoinPhase} for why that message and not {@code BASE_SET}.
     */
    private coop.session.CoopJoinPhase guestJoinPhase() {
        if (sessionState.connectionState() != CoopLobbyState.GUEST_CONNECTED) {
            return null;
        }
        coop.session.CoopJoinPhase phase = coop.session.CoopJoinPhase.LINK_ESTABLISHED;
        if (sessionState.handshakeValidated()) {
            phase = coop.session.CoopJoinPhase.VERSIONS_MATCHED;
        }
        if (sessionState.seedLong() != null) {
            phase = coop.session.CoopJoinPhase.SEED_LOCKED;
        }
        if (latestTimeSnapshot != null) {
            phase = coop.session.CoopJoinPhase.SNAPSHOT_APPLIED;
        }
        if (guestReadyRequested && phase == coop.session.CoopJoinPhase.SNAPSHOT_APPLIED) {
            phase = coop.session.CoopJoinPhase.READY;
        }
        return phase;
    }

    /** Guest: one {@code READY_STATE} per phase/ready change, and one on every reconnect. */
    private void maybeSendReadyState(long now, coop.session.CoopJoinPhase phase) {
        if (phase == null || sessionState.sessionId() == null) {
            return;
        }
        boolean ready = phase == coop.session.CoopJoinPhase.READY;
        if (phase == lastSentJoinPhase && lastSentReady != null && lastSentReady == ready) {
            return;
        }
        lastSentJoinPhase = phase;
        lastSentReady = ready;
        CoopMessages.Message message = CoopMessages.readyState(
                sessionState.sessionId(), service.nextSeq(), now, phase.name(), ready);
        service.send(message);
        log("outbound", message);
    }

    /** The named cause of a failed join, or null while it is still running. */
    private coop.ui.CoopConnectingDialog.Failure guestJoinFailure(long now) {
        String handshakeReason = sessionState.handshakeRejectReason();
        if (handshakeReason != null) {
            return desyncOwnsFailure.test(handshakeReason)
                    ? null
                    : coop.ui.CoopConnectingDialog.Failure.VERSION_MISMATCH;
        }
        String rejectReason = sessionState.rejectReason();
        if (rejectReason != null) {
            return desyncOwnsFailure.test(rejectReason)
                    ? null
                    : coop.ui.CoopConnectingDialog.Failure.HOST_REFUSED;
        }
        if (sessionState.connectionState() != CoopLobbyState.GUEST_CONNECTED
                && guestConnectStartedAtMillis > 0L
                && now - guestConnectStartedAtMillis >= coop.ui.CoopConnectingDialog.CONNECT_TIMEOUT_MILLIS) {
            return coop.ui.CoopConnectingDialog.Failure.TIMED_OUT;
        }
        return null;
    }

    private void requestConnectingDialog(coop.ui.CoopConnectingDialog.Failure failure) {
        // The lobby is not consulted here: the caller has already decided which of the two belongs on
        // screen (they are mutually exclusive join states), so this side of the precedence is only
        // about the reconnect dialog, which outranks both.
        boolean blocked = reconnect.active() || !coop.ui.CoopDialogArbiter.mayRequest(
                coop.ui.CoopDialogArbiter.CONNECTING,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null);
        if (blocked) {
            connectingDialogs.close();
            connectingDialog = null;
            return;
        }
        lobbyDialogs.close();
        lobbyDialog = null;
        if (connectingDialog == null || !connectingDialogs.isRequested()) {
            connectingDialog = new coop.ui.CoopConnectingDialog(
                    this::connectingView, clockMillis::getAsLong, this::onConnectingCancelled);
            connectingDialogs.request(connectingDialog);
        }
    }

    private coop.ui.CoopConnectingDialog.View connectingView() {
        long now = clockMillis.getAsLong();
        coop.ui.CoopConnectingDialog.Failure failure = guestJoinFailure(now);
        String detail = "";
        if (failure == coop.ui.CoopConnectingDialog.Failure.VERSION_MISMATCH) {
            detail = String.valueOf(sessionState.handshakeRejectReason());
        } else if (failure == coop.ui.CoopConnectingDialog.Failure.HOST_REFUSED) {
            detail = String.valueOf(sessionState.rejectReason());
        }
        long elapsed = guestConnectStartedAtMillis == 0L ? 0L : Math.max(0L, now - guestConnectStartedAtMillis);
        // Only a terminal reject (the wrong lobby password) stops the connect loop; everything else
        // is back off five seconds and dial again, and the remedy line has to say so.
        boolean retrying = !sessionState.rejectTerminal();
        return new coop.ui.CoopConnectingDialog.View(guestJoinPhase(), elapsed, failure, detail, retrying);
    }

    /**
     * Guest: Cancel on the connecting dialog. Stops the retry loop and leaves the guest sitting on a
     * paused campaign; the host sees the ordinary disconnect it would have seen anyway, and nothing
     * about the cancel reaches further than that.
     */
    private void onConnectingCancelled() {
        guestJoinCancelled = true;
        long now = clockMillis.getAsLong();
        try {
            service.stopReconnecting("join cancelled by the player");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not stop the connect loop after a cancel", ex);
        }
        CoopLog.info(CoopNetPump.class, "Coop join cancelled by the player");
        postFeed(FEED_LOBBY_CANCELLED_JOIN, now,
                "Co-op: joining cancelled. Your campaign stays paused.", FEED_WARN_COLOR);
    }

    // ---- shared view --------------------------------------------------------------------------------

    /**
     * R2b: one marker and one feed line when the transport has seen a peer's frames fail to open
     * three times in a row. Polled every frame because the flag is set by the transport's own poll,
     * which runs on several paths; the boolean makes it once per launch.
     *
     * <p>The lobby carries the same sentence as a verdict line (see {@link #lobbyVerdictLines()}),
     * because a player sitting in the lobby may never open the campaign feed. Both are worded as a
     * suspicion, never as a fact: spoofed garbage produces the same evidence as a wrong password.
     */
    private void maybeReportEncryptionMismatch() {
        if (encryptionMismatchReported || !service.encryptionMismatchSuspected()) {
            return;
        }
        encryptionMismatchReported = true;
        long now = clockMillis.getAsLong();
        String peer = service.encryptionMismatchPeer();
        int frames = service.encryptionMismatchFrames();
        try {
            coop.ui.CoopDoctorMarker.logCryptoMismatch(sessionState.sessionId(), service.role(),
                    sessionState.localName(), peer, frames);
        } catch (Throwable ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not write the crypto doctor marker", ex);
        }
        postFeed(FEED_ENCRYPTION_MISMATCH, now, coop.ui.CoopUiLang.tr(
                "Co-op: the partner's frames cannot be decrypted - check that coop.password and"
                        + " coop.encryption match on both PCs.",
                "Кооп: кадры партнёра не расшифровываются — проверьте, что coop.password и"
                        + " coop.encryption совпадают на обоих ПК."), FEED_BAD_COLOR);
    }

    private coop.ui.CoopLobbyView lobbyView() {
        long now = clockMillis.getAsLong();
        String localId = sessionState.localPlayerId();
        java.util.List<coop.ui.CoopLobbyView.Row> rows = new java.util.ArrayList<>();
        for (coop.session.CoopLobbyRoster.Row row : lobbyRoster.rows()) {
            rows.add(new coop.ui.CoopLobbyView.Row(row.name(), lobbyRoster.stateWord(row, now),
                    row.playerId().equals(localId)));
        }
        coop.session.CoopJoinPhase phase = guestJoinPhase();
        boolean canReady = service.role() == CoopConnectionRole.GUEST
                && phase != null && phase.atLeast(coop.session.CoopJoinPhase.SNAPSHOT_APPLIED);
        // Quantised to whole seconds because the dialog's "did anything change?" guard is
        // record equality: a raw millisecond counter differs on every frame, which turned the guard
        // off entirely and rebuilt the option panel underneath the host's own confirm press.
        long elapsedSeconds = (lobbyRoster.elapsedMillis(now) / 1000L) * 1000L;
        return new coop.ui.CoopLobbyView(service.role(), rows, lobbyVerdictLines(),
                lobbyRoster.countdownRemainingMillis(now), elapsedSeconds,
                lobbyRoster.afkHint(now), lobbyRoster.allReady(), lobbyRoster.startLabel(),
                guestReadyRequested, canReady, sessionState.lobbyReleased());
    }

    /** The Phase 20 connection-doctor verdict as dialog text rather than log lines. */
    java.util.List<String> lobbyVerdictLines() {
        java.util.List<String> lines = new java.util.ArrayList<>();
        if (service.encryptionMismatchSuspected()) {
            // First, not last: when this line applies it is the reason the lobby has not moved, and
            // the RTT/tier lines below it are measurements of a link that is not carrying the lobby.
            lines.add(coop.ui.CoopUiLang.tr(
                    "Encryption: the partner's frames cannot be decrypted - check that coop.password"
                            + " and coop.encryption match on both PCs.",
                    "Шифрование: кадры партнёра не расшифровываются — проверьте, что coop.password и"
                            + " coop.encryption совпадают на обоих ПК."));
        }
        coop.ui.CoopSessionIntelModel model = coop.ui.CoopSessionIntelFeed.currentModel();
        coop.ui.CoopSessionIntelModel.Reachability reach = model.reachability();
        if (reach != null && !reach.tierText().isEmpty()) {
            lines.add("Connection: " + reach.tierText());
        }
        if (reach != null && !reach.externalEndpoint().isEmpty()) {
            lines.add("Endpoint: " + reach.externalEndpoint());
        }
        coop.ui.CoopSessionIntelModel.LinkSample link = model.localLink();
        if (link != null) {
            lines.add("Link: " + coop.ui.CoopSessionIntelModel.formatRtt(link.rttMillis())
                    + " over " + coop.ui.CoopSessionIntelModel.describeTransport(link.transport()));
        }
        return lines;
    }

    // ---- inbound ------------------------------------------------------------------------------------

    /** Host: the guest's own view of its progress and its ready toggle. */
    private void handleReadyState(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        String senderId = message.senderId();
        String guestId = (senderId != null && sessionState.hasGuest(senderId))
                ? senderId : sessionState.remotePlayerId();
        if (guestId == null) {
            return;
        }
        CoopMessages.ReadyState state = CoopMessages.parseReadyState(message);
        coop.session.CoopJoinPhase phase = coop.session.CoopJoinPhase.parse(
                state.phase(), coop.session.CoopJoinPhase.LINK_ESTABLISHED);
        guestReportedPhases.put(guestId, phase);
        guestReportedReadies.put(guestId, state.ready());
        guestReadyPendingIds.add(guestId);
        if (guestId.equals(sessionState.remotePlayerId())) {
            guestReportedPhase = phase;
            guestReportedReady = state.ready();
            guestReadyStatePending = true;
        }
        CoopLog.info(CoopNetPump.class, "Coop lobby ready-state " + sessionState.guestDisplayName(guestId)
                + " ready=" + state.ready() + " phase=" + phase);
    }

    /** Guest: the host's authoritative roster. Full replacement; the host owns this list. */
    private void handleLobbyStatus(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        CoopMessages.LobbyStatus status = CoopMessages.parseLobbyStatus(message);
        long now = clockMillis.getAsLong();
        java.util.List<coop.session.CoopLobbyRoster.Row> rows = new java.util.ArrayList<>();
        boolean first = true;
        String localId = sessionState.localPlayerId();
        for (CoopMessages.LobbyPlayer player : status.players()) {
            rows.add(coop.session.CoopLobbyRoster.mirroredRow(player.playerId(), player.name(), first,
                    coop.session.CoopJoinPhase.parse(player.phase(),
                            coop.session.CoopJoinPhase.LINK_ESTABLISHED),
                    player.ready(),
                    player.reconnectingMillis() < 0L ? null : now + player.reconnectingMillis(),
                    player.reason(), now));
            if (player.playerId() != null && !player.playerId().equals(localId)) {
                peerPlayerNames.put(player.playerId(), player.name());
            }
            first = false;
        }
        if (status.players().size() >= 2) {
            sessionState.setKnownTotalPlayers(status.players().size());
        }
        lobbyRoster.replaceAll(rows, now);
        lobbyRoster.applyElapsed(status.elapsedMillis(), now);
        lobbyRoster.applyCountdownRemaining(status.countdownRemainingMillis(), now);
        if (!status.resetReason().isEmpty()) {
            guestReadyRequested = false;
            postFeed(FEED_LOBBY_RESET, now, "Co-op: ready reset - " + status.resetReason() + ".",
                    FEED_WARN_COLOR);
        }
        if (status.released()) {
            if (sessionState.releaseLobby()) {
                long seconds = Math.max(0L, now - lobbyOpenedAtMillis) / 1000L;
                // No start-anyway flag: LOBBY_STATUS does not carry one, and printing a constant
                // false was a wrong answer dressed as a real reading. Only the host knows.
                CoopLog.info(CoopNetPump.class, "Coop lobby released after " + seconds + " s");
                postFeed(FEED_LOBBY_STARTED, now, "Co-op: session started.", FEED_GOOD_COLOR);
            }
            closeLobbyUi();
            resetLobbyState();
        }
    }

    // ---- 0.1.1 netfault: schedule step, HUD feed and campaign feed --------------------------------

    /**
     * Last reading of this instance's deliberate outage, taken on the campaign thread once a frame.
     *
     * <p>Volatile and cached rather than read live by {@link #hudState}, because the HUD renders on
     * the render thread and {@link CoopNetService#netFaultStatus()} takes the transport's lifecycle
     * lock — the same lock the network poll holds while it is reading sockets. A cosmetic line is
     * never worth a chance of stalling a frame behind a socket read.
     */
    private volatile CoopNetService.NetFaultStatus netFaultStatus =
            CoopNetService.NetFaultStatus.INACTIVE;

    /**
     * Steps the netfault schedule and posts the two campaign-feed lines the HUD countdown cannot: one
     * when the outage actually starts and one when it ends.
     *
     * <p>The feed gets exactly these two, and never the countdown — the countdown is a per-second
     * value, and per-second writes are what make the vanilla text panel flash (which is why the HUD
     * draws it instead). What the feed is for here is the record: {@link #postFeed} also files each
     * line on the intel page's event log, which is what the bridge's {@code feed} verb reads, so a
     * smoke run can prove afterwards that the outage it saw was the one it asked for.
     */
    private void tickNetFault() {
        CoopNetService.NetFaultStatus previous = netFaultStatus;
        // Reading the status is also what steps the schedule (it expires a due fault and latches the
        // armed-to-active flip), so this call is the tick, not just a poll of one.
        CoopNetService.NetFaultStatus current = service.netFaultStatus();
        netFaultStatus = current;
        if (previous.active() == current.active()) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (current.active()) {
            postFeed(FEED_NET_FAULT_ACTIVE + ":" + current.endsAtMillis(), now,
                    "Co-op test: net fault (" + current.mode() + ") active for "
                            + current.seconds() + " s.", FEED_WARN_COLOR);
        } else {
            postFeed(FEED_NET_FAULT_ENDED + ":" + previous.endsAtMillis(), now,
                    "Co-op test: net fault ended.", FEED_WARN_COLOR);
        }
    }

    /**
     * The cached fault reading as the HUD wants it, or null when there is none. Null rather than an
     * "inactive" record so {@link CoopHudState#formatNetFaultLine} has one thing to check.
     */
    private CoopHudState.NetFault hudNetFault() {
        CoopNetService.NetFaultStatus status = netFaultStatus;
        if (!status.present()) {
            return null;
        }
        return new CoopHudState.NetFault(status.mode(), status.seconds(), status.armed(),
                status.startsInSeconds(), status.remainingSeconds());
    }

    // ---- Phase 20.6 link HUD accessor ------------------------------------------------------------

    /**
     * Read-only snapshot of the link for {@link coop.ui.CoopLinkHud}. Pure: it reads the session
     * record, the pause coordinator and the clock reconciler, and mutates nothing.
     *
     * <p>Deliberately engine-free — the caller passes its own {@code sector.isPaused()} read in
     * rather than this method taking one — so the whole role/status/holder/drift mapping can be
     * tested against a fake transport with no {@code Global.getSector()} in sight.
     *
     * @param paused the caller's live {@code sector.isPaused()}; drives the HUD's colour only
     */
    public CoopHudState hudState(boolean paused) {
        CoopConnectionRole role = service.role();
        CoopLobbyState lobby = sessionState.connectionState();
        boolean active = isGameplaySessionActive();

        String badge;
        String status;
        if (role == CoopConnectionRole.HOST) {
            badge = CoopHudState.BADGE_HOST;
            // Phase 20.2 outranks the lobby state: during a grace window the session record is
            // deliberately still HOST_CONNECTED, which would otherwise read as "session active".
            status = reconnect.hostWaiting() ? CoopHudState.STATUS_GUEST_DISCONNECTED_HOLDING
                    : switch (lobby) {
                case HOST_CONNECTED -> active
                        ? (sessionState.lobbyReleased()
                                ? CoopHudState.STATUS_SESSION_ACTIVE
                                : CoopHudState.STATUS_IN_LOBBY)
                        : CoopHudState.STATUS_HANDSHAKING;
                case REJECTED -> rejectedHudStatus();
                case NONE -> CoopHudState.STATUS_NO_SESSION;
                // HOST_WAITING covers both "never had a guest" and the 12b post-drop rewind; the
                // pump's disconnect edge is the only thing that can tell them apart.
                default -> peerDroppedAfterLiveSession
                        ? CoopHudState.STATUS_GUEST_DISCONNECTED_HOLDING
                        : CoopHudState.STATUS_WAITING_FOR_GUEST;
            };
        } else if (role == CoopConnectionRole.GUEST) {
            badge = CoopHudState.BADGE_GUEST;
            status = reconnect.guestReconnecting() ? CoopHudState.STATUS_RECONNECTING
                    : switch (lobby) {
                case GUEST_CONNECTED -> active
                        ? (sessionState.lobbyReleased()
                                ? CoopHudState.STATUS_SESSION_ACTIVE
                                : CoopHudState.STATUS_IN_LOBBY)
                        : CoopHudState.STATUS_HANDSHAKING;
                case REJECTED -> rejectedHudStatus();
                case NONE -> CoopHudState.STATUS_NO_SESSION;
                default -> peerDroppedAfterLiveSession
                        ? CoopHudState.STATUS_RECONNECTING
                        : CoopHudState.STATUS_CONNECTING;
            };
        } else {
            badge = CoopHudState.BADGE_COOP;
            status = CoopHudState.STATUS_NO_SESSION;
        }

        String rawHolder = "";
        if (active && pauseCoordinator.reconnectHold()) {
            // Both roles, ahead of the host/guest split: during a grace window the holder is the
            // session itself, and the guest has no host snapshot arriving to tell it so.
            rawHolder = CoopHudState.HOLDER_RECONNECT;
        } else if (active) {
            if (role == CoopConnectionRole.HOST) {
                rawHolder = hostPauseHolder();
            } else if (role == CoopConnectionRole.GUEST) {
                // Only the host can name the holder: the guest deliberately does not store its own
                // pause-key intent locally (see CoopSharedPauseCoordinator#recordGuestPauseKeyPress),
                // so it would otherwise attribute its own press to the host. The host ships the
                // holder in the 5 Hz TIME_SNAPSHOT; the pre-field fallback is "it came from the host".
                String fromHost = latestTimeSnapshot == null ? "" : latestTimeSnapshot.pausedBy();
                if (fromHost != null && !fromHost.isEmpty()) {
                    rawHolder = fromHost;
                } else if (pauseCoordinator.observedPaused()) {
                    rawHolder = CoopHudState.HOLDER_HOST;
                }
            }
        }
        String display = CoopHudState.displayHolder(rawHolder, role);
        String pauseHolder = display.isEmpty() ? null : display;

        Integer driftGameHours = null;
        if (role == CoopConnectionRole.GUEST && active) {
            long driftMillis = clockReconciler.driftEstimateMillisForHud();
            long hours = Math.round(driftMillis / 3_600_000.0);
            if (hours != 0L) {
                driftGameHours = (int) hours;
            }
        }

        // Phase 20.6: link numbers only while a session is live — outside one they would be stale
        // readings of a link that no longer exists.
        Integer rttMillis = null;
        Integer lossPercent = null;
        String transport = null;
        Integer cadenceHz = null;
        if (active) {
            long now = clockMillis.getAsLong();
            rttMillis = linkQuality.rttMillis();
            lossPercent = linkQuality.lossPercent(now);
            transport = stateStreamFallbackActive
                    ? CoopHudState.TRANSPORT_TCP_FALLBACK
                    : CoopHudState.TRANSPORT_UDP;
            // Phase 29 M2: the line only grows a cadence segment when the tier has left default;
            // formatLine owns that rule, so what goes in here is simply the current tier.
            cadenceHz = stateStreamTier.hz();
        }

        // 0.1.1: outside the session gate above on purpose. A netfault is what makes the link look
        // dead, so the warning about it has to survive the session going away.
        return new CoopHudState(badge, status, paused, pauseHolder, driftGameHours,
                rttMillis, lossPercent, transport, cadenceHz, hudNetFault());
    }

    /**
     * R4: the second HUD row — the compact session-health readout {@link coop.ui.CoopLinkHud} draws
     * under the role line.
     *
     * <p>Pure like {@link #hudState(boolean)}: it reads the link quality, the live combat session's
     * drop counter and the session's own party count, and mutates nothing. No traffic is generated —
     * every number is state the pump already keeps — so calling it on the HUD's 100 ms refresh tick
     * costs a handful of field reads.
     *
     * <p>Gated on {@link #isSessionPlayable()} rather than on {@code isGameplaySessionActive()}: a
     * lobby that has not been released has no gameplay link to report on, and a row of zeroes during
     * the lobby would read as a broken connection.
     *
     * <p>The drop counter is only read while a live combat session exists. The counter is cumulative
     * for the life of the session object, so a fight that dropped messages an hour ago must not keep
     * reporting {@code drop 12} over a healthy campaign link.
     *
     * <p>The party size is {@code totalPlayerCount()} rather than the host's guest table: the table is
     * empty on the guest side, while this row has to mean the same thing on both machines. Two is the
     * standard pair and is what the formatter leaves out.
     */
    public CoopSessionStatus sessionStatus() {
        if (!isSessionPlayable()) {
            return CoopSessionStatus.inactive();
        }
        boolean combatSession = liveCombatSession.role()
                != coop.combat.live.CoopLiveCombatSession.Role.NONE;
        // R5-2 M3: the arena roster is the session's client set, so the HUD says "pilots N" when
        // more than one pilot is flying without a single byte of extra traffic. A client side keeps
        // no roster of its own (the authority is its only peer), so it reports zero and draws no
        // segment; only the authority knows how many pilots it is holding.
        int arenaPilots = combatSession ? liveCombatSession.clients().size() : 0;
        return new CoopSessionStatus(true,
                linkQuality.rttMillis(),
                linkQuality.jitterStdDevMillis(),
                linkQuality.lossPercent(clockMillis.getAsLong()),
                stateStreamFallbackActive,
                stateStreamTier.hz(),
                combatSession ? liveCombatSession.droppedMessages() : 0,
                sessionState.totalPlayerCount(),
                arenaPilots);
    }

    // ---- ally economy panel -----------------------------------------------------------------------

    /**
     * The partner's economy for {@link coop.ui.CoopLinkHud}'s box, or null when there is nobody to
     * show one for.
     *
     * <p>Three answers, deliberately distinct:
     * <ul>
     *   <li>{@code null} — no gameplay session: the HUD draws no box at all, which is the right
     *   reading of "solo".</li>
     *   <li>a record with {@code hasData == false} — a live session whose first sample has not
     *   arrived yet, or whose {@link CoopMessages.Type#ALLY_ECONOMY} never will (an older peer
     *   cannot name the type). The panel draws its heading and "no data".</li>
     *   <li>the received sample — the panel draws the numbers, and says "no data" on its own once
     *   the sample is older than {@link coop.ui.CoopAllyEconomy#STALE_AFTER_MILLIS}.</li>
     * </ul>
     *
     * <p>Cosmetic and cheap, like {@link #sessionStatus()}: no traffic, no measurement, just a field
     * read plus the session gate.
     */
    public coop.ui.CoopAllyEconomy allyEconomy() {
        if (service.role() == CoopConnectionRole.NONE || !isGameplaySessionActive()) {
            return null;
        }
        coop.ui.CoopAllyEconomy sample = partnerEconomy;
        return sample == null
                ? coop.ui.CoopAllyEconomy.pending(safeRemoteDisplayName())
                : sample;
    }

    /** {@link #remoteDisplayName()} with its own guard: the HUD's box must not be an exception path. */
    private String safeRemoteDisplayName() {
        try {
            return remoteDisplayName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * Frame tick for the panel: drops the sample when there is no session to attribute it to, and
     * sends this side's own fleet every {@link #ALLY_ECONOMY_INTERVAL_MILLIS}.
     *
     * <p>Both roles run it. The host needs the guest's numbers as much as the guest needs the host's,
     * and neither can derive the other's holds from anything already on the wire.
     */
    private void tickAllyEconomy(long now) {
        if (service.role() == CoopConnectionRole.NONE || !isGameplaySessionActive()) {
            // The sample belonged to the session that just ended. Keeping it would put the old
            // partner's supplies on screen after a reconnect to somebody else.
            partnerEconomy = null;
            return;
        }
        if (now < nextAllyEconomySendAtMillis) {
            return;
        }
        nextAllyEconomySendAtMillis = now + ALLY_ECONOMY_INTERVAL_MILLIS;
        maybeSendAllyEconomy(now);
    }

    /** One sample of this side's own fleet. Missing cargo or logistics is a silent skip, not an error. */
    private void maybeSendAllyEconomy(long now) {
        if (service.role() == CoopConnectionRole.NONE || !service.isConnected()
                || !peerProvenForOutbound() || sessionState.sessionId() == null) {
            return;
        }
        try {
            SectorAPI sector = sectorOrNull();
            CampaignFleetAPI fleet = sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.CargoAPI cargo = fleet == null ? null : fleet.getCargo();
            com.fs.starfarer.api.fleet.FleetLogisticsAPI logistics =
                    fleet == null ? null : fleet.getLogistics();
            if (cargo == null && logistics == null) {
                return;
            }
            // CoopMessages.allyEconomy reads the game's own names: the cargo id is the item id the
            // engine uses ("supplies"), and the logistics getters are what the fleet screen shows.
            CoopMessages.Message message = CoopMessages.allyEconomy(sessionState.sessionId(),
                    service.nextSeq(), now,
                    cargo == null ? 0f : cargo.getCommodityQuantity("supplies"),
                    logistics == null ? 0f : logistics.getTotalSuppliesPerDay(),
                    cargo == null ? 0f : cargo.getFuel(),
                    cargo == null ? 0f : cargo.getMaxFuel(),
                    logistics == null ? 0f : logistics.getFuelCostPerLightYear(),
                    cargo == null ? 0f : cargo.getSpaceUsed(),
                    cargo == null ? 0f : cargo.getMaxCapacity());
            service.send(message);
            log("outbound", message);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not send ALLY_ECONOMY", ex);
        }
    }

    /**
     * Applies the partner's sample. Session-gated like every other campaign message routed around the
     * replicator's {@code default} arm, and it swallows a malformed body rather than the frame: the
     * reader is {@link CoopMessages#parseAllyEconomy}, which answers null for anything it cannot see
     * seven keys in.
     */
    private void handleAllyEconomy(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.AllyEconomy body = CoopMessages.parseAllyEconomy(message);
            if (body == null) {
                return;
            }
            partnerEconomy = coop.ui.CoopAllyEconomy.received(body, safeRemoteDisplayName(),
                    clockMillis.getAsLong());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply ALLY_ECONOMY", ex);
        }
    }

    /**
     * Raw shared-pause holder token as only the host can compute it, in coordinator precedence order.
     * Feeds both the host's own HUD line and the {@code pausedBy} field of the outbound
     * {@code TIME_SNAPSHOT} that lets the guest label its HUD correctly. Empty string = nobody.
     */
    private String hostPauseHolder() {
        // Phase 20.2 first: nobody chose this pause and no pause key clears it, so naming any player
        // as the holder while the world is held for a reconnect would be a lie.
        if (pauseCoordinator.reconnectHold()) {
            return CoopHudState.HOLDER_RECONNECT;
        }
        if (pauseCoordinator.hostPauseIntent()) {
            return CoopHudState.HOLDER_HOST;
        }
        if (pauseCoordinator.allowGuestPause() && pauseCoordinator.guestKeyPauseIntent()) {
            return CoopHudState.HOLDER_GUEST;
        }
        if (pauseCoordinator.guestScreenPauseIntent()) {
            return CoopHudState.HOLDER_GUEST_SCREEN;
        }
        if (pauseCoordinator.eitherInCombat()) {
            return CoopHudState.HOLDER_COMBAT;
        }
        return "";
    }

    @Override
    public boolean isDone() {
        return false;
    }

    @Override
    public boolean runWhilePaused() {
        return true;
    }

    @Override
    public void advance(float amount) {
        coop.CoopModPlugin.markCampaignFrameEntered();
        // Red-team A14: nothing below may take the pump down. An EveryFrameScript that throws is
        // removed by the engine, so one unhandled RuntimeException anywhere in the frame body -- or
        // one LinkageError from a mod-load skew that only shows up on a rarely-taken branch -- ends
        // the whole session silently, mid-game, with the world already half-synchronised. The frame
        // is the right granularity: a frame that fails part way through is recoverable (every
        // subsystem below is idempotent per frame and re-runs next frame), a dead pump is not.
        try {
            advanceFrame(amount);
        } catch (RuntimeException | LinkageError ex) {
            noteFrameFailure(ex);
        }
    }

    /**
     * Log-throttled record of a frame that threw. Rate-limited because the failure that reaches here
     * is by definition one this code did not anticipate, and an every-frame stack trace at 60 Hz is
     * how a log file becomes a gigabyte.
     */

    /**
     * Drops a {@code BattleAPI} the player fleet still references but is not a participant of.
     *
     * <p>Vanilla keeps the reference after a battle ends or after a battle the player only watched,
     * and {@code CampaignState.startBattle} then builds its context from
     * {@code battle.getPlayerCombined()} - null for a battle with no player side - and dereferences
     * the resulting null field immediately. Detaching here is the only place in our code that can see
     * the stale reference before the player's next engage reads it.
     */
    private void sanitizePlayerBattleAttachment() {
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector =
                    com.fs.starfarer.api.Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.BattleAPI battle =
                    player == null ? null : player.getBattle();
            if (!isStalePlayerBattle(battle == null, battle == null || battle.isPlayerInvolved())) {
                return;
            }
            player.setBattle(null);
            CoopLog.info(CoopNetPump.class, "Coop detached a battle the player is not part of;"
                    + " vanilla startBattle would have crashed on it");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not detach a stale player battle", ex);
        }
    }

    /** True only for a battle that exists and that the player is not on a side of. */
    static boolean isStalePlayerBattle(boolean battleAbsent, boolean playerInvolved) {
        return !battleAbsent && !playerInvolved;
    }

    private void noteFrameFailure(Throwable ex) {
        frameFailureCount++;
        long now = clockMillis.getAsLong();
        if (now < nextFrameFailureLogAtMillis) {
            return;
        }
        nextFrameFailureLogAtMillis = now + FAILURE_LOG_INTERVAL_MILLIS;
        CoopLog.warn(CoopNetPump.class, "Coop pump frame failed (" + frameFailureCount
                + " total); the pump keeps running", ex);
    }

    /** How many frames have thrown out of the body; diagnostics and tests. */
    long frameFailureCount() {
        return frameFailureCount;
    }

    private void advanceFrame(float amount) {
        // A battle object the player fleet still points at but is not part of crashes vanilla's
        // CampaignState.startBattle: it assigns `playerFleetForBattle = context.getPlayerFleet()` and
        // dereferences it on the next instruction, and the context's player side is
        // `battle.getPlayerCombined()`, which is null for a battle the player never joined. The
        // 2026-11-29 smoke hit exactly that NullPointerException on the first engage after a drop-in
        // session, so the attachment is cleaned before anything else can read it.
        sanitizePlayerBattleAttachment();
        // net-fix-3: the transport's inbound frame and byte budgets are per campaign frame, and this
        // is the one call per frame that opens them. First, before any flushOutbound() below.
        service.beginFrame();
        // Instrumentation only (CoopFrameProfiler): dormant unless -Dcoop.debug.frameProfile=true or
        // the $coopFrameProfile memory flag is set, in which case each split() below is one clock read.
        // Disabled, every call here is a static boolean read and a return.
        profiler.beginFrame();
        // Same shape: CoopDebug.diagnosticsEnabled() is read 3-4x a frame from the hot paths, so the
        // property + sector-memory lookup behind it runs here on a 300-frame poll instead.
        CoopDebug.pollFrame();
        // S5-B (2026-09-15): per-frame watch on the LOCAL player's own fleet, dormant unless
        // diagnostics are on. Immediately after the poll that decides whether it runs at all, and
        // before anything below can write to the world, so the "previous frame" it diffs against is
        // the state this frame started in.
        coop.debug.CoopOwnFleetProbe.INSTANCE.tickFromGlobal(clockMillis.getAsLong());
        // Same again for the datagram wiretap, which also emits its size summary from this poll.
        CoopWiretap.pollFrame();
        // Phase 29 M1: stream time advances by campaign dt, frozen while paused, before anything
        // this frame stamps an outbound datagram with it.
        streamClock.advance(amount, isSectorPausedForStream());
        // Phase 20.2 exemption (c): the gap since the previous frame is how the link-death rule knows
        // whether it was the peer that went quiet or this process that stopped running.
        linkQuality.noteFrame(clockMillis.getAsLong());
        long t = profiler.start();
        // Phase 31: before either start path, because this is the frame that would otherwise open a
        // port or dial the host.
        maybeRefuseForGameVersion();
        maybeStartFromSystemProperties();
        t = profiler.split(SECTION_CFG_PROPERTIES, t);
        maybeStartFromMemoryFlags();
        t = profiler.split(SECTION_CFG_MEMORY_FLAGS, t);
        pollConnectMenuHotkey();
        pollDialogRejoinHotkey();
        pollPartnerFleetHotkey();
        service.flushOutbound();
        // net-fix-7: before the producers below tick, so a snapshot the queue cap threw away is
        // re-sent on this frame rather than the next one.
        resendSnapshotsDroppedByQueueOverflow();
        t = profiler.split(SECTION_FLUSH_OUTBOUND_PRE, t);
        detectPeerDisconnect();
        drainDroppedPeerIds();
        // R2b: right after the poll inside detectPeerDisconnect, so the flag the transport set on
        // this frame's undecryptable frames reaches the lobby/feed on the same frame.
        maybeReportEncryptionMismatch();
        // Before the inbound drain: the session edge resets the link measurements, and a LINK_STATUS
        // that lands on the same frame the session goes live must survive that reset.
        syncLinkSupervisionArming();
        t = profiler.split(SECTION_DETECT_DISCONNECT, t);
        // Phase 20.2: the grace timer and the dialog's retry-to-open loop, right after the edge that
        // opens the window and before anything downstream reads the session as live or dead.
        tickReconnect();
        t = profiler.split(SECTION_RECONNECT, t);
        // Phase 20.3: the router mapping, cheap once it has finished.
        tickPortMapper();
        t = profiler.split(SECTION_PORT_MAPPER, t);
        syncGuestInputBlocker();
        t = profiler.split(SECTION_GUEST_INPUT_BLOCKER, t);
        maybeSendSessionResumeRequest();
        maybeSendLobbyHello();
        t = profiler.split(SECTION_LOBBY_HELLO, t);
        drainInbound();
        // 0.1.1: one acknowledgement per peer for everything reliable this frame applied, before the
        // frame's closing flush writes it. Until the peer sees this it keeps owing us those messages.
        flushReliableAcks();
        // Immediately after the real drain, so a message released from the debug latency queue takes
        // the exact frame path a just-arrived one would: claims before the interaction gate runs,
        // pause intents before syncSharedPause computes the effective pause.
        drainDelayedGuestMessages();
        if (lightMessageHold.isArmed()) lightMessageHold.check(lightMessageHoldContext(), clockMillis.getAsLong());
        // R2c: after the drain, so a SESSION_LOAD that arrived on this frame is armed before the
        // first chance to nudge, and before anything below can end the campaign this is watching.
        tickSessionLoadReminder(clockMillis.getAsLong());
        t = profiler.split(SECTION_DRAIN_INBOUND, t);
        assertMirrorEngagementShields();
        t = profiler.split(SECTION_MIRROR_SHIELDS, t);
        maybeSendHandshakeManifest();
        t = profiler.split(SECTION_HANDSHAKE_MANIFEST, t);
        maybeSendSeedLockRequest();
        maybeSendGuestSnapshotRestore();
        maybeRequestWreckRecovery();
        t = profiler.split(SECTION_SEED_LOCK_REQUEST, t);
        // Phase 21: before tickLobby so the lower-ranked lobby and connecting controllers see this
        // one's request on the same frame rather than one frame late.
        tickDesyncDialog();
        // Phase 21: after the inbound drain (so a LOBBY_STATUS or READY_STATE that landed this
        // frame is already in the roster) and before the hold, so the frame that releases the lobby
        // is the frame that unpauses.
        tickLobby();
        // Last of the dialog controllers: it yields to every other coop dialog, and it has
        // anything to do only on the handful of frames after the marker key was pressed.
        tickMarkDialog();
        tickAllyReinforce();
        // R5: the PvP invitation controllers and the offer's expiry. Behind the same arbiter order as
        // everything else, so a duel prompt never fights a reconnect screen for the slot.
        tickPvp();
        tickCommsDialogs();
        tickDialogSpectator();
        t = profiler.split(SECTION_LOBBY, t);
        // Phase 21: after the lobby, so the release that starts the session is already visible and
        // isSessionPlayable() is true on the very frame the first sample is taken.
        tickSessionStats(clockMillis.getAsLong());
        // Ally economy panel: this side's own fleet, every two seconds, for the partner's HUD box.
        // Behind the same session gate the stats tick sits behind, so a lobby shows no panel.
        tickAllyEconomy(clockMillis.getAsLong());
        // R4-2: right behind the stats tick, which is the other once-per-30 s periodic producer. It
        // samples the same kind of campaign state and only writes when the worlds actually diverged.
        tickWorldFingerprint(clockMillis.getAsLong());
        // Phase 28 M2: after the drain (a snapshot that landed this frame is already applied) and
        // before syncSharedPause, which is the one consumer that reads the policy this frame.
        tickOptionsPolicy();
        t = profiler.split(SECTION_OPTIONS_POLICY, t);
        maybeHoldPausedUntilSessionReady();
        t = profiler.split(SECTION_HOLD_PAUSED, t);
        // Phase 14 runs before syncSharedPause so a battle that began (or ended) this frame is already
        // reflected in the combat intent when the host computes its effective pause.
        tickBattleBridge();
        // Phase 33, in the battle-bridge slot and ahead of syncFleetMirror: taking the mirror's
        // outcome is what releases its member-state freeze, so reading it here means the owner's
        // snapshot resumes applying this frame rather than the next one.
        tickAllyBattle();
        t = profiler.split(SECTION_BATTLE_BRIDGE, t);
        // Phase 31: BEFORE the pause is applied, so the frame that notices the abandoned screen is the
        // frame the world runs again. It reads no output of syncSharedPause - only the intents and the
        // peer's silence - so nothing is lost by asking first.
        tickAbandonedGuestPause(clockMillis.getAsLong());
        syncSharedPause();
        // Phase 28 M2: immediately behind it, because syncGuestSharedPauseIntent is where the
        // guest's apply boundary is crossed and the host is waiting to be told that it was.
        maybeSendOptionsApplied();
        t = profiler.split(SECTION_SHARED_PAUSE, t);
        syncFastForwardLock();
        t = profiler.split(SECTION_TIME_FAST_FORWARD, t);
        maybeApplyTimeSnapshot();
        t = profiler.split(SECTION_TIME_APPLY, t);
        tickClockReconciler(amount);
        // Native terrain fade hooks are suppressed only for registered streams. Commit both
        // roles' canonical grid from the FINAL clock, before bridge and save snapshot readers.
        tickSlipstreamFadeControl();
        t = profiler.split(SECTION_TIME_CLOCK_RECONCILE, t);
        maybeSendTimeSnapshot();
        t = profiler.split(SECTION_TIME_SEND, t);
        syncFleetMirror();
        t = profiler.split(SECTION_FLEET_MIRROR, t);
        drainFleetDatagrams();
        t = profiler.split(SECTION_FLEET_DATAGRAMS, t);
        // Immediately after the drain so this frame renders this frame's samples: advance the shared
        // render cursor by campaign dt and place every mirror on its buffered trajectory (Phase 29 M1).
        advanceMirrorMotion(amount);
        maybeSendFleetSnapshot();
        t = profiler.split(SECTION_FLEET_SNAPSHOT_SEND, t);
        tickRespawnNotifier();
        t = profiler.split(SECTION_RESPAWN_NOTIFIER, t);
        maybeSendGuestSnapshot();
        t = profiler.split(SECTION_GUEST_SNAPSHOT_SEND, t);
        tickSaveCheckpoint();
        t = profiler.split(SECTION_SAVE_CHECKPOINT, t);
        tickOutboundPlayerSaveSync();
        // 0.1.1: right behind the save checkpoint, because both are "what happens when this process
        // stops being the one driving the campaign". Two field reads on the frames that are not an
        // edge, so it is deliberately not given its own profiler section.
        tickSessionLeaveWatchdog();
        // 0.1.1: steps the netfault schedule on the campaign thread and caches the reading the HUD
        // draws, so the render pass never takes the transport's lifecycle lock. Two field reads on
        // the frames that are not an edge, so it gets no profiler section of its own either.
        tickNetFault();
        // Seasonal membership must be read before NPC suppression removes SlipstreamManager.
        syncEncounterReplication(amount);
        syncSlipstreamReplication();
        syncNpcReplication();
        syncWreckReplication();
        syncLightReplication();
        syncStormReplication();
        t = profiler.split(SECTION_NPC_REPLICATION, t);
        tickNpcThreatWatcher();
        t = profiler.split(SECTION_NPC_THREAT_WATCHER, t);
        syncBaseReplication();
        syncBountyReplication();
        syncStoryReplication();
        t = profiler.split(SECTION_BASE_REPLICATION, t);
        syncBarGeneration();
        t = profiler.split(SECTION_BAR_SUPPRESSOR, t);
        syncInteractionGate();
        t = profiler.split(SECTION_INTERACTION_GATE, t);
        debugDialogState();
        t = profiler.split(SECTION_DEBUG_DIALOG_STATE, t);
        syncCampaignReplicator();
        t = profiler.split(SECTION_REPLICATOR_SYNC, t);
        campaignReplicator.tickWorldDeltas();
        t = profiler.split(SECTION_REPLICATOR_WORLD_DELTAS, t);
        campaignReplicator.tickOrbitSync();
        t = profiler.split(SECTION_REPLICATOR_ORBIT_SYNC, t);
        campaignReplicator.tickPlayerRepSync();
        t = profiler.split(SECTION_REPLICATOR_REP_SYNC, t);
        // Before tickBarPool on purpose: the acceptance watcher names the offer that vanished
        // from the local pool, and on the host the claim it raises has to land while that
        // offer is still in the mission board's pool — the very next capture drops it.
        campaignReplicator.tickBarAcceptance();
        t = profiler.split(SECTION_REPLICATOR_BAR_ACCEPT, t);
        campaignReplicator.tickBarPool();
        t = profiler.split(SECTION_REPLICATOR_BAR_POOL, t);
        campaignReplicator.tickContactMissions();
        t = profiler.split(SECTION_REPLICATOR_CONTACTS, t);
        campaignReplicator.tickColonyLifecycle();
        t = profiler.split(SECTION_REPLICATOR_COLONY, t);
        campaignReplicator.tickColonyManagement();
        t = profiler.split(SECTION_REPLICATOR_COLONY_MGMT, t);
        campaignReplicator.tickColonyIncome();
        t = profiler.split(SECTION_REPLICATOR_COLONY_INCOME, t);
        campaignReplicator.tickExpeditionWarnings();
        t = profiler.split(SECTION_REPLICATOR_EXPEDITIONS, t);
        // Phase 20 M6: runs after the inbound drain that would have applied the snapshot, so a
        // snapshot that arrived this frame releases the gate before the options are re-asserted.
        campaignReplicator.tickMarketSyncGate();
        t = profiler.split(SECTION_REPLICATOR_MARKET_GATE, t);
        maybeSendPing();
        t = profiler.split(SECTION_PING, t);
        tickLinkSupervision();
        t = profiler.split(SECTION_LINK_SUPERVISION, t);
        service.flushOutbound();
        // Immediately behind the flush that carries a deterministic reject onto the wire: the guest's
        // connect loop may only close once its reason has left the socket.
        tickTerminalStop();
        profiler.record(SECTION_FLUSH_OUTBOUND_POST, t);
        profiler.endFrame();
    }

    // ---- Phase 20.3: port mapper + connection doctor ----------------------------------------------

    /**
     * Starts the router mapping for a host port, once per session. Nothing touches the network until
     * the first {@link #tickPortMapper()}, so this is safe on the frame the host socket opens.
     *
     * <p><b>Both host start paths read the same JVM property.</b> {@code coop.portMapping} is a
     * launch-time setting, not a per-campaign one: a host started from the sector-memory flags (the
     * in-game control path) still reads {@code -Dcoop.portMapping} rather than looking for a memory
     * flag of its own. There is no second place to configure it, and adding one would mean two answers
     * to "will this host try UPnP".
     */
    private void startPortMapper(int port) {
        if (portMapper != null) {
            return;
        }
        boolean enabled = true;
        try {
            enabled = CoopNetStartupConfig.fromSystemProperties().portMappingEnabled();
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class,
                    "Unusable coop port-mapping property; attempting automatic mapping anyway", ex);
        }
        try {
            portMapper = portMapperFactory == null
                    ? CoopPortMapper.start(port, enabled, clockMillis)
                    : portMapperFactory.apply(port);
            portMapperReportLogged = false;
        } catch (RuntimeException | LinkageError ex) {
            portMapper = null;
            CoopLog.warn(CoopNetPump.class, "Coop port mapping could not start; the host is reachable"
                    + " only through whatever the router already allows", ex);
        }
    }

    /**
     * One slice of the mapping negotiation per frame, then the connection-doctor block exactly once,
     * when the mapper reports it has stopped trying. Cheap after that: {@code tick} on a finished
     * mapper is a switch that falls through to "no work left", and the report flag short-circuits.
     */
    private void tickPortMapper() {
        CoopPortMapper mapper = portMapper;
        if (mapper == null) {
            return;
        }
        try {
            mapper.tick(clockMillis.getAsLong());
            // Red-team B5: not once per session, once per distinct verdict. The mapping is renewed
            // for as long as the host runs, and a renewal can fail or repair it - after which the
            // log line and the intel page both still showed the verdict from the first minute of the
            // session. resultVersion() moves exactly when result() would read differently.
            long version = mapper.resultVersion();
            if (mapper.result().finished()
                    && (!portMapperReportLogged || version != lastPublishedPortMapperVersion)) {
                portMapperReportLogged = true;
                lastPublishedPortMapperVersion = version;
                CoopLog.info(CoopNetPump.class,
                        CoopConnectionDoctor.hostReport(mapper.port(), mapper.result(),
                                !lobbyPassword.isEmpty(), service.peerCapacity()));
                // Phase 20.6: the same verdict, on the intel page, where a host can read it without
                // opening starsector.log.
                intelFeed.noteReachability(mapper.result());
            }
        } catch (RuntimeException | LinkageError ex) {
            // The mapper swallows its own failures, so reaching here means something structural.
            // Drop it rather than log every frame; the host stays reachable by manual forwarding.
            portMapper = null;
            CoopLog.warn(CoopNetPump.class, "Coop port mapper failed; giving up on automatic mapping", ex);
        }
    }

    /**
     * Stops the outgoing pump's session-leave watchdog (0.1.1). Called from the same teardown as
     * {@link #shutdownPortMapper()}: without it every game load would leave another daemon thread
     * polling the campaign state on behalf of a pump whose transport is already shut down.
     */
    public void shutdownSessionLeaveWatchdog() {
        CoopSessionLeaveWatchdog watchdog = leaveWatchdog;
        leaveWatchdog = null;
        leaveWatchdogArmed = false;
        if (watchdog == null) {
            return;
        }
        try {
            watchdog.stop();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not stop the session-leave watchdog", ex);
        }
    }

    /**
     * Releases the router mapping. Called from {@code CoopModPlugin.onGameLoad}, which is the only
     * teardown hook the engine gives a mod — there is no quit-to-menu or exit callback. A process that
     * exits without reaching it leaves the mapping to expire on its own: the lease
     * ({@link CoopPortMapper#LEASE_SECONDS}) is an hour, and both UPnP and NAT-PMP drop it then.
     */
    public void shutdownPortMapper() {
        CoopPortMapper mapper = portMapper;
        portMapper = null;
        portMapperReportLogged = false;
        if (mapper != null) {
            try {
                mapper.shutdown();
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class, "Coop port mapper did not shut down cleanly", ex);
            }
        }
    }

    /** Test seam: production talks to the real router; tests pass {@code CoopPortMapper::startOffline}. */
    void setPortMapperFactory(java.util.function.IntFunction<CoopPortMapper> factory) {
        this.portMapperFactory = factory;
    }

    /** Test-only read of the mapper the host start paths created. */
    CoopPortMapper portMapperForTest() {
        return portMapper;
    }

    /**
     * The Phase 31 game-version refusal, or null when this install may start a session.
     *
     * <p>One choke point for all three ways a session begins - the lobby that opens on a game load,
     * a new game started from the co-op New Game dialog, and a guest connect - because all three go
     * through {@link #maybeStartFromSystemProperties()} or {@link #maybeStartFromMemoryFlags()}, and
     * those two are the only places in the mod that call {@code startHost} or {@code connect}.
     * Gating them means no port is opened and no connection is attempted, which is stronger than
     * gating the lobby: {@code CoopSessionState.lobbyReleased} only decides when a session that is
     * already connected starts playing.
     */
    private coop.handshake.CoopGameVersionCheck.Result gameVersionRefusal() {
        coop.handshake.CoopGameVersionCheck.Result result;
        try {
            result = coop.handshake.CoopGameVersionCheck.remembered();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        return result != null && result.refuses() ? result : null;
    }

    /**
     * Says so, once, on the first campaign frame after a refused load: the doctor marker, the feed
     * line and the dialog, exactly as a wire reject would.
     *
     * <p>Deliberately not raised from {@code onApplicationLoad}, where the check runs: there is no
     * campaign UI at that point, and a dialog is the only surface a player actually reads. Waiting
     * for the first frame costs nothing, because {@link #gameVersionRefusal()} has already stopped
     * the two start paths below from doing anything.
     */
    private void maybeRefuseForGameVersion() {
        if (gameVersionRefusalRaised) {
            return;
        }
        coop.handshake.CoopGameVersionCheck.Result result = gameVersionRefusal();
        if (result == null) {
            return;
        }
        gameVersionRefusalRaised = true;
        CoopLog.error(CoopNetPump.class, result.mismatchMessage()
                + "; refusing to start a co-op session (no port opened, no connection attempted)");
        raiseDesyncDialog(result.rawReason(), coop.ui.CoopDesyncReason.Source.OTHER,
                desyncCorrelationId());
    }

    private void maybeStartFromSystemProperties() {
        if (gameVersionRefusal() != null) {
            return;
        }
        if (startupConfigChecked || service.role() != CoopConnectionRole.NONE) {
            return;
        }
        startupConfigChecked = true;

        CoopNetStartupConfig config;
        try {
            config = CoopNetStartupConfig.fromSystemProperties();
        } catch (RuntimeException ex) {
            // Parse failures only. Opening the socket is a separate try below, because a port that
            // cannot be bound used to land here and be reported as "invalid properties" — the one
            // explanation that is certainly wrong, on the one failure the player has to act on.
            CoopLog.warn(CoopNetPump.class, "Invalid coop networking JVM properties", ex);
            return;
        }
        if (!config.isPresent() || refuseSurvivalCampaign()) {
            return;
        }
        try {
            if (config.role() == CoopConnectionRole.HOST) {
                service.startHost(config.port());
                beginLocalRole(CoopConnectionRole.HOST);
                startPortMapper(config.port());
                CoopLog.info(CoopNetPump.class, "Coop host started from JVM property "
                        + CoopNetStartupConfig.HOST_PORT_PROPERTY + "=" + config.port());
            } else if (config.role() == CoopConnectionRole.GUEST) {
                beginLocalRole(CoopConnectionRole.GUEST);
                guestConnectHost = config.host();
                guestConnectPort = config.port();
                service.connect(config.host(), config.port());
                CoopLog.info(CoopNetPump.class, "Coop guest started from JVM properties "
                        + CoopNetStartupConfig.CONNECT_HOST_PROPERTY + "=" + config.host() + ", "
                        + CoopNetStartupConfig.CONNECT_PORT_PROPERTY + "=" + config.port());
            }
        } catch (RuntimeException ex) {
            reportStartupFailure(config, ex);
        }
    }

    private static boolean refuseSurvivalCampaign() {
        SectorAPI sector = Global.getSector();
        if (sector == null || !sector.isExtMode()) {
            return false;
        }
        String message = "This save uses Survival mode. Load a Normal campaign save or start"
                + " a new co-op campaign.";
        CoopLog.warn(CoopNetPump.class, message);
        CoopCampaignNotice.install(sector, message);
        return true;
    }

    /**
     * The socket would not open. Says so on screen instead of leaving the player on a campaign with
     * no lobby, no pause hold and a log line blaming the launch properties: {@code startHost} rolls
     * its own transport back and rethrows, so the only trace used to be that one misleading WARN
     * while the partner's connect loop retried forever against a closed port.
     */
    private void reportStartupFailure(CoopNetStartupConfig config, RuntimeException ex) {
        String detail = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        if (ex instanceof CoopNetService.RelayRefusalException refusal) {
            // A relay refusal is not a dial failure: the relay answered. Word it with the reason it
            // gave, and word lobby_full exactly as the direct lobby words a full room.
            boolean full = refusal.lobbyFull();
            String reason = refusal.relayReason();
            CoopLog.warn(CoopNetPump.class, "Coop relay refused this guest: " + reason
                    + "; no session will start");
            String en = full
                    ? "The host's relay room is full: every guest slot it announced is taken. No"
                            + " session was started. Ask the host to raise Max guests, or wait for a"
                            + " guest to leave."
                    : "The coop relay refused the connection (" + reason + "). No session was"
                            + " started.";
            String ru = full
                    ? "Релей-комната хоста заполнена: заняты все гостевые места. Сессия не запущена."
                            + " Попросите хоста поднять «Гости» (Max guests) или подождите, пока"
                            + " кто-то выйдет."
                    : "Релей коопа отклонил подключение (" + reason + "). Сессия не запущена.";
            raiseDesyncDialog(CoopUiLang.tr(en, ru),
                    coop.ui.CoopDesyncReason.Source.OTHER, desyncCorrelationId());
            return;
        }
        boolean relayConfig = detail.startsWith(CoopNetService.RELAY_CONFIG_ERROR_PREFIX);
        boolean relayDial = detail.startsWith("Unable to join the coop relay")
                || detail.startsWith("Unable to register on the coop relay")
                || detail.startsWith("relay refused the handshake");
        String what;
        if (relayConfig) {
            what = "relay configuration is unusable: " + detail;
        } else if (relayDial) {
            what = "could not reach the coop relay: " + detail;
        } else if (config.role() == CoopConnectionRole.HOST) {
            what = "could not open the co-op host port " + config.port();
        } else {
            what = "could not start the co-op connection to " + config.host() + ":" + config.port();
        }
        CoopLog.error(CoopNetPump.class, "Coop " + what + "; no session will start", ex);
        // R2b: a relay configuration that is set but unusable refuses before any socket exists, so
        // the port/holder explanation below is certainly wrong for it. Say exactly what is wrong
        // and what to edit instead of sending the player after a phantom port conflict.
        if (relayConfig) {
            raiseDesyncDialog(CoopUiLang.tr(
                            detail + " No session was started.",
                            "Ошибка конфигурации релея: " + detail.substring(
                                    CoopNetService.RELAY_CONFIG_ERROR_PREFIX.length())
                                    + " Сессия не запущена."),
                    coop.ui.CoopDesyncReason.Source.OTHER, desyncCorrelationId());
            return;
        }
        if (relayDial) {
            // A relay dial that failed has nothing to do with a local port being held; say only
            // what happened and that the session did not start.
            raiseDesyncDialog(CoopUiLang.tr(
                            "Co-op relay connection failed: " + detail + " No session was started.",
                            "Не удалось подключиться к релею коопа: " + detail
                                    + " Сессия не запущена."),
                    coop.ui.CoopDesyncReason.Source.OTHER, desyncCorrelationId());
            return;
        }
        raiseDesyncDialog(what + " (" + detail + "). Another program - often a game instance that has"
                        + " not finished shutting down - may already hold it. Free the port or pick"
                        + " another, then relaunch.",
                coop.ui.CoopDesyncReason.Source.OTHER, desyncCorrelationId());
    }

    /**
     * Takes the local role and settles this client's identity before anything is sent: a stable
     * player id (see {@link #adoptStableLocalPlayerId()}) has to be in place before it becomes the
     * transport's sender id and rides the first {@code LOBBY_HELLO}.
     */
    private void beginLocalRole(CoopConnectionRole role) {
        if (role == CoopConnectionRole.HOST) {
            sessionState.startHost(localPlayerName(CoopConnectionRole.HOST));
        } else {
            sessionState.startGuest(localPlayerName(CoopConnectionRole.GUEST));
        }
        // R2c: the transport has just re-read coop.maxGuests and sized its table for this session;
        // the lobby's own admission check reads the same number, so it must not keep whatever the
        // pump was constructed with (a value from the previous session, or 1 before any start).
        sessionState.setMaxGuests(service.peerCapacity());
        adoptStableLocalPlayerId();
        service.setLocalSenderId(sessionState.localPlayerId());
        lobbyHelloSent = false;
        handshakeManifestSent = false;
        seedLockRequestSent = false;
        // R2b: a new launch/session gets its own chance to report; the transport clears its flag in
        // the same shutdownLocked() that every session start runs first.
        encryptionMismatchReported = false;
        resetDialogSpectator();
    }

    /**
     * Settles this client's identity before anything is sent.
     *
     * <p><b>The install's id, not the save's (0.4.1).</b> The id used to be adopted from the loaded
     * campaign's persistent data, which is correct only while every install owns its own save. The
     * documented guest path breaks that: a guest without a personal save receives the host's save from
     * the title screen and loads it, so it inherited the host's id and the host then accepted a
     * "guest" that was itself. {@link CoopPlayerIdentity} keeps the id in {@code saves/common}, which
     * is per install and never travels with a shared save; a save's stored id is no longer adopted,
     * only written back so older builds and the reconnect bookkeeping still see a self-describing
     * save.
     */
    private void adoptStableLocalPlayerId() {
        try {
            String installId = CoopPlayerIdentity.sanitize(installPlayerIdSupplier.get());
            if (!installId.isEmpty()) {
                sessionState.adoptLocalPlayerId(installId);
            } else {
                // First co-op launch on this install (or an unreadable file): the freshly minted id
                // becomes this install's identity from now on.
                installPlayerIdStore.accept(sessionState.localPlayerId());
            }
            localPlayerIdStore.accept(sessionState.localPlayerId());
            // A save that carries somebody else's id is the shared-save path (the guest received this
            // save from the host). Say so once: it is the state that used to make two players wear one
            // identity, and the line is what a future log read needs.
            try {
                String saveId = CoopPlayerIdentity.sanitize(storedLocalPlayerIdSupplier.get());
                if (!saveId.isEmpty() && !saveId.equals(sessionState.localPlayerId())) {
                    CoopLog.info(CoopNetPump.class, "Coop this save carries another player's id"
                            + " (save=" + saveId + "); keeping this install's id="
                            + sessionState.localPlayerId());
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Diagnostics only: the identity is already settled.
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not settle a stable local player id;"
                    + " this launch uses a fresh one", ex);
        }
    }

    private boolean connectMenuKeyWasDown;
    private boolean dialogRejoinKeyWasDown;
    /** R6.4: F9's edge state, and the once-per-session line that teaches the key. */
    private boolean partnerFleetKeyWasDown;
    private boolean partnerFleetHotkeyHintPosted;
    /** Last answer of {@link #isPartnerFleetInfoAvailable()} and when it was computed. */
    private boolean partnerFleetAvailable;
    private long partnerFleetAvailableAtMillis;

    /**
     * Polls {@code F6} (edge-triggered) inside the campaign as a fallback to reopen a minimized
     * partner dialog spectator window even if the HUD font failed to load.
     */
    private void pollDialogRejoinHotkey() {
        try {
            if (!org.lwjgl.input.Keyboard.isCreated()) {
                return;
            }
            boolean down = org.lwjgl.input.Keyboard.isKeyDown(coop.ui.CoopLinkHud.REJOIN_DIALOG_KEY);
            boolean pressed = down && !dialogRejoinKeyWasDown;
            dialogRejoinKeyWasDown = down;
            if (!pressed || !isDialogSpectatorRejoinAvailable()) {
                return;
            }
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getCampaignUI() == null) {
                return;
            }
            if (sector.getCampaignUI().isShowingDialog() || sector.getCampaignUI().isShowingMenu()) {
                return;
            }
            requestReopenDialogSpectator();
        } catch (Throwable ignored) {
            // Headless tests or LWJGL unavailable.
        }
    }

    /**
     * Polls {@code F7} (edge-triggered) inside the campaign to open the native in-game
     * Host / Join dialog without leaving the game. Silently ignored in headless tests.
     */
    private void pollConnectMenuHotkey() {
        try {
            if (!org.lwjgl.input.Keyboard.isCreated()) {
                return;
            }
            boolean down = org.lwjgl.input.Keyboard.isKeyDown(org.lwjgl.input.Keyboard.KEY_F7);
            boolean pressed = down && !connectMenuKeyWasDown;
            connectMenuKeyWasDown = down;
            if (!pressed) {
                return;
            }
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getCampaignUI() == null) {
                return;
            }
            if (sector.getCampaignUI().isShowingDialog() || sector.getCampaignUI().isShowingMenu()) {
                return;
            }
            sector.getCampaignUI().showInteractionDialog(
                    new coop.ui.CoopCampaignConnectDialog(), sector.getPlayerFleet());
        } catch (Throwable ignored) {
            // Headless tests or LWJGL unavailable.
        }
    }

    /**
     * Starts hosting live from the in-campaign Host / Join dialog. Returns {@code null} on success,
     * or a human-readable error message on failure.
     */
    public String startHostRuntime(int port, String password, boolean enablePortMapping) {
        coop.handshake.CoopGameVersionCheck.Result versionRefusal = gameVersionRefusal();
        if (versionRefusal != null) {
            return versionRefusal.mismatchMessage();
        }
        if (refuseSurvivalCampaign()) {
            return "Survival mode is not supported in co-op.";
        }
        if (port < 1 || port > 65535) {
            return "Port must be between 1 and 65535.";
        }
        if (service.role() != CoopConnectionRole.NONE) {
            stopRuntimeSession();
        }
        try {
            lobbyPassword = password == null ? "" : password.trim();
            service.startHost(port);
            beginLocalRole(CoopConnectionRole.HOST);
            if (enablePortMapping) {
                startPortMapper(port);
            }
            CoopLog.info(CoopNetPump.class, "Coop host started live from in-game UI on port " + port);
            return null;
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Live host start failed on port " + port, ex);
            return liveStartFailureMessage(ex);
        }
    }

    /**
     * A live start's dialog text. A relay refusal carries the reason the relay gave; lobby_full is
     * worded as the full room it is, not as a generic handshake failure.
     */
    private static String liveStartFailureMessage(RuntimeException ex) {
        if (ex instanceof CoopNetService.RelayRefusalException refusal) {
            return refusal.lobbyFull()
                    ? "The host's relay room is full (lobby_full): all guest slots are taken."
                    : "The coop relay refused the connection (" + refusal.relayReason() + ").";
        }
        return ex.getMessage() == null ? ex.toString() : ex.getMessage();
    }

    /**
     * Connects live as a guest from the in-campaign Host / Join dialog. Returns {@code null} on
     * success, or a human-readable error message on failure.
     */
    public String startGuestRuntime(String host, int port, String password) {
        coop.handshake.CoopGameVersionCheck.Result versionRefusal = gameVersionRefusal();
        if (versionRefusal != null) {
            return versionRefusal.mismatchMessage();
        }
        if (refuseSurvivalCampaign()) {
            return "Survival mode is not supported in co-op.";
        }
        String cleanHost = host == null ? "" : host.trim();
        if (cleanHost.isEmpty()) {
            return "Host address is blank.";
        }
        if (port < 1 || port > 65535) {
            return "Port must be between 1 and 65535.";
        }
        if (service.role() != CoopConnectionRole.NONE) {
            stopRuntimeSession();
        }
        try {
            lobbyPassword = password == null ? "" : password.trim();
            beginLocalRole(CoopConnectionRole.GUEST);
            guestConnectHost = cleanHost;
            guestConnectPort = port;
            service.connect(cleanHost, port);
            CoopLog.info(CoopNetPump.class,
                    "Coop guest connect started live from in-game UI to " + cleanHost + ":" + port);
            return null;
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Live guest connect failed to " + cleanHost + ":" + port, ex);
            return liveStartFailureMessage(ex);
        }
    }

    /** Returns the active live transport role ({@code HOST}, {@code GUEST}, or {@code NONE}). */
    public CoopConnectionRole currentRole() {
        return service.role();
    }

    /** Stops the active live host/guest session cleanly from the in-campaign UI. */
    public void stopRuntimeSession() {
        try {
            if (service.role() != CoopConnectionRole.NONE) {
                sendSessionLeaveInline(CoopMessages.LEAVE_REASON_MENU);
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        shutdownPortMapper();
        try {
            service.shutdown();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Error shutting down live co-op session", ex);
        }
        lobbyHelloSent = false;
        handshakeManifestSent = false;
        seedLockRequestSent = false;
        resetDialogSpectator();
    }

    private void maybeStartFromMemoryFlags() {
        if (gameVersionRefusal() != null) {
            return;
        }
        if (service.role() != CoopConnectionRole.NONE) {
            return;
        }

        SectorAPI sector;
        try {
            sector = Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return;
        }
        if (sector == null) {
            return;
        }
        consumeMemoryFlags(sector.getMemoryWithoutUpdate());
    }

    /** The flag half of {@link #maybeStartFromMemoryFlags()}, separated so it can be driven in tests. */
    void consumeMemoryFlags(MemoryAPI memory) {
        boolean hosting = memory.contains(HOST_PORT_FLAG);
        boolean joining = memory.contains(CONNECT_HOST_FLAG) && memory.contains(CONNECT_PORT_FLAG);
        if (!hosting && !joining) {
            return;
        }
        // Read once, then clear, before anything can throw. Sector memory is serialized into the
        // save, and this method runs every frame while the role is NONE: a flag left standing made
        // "consumed" a lie twice over - a bind failure repeated the open/bind/close cycle at frame
        // rate behind a single WARN, and the flags re-fired on every later load of that save, so a
        // one-off console join silently redialled the recorded address months later.
        Object hostPortValue = hosting ? memory.get(HOST_PORT_FLAG) : null;
        Object connectHostValue = joining ? memory.get(CONNECT_HOST_FLAG) : null;
        Object connectPortValue = joining ? memory.get(CONNECT_PORT_FLAG) : null;
        memory.unset(HOST_PORT_FLAG);
        memory.unset(CONNECT_HOST_FLAG);
        memory.unset(CONNECT_PORT_FLAG);

        if (refuseSurvivalCampaign()) {
            return;
        }

        try {
            if (hosting) {
                int port = parsePort(hostPortValue, HOST_PORT_FLAG);
                service.startHost(port);
                beginLocalRole(CoopConnectionRole.HOST);
                // Same launch-time -Dcoop.portMapping property as the JVM-property path; see
                // startPortMapper for why there is no memory-flag equivalent.
                startPortMapper(port);
                CoopLog.info(CoopNetPump.class, "Coop host control consumed memory flag " + HOST_PORT_FLAG + "=" + port);
                return;
            }

            String host = String.valueOf(connectHostValue).trim();
            int port = parsePort(connectPortValue, CONNECT_PORT_FLAG);
            if (host.isEmpty()) {
                throw new IllegalArgumentException(CONNECT_HOST_FLAG + " is blank");
            }
            beginLocalRole(CoopConnectionRole.GUEST);
            guestConnectHost = host;
            guestConnectPort = port;
            service.connect(host, port);
            CoopLog.info(CoopNetPump.class,
                    "Coop guest control consumed memory flags " + CONNECT_HOST_FLAG + "=" + host
                            + ", " + CONNECT_PORT_FLAG + "=" + port);
        } catch (RuntimeException ex) {
            if (!memoryConfigWarningLogged) {
                CoopLog.warn(CoopNetPump.class, "Invalid coop networking memory flags", ex);
                memoryConfigWarningLogged = true;
            }
        }
    }

    /**
     * Name this client announces in {@code LOBBY_HELLO}; it becomes {@link CoopPlayerInfo#name()} and
     * is what the presence indicator and the partner's mirror fleet are labelled with.
     *
     * <p>Resolution order: {@code -Dcoop.playerName}, then the local character's own name, then the
     * role literal. The character name is only readable once the sector exists, which it does at
     * every call site -- both {@code maybeStartFrom*} paths run from {@link #advance(float)}, i.e.
     * after the campaign is up. The result is not cached here; it is captured once by
     * {@code CoopSessionState.startHost/startGuest} at session start, which is the same moment.
     */
    String localPlayerName(CoopConnectionRole role) {
        String configured = configuredPlayerName();
        if (configured != null && !configured.trim().isEmpty()) {
            return configured.trim();
        }
        String characterName = characterNameSupplier.get();
        if (characterName != null && !characterName.trim().isEmpty()) {
            return characterName.trim();
        }
        // The lobby's default name. A player who has neither typed coop.playerName nor loaded a
        // character yet (title-screen drop-in) shows up as "User" on both sides rather than as the
        // role, which reads like a placeholder the mod forgot to fill in.
        return "User";
    }

    /**
     * The hull id of the ship this player is flying right now, or "" outside a campaign. Sent with a
     * one-ship join so the host can pick the same hull out of the mirror; only ever a hint, and
     * never allowed to fail the reply.
     */
    private static String localFlagshipHullId() {
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector =
                    com.fs.starfarer.api.Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.fleet.FleetMemberAPI flagship =
                    player == null ? null : player.getFlagship();
            String hullId = flagship == null ? null : flagship.getHullId();
            return hullId == null ? "" : hullId.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * The {@code coop.playerName} option, through the options store rather than
     * {@code System.getProperty}: that is what lets it be set from the settings file as well as from
     * a {@code -D}, on the same precedence every other coop option follows.
     */
    private static String configuredPlayerName() {
        try {
            return coop.config.CoopOptionsStore.system()
                    .raw(coop.config.CoopOptionsRegistry.PLAYER_NAME);
        } catch (RuntimeException | LinkageError ex) {
            // No engine settings surface (a unit test, a very early frame). The -D layer is still the
            // one that matters here, and it is readable without any of that.
            return System.getProperty(PLAYER_NAME_PROPERTY);
        }
    }

    /** Test seam: the production supplier reads the sector, which a unit test does not have. */
    void setCharacterNameSupplier(Supplier<String> supplier) {
        this.characterNameSupplier = Objects.requireNonNull(supplier, "characterNameSupplier");
    }

    private static String characterNameFromSector() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return "";
            }
            PersonAPI player = sector.getPlayerPerson();
            if (player == null) {
                return "";
            }
            String name = player.getNameString();
            return name == null ? "" : name.trim();
        } catch (Throwable ex) {
            return "";
        }
    }

    private int parsePort(Object value, String flagName) {
        int port;
        if (value instanceof Number number) {
            port = number.intValue();
        } else {
            port = Integer.parseInt(String.valueOf(value).trim());
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(flagName + " must be in range 1..65535");
        }
        return port;
    }

    /**
     * Connected&rarr;disconnected edge (12b reconnect hygiene). Rewinds the lobby/session so a
     * reconnecting peer can rerun the full lobby/handshake/seed-lock on the new connection. Without
     * this the host kept the dead guest's slot and answered every rejoin with "Lobby already has a
     * guest" — while resuming its snapshot streams down the new, never-handshaken socket the moment
     * it attached, because the stale session state still read as active. All session-scoped
     * machinery (fleet mirror, NPC replication, campaign replicator, interaction gate, shared
     * pause) tears itself down on the same frame because {@link #isGameplaySessionActive()} goes
     * false; the host's connect-time pause hold also re-engages, so the world stops advancing while
     * the partner is gone.
     */
    /**
     * Item 2.6: multiguest drops are invisible to {@link #detectPeerDisconnect()} - its edge is the
     * aggregate {@code isConnected()}, which stays true while any other guest is up. The transport
     * names each proven link that went away instead, and here that becomes an independent grace
     * window: the session keeps running for everybody else, the dropped guest's slot and roster row
     * stay put, and its {@code SESSION_RESUME_REQUEST} is accepted from the per-peer table rather
     * than refused for a window this host never opened.
     */
    private void drainDroppedPeerIds() {
        String peerId;
        while ((peerId = service.pollDroppedPeer()) != null) {
            if (kickedPeerIds.remove(peerId)) {
                // R2: the host removed this guest on purpose. Holding their slot for a grace window
                // would be holding it for somebody the host just threw out, and their resume request
                // would be accepted into it.
                CoopLog.info(CoopNetPump.class, "Coop guest " + peerId
                        + " was kicked; no per-peer grace window is opened for it");
                continue;
            }
            if (service.role() != CoopConnectionRole.HOST || sessionState.maxGuests() <= 1
                    || !isGameplaySessionActive() || !service.isConnected()) {
                // Single-guest hosts and dead sessions keep the aggregate path; nothing else changed.
                continue;
            }
            String sessionId = sessionState.sessionId();
            long now = clockMillis.getAsLong();
            if (!reconnect.beginHostWaitForPeer(sessionId, peerId, now)) {
                continue;
            }
            String name = sessionState.guestDisplayName(peerId);
            postFeed(FEED_RECONNECT_WAIT, now, "Co-op: " + name
                    + " dropped - holding their slot for " + reconnect.remainingSeconds(now)
                    + " s while the session keeps running.", FEED_WARN_COLOR);
            CoopLog.warn(CoopNetPump.class, "Coop guest " + peerId + " dropped mid-session; holding"
                    + " a per-peer grace window, the session continues");
        }
    }

    private void detectPeerDisconnect() {
        boolean connected = service.isConnected();
        // Unconditionally, every frame: the generation has to be tracked even across frames where
        // there is no link, or the first attach after a quiet stretch reads as a replacement.
        boolean replaced = consumeConnectionReplaced();
        // Multi-guest hosts share a single connectionGeneration counter across peer slots;
        // accepting guest 2 on slot 1 bumps generation while guest 1 is still connected and must
        // never trigger a single-peer disconnect teardown.
        boolean multiGuestHost = service.role() == CoopConnectionRole.HOST && sessionState.maxGuests() > 1;
        if (channelWasConnected && (!connected || (replaced && !multiGuestHost))
                && service.role() != CoopConnectionRole.NONE) {
            if (replaced && connected) {
                CoopLog.warn(CoopNetPump.class, "Coop TCP link was replaced without a visible"
                        + " disconnect (connection generation " + lastConnectionGeneration
                        + "); treating it as a drop edge");
            }
            // net-fix-5: name the connection that just died, BEFORE anything drains the queue. That
            // generation is the only thing that distinguishes the departing partner's last campaign
            // deltas from the opening frames of whatever socket took the slot - which on the
            // half-open replacement path is a peer that has authenticated nothing, and whose frames
            // land in the same drain as the dead connection's tail.
            //
            // A drop that happens while a grace window is ALREADY open names nothing: the socket that
            // just died never resumed the session (a resume closes the window), so it was never the
            // proven one and its tail earns no exemption. Red-team B1 already treats that case as
            // hygiene only.
            preDropConnectionGeneration = reconnect.active()
                    ? NO_CONNECTION_GENERATION
                    : (replaced ? replacedConnectionGeneration : lastConnectionGeneration);
            // The peer's reason before the drop's consequences; see drainTerminalRejectsBeforeDrop.
            // A reject dispatched here has already ended the session by the time the flags below are
            // read, which is exactly what makes them read it as a refused join rather than a blip.
            drainTerminalRejectsBeforeDrop();
            // Read BEFORE anything rewinds: once the lobby is back at HOST_WAITING/GUEST_CONNECTING
            // nothing distinguishes "never had a partner" from "lost the one we had". The HUD
            // needs that distinction to say "guest disconnected, holding" rather than "waiting for
            // guest". Assignment, not OR: a drop during handshake really is not a lost session.
            //
            // Phase 21 live smoke: "mid-session" has to mean the GUEST reached a session, not that
            // this host recorded its own seed when it sent the request. isGameplaySessionActive()
            // goes true on the host at SEED_LOCK_REQUEST time, several round trips before the guest
            // has accepted anything - so a guest that rejected the seed, or vanished during the
            // handshake, used to buy a 60 s grace, a reconnect dialog and then a COOP-SESSION expiry
            // dialog for a session that never existed. SEED_LOCKED is the threshold: below it there
            // is nothing a resume could restore.
            boolean guestReachedSeedLock = service.role() != CoopConnectionRole.HOST
                    || guestPassedSeedLock();
            peerDroppedAfterLiveSession = isGameplaySessionActive() && guestReachedSeedLock;
            boolean droppedDuringJoin = isGameplaySessionActive() && !guestReachedSeedLock;
            // Read before the teardown takes the name away.
            String departingName = remoteDisplayName();
            // The session id died with the connection: keep accepting datagrams stamped with its token
            // and a reconnecting peer's stale in-flight traffic would apply to the next session. It
            // stays cleared for the whole grace window and is re-set only on an accepted resume.
            service.setExpectedSessionToken(null);
            lobbyHelloSent = false;
            handshakeManifestSent = false;
            seedLockRequestSent = false;
            preSessionCampaignDropWarned = false;
            // Red-team A4: one refusal line per connection, so the next stranger gets its own.
            unprovenPeerRefusalLogged = false;
            unprovenPeerAnswersRefused = 0L;
            // Phase 20.4: the next connection runs its own password round from scratch. An
            // outstanding nonce belonged to the socket that just died and must not be reusable.
            pendingLobbyNonce = null;
            lobbyChallengeSeen = false;
            // The link measurements belonged to the dead connection; carrying them into the next one
            // would let a pre-drop RTT sample or UDP silence decide the new link's transport.
            linkSupervisionArmed = false;
            applyStateStreamFallback(false, "peer disconnected", false, clockMillis.getAsLong());
            resetLinkSupervision(clockMillis.getAsLong());
            // The claims the dead connection was holding go with it. syncInteractionGate() resets on
            // a frame that reads !isConnected(), and on the half-open replacement path there is no
            // such frame: the stale socket is closed and the returning peer accepted inside one
            // pollNetworkLocked, so connected reads true before and after and the peer's claim from
            // drop time survived into the resumed session - a permanent "Remote player is
            // interacting: X" that disallowed every local interaction until the peer happened to
            // re-open and close X. The drop edge is the one place that sees every case.
            resetInteractionState();
            // Phase 20.2: a live session gets a grace window instead of a teardown. Everything above
            // is transport hygiene that applies either way; the session record itself survives only
            // on the grace path.
            //
            // Red-team B1: a SECOND drop while a window is already open is hygiene and nothing else.
            // beginReconnectGrace() answers false for an already-active window, which the old code
            // read as "declined, tear down" - so a guest that reconnected and dropped again inside
            // the same window had its session ended underneath a coordinator that kept holding the
            // ids. The next resume request then matched the coordinator's cached ids and was
            // ACCEPTED while sessionState.sessionId() was null: two machines, one believing it had
            // resumed, the other with no session at all.
            if (reconnect.active()) {
                CoopLog.info(CoopNetPump.class, "Coop link dropped again inside the reconnect grace"
                        + " window; the held session stands and the window keeps running");
            } else if (!beginReconnectGrace()) {
                // Red-team B7: nothing else clears this, and the HUD reads it forever after.
                peerDroppedAfterLiveSession = false;
                if (droppedDuringJoin) {
                    CoopLog.warn(CoopNetPump.class, "Coop guest left during the join handshake before"
                            + " it accepted the seed lock; no reconnect grace is owed and the lobby"
                            + " goes back to waiting for a guest");
                    // Same feed key as the roster's own departure line, so the two collapse into one
                    // notice rather than telling the player the same thing twice.
                    postFeed(FEED_LOBBY_LEFT, clockMillis.getAsLong(), "Co-op: " + departingName
                            + " left during the join handshake.", FEED_WARN_COLOR);
                }
                endSessionAfterDrop();
            }
            // 0.1.1: consumed here whichever branch ran. It describes the departure that produced
            // THIS edge; leaving it set would let a later session's ordinary link blip inherit
            // "no grace is owed" and end a session the players could still have saved.
            partnerLeftDeliberately = false;
        }
        if (connected && !channelWasConnected) {
            noteChannelConnected();
        }
        channelWasConnected = connected;
        if (!connected) {
            // Each new socket owes a fresh resume request; while there is no socket, none is pending.
            reconnect.noteChannelDown();
        }
    }

    /**
     * Disconnected&rarr;connected edge (F5). Guarantees the guest never sits silent on the host's one
     * lobby slot: a new connection either opens a lobby round or is terminal.
     *
     * <p>The hole it closes: the host writes {@code LOBBY_REJECT} and closes the socket immediately
     * behind it, so the guest's transport reports the close on the same frame the message lands in
     * the inbound queue. {@link #detectPeerDisconnect} runs before {@link #drainInbound}, so the drop
     * edge rewinds the lobby and <em>then</em> the reject sets {@link CoopLobbyState#REJECTED} — a
     * state nothing else clears while disconnected. The guest reconnected 500 ms later,
     * {@link #maybeSendLobbyHello} refused to send in REJECTED, and the connection sat mute until the
     * host's 15 s handshake deadline killed it. Twice per reject cycle, for as long as the player
     * left the game running.
     *
     * <p>A terminal reject (wrong password) does not rearm — there is no reconnect to rearm for, and
     * the state is the HUD's only explanation.
     */
    private void noteChannelConnected() {
        if (service.role() != CoopConnectionRole.GUEST || reconnect.guestReconnecting()) {
            return;
        }
        if (!sessionState.guestRearmLobby()) {
            return;
        }
        lobbyHelloSent = false;
        handshakeManifestSent = false;
        seedLockRequestSent = false;
        CoopLog.info(CoopNetPump.class, "Coop guest reconnected after a lobby reject; starting a fresh"
                + " lobby round on the new connection");
    }

    /**
     * Whether the transport attached a <em>different</em> socket since the last frame (red-team
     * B2/C1).
     *
     * <p>{@link CoopNetService#isConnected()} cannot express this. When a half-open link is replaced
     * inside one poll - the stale slot is closed and the returning peer's connection accepted in the
     * same {@code pollNetworkLocked} - the flag reads true before and after, so the pump sees no
     * edge: no token clear, no grace window, and the host stays {@code HOST_CONNECTED}. The guest's
     * resume request, dispatched later in this very frame, is then answered {@code REJECT_NOT_WAITING}
     * ("the host is not in a grace window"), the guest tears down, and the host goes on believing it
     * has a partner. That is a permanent lockout on the exact failure - an RST-style drop - the
     * reconnect grace exists for.
     *
     * <p>Reading it here, before {@link #drainInbound()}, is what makes the ordering work: the drop
     * edge opens the window, and the resume request already sitting in the inbound queue resolves it
     * on the same frame.
     *
     * <p>It also records which generation went away ({@link #replacedConnectionGeneration}), because
     * "the socket changed" and "which socket the messages in the queue came from" are different
     * questions and the drop edge below has to answer the second one (net-fix-5).
     */
    private boolean consumeConnectionReplaced() {
        long generation = service.connectionGeneration();
        replacedConnectionGeneration = NO_CONNECTION_GENERATION;
        if (!connectionGenerationInitialized) {
            connectionGenerationInitialized = true;
            lastConnectionGeneration = generation;
            return false;
        }
        if (generation == lastConnectionGeneration) {
            return false;
        }
        replacedConnectionGeneration = lastConnectionGeneration;
        lastConnectionGeneration = generation;
        return true;
    }

    /**
     * Whether an inbound message stamped {@code generation} came over the connection that carried the
     * live session up to the most recent drop edge; see {@link #preDropConnectionGeneration}.
     *
     * <p>This replaced a positional rule — "everything drained before the edge is the partner's,
     * everything after it is a stranger's" — which is not something the drain can observe. One
     * {@code pollNetworkLocked} closes a stale link and accepts its replacement, so the pre-drain
     * loop routinely pulls the dead socket's tail and the replacement's opening frames out of the
     * same queue, and it used to tag both as proven. That let a {@code WORLD_DELTA} or a
     * {@code MARKET_TXN} from an unauthenticated socket bypass the grace whitelist and mutate the
     * host's campaign before any password or resume proof.
     */
    private boolean isPreDropProven(long generation) {
        return preDropConnectionGeneration != NO_CONNECTION_GENERATION
                && generation == preDropConnectionGeneration;
    }

    /**
     * Re-sends the snapshots the transport's outbound queue cap discarded (net-fix-7).
     *
     * <p>The cap drops the oldest coalescable message when a peer's socket has stopped draining, on
     * the reasoning that a superseded snapshot is the one thing whose loss changes nothing. That is
     * only true if the producer sends another one — and two of them will not. {@code NPC_FLEET_SET}
     * is suppressed while the roster's content hash is unchanged, and the bar pool's
     * {@code MISSION_POOL_SNAPSHOT} the same way, so a dropped copy stayed dropped until the roster
     * actually changed or the link reconnected. On the guest that reads as NPC fleets that are there
     * and should not be, or gone and should not be, for as long as the sector stays quiet.
     *
     * <p>The other coalescable types are genuinely periodic and heal themselves:
     * {@code TIME_SNAPSHOT}, {@code LINK_STATUS} and {@code STATE_DATAGRAM} are re-sent every few
     * frames. {@code PLAYER_REP_SNAPSHOT} is on a 30 s timer rather than a hash, which heals but
     * slowly, so it is pulled forward here too rather than left to drift for half a minute.
     */
    private void resendSnapshotsDroppedByQueueOverflow() {
        java.util.Set<CoopMessages.Type> dropped = service.drainOverflowDroppedSnapshotTypes();
        if (dropped.isEmpty()) {
            return;
        }
        for (CoopMessages.Type type : dropped) {
            switch (type) {
                case NPC_FLEET_SET -> {
                    npcFleetReplicator.forceResendSet();
                    overflowSnapshotResendsForced.add(type);
                }
                case MISSION_POOL_SNAPSHOT -> {
                    campaignReplicator.forceResendMissionPool();
                    overflowSnapshotResendsForced.add(type);
                }
                case PLAYER_REP_SNAPSHOT -> {
                    campaignReplicator.forceResendPlayerRepSnapshot();
                    overflowSnapshotResendsForced.add(type);
                }
                default -> {
                    // TIME_SNAPSHOT, LINK_STATUS, STATE_DATAGRAM: the next tick sends another.
                }
            }
        }
        CoopLog.warn(CoopNetPump.class, "Coop outbound queue overflow discarded snapshot types "
                + dropped + "; forcing a resend of the ones whose producer suppresses unchanged"
                + " content, because for those the discarded copy was the only one");
    }

    // ---- Phase 20.2: in-session reconnect grace ---------------------------------------------------

    /**
     * Today's full session teardown, unchanged: the lobby rewinds so a reconnecting peer runs the
     * whole lobby/handshake/seed-lock sequence on the new connection, and every session-scoped
     * subsystem tears itself down on the same frame because {@link #isGameplaySessionActive()} goes
     * false. Reached on a pre-session drop, on grace expiry, and whenever the grace is declined.
     */
    private void endSessionAfterDrop() {
        boolean changed = sessionState.onChannelDisconnected();
        latestTimeSnapshot = null;
        outboundSaveSyncZip = null;
        outboundSaveSyncName = "";
        outboundSaveSyncNextChunk = 0;
        outboundSaveSyncTotalChunks = 0;
        inboundSaveSyncs.clear();
        // Credit red-team P1-1: past this edge peerProvenForOutbound() goes true again and
        // expectedSessionToken is already null, so both gates that were holding a queued CREDITS_GRANT
        // for the reconnect are down. The next socket to attach would be written a grant belonging to
        // a session that no longer exists. Drop them here instead; each one is refunded to the sender.
        int refundedGrants = service.discardOutboundCreditsGrants();
        // 0.1.1: and the same edge for reliable messages that DID reach a socket but were never
        // acknowledged. There is no session left to replay them into, so the grants among them are
        // refunded through the same listener (which writes its own line and feed entry per refund)
        // and the rest - returned here - is written off loudly, because a MARKET_TXN that never
        // landed is a divergence the two saves now carry.
        java.util.Map<CoopMessages.Type, Integer> lost =
                service.drainUnackedReliable("session-end");
        if (refundedGrants > 0) {
            CoopLog.warn(CoopNetPump.class, "Coop dropped " + refundedGrants
                    + " undelivered credit grant(s) with the session; they were returned to the sender");
        }
        int lostActions = CoopNetService.totalOf(lost);
        if (lostActions > 0) {
            String types = CoopNetService.describeTypeCounts(lost);
            CoopLog.warn(CoopNetPump.class, "Coop lost " + lostActions + " reliable message(s) that"
                    + " reached the socket but were never acknowledged before the session ended ("
                    + types + "); the two campaigns have diverged by exactly those actions");
            postFeed(FEED_RELIABLE_LOST, clockMillis.getAsLong(), "Co-op: " + lostActions
                    + " action(s) never reached " + remoteDisplayName() + " before the session"
                    + " ended (" + types + ").", FEED_WARN_COLOR);
        }
        // The slot is free, so the next guest owes its own seed-lock ack before it counts as one.
        guestSeedLockAcked = false;
        // A restore armed for this guest must not outlive its session: left standing, the next guest
        // to be admitted would be sent THIS guest's fleet.
        pendingGuestRestorePlayerId = null;
        pendingGuestRestoreSnapshot = null;
        // 0.1.1: and the receiver's dedup ids go with the session that minted them. They are seqs
        // from ONE session's envelope counter, which the next session starts over, so carrying them
        // across would let a new session's first MARKET_TXN read as a duplicate of the old one's.
        //
        // This edge rather than the link-supervision edge, which looks like a session edge and is
        // not: detectPeerDisconnect disarms supervision on every drop, so re-arming happens on the
        // frame a link dies - in the middle of the window the dedup ids exist to survive. Session
        // end is the only edge a resume does not cross.
        appliedReliableSeqs.clear();
        pendingReliableAcks.clear();
        reliableDuplicatesDropped = 0L;
        // S4-I: the session the held messages belonged to is over, so no resume can release them.
        // The discard logs what is being lost first; the counters are session-scoped like the dedup
        // ids above and start over with the next session.
        discardGraceBufferedInbound("the session ended before the connection proved itself");
        graceBufferedReleased = 0L;
        graceBufferedDiscarded = 0L;
        // R2: a kicked peer the transport never reported (the link was already gone when the kick
        // ran) would otherwise sit in this set forever. There is no session left to correlate it with.
        kickedPeerIds.clear();
        // Phase 20.6: drop every live reading but keep the event log, so the page still explains what
        // happened after the session it described is gone.
        intelFeed.endSession();
        if (changed) {
            CoopLog.warn(CoopNetPump.class, "Coop peer disconnected; session reset, awaiting reconnect as "
                    + service.role());
        }
    }

    /**
     * Opens the grace window if this drop deserves one, i.e. the session was live and the identity a
     * resume has to be matched against still exists. A drop before the session went live keeps the
     * pre-20.2 behaviour exactly: there is nothing to hold.
     *
     * <p>0.1.1 adds one more refusal: a partner that said {@code SESSION_LEAVE} is not coming back,
     * and a window held for it is sixty seconds of a stopped world followed by a dialog explaining
     * something the players already know.
     *
     * @return true when a window opened and the session record must be kept
     */
    private boolean beginReconnectGrace() {
        if (partnerLeftDeliberately) {
            CoopLog.info(CoopNetPump.class, "Coop opening no reconnect grace window as "
                    + service.role() + ": the partner said it was leaving the game");
            return false;
        }
        if (!peerDroppedAfterLiveSession || reconnect.graceMillis() <= 0L || reconnect.active()) {
            return false;
        }
        String sessionId = sessionState.sessionId();
        long now = clockMillis.getAsLong();
        if (service.role() == CoopConnectionRole.HOST) {
            reconnect.beginHostWait(sessionId, sessionState.remotePlayerId(), now);
        } else if (service.role() == CoopConnectionRole.GUEST) {
            // The guest matches on its OWN id: that is what the host remembers about the peer it lost.
            reconnect.beginGuestReconnect(sessionId, sessionState.localPlayerId(), now);
        }
        return reconnect.active();
    }

    /**
     * Host: has the guest reached {@link coop.session.CoopJoinPhase#SEED_LOCKED}? Three sources, any
     * of which is proof: the {@code SEED_LOCK_ACK} this host accepted, the phase the guest reports in
     * {@code READY_STATE} (which covers a guest whose ack this host somehow missed), and a released
     * lobby. The host's own seed state is deliberately not one of them - that is the value that made
     * a never-joined guest look mid-session.
     */
    private boolean guestPassedSeedLock() {
        return guestSeedLockAcked
                || (guestReportedPhase != null
                        && guestReportedPhase.atLeast(coop.session.CoopJoinPhase.SEED_LOCKED))
                // A released lobby is proof by construction: the gate cannot open without a guest
                // that reached SNAPSHOT_APPLIED and pressed Ready, which is two phases past the seed
                // lock. It is listed because the ack flag is per-connection state and this one is
                // per-session - a session in play must never lose its grace to a bookkeeping gap.
                || sessionState.lobbyReleased();
    }

    /** Frame tick for the grace window and the dialog's retry-until-it-opens loop. */
    private void tickReconnect() {
        if (reconnect.active() && service.role() == CoopConnectionRole.NONE) {
            // The transport was torn down under us (game unload, explicit shutdown): there is no
            // session left to hold and no teardown left to run.
            reconnect.abandon();
            releaseReconnectHold();
            return;
        }
        reconnect.tick(clockMillis.getAsLong());
        tickExpiredPeerGraces();
        reconnectDialogs.tick();
    }

    /** Item 2.6: a per-peer window that ran out drops that guest's row; the others are untouched. */
    private void tickExpiredPeerGraces() {
        java.util.List<String> expired = reconnect.tickExpiredPeers(clockMillis.getAsLong());
        for (String peerId : expired) {
            String name = sessionState.guestDisplayName(peerId);
            if (sessionState.hostRemoveGuest(peerId)) {
                CoopLog.warn(CoopNetPump.class, "Coop guest " + peerId
                        + " did not return within the grace window; slot released");
                postFeed(FEED_RECONNECT_WAIT, clockMillis.getAsLong(),
                        "Co-op: " + name + " did not come back; their slot is free.", FEED_WARN_COLOR);
            }
        }
    }

    /** Guest: one {@code SESSION_RESUME_REQUEST} per reconnected socket, in place of the lobby hello. */
    private void maybeSendSessionResumeRequest() {
        if (!reconnect.resumeRequestDue()
                || service.role() != CoopConnectionRole.GUEST
                || !service.isConnected()) {
            return;
        }
        String sessionId = sessionState.sessionId();
        String playerId = sessionState.localPlayerId();
        if (sessionId == null || playerId == null) {
            // Nothing to ask for: fall back to the ordinary lobby round.
            reconnect.end("local session identity was lost");
            return;
        }
        CoopMessages.Message request = CoopMessages.sessionResumeRequest(
                sessionId, service.nextSeq(), clockMillis.getAsLong(), playerId);
        service.send(request);
        reconnect.markResumeRequestSent();
        log("outbound", request);
    }

    /**
     * Host: a returning guest is asking for its session back. A mismatch is rejected and the window
     * keeps running — a stranger connecting mid-grace must not be able to end the wait early, which
     * is exactly what would happen if a bad request were treated as "the peer is not coming back".
     */
    private void handleSessionResumeRequest(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST) {
            return;
        }
        // Red-team B1: with no session id there is nothing a resume could restore. The coordinator
        // may still be holding cached ids from a window that was torn down underneath it, and
        // matching a request against those alone would hand the session back to a peer while this
        // side has none - the exact divergence the second-drop bug produced.
        if (sessionState.sessionId() == null) {
            CoopMessages.Message reject = CoopMessages.sessionResumeReject(
                    null, service.nextSeq(), clockMillis.getAsLong(), "no session to resume");
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            CoopLog.warn(CoopNetPump.class, "Coop rejected SESSION_RESUME_REQUEST: this side holds"
                    + " no session id, so there is nothing to give back");
            noteDesyncMarkerOnly("no session to resume",
                    coop.ui.CoopDesyncReason.Source.SESSION_RESUME, desyncCorrelationId());
            return;
        }
        if (!checkResumePassword(message)) {
            return;
        }
        String requestSession = CoopMessages.parseResumeSessionId(message);
        String requestPlayer = CoopMessages.parseResumePlayerId(message);
        boolean peerGrace = reconnect.isPeerWaiting(requestPlayer);
        CoopReconnectCoordinator.ResumeDecision decision =
                reconnect.evaluatePeerResumeRequest(requestSession, requestPlayer);
        if (!decision.accepted()) {
            String reason = CoopReconnectCoordinator.rejectReason(decision);
            CoopMessages.Message reject = CoopMessages.sessionResumeReject(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), reason);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            CoopLog.warn(CoopNetPump.class, "Coop rejected SESSION_RESUME_REQUEST (" + reason
                    + "); the grace window keeps running");
            // Marker only: the guest that just got this will raise the dialog on its own side, and
            // this host's window is still open for the peer it is actually waiting for.
            noteDesyncMarkerOnly(reason, coop.ui.CoopDesyncReason.Source.SESSION_RESUME,
                    desyncCorrelationId());
            return;
        }
        CoopMessages.Message accept = CoopMessages.sessionResumeAccept(
                sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong());
        service.sendTo(message.senderId(), accept);
        log("outbound", accept);
        // Only after the accept is queued: the resume re-sets the datagram token and forces the
        // rebroadcast, and both belong strictly after the guest has been told it may keep the session.
        if (peerGrace) {
            // Item 2.6: one guest of several came back. Closing the per-peer window must not run the
            // single-peer resume (that would release a hold nobody took and reset the shared clock
            // samples for the guests that never left).
            reconnect.resumePeer(requestPlayer);
            CoopLog.info(CoopNetPump.class, "Coop guest " + requestPlayer
                    + " resumed inside its own grace window; the session was never held");
        } else {
            reconnect.resume();
        }
        // S4-I: this socket has now cleared the password gate and named the session it is resuming,
        // so whatever it said while the gate was shut may be applied. Before the replay below, so the
        // guest's own pre-resume events are dispatched in arrival order ahead of our echo of them.
        releaseGraceBufferedInbound(dispatchingConnectionGeneration);
        // R8.9: the guest is back, and if this side is still in a live battle its arena has to be
        // handed back to it - same battle, same seat (or the camera when that hull is gone). Sent
        // before the reliable replay so it lands directly behind the accept on the same channel.
        resendLiveCombatInitAfterResume(requestPlayer);
        // 0.1.1: and only after the resume, which is what marks this connection proven — the flush
        // holds session traffic until then, so a replay queued before it would sit in a pre-proof
        // hold rather than go out. It lands behind the accept above — which, since S4-I, is at the
        // head of the queue rather than at its tail; see CoopPeerLink#enqueueAheadOfSessionTraffic.
        resendUnackedReliable(message.senderId());
    }

    /** Guest: the host gave the session back. */
    private void handleSessionResumeAccept(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !reconnect.guestReconnecting()) {
            return;
        }
        // net-fix-2: an accept can reach this handler with no socket under it - it arrived on the
        // pre-drop connection, was parked by drainTerminalRejectsBeforeDrop, and is dispatched after
        // the drop edge that killed the link. Resuming on it unpauses the guest against a host that
        // cannot hear it, for as long as it takes the host's handshake deadline to force a fresh
        // drop edge. The window stays open instead, and resumeRequestDue() re-asks on the next
        // socket - which is the one exchange that can prove the link is really back.
        if (!service.isConnected()) {
            CoopLog.info(CoopNetPump.class, "Coop ignoring SESSION_RESUME_ACCEPT for session "
                    + sessionState.sessionId() + ": there is no live connection to resume on;"
                    + " the reconnect window keeps running and the request goes out again");
            return;
        }
        if (dispatchingConnectionGeneration != service.connectionGeneration()) {
            CoopLog.info(CoopNetPump.class, "Coop ignoring SESSION_RESUME_ACCEPT from connection "
                    + dispatchingConnectionGeneration + ": the live connection is "
                    + service.connectionGeneration() + "; the reconnect window keeps running");
            return;
        }
        String accepted = CoopMessages.parseResumeSessionId(message);
        if (!accepted.equals(sessionState.sessionId())) {
            CoopLog.warn(CoopNetPump.class, "Coop SESSION_RESUME_ACCEPT named session " + accepted
                    + " but this guest holds " + sessionState.sessionId() + "; ending the session");
            reconnect.end("resume accept named a different session");
            return;
        }
        reconnect.resume();
        // S4-I: the accept named the session this guest holds, so the connection that carried it is
        // the partner's. Anything it said ahead of the accept — a replay that overtook it, or session
        // traffic the host's write gate released behind it — is dispatched now rather than lost.
        releaseGraceBufferedInbound(dispatchingConnectionGeneration);
        // 0.1.1, guest half: everything this guest wrote into the socket that died and never heard
        // back about goes out again on the connection that just proved itself.
        resendUnackedReliable(message.senderId());
    }

    /** Guest: the host will not take us back, so the session is over now rather than at expiry. */
    private void handleSessionResumeReject(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !reconnect.guestReconnecting()) {
            return;
        }
        String reason = CoopMessages.parseResumeRejectReason(message);
        reconnect.end(CoopReconnectCoordinator.REASON_HOST_REJECTED
                + (reason.isEmpty() ? "" : ": " + reason));
    }

    /**
     * The only vocabulary an unproven peer may speak while a grace window is open: the resume
     * exchange itself, a lobby hello, and the heartbeat that keeps the half-open detector honest.
     * Deliberately a whitelist — a new message type must be argued into this window rather than fall
     * into it.
     *
     * <p>The hello is on this list because it is the <em>only</em> thing a relaunched partner can
     * say, and since the Phase 21 live smoke it is served rather than refused: it runs the host's
     * password gate and, if it clears, ends the wait and opens a fresh lobby round
     * ({@link #endHostWaitForReturningPartner}). {@code LOBBY_CHALLENGE} below is what makes the
     * proof round possible in both directions.
     */
    static boolean allowedDuringReconnectGrace(CoopMessages.Type type) {
        return type == CoopMessages.Type.SESSION_RESUME_REQUEST
                || type == CoopMessages.Type.SESSION_RESUME_ACCEPT
                || type == CoopMessages.Type.SESSION_RESUME_REJECT
                || type == CoopMessages.Type.LOBBY_HELLO
                // The answer to the hello above, when the host runs a password gate. Without it a
                // guest that reconnects on a password-protected host would be told to prove itself
                // and then have its own proof round silently dropped.
                || type == CoopMessages.Type.LOBBY_CHALLENGE
                || type == CoopMessages.Type.PING
                || type == CoopMessages.Type.PONG;
    }

    /**
     * Of the messages that arrived over the <em>proven</em> pre-drop connection and were parked by
     * {@link #drainTerminalRejectsBeforeDrop()}, the ones still worth applying once the drop edge has
     * run (net-fix-2).
     *
     * <p>The rule is not "is it safe from a stranger" - these did not come from a stranger, they came
     * from the partner, before the link died. The rule is "did the drop edge already destroy what
     * this would have been applied to". {@link #detectPeerDisconnect()} clears the session token,
     * rewinds the lobby round (hello/manifest/seed-lock flags, the outstanding password nonce), and
     * runs {@link #resetInteractionState()}. So:
     *
     * <ul>
     *   <li><b>Applied</b> - campaign deltas, events and snapshots. They describe the world, not this
     *   connection: a MARKET_TXN the partner made a frame before its router died is as true after the
     *   drop as before it, and dropping it is a silent divergence that survives the resume (the
     *   forced rebroadcast heals host-to-guest snapshot state only, and nothing at all heals
     *   guest-to-host events).</li>
     *   <li><b>Discarded</b> - INTERACTION_* and DIALOG_BEGIN, because resetInteractionState() has
     *   already released every claim they refer to and applying one re-creates the permanent
     *   "Remote player is interacting" lock that reset exists to clear; the lobby, handshake,
     *   seed-lock and resume vocabularies, because the drop edge rewound the round they belong to and
     *   the new connection runs its own; LINK_STATUS/PING/PONG and READY_STATE, which measure or
     *   describe a connection that no longer exists.</li>
     * </ul>
     *
     * <p>Enumerated in full, with no {@code default -> true}: a message type added later must be
     * argued onto this list rather than inherit a pass.
     */
    static boolean survivesTheDropEdge(CoopMessages.Type type) {
        return switch (type) {
            // Campaign deltas and events: the world moved, and it stays moved.
            case WORLD_DELTA, MARKET_OPEN, MARKET_SNAPSHOT, MARKET_TXN,
                 RAID_RESULT, SHIP_LOST,
                 COLONY_FOUNDED, COLONY_ABANDONED, COLONY_MGMT, COLONY_INCOME, EXPEDITION_WARNING,
                 BOUNTY_SET,
                 MISSION_POOL_SNAPSHOT, MISSION_CLAIM_REQUEST, MISSION_CLAIM_ACCEPT,
                 MISSION_CLAIM_REJECT,
                 // A contact mission's accepted/completed/failed fact outlives the socket, and the
                 // snapshot behind it is a full statement the resume refreshes anyway.
                 CONTACT_SYNC, CONTACT_MISSION,
                 REP_DELTA, GUEST_REP_DELTA, PLAYER_REP_SNAPSHOT, FACTION_REL_DELTA,
                 ABILITY_ACTIVATE,
                 BATTLE_BEGIN, BATTLE_STATUS, BATTLE_END, BATTLE_RESULT, ENGAGE_GUEST,
                 SAVE_CHECKPOINT, SAVE_CHECKPOINT_RESULT, RESPAWN_PLAYER, STALL_NOTICE,
                 // R8.3: the fact "the partner's save finished" does not stop being true when the
                 // socket it arrived on dies - and dropping it would leave the local indicator
                 // waiting for a save that is already on the other player's disk.
                 SAVE_STATUS,
                 // 0.1.1, and the second member of isConnectionScopedControl that survives. The two
                 // questions are opposites: "may a leftover copy be written to the NEXT socket" is
                 // no, and "does a copy the partner wrote to the LAST one still mean something" is
                 // emphatically yes. A leave written a frame before the socket died, read after the
                 // grace window opened, is precisely the case this feature exists for - it turns a
                 // sixty second hold into an immediate, explained ending.
                 SESSION_LEAVE,
                 // A load order written a frame before the socket died still tells the partner the
                 // host is leaving that campaign; dropping it would strand them in a world nobody
                 // else is running.
                 SESSION_LOAD,
                 // The sender already debited itself; dropping this on the drop edge would burn the
                 // money. The receiver's grant ledger absorbs the duplicate if it also arrives again.
                 CREDITS_GRANT,
                 // Snapshots. Superseded by the resume's forced rebroadcast when one comes, and the
                 // best available picture of the world when it does not.
                 ORBIT_SNAPSHOT, NPC_FLEET_SET, NPC_FLEET_MOTION, BASE_SET,
                 STREAM_SET, STREAM_ADD, STREAM_REMOVE, ENC_SET, FLEET_SNAPSHOT,
                 WRECK_SET, WRECK_ADD, WRECK_REMOVE, WRECK_CONSUME, WRECK_MUTATION, WRECK_MUTATION_ACK,
                 LIGHT_SET, LIGHT_REQUEST, LIGHT_RESULT,
                 STORM_SET, STORM_GRID,
                 FLEET_ROSTER, GUEST_SNAPSHOT, SESSION_STATS, STATE_DATAGRAM,
                 TIME_SNAPSHOT, PAUSE_INTENT, FF_INTENT,
                 OPTIONS_SNAPSHOT, OPTIONS_APPLIED,
                 // A marker records a moment that has already happened; the drop edge does not
                 // undo it, and a marker the partner pressed a frame before its router died is
                 // exactly the one a tester will go looking for afterwards.
                 MARK,
                 // R8.1: the spot has not moved, and a mark queued a frame before the socket died
                 // is precisely the one the partner is still waiting to see. Same argument as MARK,
                 // plus it is reliable, and a reliable type may not be dropped at the edge.
                 MAP_MARK,
                 // Phase 33. Both halves describe a battle on the other engine that the drop edge
                 // does not un-fight. The result is reliable, so it has to survive by the
                 // cross-table rule anyway; the join is here for the same reason a battle banner is,
                 // and the owner would rather learn a frame late why its campaign stopped.
                 ALLY_BATTLE_JOIN, ALLY_BATTLE_RESULT,
                 // Extended sync: guest restore, contacts, story flags, chat, Nexerelin events.
                 GUEST_SNAPSHOT_RESTORE, STORY_STATE, CHAT_MSG,
                 // R8.8: a request queued a frame before the socket died still asks for a state the
                 // resume rebroadcasts anyway; honouring it costs one duplicate send, and a reliable
                 // one-shot may not be dropped at the edge.
                 CANONICAL_REQUEST,
                 // 0.1.1, and the one member of isConnectionScopedControl that survives: a pre-drop
                 // ack is the partner saying it applied those seqs, which stays true after the drop.
                 // Honouring it is what stops the resume replaying messages that already landed.
                 RELIABLE_ACK -> true;
            // Scoped to the connection the drop edge just tore down, or to state it just reset.
            case STORM_CONTROL, TRADE_SYNC,
                 // ALLY_JOIN_RESULT is the verdict on one prompt about one battle; like the reply it
                 // answers, replaying it on the next socket describes a fight that has moved on.
                 ALLY_JOIN_OFFER, ALLY_JOIN_REPLY, ALLY_JOIN_RESULT,
                 // R5: the PvP offer names an arena that has not started. The host's ledger is reset
                 // by the drop edge, so a replayed offer would open a prompt for a battle that can
                 // no longer start; the host presses the button again instead.
                 PVP_INVITE,
                 DIALOG_SYNC, DIALOG_VOTE,
                 COMBAT_INIT, COMBAT_SPAWN, COMBAT_STATE, COMBAT_INPUT, COMBAT_ARMOR_DELTA,
                 COMBAT_PROJ_SPAWN, COMBAT_PROJ_HIT, COMBAT_MISSILE_STATE, COMBAT_BEAMS, COMBAT_EVENT,
                 INTERACTION_CLAIM, INTERACTION_ACCEPT, INTERACTION_REJECT, INTERACTION_RELEASE,
                 DIALOG_BEGIN,
                 PLAYER_SAVE_SYNC,
                 LOBBY_HELLO, LOBBY_CHALLENGE, LOBBY_ACCEPT, LOBBY_REJECT, LOBBY_STATUS,
                 HANDSHAKE_MANIFEST, HANDSHAKE_RESULT,
                 SEED_LOCK_REQUEST, SEED_LOCK_ACK, SEED_LOCK_REJECT,
                 SESSION_RESUME_REQUEST, SESSION_RESUME_ACCEPT, SESSION_RESUME_REJECT,
                 READY_STATE, FLEET_ROSTER_REQUEST, LINK_STATUS,
                 // R4-2: a pre-drop sample describes the world at the old socket's last frame.
                 // Applying it after the resume would compare it with a world that has just been
                 // rebroadcast, which is exactly the transient this detector must not call a desync.
                 WORLD_FINGERPRINT,
                 // Ally economy: the resume's first frames produce a fresh sample within two
                 // seconds, and an old one is already declared stale by the panel.
                 ALLY_ECONOMY,
                 PING, PONG, UDP_PROBE, PATH_PROBE -> false;
        };
    }

    /**
     * The dialogs' "wait more" option (Phase 20 live QA, finding F1). Pushes the deadline back by
     * {@link CoopReconnectCoordinator#WAIT_MORE_MILLIS} and leaves everything else exactly as it was:
     * the hold stands, the dialog stays up, and its countdown picks the new number up on its own.
     *
     * <p>Called from the engine's option handler rather than from {@code advance()}, so like every
     * other UI callback it swallows what it might throw — a dialog press must never be able to take
     * the pump down.
     */
    private void extendReconnectWait() {
        try {
            long now = clockMillis.getAsLong();
            if (!reconnect.extend(CoopReconnectCoordinator.WAIT_MORE_MILLIS, now)) {
                return;
            }
            CoopLog.info(CoopNetPump.class, "Coop reconnect wait extended by "
                    + (CoopReconnectCoordinator.WAIT_MORE_MILLIS / 1000L) + " s as " + service.role()
                    + "; " + reconnect.remainingSeconds(now) + " s left on session "
                    + sessionState.sessionId());
            postFeed(FEED_RECONNECT_EXTENDED, now, "Co-op: still waiting - "
                    + (CoopReconnectCoordinator.WAIT_MORE_MILLIS / 60_000L)
                    + " more minutes on the clock.", FEED_WARN_COLOR);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not extend the reconnect wait", ex);
        }
    }

    /** Clears the shared hold and takes the dialog down; safe to call when neither is engaged. */
    private void releaseReconnectHold() {
        pauseCoordinator.setReconnectHold(false);
        reconnectDialogs.close();
    }

    /**
     * Guest-side hold. The guest's clock follows the host's {@code TIME_SNAPSHOT}, and there will be
     * no more of those until the link is back — so the last one is re-stamped as paused and the
     * every-frame re-apply that already exists becomes the hold. Reusing that path rather than adding
     * a second {@code setPaused} caller is what keeps the guest's own interaction-dialog exemption
     * (see {@link #maybeApplyTimeSnapshot()}) intact: with the reconnect dialog open, vanilla owns the
     * clock and pauses it anyway, and this is the backstop for the frames before it manages to open.
     */
    private void holdGuestClockForReconnect() {
        if (latestTimeSnapshot == null) {
            return;
        }
        latestTimeSnapshot = new CoopTimeLock.TimeSnapshot(
                true,
                false,
                latestTimeSnapshot.timestampMillis(),
                latestTimeSnapshot.campaignDay(),
                latestTimeSnapshot.sentAtMillis(),
                CoopHudState.HOLDER_RECONNECT);
    }

    /**
     * The forced full rebroadcast a resume owes the returning peer. It does not build a second
     * broadcast path: the session-start rebroadcast <em>is</em> the streaming edges in
     * {@link #syncNpcReplication()}, {@link #syncBaseReplication()}, {@link #syncBarGeneration()} and
     * {@link #syncCampaignReplicator()}, all gated on {@code service.isConnected()}. They already went
     * inactive on the drop, so the resume frame takes the active edge and everything — NPC set, base
     * set, bar/mission pool, faction relations, player rep snapshot, colony state — is re-sent from
     * scratch, and the two cadenced streams that are not edge-driven are pulled forward by hand.
     *
     * <p>The NPC and base flags are deliberately <em>not</em> cleared here any more: since a held drop
     * stopped being a session edge (see {@link #syncNpcReplication()}), clearing them would replay the
     * whole session start on the resume — a second {@code wiretap.sessionStarted()} with no matching
     * end, a wiped battle-result dedup set that lets a re-sent {@code BATTLE_RESULT} apply twice, and
     * on the guest the very spawner-suppression re-run this change exists to stop. The two resets the
     * host actually owes the returning peer are the two right below, which the start edge would have
     * called anyway.
     *
     * <p>The NPC replicator gets {@link CoopNpcFleetReplicator#rearmFullBroadcast()} rather than the
     * full {@link CoopNpcFleetReplicator#reset()} the start edge itself would call: a full reset also
     * unregisters the guest's presence with the vanilla fleet managers, and an unregistered guest is
     * exactly what lets those managers despawn the fleets around it. Presence must stay registered
     * through a resume.
     */
    private void forceFullRebroadcast() {
        barSuppressionArmed = false;
        npcFleetReplicator.rearmFullBroadcast();
        baseAuthority.reset();
        slipstreamAuthority.rearmFullBroadcast();
        wreckAuthority.rearmFullBroadcast();
        encounterAuthority.rearmFullBroadcast();
        lightAuthority.rearmFullBroadcast();
        stormAuthority.rearmFullBroadcast();
        if (bountyAuthority != null) {
            bountyAuthority.rearmBroadcast();
        }
        if (storyAuthority != null) {
            storyAuthority.rearmBroadcast();
        }
        datagramWatermark.reset();
        datagramRedundancy.reset();
        // Phase 20 M4: the returning peer holds no roster, so this side owes it one before its next
        // tick can be applied to anything.
        lastSentRosterHash = "";
        if (sessionState.guestCount() <= 1) {
            rosterCache.reset();
        }
        // Phase 28 M2: the returning peer may have missed a policy change while it was gone, and
        // the resume broadcast the plan asks for is exactly this one line - the periodic comparison
        // in maybeSendOptionsSnapshot does the rest.
        lastSentOptionsVersion = -1;
        // ...and the returning guest owes the host a fresh acknowledgement of it.
        lastSentOptionsAppliedVersion = -1;
        // The returning guest's clock is frozen until the first snapshot lands, so it does not wait
        // out the 5 Hz cadence; the guest snapshot is cheap and re-establishes the save material.
        nextTimeSnapshotAtMillis = 0L;
        nextGuestSnapshotAtMillis = 0L;
        // R4-2: the returning peer's first comparison should not wait out the 30 s cadence; the
        // resume rebroadcast is the moment both sides are closest to identical.
        nextWorldFingerprintAtMillis = 0L;
        // Phase 32 (red-team P0-1): the storage-unlock baseline and the commission first-poll are
        // once-per-session and the replicator is NOT torn down by a reconnect grace
        // (campaignReplicatorShouldBeActive keeps it alive), so nothing re-armed them. Both kept
        // polling into a dead link while the peer was away, burning their world-ledger entries on
        // sends that reached nobody. Re-arming them here is the same guarantee the base set and the
        // roster get one line up; the ledger refusal that would otherwise swallow the resend is
        // handled by the replicator's baseline emit path.
        campaignReplicator.rearmSessionBaselines();
    }

    /** The grace window's side effects; see {@link CoopReconnectCoordinator}. */
    private final class ReconnectListener implements CoopReconnectCoordinator.Listener {

        @Override
        public void onGraceStarted(CoopReconnectCoordinator.State state, long graceMillis) {
            long now = clockMillis.getAsLong();
            long seconds = graceMillis / 1000L;
            // RECONNECT is the top of the precedence order and the arbiter is only consulted by the
            // lower-ranked requesters, so the lower-ranked dialogs are closed here rather than left
            // to lose a race for the exclusive slot on some later frame.
            closeLobbyUi();
            desyncDialogs.close();
            pauseCoordinator.setReconnectHold(true);
            // Before the hold reaches the clock: from here the pause on screen is coop's, and it has
            // to still be coop's after an expiry hands the clock to the no-session hold (F2).
            claimCoopPauseHoldForReconnect();
            // One warning per window, not one per session: a second blip deserves its own line.
            graceTrafficDropWarned = false;
            if (state == CoopReconnectCoordinator.State.HOST_WAIT) {
                CoopLog.warn(CoopNetPump.class, "Coop guest link died mid-session; holding the world"
                        + " for " + seconds + " s awaiting a resume of session " + sessionState.sessionId());
                postFeed(FEED_RECONNECT_WAIT, now, "Co-op: " + remoteDisplayName()
                        + " disconnected - holding the game for " + seconds + "s.", FEED_WARN_COLOR);
                reconnectDialogs.request(new coop.ui.CoopReconnectHostDialog(
                        sessionState.remoteName(),
                        () -> reconnect.remainingSeconds(clockMillis.getAsLong()),
                        CoopNetPump.this::extendReconnectWait,
                        () -> reconnect.end(CoopReconnectCoordinator.REASON_ENDED_BY_PLAYER)));
            } else {
                holdGuestClockForReconnect();
                CoopLog.warn(CoopNetPump.class, "Coop host link died mid-session; reconnecting for "
                        + seconds + " s to resume session " + sessionState.sessionId());
                postFeed(FEED_RECONNECT_WAIT, now, "Co-op: connection to the host lost -"
                        + " reconnecting for " + seconds + "s.", FEED_WARN_COLOR);
                reconnectDialogs.request(new coop.ui.CoopReconnectGuestDialog(
                        sessionState.remoteName(),
                        () -> reconnect.remainingSeconds(clockMillis.getAsLong()),
                        CoopNetPump.this::extendReconnectWait,
                        () -> reconnect.end(CoopReconnectCoordinator.REASON_ENDED_BY_PLAYER)));
            }
        }

        @Override
        public void onResumed(CoopReconnectCoordinator.State previous) {
            long now = clockMillis.getAsLong();
            releaseReconnectHold();
            // Same session, same token: the datagram watermark is session-scoped by that token, so
            // epochs continue where they left off and M1's re-attach has already invalidated the
            // validated UDP address for the challenge to re-earn.
            String sessionId = sessionState.sessionId();
            if (sessionId != null) {
                service.setExpectedSessionToken(CoopMessages.wireToken(sessionId));
            }
            // Silence timers only: the RTT history is the same two machines on the same path.
            linkQuality.resetSilence(now);
            // Phase 20 M6: the guest may be a fresh process counting PAUSE_INTENT seqs from zero
            // again, and a stale high-water mark would eat its first several pause presses. Nothing
            // older can still be in flight -- the connection that carried them is gone.
            pauseCoordinator.resetGuestIntentWatermark();
            // Phase 31: same argument for the screen level, which is also edge-triggered from this
            // side. The host forgot every intent it held, so a level that has not changed here has
            // still never reached that host - the next frame re-sends it.
            pauseCoordinator.resetGuestScreenIntentBookkeeping();
            // Every clock sample spans a stalled link, so none of them says anything about drift.
            clockReconciler.clearSamples();
            // Phase 20 M4: both roles owe the peer a roster on a resume, and neither may trust the
            // one it cached across the outage. The host's forceFullRebroadcast below repeats this;
            // it is here so the guest branch gets it too.
            lastSentRosterHash = "";
            rosterCache.reset();
            if (previous == CoopReconnectCoordinator.State.HOST_WAIT) {
                forceFullRebroadcast();
            } else {
                // Drop the synthesized hold snapshot; the host's next real one is the truth.
                stormAuthority.rearmFullBroadcast();
        if (bountyAuthority != null) {
            bountyAuthority.rearmBroadcast();
        }
        if (storyAuthority != null) {
            storyAuthority.rearmBroadcast();
        }
                latestTimeSnapshot = null;
        outboundSaveSyncZip = null;
        outboundSaveSyncName = "";
        outboundSaveSyncNextChunk = 0;
        outboundSaveSyncTotalChunks = 0;
        inboundSaveSyncs.clear();
                lastReconciledTimeSnapshot = null;
            }
            CoopLog.info(CoopNetPump.class, "Coop session " + sessionId + " resumed after a link drop as "
                    + service.role() + "; forcing a full rebroadcast");
            postFeed(FEED_RECONNECT_RESUMED, now, "Co-op: connection restored - session resumed.",
                    FEED_GOOD_COLOR);
            // R8.9: this guest may have dropped out of a live battle rather than out of the campaign
            // map. The authority above the link decides whether the fight still exists; arming the
            // reentry here (and not in the resume accept) covers both orders of the accept and the
            // battle traffic that followed it.
            if (previous == CoopReconnectCoordinator.State.GUEST_RECONNECTING) {
                armBattleReentry(now);
                // ...and if THIS side is the one running the battle, the peer's arena is what died
                // with the link; hand it back. In that direction there is no resume request to
                // answer (the host accepts those), so this edge is the only place that can.
                resendLiveCombatInitAfterResume(liveCombatSession.partnerPlayerId());
            }
        }

        @Override
        public void onEnded(CoopReconnectCoordinator.State previous, String reason) {
            long now = clockMillis.getAsLong();
            // Before endSessionAfterDrop, which runs onChannelDisconnected and with it the clear that
            // takes the session id away.
            String correlationId = desyncCorrelationId();
            releaseReconnectHold();
            service.setExpectedSessionToken(null);
            // Red-team B7: the flag that told the HUD "we lost a partner, we are holding" is only
            // ever set. Once the window has closed there is nothing left to hold, and leaving it set
            // makes every later pre-session state render as a reconnect hold for the rest of the
            // process - including the fresh lobby the player opens next.
            peerDroppedAfterLiveSession = false;
            // R8.9: nothing is coming back into this session, so a pending battle reentry would only
            // announce a battle nobody can rebuild.
            clearBattleReentry("the reconnect window closed");
            clientArenaLostToDrop = false;
            endSessionAfterDrop();
            if (previous == CoopReconnectCoordinator.State.HOST_WAIT) {
                // In onEnded rather than at any one of the three exits (relaunch, expiry, the
                // player's give-up), so they cannot diverge: whichever way the wait ended, the held
                // session is gone and the row standing in for its guest goes with it.
                forgetDepartedGuestLobbyRows(null, "the reconnect wait ended (" + reason + ")");
            }
            // Phase 21 live smoke: the partner knocking on the lobby takes the whole teardown above
            // and none of the failure furniture below. endHostWaitForReturningPartner already wrote
            // the one line this deserves, on the frame it still knew the numbers, and the lobby it
            // is opening is the explanation - not a WARN, not a "session ended" banner, and not a
            // [COOP-DOCTOR] marker, because nothing here is a desync.
            if (CoopReconnectCoordinator.REASON_PARTNER_RELAUNCHED.equals(reason)) {
                CoopLog.info(CoopNetPump.class, "Coop held session cleared as " + service.role()
                        + "; the returning partner runs an ordinary lobby round on this connection");
                return;
            }
            CoopLog.warn(CoopNetPump.class, "Coop reconnect grace closed without a resume as "
                    + service.role() + " (" + reason + "); the session is over");
            // 0.1.1: handleSessionLeave has already posted "<name> left the game", which is the same
            // event said better. A second banner reading "session ended - the partner left the game"
            // is the shape of a mod that tells you everything twice.
            if (!CoopReconnectCoordinator.REASON_PARTNER_LEFT.equals(reason)) {
                postFeed(FEED_RECONNECT_ENDED, now, "Co-op: session ended - " + reason + ".",
                        FEED_BAD_COLOR);
            }
            // Phase 21: the two terminal ends a player did not choose get a dialog. "Ended by player"
            // does not — that one is somebody pressing the reconnect dialog's own give-up option, and
            // answering a button press with a second modal explaining what the button did is the
            // shape of an inescapable dialog loop, not an explanation.
            if (!CoopReconnectCoordinator.REASON_ENDED_BY_PLAYER.equals(reason)) {
                noteDesync(reason, coop.ui.CoopDesyncReason.Source.SESSION_RESUME, correlationId);
            }
        }
    }

    /**
     * The peer's last word, dispatched before this frame acts on the drop that came with it (Phase 21
     * live smoke, wrong-seed guest).
     *
     * <p>A guest that rejects deterministically sends the reject and closes, so the bytes and the FIN
     * land in the same poll on this side. {@link #detectPeerDisconnect()} runs before
     * {@link #drainInbound()} for a reason that must not be undone - the drop edge has to open the
     * reconnect window before the resume request already sitting in the queue is dispatched, or a
     * returning guest is answered "no window is open" - so this cannot be a blanket pre-drain. It is
     * a whitelist of the three "here is why this is over" messages instead: everything else is put
     * aside in {@link #deferredInbound} and reaches {@code drainInbound} in its original order, a few
     * lines later, exactly as before.
     *
     * <p>Dispatching them here rather than after the teardown is what makes the two logs match: the
     * session record is still whole, so {@code handleSeedLockReject} reads the same session id the
     * guest stamped on its own {@code [COOP-DOCTOR]} line, and the drop that follows is then judged
     * against a session the reject has already ended.
     */
    private void drainTerminalRejectsBeforeDrop() {
        CoopNetService.Inbound entry;
        while ((entry = service.pollInboundEntry()) != null) {
            if (isTerminalRejectType(entry.message().type())) {
                dispatchOneInbound(entry.message(), entry.connectionGeneration());
            } else {
                // net-fix-2/net-fix-5: parked with the generation of the socket that produced it, not
                // with a blanket "proven". Bytes off the connection that WAS the partner have to
                // survive the grace whitelist a few lines later - it exists to filter whoever holds
                // the slot AFTER the edge - but this same loop also drains frames from a replacement
                // socket that attached inside the very poll that killed the old one, and those are
                // exactly what the whitelist is for. Only the stamp tells them apart.
                deferredInbound.add(new DeferredInbound(entry.message(), entry.connectionGeneration()));
            }
        }
    }

    /**
     * An inbound message plus the connection generation it was framed off; see
     * {@link #drainTerminalRejectsBeforeDrop()}, {@link #isPreDropProven(long)} and
     * {@link #survivesTheDropEdge}.
     */
    private record DeferredInbound(CoopMessages.Message message, long connectionGeneration) {
    }

    /**
     * The peer's verdicts on a join; see {@link #drainTerminalRejectsBeforeDrop()}.
     *
     * <p>{@code HANDSHAKE_RESULT} carries both the accept and the reject - the distinction is in the
     * payload - so it is whitelisted whole rather than parsed here. Dispatching an accept a few lines
     * early costs nothing: it validates a handshake the drop is about to tear down anyway, exactly as
     * it would have from the ordinary drain.
     *
     * <p><b>{@code LOBBY_REJECT} is deliberately not on this list</b>, symmetrical as it would look.
     * The guest's answer to it is F5's: enter {@code REJECTED} <em>after</em> the drop edge has
     * rewound the lobby, so the reason survives on the HUD and {@code noteChannelConnected} rearms on
     * the next connection. Pulling it forward puts the rewind last, which wipes the reason the player
     * is owed. The seed and handshake rejects have no such ordering to protect - what they owe is a
     * doctor marker carrying the session id, and that only exists before the teardown.
     */
    static boolean isTerminalRejectType(CoopMessages.Type type) {
        return type == CoopMessages.Type.SEED_LOCK_REJECT
                || type == CoopMessages.Type.HANDSHAKE_RESULT;
    }

    private static final int MAX_COMBAT_DEFERRED_INBOUND = 2048;

    /**
     * Phase 22: combat-frame inbound whitelist drain. Dispatches the live-combat stream, a mid-battle
     * {@code ALLY_JOIN_REPLY}, {@code PING} and {@code PONG} while inside a battle, and parks all
     * other inbound campaign messages onto {@link #deferredInbound} with their original
     * connection-generation stamp intact (bounded so a long battle cannot accumulate an unbounded
     * backlog).
     */
    /** How often the live-combat receive counters are written to the log while an arena is armed. */
    private static final long LIVE_COMBAT_STATS_INTERVAL_MILLIS = 10_000L;
    /** How long a client arena launch may go without a combat frame before the session is released. */
    private static final long LIVE_COMBAT_ARENA_LAUNCH_TIMEOUT_MILLIS = 20_000L;
    /** How long a seat-less COMBAT_INIT may hold the guest in the campaign before giving up. */
    private static final long LIVE_COMBAT_SEAT_WAIT_MILLIS = 10_000L;
    /**
     * R8.9: how long a resumed guest waits for the authority's rebuild INIT before settling in the
     * campaign. Long enough for the round trip plus the authority's own combat frame (the host may be
     * in the middle of a battle and its combat drain is what serves the resume), short enough that a
     * battle that ended during the outage is reported rather than waited on.
     */
    private static final long BATTLE_REENTRY_WAIT_MILLIS = 8_000L;
    private long lastLiveCombatStatsAtMillis;
    private long liveCombatArenaLaunchedAtMillis;
    /** R8.9: when the guest's post-resume battle reentry was armed; 0 = not armed. */
    private long battleReentryArmedAtMillis;
    /**
     * R8.9: a link drop tore this guest's live-combat client arena down. That is what makes "stay in
     * the campaign" a loss the player is told about, instead of the silent no-op a plain campaign
     * reconnect is.
     */
    private boolean clientArenaLostToDrop;

    private void drainCombatInbound(com.fs.starfarer.api.combat.CombatEngineAPI engine) {
        // What actually arrived, once every ten seconds. The 28.11 live-battle log could not answer
        // "did COMBAT_STATE ever land?" because nothing logged it, and the whole investigation stalled
        // on that. Zeroes here are the answer as much as counts are.
        long nowMillis = clockMillis.getAsLong();
        if (nowMillis - lastLiveCombatStatsAtMillis >= LIVE_COMBAT_STATS_INTERVAL_MILLIS) {
            lastLiveCombatStatsAtMillis = nowMillis;
            if (liveCombatSession.role() != coop.combat.live.CoopLiveCombatSession.Role.NONE) {
                CoopLog.info(CoopNetPump.class, "Coop live combat rx ["
                        + liveCombatSession.role() + "]: " + liveCombatSession.rxCountsSummary()
                        + " piloted=" + liveCombatSession.pilotedShipNetId()
                        + " clients=" + liveCombatSession.clients().size()
                        + " pilots=" + liveCombatSession.pilots());
            }
        }
        // Drain UDP datagrams first so high-frequency live combat input/state/missiles/beams land immediately
        String rawDatagram;
        while ((rawDatagram = service.pollDatagram()) != null) {
            ingestStateDatagram(rawDatagram);
        }
        CoopNetService.Inbound entry;
        while ((entry = service.pollInboundEntry()) != null) {
            CoopMessages.Message msg = entry.message();
            CoopMessages.Type type = msg.type();
            if (type == CoopMessages.Type.ALLY_JOIN_REPLY) {
                handleMidBattleAllyJoinReply(engine, msg);
            } else if (type == CoopMessages.Type.STATE_DATAGRAM) {
                String wrapped = CoopMessages.parseStateDatagram(msg);
                if (wrapped != null && !wrapped.isEmpty()) {
                    ingestStateDatagram(wrapped);
                }
            } else if (isLiveCombatMessageType(type)) {
                handleLiveCombatMessage(msg);
            } else if (type == CoopMessages.Type.SESSION_RESUME_REQUEST) {
                // R8.9: a guest that reconnects while this side is fighting can only be let back in
                // from here. The campaign pump - the usual dispatch path - does not advance during a
                // battle, so deferring this request would hold the guest in the reconnect window
                // until the fight it wants to rejoin is over. The handler is the same one the
                // campaign drain uses: same thread, same coordinator, and the only thing it moves
                // back into the campaign queue is the held-message list, which this side must not
                // apply mid-battle either.
                if (mayAnswerUnprovenPeer(type)) {
                    long previousGeneration = dispatchingConnectionGeneration;
                    dispatchingConnectionGeneration = entry.connectionGeneration();
                    try {
                        handleSessionResumeRequest(msg);
                    } finally {
                        dispatchingConnectionGeneration = previousGeneration;
                    }
                }
            } else if (type == CoopMessages.Type.BATTLE_END) {
                // If partner is in our live combat puppet arena, exit cleanly on BATTLE_END too
                if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.CLIENT) {
                    if (liveCombatClient != null) {
                        liveCombatClient.forceExit(engine);
                    }
                    liveCombatSession.endBattle();
                }
                if (deferredInbound.size() >= MAX_COMBAT_DEFERRED_INBOUND) {
                    deferredInbound.pollFirst();
                }
                deferredInbound.addLast(new DeferredInbound(msg, entry.connectionGeneration()));
            } else if (type == CoopMessages.Type.PING) {
                if (mayAnswerUnprovenPeer(type)) {
                    sendPong(msg);
                }
            } else if (type == CoopMessages.Type.PONG) {
                handlePong(msg);
            } else {
                if (deferredInbound.size() >= MAX_COMBAT_DEFERRED_INBOUND) {
                    deferredInbound.pollFirst();
                }
                deferredInbound.addLast(new DeferredInbound(msg, entry.connectionGeneration()));
            }
        }
    }

    private void drainInbound() {
        DeferredInbound next;
        while ((next = nextInbound()) != null) {
            dispatchOneInbound(next.message(), next.connectionGeneration());
        }
        // S4-I: the window can close inside the loop above by any route that is not a resume — the
        // host serving a relaunched partner's LOBBY_HELLO, a reject, an expiry. Whatever is still
        // held then was never proven and never will be on this connection, so it goes, loudly: this
        // is the one place a buffered campaign event can be lost, and it must be visible in the log.
        if (!graceBufferedInbound.isEmpty() && !reconnect.active()) {
            discardGraceBufferedInbound("the reconnect window closed without a resume");
        }
    }

    // ---- 0.1.1 reliable delivery, receiver half ---------------------------------------------------

    /**
     * Remembers that this reliable message has been handled and queues its seq for this frame's ack.
     *
     * <p>Marked <em>before</em> the handler runs, deliberately. A handler that throws is caught and
     * logged by {@link #dispatchOneInbound} and the message is gone either way; treating it as
     * applied means a replay of the same broken message is dropped rather than thrown again on every
     * resume. Credit grants are the exception: their caller records them only after the wallet
     * accepts the payment. The ack is queued in both branches, including the duplicate one — a
     * sender whose ack went missing must be told again or it replays forever.
     *
     * @return false when this seq has already been applied, i.e. the caller must not dispatch it
     */
    private boolean noteReliableApplied(CoopMessages.Message message) {
        String sender = reliableSenderKey(message.senderId());
        java.util.LinkedHashSet<Long> applied =
                appliedReliableSeqs.computeIfAbsent(sender, key -> new java.util.LinkedHashSet<>());
        boolean fresh = applied.add(message.seq());
        while (applied.size() > MAX_APPLIED_RELIABLE_SEQS) {
            java.util.Iterator<Long> oldest = applied.iterator();
            oldest.next();
            oldest.remove();
        }
        pendingReliableAcks.computeIfAbsent(sender, key -> new java.util.ArrayList<>())
                .add(message.seq());
        return fresh;
    }

    private boolean wasReliableApplied(CoopMessages.Message message) {
        java.util.Set<Long> applied = appliedReliableSeqs.get(reliableSenderKey(message.senderId()));
        return applied != null && applied.contains(message.seq());
    }

    /** A grant may be received while respawn temporarily leaves the player without a wallet. */
    private void handleReliableCreditGrant(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            if (!preSessionCampaignDropWarned) {
                preSessionCampaignDropWarned = true;
                CoopLog.warn(CoopNetPump.class,
                        "Coop ignoring pre-session campaign message type=" + message.type());
            }
            return;
        }
        if (wasReliableApplied(message)) {
            noteReliableApplied(message);
            reliableDuplicatesDropped++;
            return;
        }
        CoopMessages.CreditsGrant grant;
        try {
            grant = CoopMessages.parseCreditsGrant(message);
        } catch (RuntimeException | LinkageError ex) {
            // A malformed grant can never become payable; acknowledge its terminal rejection.
            noteReliableApplied(message);
            throw ex;
        }
        campaignReplicator.handle(message);
        if (campaignReplicator.creditTransfer().hasApplied(grant.ledgerId())) {
            noteReliableApplied(message);
        }
        // Refusal leaves the sender owing this grant. Its reliable replay can retry the payment;
        // retaining a recipient-side copy could pay it after the sender discards and refunds it.
    }

    /**
     * Sends this frame's acknowledgements, one message per peer per {@link
     * CoopMessages#MAX_RELIABLE_ACK_SEQS} seqs. Batched per frame rather than per message because a
     * single market screen produces a burst of {@code MARKET_TXN}s and one ack frame for the burst is
     * the same information.
     *
     * <p>Runs after the drain rather than inside it so an ack cannot be written for a message the
     * rest of the drain has not been given a chance to see.
     */
    private void flushReliableAcks() {
        if (pendingReliableAcks.isEmpty()) {
            return;
        }
        String sessionId = sessionState.sessionId();
        long now = clockMillis.getAsLong();
        for (java.util.Map.Entry<String, java.util.List<Long>> entry
                : pendingReliableAcks.entrySet()) {
            String sender = entry.getKey();
            java.util.List<Long> seqs = entry.getValue();
            for (int from = 0; from < seqs.size(); from += CoopMessages.MAX_RELIABLE_ACK_SEQS) {
                int to = Math.min(seqs.size(), from + CoopMessages.MAX_RELIABLE_ACK_SEQS);
                try {
                    CoopMessages.Message ack = CoopMessages.reliableAck(sessionId,
                            service.nextSeq(), now, seqs.subList(from, to));
                    service.sendTo(sender.isEmpty() ? null : sender, ack);
                } catch (RuntimeException ex) {
                    // A session that has no id cannot stamp an ack. The sender keeps owing the
                    // message and replays it on the resume, where the dedup above absorbs it: the
                    // failure mode is a redundant resend, which is the one this whole layer is
                    // built to prefer.
                    CoopLog.warn(CoopNetPump.class, "Coop could not acknowledge "
                            + (to - from) + " reliable message(s) from " + describeSender(sender), ex);
                }
            }
        }
        pendingReliableAcks.clear();
    }

    /**
     * Replays whatever this side still owes {@code senderId} after an accepted resume, and says so.
     * Called from both halves of the resume exchange; see {@link CoopPeerLink#requeueUnackedForResend}
     * for why the replay lands behind the accept rather than in front of it.
     *
     * <p><b>Why there is no periodic re-send while the link is up</b> (S4-I audit, 2026-09-14). It
     * was considered: a timer that re-wrote anything unacknowledged every few seconds would cover any
     * gate that ever drops a reliable message, not just the grace gate. It is not safe, because two
     * of the eleven {@link CoopMessages#isReliableOneShot} types have no dedup of their own and are
     * additive on receipt — {@code GUEST_REP_DELTA} (the host adds {@code delta} to the standing
     * relationship) and {@code SHIP_LOST} (the host tallies it into the session stats). The nine
     * others do: {@code MARKET_TXN} keys on (sender, seq), {@code CREDITS_GRANT} on its ledger id,
     * {@code WORLD_DELTA}/{@code RAID_RESULT}/{@code COLONY_*} on their ledgers, and
     * {@code REP_DELTA}/{@code FACTION_REL_DELTA} carry an absolute {@code resultingValue} rather
     * than an increment. The receiver's per-session seq dedup would cover even the additive two —
     * but it is capped at {@link #MAX_APPLIED_RELIABLE_SEQS} entries and evicts oldest-first, so a
     * timer that can re-send an hour later is betting a doubled reputation swing on a busy session
     * not having pushed the entry out. The grace-gate buffer is the bounded, non-guessing half of
     * the same job; anything past that waits for the next resume.
     *
     * <p>The same audit is why a replay keeps its ORIGINAL seq and is never re-stamped: the seq is
     * the dedup key both at this transport ({@link #appliedReliableSeqs}) and inside
     * {@code CoopCampaignReplicator}'s MARKET_TXN table. A fresh seq would make every replay look
     * like a new event to both.
     */
    private void resendUnackedReliable(String senderId) {
        java.util.Map<CoopMessages.Type, Integer> replayed;
        try {
            replayed = service.requeueUnackedReliable(senderId);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not replay unacknowledged reliable messages"
                    + " after the resume", ex);
            return;
        }
        int total = CoopNetService.totalOf(replayed);
        if (total <= 0) {
            return;
        }
        CoopLog.info(CoopNetPump.class, "Coop resending " + total
                + " unacknowledged reliable message(s) after the resume: "
                + CoopNetService.describeTypeCounts(replayed));
    }

    // ---- S4-I grace buffer ------------------------------------------------------------------------

    /**
     * Holds one reliable one-shot that the grace gate would otherwise have destroyed, tagged with the
     * connection it arrived on.
     *
     * <p>Refuses the <em>newest</em> at the cap rather than evicting the oldest: everything already
     * held arrived earlier and is the likelier partner traffic, and a stranger hammering the socket
     * must not be able to push it out.
     */
    private void bufferDuringGrace(CoopMessages.Message message, long connectionGeneration) {
        if (graceBufferedInbound.size() >= MAX_GRACE_BUFFERED_INBOUND) {
            graceBufferedDiscarded++;
            CoopLog.warn(CoopNetPump.class, "Coop refusing to hold type=" + message.type() + " seq="
                    + message.seq() + " during the reconnect grace window: " + MAX_GRACE_BUFFERED_INBOUND
                    + " messages are already held from a connection that has not proved itself."
                    + " If this peer is the partner, the sender replays what it is owed on the next"
                    + " resume; if it is not, this is a flood.");
            return;
        }
        graceBufferedInbound.add(new DeferredInbound(message, connectionGeneration));
        CoopLog.info(CoopNetPump.class, "Coop holding type=" + message.type() + " seq="
                + message.seq() + " until the connection that sent it completes the resume ("
                + graceBufferedInbound.size() + " held)");
    }

    /**
     * The connection named by {@code provenGeneration} has just completed the resume exchange, so
     * what it said during the grace window may finally be applied. Entries go to the <em>front</em>
     * of {@link #deferredInbound} in arrival order: the drain loop takes that queue first, so they
     * are dispatched immediately after the accept/request that released them and ahead of anything
     * the same batch carried behind it.
     *
     * <p>Anything from a different generation is discarded — that connection proved nothing and the
     * session it was talking to is not the one that came back.
     */
    private void releaseGraceBufferedInbound(long provenGeneration) {
        if (graceBufferedInbound.isEmpty()) {
            return;
        }
        java.util.List<DeferredInbound> released = new java.util.ArrayList<>();
        java.util.List<DeferredInbound> foreign = new java.util.ArrayList<>();
        for (DeferredInbound entry : graceBufferedInbound) {
            if (entry.connectionGeneration() == provenGeneration) {
                released.add(entry);
            } else {
                foreign.add(entry);
            }
        }
        graceBufferedInbound.clear();
        for (int at = released.size() - 1; at >= 0; at--) {
            deferredInbound.addFirst(released.get(at));
        }
        if (!released.isEmpty()) {
            graceBufferedReleased += released.size();
            CoopLog.info(CoopNetPump.class, "Coop releasing " + released.size()
                    + " message(s) held at the reconnect gate now that the connection resumed: "
                    + describeHeld(released));
        }
        if (!foreign.isEmpty()) {
            graceBufferedDiscarded += foreign.size();
            CoopLog.warn(CoopNetPump.class, "Coop discarding " + foreign.size()
                    + " message(s) held at the reconnect gate from a connection that never proved"
                    + " itself: " + describeHeld(foreign));
        }
    }

    /** Drops everything held, with the reason, because no resume is going to release it. */
    private void discardGraceBufferedInbound(String reason) {
        java.util.List<DeferredInbound> dropped = new java.util.ArrayList<>(graceBufferedInbound);
        graceBufferedInbound.clear();
        if (dropped.isEmpty()) {
            return;
        }
        graceBufferedDiscarded += dropped.size();
        CoopLog.warn(CoopNetPump.class, "Coop discarding " + dropped.size()
                + " message(s) held at the reconnect gate: " + reason + " (" + describeHeld(dropped)
                + "). If the peer that sent them is the partner, it still owes them and replays them"
                + " on the next resume.");
    }

    private static String describeHeld(java.util.List<DeferredInbound> entries) {
        java.util.Map<CoopMessages.Type, Integer> counts = new java.util.LinkedHashMap<>();
        for (DeferredInbound entry : entries) {
            counts.merge(entry.message().type(), 1, Integer::sum);
        }
        return CoopNetService.describeTypeCounts(counts);
    }

    /** Test read: messages the grace gate held and a resume then released (S4-I). */
    long graceBufferedReleasedForTest() {
        return graceBufferedReleased;
    }

    /** Test read: messages the grace gate held and then threw away (S4-I). */
    long graceBufferedDiscardedForTest() {
        return graceBufferedDiscarded;
    }

    /** Test read: how many messages are held at the gate right now (S4-I). */
    int graceBufferedPendingForTest() {
        return graceBufferedInbound.size();
    }

    /** The key {@link #appliedReliableSeqs} is bucketed by; "" stands in for an unstamped sender. */
    private static String reliableSenderKey(String senderId) {
        return senderId == null ? "" : senderId;
    }

    private static String describeSender(String senderId) {
        return senderId == null || senderId.isEmpty() ? "an unnamed peer" : senderId;
    }

    /** Anything the pre-drain set aside comes first, so the peer's order is the order we apply. */
    private DeferredInbound nextInbound() {
        DeferredInbound deferred = deferredInbound.poll();
        if (deferred != null) {
            return deferred;
        }
        CoopNetService.Inbound entry = service.pollInboundEntry();
        // net-fix-5: judged by which socket produced it, not by when this loop happened to read it.
        // "Anything read now arrived after the drop edge" was the old assumption, and it is false in
        // both directions: the dead connection's tail can still be sitting in the queue here, and a
        // replacement socket's frames can already have been read before the edge was even noticed.
        return entry == null ? null : new DeferredInbound(entry.message(), entry.connectionGeneration());
    }

    private void dispatchOneInbound(CoopMessages.Message message, long connectionGeneration) {
        boolean preDropProven = isPreDropProven(connectionGeneration);
        logInbound(message);
        // Any inbound TCP message proves the peer's process is alive and its pump is running.
        // That is what lets the UDP-blocked rule tell "the network eats UDP" apart from "the peer
        // is in combat", where both transports go quiet together.
        linkQuality.noteInboundTcp(clockMillis.getAsLong());
        // Log-and-drop guard: handlers throw freely (missing payload fields, unknown enum values,
        // out-of-order lobby messages). Letting one escape kills EveryFrameScript.advance() and
        // with it the whole pump, so a version-skewed peer or a stray connection could take the
        // session down. One bad message is a bug to log, never a peer to disconnect (Phase 12b).
        long dispatchStart = profiler.start();
        // S4-I: published for the length of this dispatch so handleSessionResumeRequest/Accept can
        // name the connection that just proved itself when it releases the grace buffer.
        this.dispatchingConnectionGeneration = connectionGeneration;
        try {
            dispatchInbound(message, preDropProven, connectionGeneration);
        } catch (RuntimeException | LinkageError ex) {
            // LinkageError too (red-team C9): a handler that reaches an engine class this build
            // does not have throws Error, not Exception, and the whole point of this guard is
            // that no single inbound message may take the pump down.
            CoopLog.warn(CoopNetPump.class, "Coop dropped malformed/unexpected message type="
                    + message.type() + " seq=" + message.seq(), ex);
        } finally {
            this.dispatchingConnectionGeneration = NO_CONNECTION_GENERATION;
        }
        // Per-type so one expensive handler stands out in the summary rather than hiding inside
        // the aggregate drain cost. Runs on the throwing path too: the catch above swallows.
        profiler.record(SECTION_BY_MESSAGE_TYPE[message.type().ordinal()], dispatchStart);
    }

    private void dispatchInbound(CoopMessages.Message message, boolean preDropProven,
            long connectionGeneration) {
        // Phase 20.2. During a grace window the session record is deliberately still live, so
        // isGameplaySessionActive() is true and every campaign handler below would happily run — for
        // whoever happens to be on the far end of this socket, which has not yet proved it is the
        // partner we are holding the session for. Until it does, only the messages that CAN prove it
        // are dispatched. Pre-20.2 the teardown made this impossible by making the session inactive;
        // keeping the session is what re-opens the question.
        if (reconnect.active() && !allowedDuringReconnectGrace(message.type())) {
            if (preDropProven && survivesTheDropEdge(message.type())) {
                // net-fix-2: not an unproven peer at all - this one arrived over the connection that
                // died, and is the partner's last word on the campaign. Applied, and logged so the
                // two machines' logs can be lined up over exactly what crossed the edge.
                preDropMessagesApplied++;
                CoopLog.info(CoopNetPump.class, "Coop applying pre-drop type=" + message.type()
                        + " seq=" + message.seq() + " after the reconnect window opened");
            } else {
                if (preDropProven) {
                    preDropMessagesDiscarded++;
                    CoopLog.info(CoopNetPump.class, "Coop discarding pre-drop type=" + message.type()
                            + " seq=" + message.seq()
                            + ": the drop edge already reset what it would have applied to");
                    return;
                }
                // S4-I (2026-09-14): a reliable one-shot is the one class of message whose loss here
                // is a lost fact — it is exactly the set the sender replays after a resume, and the
                // replay is what arrived ahead of the accept in the live capture. Held instead of
                // dropped, and only released if THIS connection then proves itself. Everything else
                // (snapshots, streams, the moment-scoped types) keeps the old drop: the resume forces
                // a full rebroadcast and a stale copy behind the fresh one is worse than nothing.
                if (CoopMessages.isReliableOneShot(message.type())) {
                    bufferDuringGrace(message, connectionGeneration);
                    return;
                }
                if (!graceTrafficDropWarned) {
                    graceTrafficDropWarned = true;
                    // Kept for genuinely foreign traffic: an unproven peer speaking campaign
                    // vocabulary at us is still worth one line.
                    CoopLog.warn(CoopNetPump.class, "Coop ignoring type=" + message.type()
                            + " from an unproven peer during the reconnect grace window");
                }
                return;
            }
        }
        // 0.1.1 reliable delivery, after the grace gate on purpose: a message the gate refuses is
        // neither remembered nor acknowledged, so the sender keeps owing it and replays it once the
        // peer has proved itself. Note the pre-drop path a few lines up leads here too — that ack
        // dies with the socket, the sender replays, and this dedup absorbs the copy. That sequence
        // is the design, not a wasted round trip.
        if (CoopMessages.isReliableOneShot(message.type())
                && message.type() != CoopMessages.Type.CREDITS_GRANT) {
            if (!noteReliableApplied(message)) {
                reliableDuplicatesDropped++;
                CoopLog.info(CoopNetPump.class, "Coop dropping duplicate reliable type="
                        + message.type() + " seq=" + message.seq() + " from "
                        + describeSender(message.senderId()));
                return;
            }
        }
        switch (message.type()) {
            case LOBBY_HELLO -> handleLobbyHello(message);
            case LOBBY_CHALLENGE -> handleLobbyChallenge(message);
            case LOBBY_ACCEPT -> handleLobbyAccept(message);
            case LOBBY_REJECT -> handleLobbyReject(message);
            case HANDSHAKE_MANIFEST -> handleHandshakeManifest(message);
            case HANDSHAKE_RESULT -> handleHandshakeResult(message);
            case SEED_LOCK_REQUEST -> handleSeedLockRequest(message);
            case SEED_LOCK_ACK -> handleSeedLockAck(message);
            case SEED_LOCK_REJECT -> handleSeedLockReject(message);
            case TIME_SNAPSHOT -> handleTimeSnapshot(message);
            case PAUSE_INTENT -> handlePauseIntent(message);
            case FF_INTENT -> handleFfIntent(message);
            case INTERACTION_CLAIM -> handleInteractionClaim(message);
            case INTERACTION_ACCEPT -> handleInteractionAccept(message);
            case INTERACTION_REJECT -> handleInteractionReject(message);
            case INTERACTION_RELEASE -> handleInteractionRelease(message);
            case NPC_FLEET_SET -> handleNpcFleetSet(message);
            case BASE_SET -> handleBaseSet(message);
            case BOUNTY_SET -> handleBountySet(message);
            case STREAM_SET, STREAM_ADD, STREAM_REMOVE -> handleStream(message);
            case WRECK_SET, WRECK_ADD, WRECK_REMOVE, WRECK_CONSUME, WRECK_MUTATION, WRECK_MUTATION_ACK -> handleWreck(message);
            case ENC_SET -> handleEncounterSet(message);
            case LIGHT_SET, LIGHT_REQUEST, LIGHT_RESULT -> handleLight(message);
            case STORM_SET, STORM_GRID, STORM_CONTROL -> handleStorm(message);
            case BATTLE_BEGIN, BATTLE_STATUS, BATTLE_END,
                 ENGAGE_GUEST, DIALOG_BEGIN ->
                    handleBattleMessage(message);
            case BATTLE_RESULT -> handleBattleResult(message);
            case ALLY_BATTLE_JOIN -> handleAllyBattleJoin(message);
            case ALLY_BATTLE_RESULT -> handleAllyBattleResult(message);
            case GUEST_SNAPSHOT_RESTORE -> handleGuestSnapshotRestore(message);
            case STORY_STATE -> handleStoryState(message);
            case TRADE_SYNC -> handleTradeSync(message);
            case CHAT_MSG -> handleChatMsg(message);
            case ALLY_JOIN_OFFER -> handleAllyJoinOffer(message);
            case ALLY_JOIN_REPLY -> handleAllyJoinReply(message);
            case ALLY_JOIN_RESULT -> handleAllyJoinResult(message);
            case PVP_INVITE -> handlePvpInvite(message);
            case DIALOG_SYNC -> handleDialogSync(message);
            case DIALOG_VOTE -> handleDialogVote(message);
            case COMBAT_INIT, COMBAT_SPAWN, COMBAT_STATE, COMBAT_INPUT, COMBAT_ARMOR_DELTA,
                 COMBAT_PROJ_SPAWN, COMBAT_PROJ_HIT, COMBAT_MISSILE_STATE, COMBAT_BEAMS,
                 COMBAT_EVENT -> handleLiveCombatMessage(message);
            case GUEST_SNAPSHOT -> handleGuestSnapshot(message);
            case SAVE_CHECKPOINT -> handleSaveCheckpoint(message);
            case SAVE_CHECKPOINT_RESULT -> handleSaveCheckpointResult(message);
            case SAVE_STATUS -> handleSaveStatus(message);
            case PLAYER_SAVE_SYNC -> handlePlayerSaveSync(message);
            case SESSION_LEAVE -> handleSessionLeave(message);
            case SESSION_LOAD -> handleSessionLoad(message);
            case MARK -> {
                // Session-only, both directions. The gate is stated here rather than inherited
                // from the default branch below, because that branch routes through the campaign
                // replicator and a log marker is not campaign replication - it would be dropped.
                if (isGameplaySessionActive()) {
                    markService.applyInbound(message);
                } else if (!preSessionCampaignDropWarned) {
                    preSessionCampaignDropWarned = true;
                    CoopLog.warn(CoopNetPump.class,
                            "Coop ignoring pre-session campaign message type=" + message.type());
                }
            }
            case RESPAWN_PLAYER -> handleRespawnPlayer(message);
            case MAP_MARK -> handleMapMark(message);
            case PING -> {
                // Red-team A4: a connected stranger must not get a free reply channel.
                if (mayAnswerUnprovenPeer(message.type())) {
                    sendPong(message);
                }
            }
            case PONG -> handlePong(message);
            case STALL_NOTICE -> handleStallNotice(message);
            case FLEET_ROSTER_REQUEST -> handleFleetRosterRequest(message);
            case LINK_STATUS -> handleLinkStatus(message);
            case FLEET_ROSTER -> handleFleetRoster(message);
            case SESSION_RESUME_REQUEST -> {
                if (mayAnswerUnprovenPeer(message.type())) {
                    handleSessionResumeRequest(message);
                }
            }
            case READY_STATE -> handleReadyState(message);
            case SESSION_STATS -> handleSessionStats(message);
            case ALLY_ECONOMY -> handleAllyEconomy(message);
            case SHIP_LOST -> handleShipLost(message);
            case WORLD_FINGERPRINT -> handleWorldFingerprint(message);
            case CANONICAL_REQUEST -> handleCanonicalRequest(message);
            case OPTIONS_SNAPSHOT -> handleOptionsSnapshot(message);
            case OPTIONS_APPLIED -> handleOptionsApplied(message);
            case LOBBY_STATUS -> handleLobbyStatus(message);
            case SESSION_RESUME_ACCEPT -> handleSessionResumeAccept(message);
            case SESSION_RESUME_REJECT -> handleSessionResumeReject(message);
            case CREDITS_GRANT -> handleReliableCreditGrant(message);
            case RELIABLE_ACK ->
                    service.acknowledgeReliable(message.senderId(),
                            CoopMessages.parseReliableAckSeqs(message));
            case STATE_DATAGRAM -> {
                // Same session gate the UDP path gets from its token check: pre-session state must
                // never reach the mirrors, whichever wire carried it.
                if (isGameplaySessionActive()) {
                    ingestStateDatagram(CoopMessages.parseStateDatagram(message));
                }
            }
            default -> {
                // Session-scoped campaign traffic (snapshots, deltas) must not touch the engine or
                // the world ledger unless the full lobby/handshake/seed-lock pipeline has run on
                // THIS connection. The 12b reconnect drill caught a lobby-rejected guest still
                // applying the host's ORBIT_SNAPSHOT stream to what was effectively a solo campaign.
                if (!isGameplaySessionActive()) {
                    if (!preSessionCampaignDropWarned) {
                        preSessionCampaignDropWarned = true;
                        CoopLog.warn(CoopNetPump.class,
                                "Coop ignoring pre-session campaign message type=" + message.type());
                    }
                    return;
                }
                campaignReplicator.handle(message);
            }
        }
    }

    private void maybeSendLobbyHello() {
        // Phase 20.2: while the grace window is open the guest asks for its session back instead of
        // starting a fresh lobby round; see maybeSendSessionResumeRequest.
        if (reconnect.guestReconnecting()) {
            return;
        }
        if (lobbyHelloSent
                || service.role() != CoopConnectionRole.GUEST
                || !service.isConnected()
                || sessionState.connectionState() != CoopLobbyState.GUEST_CONNECTING) {
            return;
        }

        CoopMessages.Message hello = CoopMessages.lobbyHello(
                service.nextSeq(),
                clockMillis.getAsLong(),
                sessionState.localPlayerInfo());
        service.send(hello);
        lobbyHelloSent = true;
        log("outbound", hello);
    }

    private void maybeSendHandshakeManifest() {
        if (handshakeManifestSent
                || service.role() != CoopConnectionRole.GUEST
                || !service.isConnected()
                || sessionState.connectionState() != CoopLobbyState.GUEST_CONNECTED
                || sessionState.handshakeValidated()) {
            return;
        }

        try {
            CoopMessages.Message handshake = CoopMessages.handshakeManifest(
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    manifestSupplier.get(),
                    ironModeSupplier.getAsBoolean());
            service.send(handshake);
            handshakeManifestSent = true;
            log("outbound", handshake);
        } catch (RuntimeException ex) {
            // The id first: rejectHandshake is what moves the session record, and the marker has to
            // carry the id the two logs are lined up on.
            String correlationId = desyncCorrelationId();
            String reason = "Failed to capture handshake manifest: " + ex.getMessage();
            // Terminal: retrying cannot make an unreadable mod list readable, and a guest that keeps
            // dialling buries its own dialog under a fresh reject every five seconds.
            sessionState.rejectHandshake(reason, true);
            CoopLog.warn(CoopNetPump.class, "Failed to capture coop handshake manifest", ex);
            // Routed like every other handshake reject: marker, feed line, dialog, and terminal on
            // the guest. Without it this was a silent 5 s retry loop against a local failure that
            // retrying cannot fix.
            noteDesync(reason, coop.ui.CoopDesyncReason.Source.HANDSHAKE, correlationId);
        }
    }

    private void handleLobbyHello(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST) {
            return;
        }

        // Phase 20.4: the password gate runs before anything touches the session record, so a wrong
        // guess never takes the guest slot and never has to be rolled back out of it. It also runs
        // before the reconnect-grace branch below, which is the whole reason that branch can trust
        // a hello at all: an unproven stranger is challenged or rejected here and never reaches it.
        if (!checkLobbyPassword(message)) {
            return;
        }

        // Phase 20.2 + the Phase 21 live smoke. A hello arriving mid-grace used to be answered
        // "session in reconnect grace" on the theory that a returning guest should retry rather than
        // be adopted. It cannot retry its way in: a relaunched guest holds neither the session id nor
        // the player id a SESSION_RESUME_REQUEST is matched on (the id is minted per session at lobby
        // accept, and its save predates the held one), so LOBBY_HELLO is the only thing it can say.
        // With the dialog's "wait longer" option in the host player's hands, that was a loop with no
        // exit: the partner knocked every 20 s and was refused every 20 s while the host extended the
        // wait. So an authenticated hello ends the wait instead, and this frame goes on to serve it.
        if (reconnect.hostWaiting()) {
            endHostWaitForReturningPartner();
        }

        sessionState.setMaxGuests(service.peerCapacity());
        sessionState.setAllowMidSessionJoin(
                optionsPolicy.appliedBool(coop.config.CoopOptionsRegistry.ALLOW_MID_SESSION_JOIN));
        CoopMessages.Payload payload = CoopMessages.payload(message);
        CoopPlayerInfo guest = new CoopPlayerInfo(
                payload.requiredString("playerId"),
                payload.requiredString("playerName"));

        if (!sessionState.canAcceptGuest()) {
            String reason = sessionState.rejectReasonForGuest(guest);
            CoopMessages.Message reject = CoopMessages.lobbyReject(
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    reason);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            return;
        }

        if (sessionState.maxGuests() == 1) {
            // Defence in depth for single-guest mode: clear any stale row before admitting.
            forgetDepartedGuestLobbyRows(guest.playerId(),
                    "a new guest was accepted into the single v1 guest slot");
        }
        sessionState.hostAcceptGuest(guest);
        peerPlayerNames.put(guest.playerId(), guest.name());
        CoopMessages.Message accept = CoopMessages.lobbyAccept(
                service.nextSeq(),
                clockMillis.getAsLong(),
                sessionState.provisionalLobbyId(),
                sessionState.localPlayerInfo());
        service.sendTo(message.senderId(), accept);
        log("outbound", accept);
        // Item 2.3: the guest may have adopted this campaign without a fleet of its own (deleted
        // save + coop.adoptCampaignId). Arm the restore here and send it from the live-session
        // frame below - a state-changing message written during the lobby would meet the session
        // gate and be dropped.
        armGuestSnapshotRestore(guest.playerId(), guest.name());
        CoopLog.info(CoopNetPump.class,
                "Coop lobby accepted provisionalLobbyId=" + sessionState.provisionalLobbyId()
                        + " hostPlayerId=" + sessionState.localPlayerId()
                        + " guestPlayerId=" + sessionState.remotePlayerId());
    }

    /**
     * Ends a host grace window because the partner came back through a relaunch (Phase 21 live
     * smoke). Called from {@link #handleLobbyHello} only, and only for a hello that has already
     * cleared {@link #checkLobbyPassword}.
     *
     * <p><b>The teardown is the grace expiry's, deliberately.</b> This runs
     * {@code reconnect.end(...)}, which is the same call {@link CoopReconnectCoordinator#tick} makes
     * when the window runs out, so it reaches the same {@link ReconnectListener#onEnded}: the
     * reconnect hold is released and the dialog closed through the arbiter, the datagram token is
     * cleared, {@link #peerDroppedAfterLiveSession} is reset, and {@code endSessionAfterDrop()}
     * rewinds the lobby to {@code HOST_WAITING} with the guest slot free — which is exactly what
     * the fall-through in the caller needs before it can accept this hello. Building a second,
     * narrower teardown here is how half-torn state gets shipped.
     *
     * <p><b>What it does not inherit.</b> {@code onEnded} branches on the reason so this path writes
     * no {@code [COOP-DOCTOR]} marker and raises no desync dialog: a partner walking back in is not
     * a desync, and a modal explaining a session failure over a lobby that is about to open is the
     * dialog loop Phase 21 spent its red-team budget removing.
     *
     * <p><b>Ordering.</b> The log line and the feed line come first, while the window still knows how
     * much time was left and the session record still knows the id and the partner's name; both are
     * gone the instant {@code end} returns. The pause is untouched on purpose: the reconnect hold is
     * released inside {@code onEnded} and {@link #maybeHoldPausedUntilSessionReady()} takes the same
     * clock straight back over as the no-session hold later in this frame, with
     * {@link #coopHoldPaused} still recording the pause as coop's own (F2).
     */
    private void endHostWaitForReturningPartner() {
        long now = clockMillis.getAsLong();
        int secondsLeft = reconnect.remainingSeconds(now);
        String heldSession = sessionState.sessionId();
        CoopLog.info(CoopNetPump.class, "Coop reconnect wait ended: "
                + CoopReconnectCoordinator.REASON_PARTNER_RELAUNCHED + "; opening the lobby ("
                + secondsLeft + " s were left on session " + heldSession + ")");
        postFeed(FEED_RECONNECT_RELAUNCHED, now, "Co-op: " + remoteDisplayName()
                + " is back after a relaunch - starting a fresh lobby round.", FEED_GOOD_COLOR);
        reconnect.end(CoopReconnectCoordinator.REASON_PARTNER_RELAUNCHED);
    }

    // ---- Phase 20.4: optional lobby password -----------------------------------------------------

    /**
     * Host side of the password gate. Returns true when the hello may proceed to the accept path.
     *
     * <p>The flow exists in this shape because {@code LOBBY_HELLO} is the <em>first</em> message on a
     * fresh connection: there is no host-issued id yet for a proof to be bound to, so the proof
     * cannot ride the first hello. The host answers a challenge carrying a fresh nonce instead,
     * without touching {@link CoopSessionState} — no slot is taken, so an attacker spraying guesses
     * cannot occupy the session while it guesses — and the guest sends a <em>second</em> hello with
     * {@code SHA-256(password + nonce)}. A wrong proof gets the ordinary {@code LOBBY_REJECT} and the
     * connection is dropped, which puts the guesser back at the transport's rate limiter.
     *
     * <p>With no password configured this method returns true immediately and the wire is
     * byte-identical to the pre-20.4 build: no challenge, no extra field, no extra round trip.
     */
    private boolean checkLobbyPassword(CoopMessages.Message message) {
        if (lobbyPassword.isEmpty()) {
            return true;
        }
        // Red-team A3: a throttled address gets no challenge and no reject. Dropping the connection
        // on a wrong guess frees the slot, and the transport's connection throttle is only consulted
        // when no slot is free - so without this, guessing was limited by nothing but reconnect rate.
        java.net.InetAddress peer = service.activePeerAddress();
        if (service.isProofThrottled(peer)) {
            return false;
        }
        String proof = CoopMessages.parseLobbyProof(message);
        // Only the FIRST hello of a connection reads as "no proof yet"; the pending nonce is what
        // distinguishes it. Without that guard a guest launched with no password answers every
        // challenge with an empty proof and gets challenged again, one round per frame, until the
        // 15 s handshake deadline drops the socket and its retry loop starts the same ping-pong over
        // - the LOBBY_REJECT_PASSWORD that names the cause never fires. Same shape as
        // checkResumePassword. The nonce is cleared on the disconnect edge, so a fresh connection
        // still gets its own first challenge.
        if (proof.isEmpty() && pendingLobbyNonce == null) {
            issueLobbyChallenge(message.senderId());
            return false;
        }
        if (verifyPasswordProof(proof)) {
            return true;
        }
        service.noteFailedProof(peer);

        CoopMessages.Message reject = CoopMessages.lobbyReject(
                service.nextSeq(), clockMillis.getAsLong(), LOBBY_REJECT_PASSWORD);
        service.sendTo(message.senderId(), reject);
        log("outbound", reject);
        // Push the reject onto the wire before the socket goes, then close: leaving the connection
        // open would let one guesser hold the single v1 slot open indefinitely.
        service.flushOutbound();
        service.dropActiveConnection(LOBBY_REJECT_PASSWORD);
        // DEBUG, not WARN (red-team A3): this line is one per guess, i.e. written by the attacker.
        // The once-per-cooldown WARN in CoopNetService is the one a log reader wants.
        CoopLog.debug(CoopNetPump.class, "Coop lobby rejected a guest with the wrong password"
                + " and closed the connection");
        return false;
    }

    /**
     * Host side of the password gate on the <em>resume</em> path (red-team A2).
     *
     * <p>A {@code SESSION_RESUME_REQUEST} carries a session id and a player id, both of which
     * travelled in cleartext on the connection that just died. Without this, a captured request
     * replays: an attacker who watched the lobby can wait for a blip and take the session, and on a
     * password-protected host the password never enters the exchange at all. It is the same
     * challenge/nonce/proof round {@code LOBBY_HELLO} already runs, deliberately reusing
     * {@code LOBBY_CHALLENGE} rather than inventing a second protocol.
     *
     * <p>A host with no password configured returns true immediately and the resume exchange is
     * byte-identical to the pre-fix build.
     *
     * @return true when the request may proceed to the coordinator's identity check
     */
    private boolean checkResumePassword(CoopMessages.Message message) {
        if (lobbyPassword.isEmpty()) {
            return true;
        }
        java.net.InetAddress peer = service.activePeerAddress();
        if (service.isProofThrottled(peer)) {
            // Silently: the transport logs once per cooldown, and answering at all is the resource
            // a guesser is after.
            return false;
        }
        String proof = CoopMessages.parseResumeProof(message);
        if (proof.isEmpty() && pendingLobbyNonce == null) {
            issueLobbyChallenge(message.senderId());
            return false;
        }
        if (verifyPasswordProof(proof)) {
            return true;
        }
        service.noteFailedProof(peer);
        CoopMessages.Message reject = CoopMessages.sessionResumeReject(
                sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                LOBBY_REJECT_PASSWORD);
        service.sendTo(message.senderId(), reject);
        log("outbound", reject);
        service.flushOutbound();
        service.dropActiveConnection(LOBBY_REJECT_PASSWORD);
        // Marker only, and deliberately after the drop: whoever failed the proof is not necessarily
        // the partner, and the host's grace window is still running for the one that is.
        noteDesyncMarkerOnly(LOBBY_REJECT_PASSWORD, coop.ui.CoopDesyncReason.Source.SESSION_RESUME,
                desyncCorrelationId());
        return false;
    }

    /** Mints a nonce and sends the challenge; shared by the hello and resume gates. */
    private void issueLobbyChallenge(String senderId) {
        pendingLobbyNonce = newLobbyNonce();
        CoopMessages.Message challenge = CoopMessages.lobbyChallenge(
                service.nextSeq(), clockMillis.getAsLong(), pendingLobbyNonce);
        service.sendTo(senderId, challenge);
        log("outbound", challenge);
    }

    /**
     * Constant-time proof check against the nonce this host issued, consuming it either way. A proof
     * arriving with no outstanding challenge is a replay of somebody else's round and fails.
     */
    private boolean verifyPasswordProof(String proof) {
        String expected = CoopMessages.passwordProof(lobbyPassword,
                pendingLobbyNonce == null ? "" : pendingLobbyNonce);
        boolean accepted = pendingLobbyNonce != null && java.security.MessageDigest.isEqual(
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                proof.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        pendingLobbyNonce = null;
        return accepted;
    }

    /**
     * Guest side: answer the challenge with a second hello — or, while reconnecting, a second resume
     * request (red-team A2), because that is the message the host is waiting for and a hello during
     * a grace window is answered "session in reconnect grace". A guest with no password configured
     * answers with an empty proof rather than going silent — the reject that comes back is what tells
     * the player why, and silence would look like a hung connection.
     */
    private void handleLobbyChallenge(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        lobbyChallengeSeen = true;
        String nonce = CoopMessages.parseLobbyChallengeNonce(message);
        if (reconnect.guestReconnecting()) {
            answerResumeChallenge(nonce);
            return;
        }
        if (lobbyPassword.isEmpty()) {
            CoopLog.warn(CoopNetPump.class, "Coop host asked for a lobby password and none is"
                    + " configured here; launch with -D" + CoopNetStartupConfig.PASSWORD_PROPERTY
                    + "=<the host's password>. This connection will be rejected.");
        }
        CoopMessages.Message hello = CoopMessages.lobbyHello(
                service.nextSeq(),
                clockMillis.getAsLong(),
                sessionState.localPlayerInfo(),
                lobbyPassword.isEmpty() ? "" : CoopMessages.passwordProof(lobbyPassword, nonce));
        service.send(hello);
        log("outbound", hello);
    }

    /** The proof-carrying second {@code SESSION_RESUME_REQUEST}; see {@link #checkResumePassword}. */
    private void answerResumeChallenge(String nonce) {
        String sessionId = sessionState.sessionId();
        String playerId = sessionState.localPlayerId();
        if (sessionId == null || playerId == null) {
            reconnect.end("local session identity was lost");
            return;
        }
        if (lobbyPassword.isEmpty()) {
            CoopLog.warn(CoopNetPump.class, "Coop host asked for a lobby password to resume and none"
                    + " is configured here; launch with -D" + CoopNetStartupConfig.PASSWORD_PROPERTY
                    + "=<the host's password>. This resume will be rejected.");
        }
        CoopMessages.Message request = CoopMessages.sessionResumeRequest(
                sessionId, service.nextSeq(), clockMillis.getAsLong(), playerId,
                lobbyPassword.isEmpty() ? "" : CoopMessages.passwordProof(lobbyPassword, nonce));
        service.send(request);
        log("outbound", request);
    }

    private String newLobbyNonce() {
        byte[] bytes = new byte[8];
        lobbyNonceSource.nextBytes(bytes);
        StringBuilder nonce = new StringBuilder(16);
        for (byte b : bytes) {
            nonce.append(Character.forDigit((b >>> 4) & 0x0f, 16));
            nonce.append(Character.forDigit(b & 0x0f, 16));
        }
        return nonce.toString();
    }

    /** Launch-time read, defaulting to "no password" if the property stack is unusable. */
    private static String readLobbyPassword() {
        try {
            return CoopNetStartupConfig.passwordFromSystemProperties();
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Unusable "
                    + CoopNetStartupConfig.PASSWORD_PROPERTY + "; hosting without a password", ex);
            return "";
        }
    }

    /** Test seam: the password is a launch property everywhere else. */
    void setLobbyPasswordForTest(String password) {
        this.lobbyPassword = password == null ? "" : password.trim();
    }

    /** Test seam: both identity stores are the save's install-level files everywhere else. */
    void setLocalPlayerIdStoreForTest(Supplier<String> reader, Consumer<String> writer) {
        this.storedLocalPlayerIdSupplier = reader == null ? () -> "" : reader;
        this.localPlayerIdStore = writer == null ? id -> { } : writer;
        // The install id is what decides identity since 0.4.1, so a test that means "the same
        // machine launching twice" has to point both seams at its store.
        this.installPlayerIdSupplier = reader == null ? () -> "" : reader;
        this.installPlayerIdStore = writer == null ? id -> { } : writer;
    }

    /**
     * 0.4.1: a guest that presents <em>this</em> install's player id is running a copy of this
     * install's identity — in practice the guest loaded the save this host served it, back when the
     * id lived in the save. The session still works, but every per-player fact (mirror owner, pilot
     * seat, stats column, chat author) resolves to one person, so say it loudly once instead of
     * letting it read as a broken partner.
     */
    private void noteGuestIdentityCollision(String guestPlayerId) {
        if (guestIdentityCollisionLogged) {
            return;
        }
        try {
            String guest = guestPlayerId == null ? "" : guestPlayerId.trim();
            String local = sessionState.localPlayerId();
            if (guest.isEmpty() || !guest.equals(local)) {
                return;
            }
            guestIdentityCollisionLogged = true;
            CoopLog.warn(CoopNetPump.class, "Coop the guest presents THIS install's player id="
                    + guest + "; both sides share one identity (the guest loaded the host's save)."
                    + " Update the guest's install so it mints its own id (0.4.1+).");
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: the partner is using your player identity - update their install"
                                    + " (the partner's build is 0.4.0 or older).",
                            "Кооп: у напарника ваша же идентичность игрока — обновите установку напарника"
                                    + " (у него сборка 0.4.0 или старее)."),
                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
        } catch (RuntimeException | LinkageError ignored) {
            // A diagnostic must never refuse a handshake the transport already accepted.
        }
    }

    private void handleLobbyAccept(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        if (!lobbyPassword.isEmpty() && !lobbyChallengeSeen && !lobbyPasswordUnusedWarned) {
            lobbyPasswordUnusedWarned = true;
            CoopLog.warn(CoopNetPump.class, "Coop host did not ask for a password; the one configured"
                    + " here was not used. The session is unprotected on the host's port.");
        }

        CoopMessages.Payload payload = CoopMessages.payload(message);
        CoopPlayerInfo host = new CoopPlayerInfo(
                payload.requiredString("hostPlayerId"),
                payload.requiredString("hostName"));
        sessionState.guestAcceptLobby(
                payload.requiredString("provisionalLobbyId"),
                host);
        CoopLog.info(CoopNetPump.class,
                "Coop lobby connected provisionalLobbyId=" + sessionState.provisionalLobbyId()
                        + " hostPlayerId=" + sessionState.remotePlayerId()
                        + " guestPlayerId=" + sessionState.localPlayerId());
    }

    /**
     * Guest side of {@code LOBBY_REJECT}, in two flavours (F4).
     *
     * <p>A <b>password</b> reject is terminal for this launch: the password is a JVM property read at
     * startup, so no amount of retrying can turn it into an accept, and every retry costs the host a
     * connection slot and pushes its proof throttle further out (three failures buy a 30 s silent
     * refusal, doubling to 10 minutes). The connect loop stops, one WARN says what to do about it,
     * and the reason reaches the HUD line and the campaign feed — before this, the only symptom a
     * player saw was a guest that never connected and never said why.
     *
     * <p>Every other reason — "Lobby already has a guest", a seed or handshake mismatch, the grace
     * window's {@link CoopReconnectCoordinator#LOBBY_REJECT_IN_GRACE} — is retryable, because the
     * host's answer can change without either side relaunching. Those keep the retry loop but back it
     * off to 5 s; a plain TCP drop with no reject still retries at 500 ms.
     *
     * <p>{@code LOBBY_REJECT_IN_GRACE} is no longer sent by a host on this build — an authenticated
     * hello ends the wait instead of being turned away — but it stays retryable here on purpose. It
     * arrives before the handshake that would have caught a version skew, so a host on an older build
     * is exactly the peer that still sends it, and the correct answer to it has always been "ask
     * again in 5 s": that host's window does expire on its own. The related v1 limitation lives on
     * the host side and cannot be fixed from here: a relaunched process mints a new player id, so the
     * host cannot tell the returning partner from a different guest who knows the password, and on a
     * passwordless host it cannot tell it from anyone at all.
     */
    private void handleLobbyReject(CoopMessages.Message message) {
        // Parse once: the second parse used to run after guestRejectLobby had already changed state,
        // so a malformed payload threw from the log line rather than the state transition.
        String reason = CoopMessages.requiredPayloadString(message, "reason");
        if (service.role() != CoopConnectionRole.GUEST) {
            CoopLog.warn(CoopNetPump.class, "Coop lobby rejected: " + reason);
            return;
        }
        if (LOBBY_REJECT_PASSWORD.equals(reason)) {
            sessionState.guestRejectLobby(LOBBY_REJECT_PASSWORD_HELP, true);
            service.stopReconnecting(LOBBY_REJECT_PASSWORD);
            CoopLog.warn(CoopNetPump.class, "Coop lobby rejected: the host's lobby password did not"
                    + " match. Not retrying; relaunch this client with -D"
                    + CoopNetStartupConfig.PASSWORD_PROPERTY + "=<the host's password>.");
            coop.ui.CoopFeed.post("Co-op: wrong lobby password - relaunch with the host's password.",
                    FEED_WARN_COLOR);
            intelFeed.noteEvent("lobby rejected: " + LOBBY_REJECT_PASSWORD_HELP);
            return;
        }
        sessionState.guestRejectLobby(reason);
        if (!reconnect.guestReconnecting()) {
            service.noteLobbyRejected();
        }
        CoopLog.warn(CoopNetPump.class, "Coop lobby rejected: " + reason);
    }

    private void handleHandshakeManifest(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST) {
            return;
        }
        // Explicit out-of-order guard: a manifest arriving before the lobby completes would make
        // hostAcceptHandshake() throw. Handle it deliberately rather than via the dispatch catch-all.
        if (sessionState.connectionState() != CoopLobbyState.HOST_CONNECTED) {
            CoopLog.warn(CoopNetPump.class, "Coop ignoring HANDSHAKE_MANIFEST in state "
                    + sessionState.connectionState() + " (expected HOST_CONNECTED)");
            return;
        }

        String diff = handshakeDiffFor(message);
        if (!diff.isEmpty()) {
            // Read the correlation id first: rejectHandshake clears the canonical session. There is no
            // session id at this point anyway (hostAcceptHandshake below is what mints it), so this is
            // the provisional lobby id, which the guest holds under the same value.
            String correlationId = desyncCorrelationId();
            // Not terminal on the host: the host stays in its lobby and a guest that fixes its mod
            // list must be able to come back without the host relaunching.
            sessionState.rejectHandshake(diff);
            CoopMessages.Message reject = CoopMessages.handshakeResultReject(
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    diff);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            CoopLog.warn(CoopNetPump.class, "Coop handshake rejected:\n" + diff);
            noteDesync(diff, coop.ui.CoopDesyncReason.Source.HANDSHAKE, correlationId);
            return;
        }

        String sessionId = sessionState.hostAcceptHandshake(message.senderId());
        // The transport drops every datagram until it knows what this session's token looks like, so
        // it has to learn it at the same instant the session id exists — not a frame later.
        service.setExpectedSessionToken(CoopMessages.wireToken(sessionId));
        CoopMessages.Message accept = CoopMessages.handshakeResultAccept(
                service.nextSeq(),
                clockMillis.getAsLong(),
                sessionId);
        service.sendTo(message.senderId(), accept);
        log("outbound", accept);
        CoopLog.info(CoopNetPump.class, "Coop handshake accepted sessionId=" + sessionId
                + " guest=" + message.senderId());
        noteGuestIdentityCollision(message.senderId());
        // Phase 27: if a 2nd/3rd guest joins after the session is already seed-locked, send it
        // a unicast SEED_LOCK_REQUEST right away without disturbing the already-running peers.
        if (seedLockRequestSent && sessionState.seedLong() != null) {
            CampaignIdResolution campaignId = resolveHostCampaignId();
            CoopMessages.Message seedReq = CoopMessages.seedLockRequest(
                    sessionId,
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    sessionState.seedLong(),
                    sessionState.seedString(),
                    sessionState.sectorFingerprint(),
                    campaignId.id(),
                    campaignId.minted());
            service.sendTo(message.senderId(), seedReq);
            log("outbound", seedReq);
        }
    }

    private void maybeSendSeedLockRequest() {
        if (seedLockRequestSent
                || service.role() != CoopConnectionRole.HOST
                || !service.isConnected()
                || !sessionState.handshakeValidated()
                || sessionState.seedLong() != null) {
            return;
        }

        try {
            CoopSeedSync.SeedData seed = hostSeedSupplier.get();
            String fingerprint = seed.sectorFingerprint().isEmpty()
                    ? sectorFingerprintSupplier.get()
                    : seed.sectorFingerprint();
            CoopSeedSync.SeedData lockedSeed = seed.withFingerprint(fingerprint);
            CampaignIdResolution campaignId = resolveHostCampaignId();
            sessionState.recordSeedLock(lockedSeed.seedLong(), lockedSeed.seedString(), lockedSeed.sectorFingerprint());
            CoopSeedSync.storeCurrentSectorPersistentData(lockedSeed);

            CoopMessages.Message request = CoopMessages.seedLockRequest(
                    sessionState.sessionId(),
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    lockedSeed.seedLong(),
                    lockedSeed.seedString(),
                    lockedSeed.sectorFingerprint(),
                    campaignId.id(),
                    campaignId.minted());
            service.send(request);
            seedLockRequestSent = true;
            log("outbound", request);
            CoopLog.info(CoopNetPump.class,
                    "Coop seed lock requested seedLong=" + lockedSeed.seedLong()
                            + " seedString=" + lockedSeed.seedString()
                            + " sectorFingerprint=" + lockedSeed.sectorFingerprint()
                            + " campaignId=" + campaignId.id()
                            + " minted=" + campaignId.minted());
        } catch (RuntimeException ex) {
            String reason = "seedLock: " + ex.getMessage();
            String correlationId = desyncCorrelationId();
            // Read before the reject clears the canonical session out from under it.
            String rejectedSessionId = sessionState.sessionId();
            sessionState.rejectHandshake(reason);
            CoopLog.warn(CoopNetPump.class, "Failed to create coop seed lock request", ex);
            // Tell the guest and close the socket. Every other reject site does; this one used to
            // reject locally and go quiet, and because hostAcceptHandshake had already set the
            // expected session token the handshake deadline no longer applied - the guest sat
            // waiting for a SEED_LOCK_REQUEST that would never come, on a connection nothing would
            // ever drop, while the host's lobby stayed REJECTED and admitted nobody else.
            CoopMessages.Message reject = CoopMessages.seedLockReject(
                    rejectedSessionId,
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    reason);
            service.send(reject);
            log("outbound", reject);
            service.flushOutbound();
            service.setExpectedSessionToken(null);
            service.dropActiveConnection(reason);
            noteDesync(reason, coop.ui.CoopDesyncReason.Source.SEED_LOCK, correlationId);
        }
    }

    /**
     * The campaign's identity for the seed lock (Phase 6b): the stored id when the campaign has one,
     * otherwise minted once and stored. The same id then rides every {@code SEED_LOCK_REQUEST} for
     * the life of the campaign, across sessions and saves — it is what distinguishes "this campaign,
     * resumed" from "a fresh re-roll of the same seed", which the seed string and structural
     * fingerprint cannot (both are pure functions of the seed).
     *
     * <p><b>Minted here, written to the save only when a guest acks it.</b> Storing at request time
     * made a failed birth lock permanent: the guest that mistyped its seed was rejected, the id it
     * never accepted stayed in the host's persistent data, and every later request carried
     * {@code minted=false} — so the corrected fresh guest was turned away as joining a campaign
     * "already in flight" that had never run one, recoverable only with {@code -AdoptCampaign}. The
     * id is held in this field meanwhile, so retries inside the same process reuse it and still
     * present as the birth lock.
     */
    private CampaignIdResolution resolveHostCampaignId() {
        String stored = storedCampaignIdSupplier.get();
        if (stored != null && !stored.trim().isEmpty()) {
            return new CampaignIdResolution(stored.trim(), false);
        }
        if (mintedCampaignId == null) {
            mintedCampaignId = UUID.randomUUID().toString();
            CoopLog.info(CoopNetPump.class, "Coop campaign id minted campaignId=" + mintedCampaignId);
        }
        return new CampaignIdResolution(mintedCampaignId, true);
    }

    /** Persists a minted campaign id once the guest has accepted the lock it rode on. */
    private void commitMintedCampaignId() {
        String minted = mintedCampaignId;
        if (minted == null) {
            return;
        }
        mintedCampaignId = null;
        campaignIdStore.accept(minted);
        CoopLog.info(CoopNetPump.class, "Coop campaign id confirmed by the guest campaignId=" + minted);
    }

    /** {@code minted} = the id was created at this very seed lock, i.e. the campaign is being born. */
    private record CampaignIdResolution(String id, boolean minted) {
    }

    /** Host: a campaign id minted this process and not yet accepted by any guest. */
    private String mintedCampaignId;

    /**
     * Logs the full canonical fingerprint text (one line per entry, the exact SHA input) so the two
     * sides' logs can be diffed to find which entry diverged. Deliberately unconditional — a failed
     * session start is rare and this is the only diagnosable artifact it leaves (Phase 6b; no diff
     * protocol on purpose: the framed transport has a fixed buffer and the canonical is ~11 KB).
     */
    private void dumpCanonicalFingerprint(String context) {
        try {
            String canonical = canonicalFingerprintSupplier.get();
            if (canonical == null || canonical.trim().isEmpty()) {
                CoopLog.warn(CoopNetPump.class, "Coop fingerprint canonical unavailable (" + context + ")");
                return;
            }
            int entries = canonical.split("\n").length;
            CoopLog.info(CoopNetPump.class,
                    "Coop fingerprint canonical (" + context + ", " + entries + " entries):\n" + canonical);
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to dump coop canonical fingerprint", ex);
        }
    }

    private String handshakeDiffFor(CoopMessages.Message message) {
        try {
            boolean hostIronMode = ironModeSupplier.getAsBoolean();
            CoopMessages.Payload payload = CoopMessages.payload(message);
            boolean guestIronMode = Boolean.parseBoolean(payload.requiredString("ironMode"));
            if (hostIronMode) {
                return "ironMode: host=true";
            }
            if (guestIronMode) {
                return "ironMode: guest=true";
            }

            CoopHandshakeManifest hostManifest = manifestSupplier.get();
            CoopHandshakeManifest guestManifest = CoopHandshakeManifest.fromJson(
                    payload.requiredString("manifestJson"));
            return CoopHandshakeDiff.compare(hostManifest, guestManifest).toDisplayString();
        } catch (RuntimeException ex) {
            // toString(), not getMessage(): the latter is null for exceptions thrown without one
            // (e.g. NullPointerException), which would render the diff as "handshakeManifest: null".
            return "handshakeManifest: " + ex.toString();
        }
    }

    private void handleHandshakeResult(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }

        CoopMessages.Payload payload = CoopMessages.payload(message);
        boolean accepted = Boolean.parseBoolean(payload.requiredString("accepted"));
        if (accepted) {
            String sessionId = payload.requiredString("sessionId");
            sessionState.guestAcceptHandshake(sessionId);
            service.setExpectedSessionToken(CoopMessages.wireToken(sessionId));
            CoopLog.info(CoopNetPump.class, "Coop handshake accepted sessionId=" + sessionId);
            return;
        }

        String diff = payload.requiredString("diff");
        String correlationId = desyncCorrelationId();
        // Terminal on the guest: a mod list is fixed by relaunching, so retrying every 5 s can only
        // earn the identical reject and bury the dialog that explains it.
        sessionState.rejectHandshake(diff, true);
        CoopLog.warn(CoopNetPump.class, "Coop handshake rejected:\n" + diff);
        noteDesync(diff, coop.ui.CoopDesyncReason.Source.HANDSHAKE, correlationId);
    }

    private void handleSeedLockRequest(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !sessionState.handshakeValidated()) {
            return;
        }

        CoopMessages.Payload payload = CoopMessages.payload(message);
        long seedLong = payload.requiredLong("seedLong");
        String seedString = payload.requiredString("seedString");
        String hostFingerprint = payload.requiredString("sectorFingerprint");
        String hostCampaignId = payload.requiredString("campaignId");
        boolean hostCampaignIdMinted = Boolean.parseBoolean(
                payload.requiredString("campaignIdMinted"));
        String guestSeedString = sectorSeedStringSupplier.get();
        String guestFingerprint = sectorFingerprintSupplier.get();
        CoopLog.info(CoopNetPump.class,
                "Coop seed lock comparing hostSeedString=" + seedString
                        + " guestSeedString=" + guestSeedString
                        + " hostFingerprint=" + hostFingerprint
                        + " guestFingerprint=" + guestFingerprint
                        + " hostCampaignId=" + hostCampaignId);

        // Check whether this guest save is resuming the exact same campaign before checkOrAdoptCampaignId
        // may adopt a new id into storedCampaignIdSupplier.
        String storedCampaignIdBeforeCheck = storedCampaignIdSupplier.get();
        storedCampaignIdBeforeCheck = storedCampaignIdBeforeCheck == null
                ? ""
                : storedCampaignIdBeforeCheck.trim();
        boolean sameCampaignResume = !hostCampaignIdMinted
                && !storedCampaignIdBeforeCheck.isEmpty()
                && storedCampaignIdBeforeCheck.equals(hostCampaignId);

        // Identity first (Phase 6b check order: campaignId -> seedString -> fingerprint), so a
        // wrong save produces the clear "not this campaign" message instead of a confusing state
        // diff. The id distinguishes this campaign from a fresh re-roll of the same seed, which
        // passes both downstream checks identically.
        if (!checkOrAdoptCampaignId(message, hostCampaignId, hostCampaignIdMinted)) {
            return;
        }

        String seedMismatch = CoopSeedSync.seedStringMismatch(seedString, guestSeedString);
        if (!seedMismatch.isEmpty()) {
            // The correlation id first, and it is the session id here: the handshake has already
            // validated by the time a seed lock runs, so both machines hold the same minted id.
            String correlationId = desyncCorrelationId();
            // Terminal: a different seed is fixed by rolling a new campaign or loading the
            // coordinated save, never by reconnecting.
            sessionState.rejectHandshake(seedMismatch, true);
            CoopMessages.Message reject = CoopMessages.seedLockReject(
                    message.sessionId(),
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    seedMismatch);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            CoopLog.warn(CoopNetPump.class, "Coop seed lock rejected: " + seedMismatch);
            noteDesync(seedMismatch, coop.ui.CoopDesyncReason.Source.SEED_LOCK, correlationId);
            return;
        }

        String mismatch = CoopSeedSync.fingerprintMismatch(hostFingerprint, guestFingerprint);
        if (!mismatch.isEmpty()) {
            if (!sameCampaignResume) {
                String correlationId = desyncCorrelationId();
                sessionState.rejectHandshake(mismatch, true);
                CoopMessages.Message reject = CoopMessages.seedLockReject(
                        message.sessionId(),
                        service.nextSeq(),
                        clockMillis.getAsLong(),
                        mismatch);
                service.sendTo(message.senderId(), reject);
                log("outbound", reject);
                CoopLog.warn(CoopNetPump.class, "Coop seed lock rejected: " + mismatch);
                dumpCanonicalFingerprint("guest fingerprint comparison failed");
                noteDesync(mismatch, coop.ui.CoopDesyncReason.Source.SEED_LOCK, correlationId);
                return;
            }
            CoopLog.warn(CoopNetPump.class,
                    "Coop seed lock: resuming matching campaignId=" + hostCampaignId
                            + " seedString=" + seedString
                            + " despite live sectorFingerprint drift (" + mismatch + "); accepting resume");
            dumpCanonicalFingerprint("guest resumed campaign fingerprint drift");
        }

        sessionState.recordSeedLock(seedLong, seedString, hostFingerprint);
        // A new session on the same guest process gets a clean checkpoint history. The host's
        // CoopSaveCheckpoint is rebuilt with every game load and numbers from 1 again, while this
        // guest's lives for the life of the pump: if the last id it handled in the previous session
        // was 1, the new session's first SAVE_CHECKPOINT read as "already handled" and the guest
        // silently skipped the coordinated autosave that keeps the two saves in step.
        saveCheckpoint.reset();
        // R8.3: a new session starts with neither side having saved in it, and with the previous
        // session's sequences forgotten so the new one's counter from 1 is not read as a replay.
        saveStatusModel.reset();
        CoopSeedSync.storeCurrentSectorPersistentData(new CoopSeedSync.SeedData(seedLong, seedString, hostFingerprint));
        String ackFingerprint = sameCampaignResume && !mismatch.isEmpty() ? hostFingerprint : guestFingerprint;
        CoopMessages.Message ack = CoopMessages.seedLockAck(
                message.sessionId(),
                service.nextSeq(),
                clockMillis.getAsLong(),
                ackFingerprint);
        service.sendTo(message.senderId(), ack);
        log("outbound", ack);
        CoopLog.info(CoopNetPump.class,
                "Coop seed lock accepted seedLong=" + seedLong
                        + " seedString=" + seedString
                        + " sectorFingerprint=" + hostFingerprint);
    }

    /**
     * Guest half of the campaign-identity check. Returns true when the seed-lock flow may continue.
     *
     * <ul>
     *   <li>Stored id matches the host's: continue.</li>
     *   <li>No stored id and the host <em>minted the id at this seed lock</em>: the campaign is
     *   being born — adopt and continue.</li>
     *   <li>No stored id, host id pre-existing, but this save carries pre-6b coop seed markers:
     *   a save from before campaign ids existed — adopt as migration and continue.</li>
     *   <li>No stored id, host id pre-existing, no markers: a fresh same-seed campaign trying to
     *   join a campaign already in flight — the replay hole this phase closes. Reject unless the
     *   explicit-consent override is set. (This is also the deliberate save-less-guest rejoin
     *   path: launch-guest.ps1 -AdoptCampaign sets the override.)</li>
     *   <li>Stored id differs: the save belongs to a different campaign — reject unless the
     *   override is set. Never adopt silently.</li>
     * </ul>
     */
    private boolean checkOrAdoptCampaignId(CoopMessages.Message message, String hostCampaignId,
                                           boolean hostCampaignIdMinted) {
        String stored = storedCampaignIdSupplier.get();
        stored = stored == null ? "" : stored.trim();
        if (stored.equals(hostCampaignId)) {
            return true;
        }
        if (stored.isEmpty()) {
            if (hostCampaignIdMinted) {
                campaignIdStore.accept(hostCampaignId);
                guestFreshlyAdoptedCampaign = true;
                CoopLog.info(CoopNetPump.class,
                        "Coop campaign id adopted at campaign birth campaignId=" + hostCampaignId);
                return true;
            }
            if (priorCoopSessionSupplier.getAsBoolean()) {
                campaignIdStore.accept(hostCampaignId);
                guestFreshlyAdoptedCampaign = true;
                CoopLog.info(CoopNetPump.class, "Coop campaign id adopted by pre-6b save migration"
                        + " campaignId=" + hostCampaignId);
                return true;
            }
            if (adoptCampaignIdSupplier.getAsBoolean()) {
                campaignIdStore.accept(hostCampaignId);
                guestFreshlyAdoptedCampaign = true;
                consumeAdoptCampaignIdConsent();
                CoopLog.warn(CoopNetPump.class, "Coop campaign id adopted by explicit override ("
                        + ADOPT_CAMPAIGN_ID_PROPERTY + "=true): fresh guest campaign joins in-flight"
                        + " campaignId=" + hostCampaignId + "; fresh-start divergence knowingly accepted");
                return true;
            }
            return rejectCampaignId(message,
                    "campaignId: host=" + hostCampaignId + " guest=<none>"
                            + "; this campaign is already in flight and this guest campaign is brand new"
                            + " (a fresh same-seed roll cannot silently rejoin it). To join anyway with"
                            + " a fresh start, tick \"" + coop.ui.CoopDesyncDialog.ADOPT_CAMPAIGN_CHECKBOX
                            + "\" in " + coop.ui.CoopDesyncDialog.ADOPT_CAMPAIGN_LOCATION
                            + " (-D" + ADOPT_CAMPAIGN_ID_PROPERTY + "=true for script launches)");
        }
        if (adoptCampaignIdSupplier.getAsBoolean()) {
            campaignIdStore.accept(hostCampaignId);
            guestFreshlyAdoptedCampaign = true;
            consumeAdoptCampaignIdConsent();
            CoopLog.warn(CoopNetPump.class, "Coop campaign id adopted by explicit override ("
                    + ADOPT_CAMPAIGN_ID_PROPERTY + "=true): host=" + hostCampaignId
                    + " replaced stored=" + stored + "; state divergence is knowingly accepted");
            return true;
        }
        return rejectCampaignId(message,
                "campaignId: host=" + hostCampaignId + " guest=" + stored
                        + "; guest save is not from this coop campaign. To adopt the host campaign"
                        + " anyway, tick \"" + coop.ui.CoopDesyncDialog.ADOPT_CAMPAIGN_CHECKBOX
                        + "\" in " + coop.ui.CoopDesyncDialog.ADOPT_CAMPAIGN_LOCATION
                        + " (-D" + ADOPT_CAMPAIGN_ID_PROPERTY + "=true for script launches)");
    }

    /**
     * Burns the one-shot adopt consent, at the point it was actually acted on and nowhere else
     * (net-fix-10). A lock that was rejected, or aborted before the adoption branch, must leave the
     * gesture intact - the player asked for one adoption, not for a process-lifetime licence.
     */
    private void consumeAdoptCampaignIdConsent() {
        try {
            adoptCampaignIdConsumer.run();
            CoopLog.info(CoopNetPump.class, "Coop consumed the -D" + ADOPT_CAMPAIGN_ID_PROPERTY
                    + " consent; a further save loaded in this process will not adopt silently");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not consume the -D"
                    + ADOPT_CAMPAIGN_ID_PROPERTY + " consent", ex);
        }
    }

    private boolean rejectCampaignId(CoopMessages.Message message, String reason) {
        String correlationId = desyncCorrelationId();
        // Terminal, and the reason text already names the two remedies (a fresh campaign from the
        // host's seed, or -DcoopAdoptCampaignId); both need a relaunch, so retrying cannot help.
        sessionState.rejectHandshake(reason, true);
        CoopMessages.Message reject = CoopMessages.seedLockReject(
                message.sessionId(),
                service.nextSeq(),
                clockMillis.getAsLong(),
                reason);
        service.sendTo(message.senderId(), reject);
        log("outbound", reject);
        CoopLog.warn(CoopNetPump.class, "Coop seed lock rejected: " + reason);
        noteDesync(reason, coop.ui.CoopDesyncReason.Source.SEED_LOCK, correlationId);
        return false;
    }

    private void handleSeedLockAck(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !sessionState.handshakeValidated()) {
            return;
        }

        String guestFingerprint = CoopMessages.requiredPayloadString(message, "sectorFingerprint");
        String mismatch = CoopSeedSync.fingerprintMismatch(sessionState.sectorFingerprint(), guestFingerprint);
        if (!mismatch.isEmpty()) {
            CoopMessages.Message reject = CoopMessages.seedLockReject(
                    message.sessionId(),
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    mismatch);
            if (hasOtherActiveGuest(message.senderId())) {
                service.sendTo(message.senderId(), reject);
                log("outbound", reject);
                sessionState.hostRemoveGuest(message.senderId());
                service.dropGuest(message.senderId(), "seed lock fingerprint mismatch");
                CoopLog.warn(CoopNetPump.class, "Coop guest " + message.senderId()
                        + " failed seed lock ACK while other guests remain active; dropping only that guest: "
                        + mismatch);
                dumpCanonicalFingerprint("host rejecting mismatched guest ack");
                return;
            }
            String correlationId = desyncCorrelationId();
            // Host side, so not terminal: the host rewinds to HOST_WAITING and keeps its lobby open.
            // The dialog still shows, because otherwise the host learns nothing about why the guest
            // it was waiting for disappeared.
            sessionState.rejectHandshake(mismatch);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            CoopLog.warn(CoopNetPump.class, "Coop seed lock rejected after guest ACK: " + mismatch);
            dumpCanonicalFingerprint("host rejecting after guest ack");
            noteDesync(mismatch, coop.ui.CoopDesyncReason.Source.SEED_LOCK, correlationId);
            return;
        }

        // The one unambiguous record that the guest reached SEED_LOCKED; read by the grace
        // eligibility rule in detectPeerDisconnect and cleared with the session in
        // endSessionAfterDrop. Not cleared on a drop: a session held through a grace window is still
        // a session whose guest passed the seed lock.
        guestSeedLockAcked = true;
        if (sessionState.seedLong() != null) {
            sessionState.recordSeedLockForGuest(message.senderId(),
                    sessionState.seedLong(), sessionState.seedString(), sessionState.sectorFingerprint());
        }
        // The campaign's birth is only real now that somebody else has accepted the id.
        commitMintedCampaignId();
        CoopLog.info(CoopNetPump.class,
                "Coop seed lock accepted by guest " + message.senderId()
                        + " sectorFingerprint=" + guestFingerprint);
        if (sessionState.lobbyReleased()) {
            // Phase 27 mid-session join: this guest joined after the host released the lobby.
            // Push the current player roster + released=true directly to it and rebroadcast world state.
            java.util.List<CoopMessages.LobbyPlayer> players = new java.util.ArrayList<>();
            players.add(new CoopMessages.LobbyPlayer(
                    sessionState.localPlayerId(), sessionState.localName(),
                    coop.session.CoopJoinPhase.READY.name(), true, -1L, ""));
            for (coop.session.CoopSessionState.PeerSession peer : sessionState.guests()) {
                players.add(new CoopMessages.LobbyPlayer(
                        peer.playerId(), peer.name(),
                        coop.session.CoopJoinPhase.READY.name(), true, -1L, ""));
            }
            CoopMessages.Message statusMsg = CoopMessages.lobbyStatus(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    players, -1L, true, "", 0L);
            service.send(statusMsg);
            for (java.util.Map.Entry<String, String> entry : lastGuestRosterPayloads.entrySet()) {
                if (!entry.getKey().equals(message.senderId())) {
                    service.sendTo(message.senderId(), CoopMessages.fleetRoster(
                            sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), entry.getValue()));
                }
            }
            forceFullRebroadcast();
        }
        if (CoopDebug.diagnosticsEnabled()) {
            dumpCanonicalFingerprint("host seed lock accepted");
        }
    }

    private void handleSeedLockReject(CoopMessages.Message message) {
        // Same state gate the request and ack handlers carry. Without it this was the one seed-lock
        // type any connected peer could send before saying hello: a scanner or an old build speaking
        // the protocol flipped a waiting host to REJECTED, earned it a doctor marker and a modal
        // dialog about a session that never existed, and held the single lobby slot until its socket
        // closed.
        if (!sessionState.handshakeValidated()) {
            CoopLog.warn(CoopNetPump.class, "Coop ignoring a SEED_LOCK_REJECT that arrived before a"
                    + " validated handshake");
            return;
        }
        String reason = CoopMessages.requiredPayloadString(message, "reason");
        if (service.role() == CoopConnectionRole.HOST && hasOtherActiveGuest(message.senderId())) {
            sessionState.hostRemoveGuest(message.senderId());
            service.dropGuest(message.senderId(), "seed lock rejected: " + reason);
            CoopLog.warn(CoopNetPump.class, "Coop guest " + message.senderId()
                    + " rejected seed lock while other guests remain active; dropping only that guest: " + reason);
            return;
        }
        String correlationId = desyncCorrelationId();
        // Reached by both roles (the guest rejects the host's request, the host rejects the guest's
        // ack), and terminal only on the guest — same asymmetry as every other seed site.
        sessionState.rejectHandshake(reason, service.role() == CoopConnectionRole.GUEST);
        CoopLog.warn(CoopNetPump.class, "Coop seed lock rejected: " + reason);
        // Both sides dump on a fingerprint reject so the two logs can be diffed entry-for-entry.
        if (reason.contains("sectorFingerprint")) {
            dumpCanonicalFingerprint("received seed-lock reject");
        }
        noteDesync(reason, coop.ui.CoopDesyncReason.Source.SEED_LOCK, correlationId);
    }

    private boolean hasOtherActiveGuest(String excludedPlayerId) {
        if (excludedPlayerId == null || excludedPlayerId.isEmpty()) {
            return false;
        }
        return sessionState.guests().stream()
                .anyMatch(g -> !g.playerId().equals(excludedPlayerId));
    }

    private void handleTimeSnapshot(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        latestTimeSnapshot = CoopTimeLock.fromMessage(message);
    }

    /**
     * <b>Phase 20 M6 latency audit — the hold has no deadline, and that is the design.</b> The one
     * failure a slow handshake could produce here would be a timeout that gave up on the hold and let
     * the host's clock run while the guest was still negotiating; at 200 ms RTT with 2% loss the
     * lobby/handshake/seed-lock exchange is several round trips of TCP with retransmits, so any fixed
     * budget would eventually be the thing that broke. There is no such budget: the predicate is
     * purely {@code role != NONE && !isGameplaySessionActive()}, evaluated every frame, and the only
     * exit is the session actually becoming active. A handshake that never completes leaves the host
     * paused forever, which is the correct outcome — there is no public clock setter and no drivable
     * fast-advance, so campaign time the guest missed cannot be given back.
     *
     * <p><b>The counterpart risk — the hold outliving its reason — is what the live QA caught
     * (finding F2).</b> The old comment claimed the hold could not become a permanent pause intent
     * because {@link #syncHostSharedPause()} seeds {@code hostPauseIntent} from whatever it observes
     * on the first active frame. That seeding was the bug: the thing it observed was <em>this
     * method's own {@code setPaused(true)}</em>, so the moment the session went live the hold was
     * promoted to "the host player pressed pause" and nothing but a key press could clear it. On a
     * fresh start that merely cost the host one keystroke; after a reconnect-grace expiry and a
     * lobby rejoin it stranded a live session paused with no player able to say why.
     *
     * <p>So the hold is now <em>owned</em>: {@link #coopHoldPaused} records that this pump, not the
     * player, put the clock where it is, and the release in {@code syncHostSharedPause} both skips
     * the intent seeding and lets {@code effectivePaused} unpause the sector. A pause the pump did
     * not apply is never claimed and therefore never released — a host who paused before hosting, or
     * a vanilla auto-pause, still owns its own pause across the whole hold.
     *
     * <p><b>Guest half (finding F3).</b> Solo play is not supported (mod enabled = coop rules), and a
     * guest between sessions was the one client still free-running: during the host's 95 s hold the
     * guest's clock ran 1.4 game-days ahead and the Phase 7c reconciler had to slew it back after the
     * rejoin. It holds on the same terms now, with one exemption that is not negotiable: never force
     * {@code setPaused} while an interaction dialog is open. That is the memory rule behind the
     * blank-options trade-tab freeze, and it covers the reconnect dialog too — that dialog is itself
     * an interaction dialog, so vanilla is already pausing the game while it is up.
     */
    private void maybeHoldPausedUntilSessionReady() {
        // Hold the local clock from the moment this client takes a coop role until the session is
        // fully established (peer connected + handshake validated + seed lock done). Otherwise time
        // advances during the multi-second connect and the two campaigns start days apart; there is
        // no public clock-setter or drivable fast-advance to let either side catch up afterwards, so
        // we prevent the gap instead of closing it. Once the session is active the hold is released
        // and the host's normal pause/unpause mirrors to the guest.
        CoopConnectionRole role = service.role();
        // Phase 21: isSessionPlayable(), not isGameplaySessionActive(). The lobby sits between "the
        // session exists" and "the players agreed to start it", and the hold is what keeps the world
        // still for it. Everything else - state streams, BASE_SET, fleet mirrors, TIME_SNAPSHOT -
        // keeps its old predicate on purpose: that traffic is how the guest reaches the phase where
        // it is allowed to press Ready at all.
        if (role == CoopConnectionRole.NONE || isSessionPlayable()
                || (role == CoopConnectionRole.HOST && sessionState.lobbyReleased()
                        && !pauseCoordinator.reconnectHold())) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            if (role == CoopConnectionRole.GUEST && isGuestInteractionDialogOpen()) {
                // Vanilla owns the clock while a dialog is up and pauses it anyway; forcing pause
                // underneath one is what froze the guest's station dialog with no options.
                return;
            }
            if (sector.isPaused()) {
                // Either our own hold from an earlier frame, or somebody else's pause. Both mean
                // there is nothing to do; the ownership flag already says which it is.
                return;
            }
            sector.setPaused(true);
            if (!coopHoldPaused) {
                coopHoldPaused = true;
                CoopLog.info(CoopNetPump.class, "Coop " + role
                        + " holding the campaign paused: no gameplay session is active");
            }
        } catch (RuntimeException | LinkageError ex) {
            // No active sector yet (e.g. still on a menu); nothing to pause.
        }
    }

    /**
     * The other half of {@link #maybeHoldPausedUntilSessionReady()}: the session is live, so the
     * pump's own hold is over. Clears the ownership flag and reports whether this frame is the one
     * that ended it, which is what tells the host's shared-pause seeding not to mistake the hold for
     * a pause the player asked for.
     *
     * <p>Deliberately does not touch the clock itself. On the host the release is
     * {@code setPaused(effectivePaused)} in {@link #syncHostSharedPause()}, which is the one place
     * allowed to drive that clock; on the guest it is the host's {@code TIME_SNAPSHOT}, re-applied
     * every frame by {@link #maybeApplyTimeSnapshot()}. Unpausing the guest here instead would let it
     * run for the 0-200 ms before the first snapshot lands — the exact free-running the guest hold
     * exists to stop.
     */
    private boolean consumeCoopHoldRelease() {
        if (!coopHoldPaused || pauseCoordinator.reconnectHold()) {
            // A reconnect window is the other reason coop holds the clock, and on the host the
            // session stays active right through it — so "the session is live" is not on its own
            // enough to say the hold is over.
            return false;
        }
        coopHoldPaused = false;
        CoopLog.info(CoopNetPump.class, "Coop " + service.role()
                + " releasing its pause hold: the gameplay session is active");
        return true;
    }

    /**
     * Claims the pause a reconnect window is about to put on the clock (Phase 20 live QA, F2). The
     * window's hold is coop's, exactly like the no-session hold, and it has to be recorded as such
     * <em>before</em> it is applied: after an expiry the sector is left paused by it, the no-session
     * hold then finds the clock already stopped and applies nothing, and without this claim nothing
     * would remember whose pause it is. That is the live path that stranded a rejoined session paused
     * with {@code hostIntent=true} and no player able to say why.
     *
     * <p>A clock that is <em>already</em> paused when the window opens is deliberately not claimed:
     * that pause belongs to the player (or to vanilla), and coop must not release what it did not
     * take.
     */
    private void claimCoopPauseHoldForReconnect() {
        if (coopHoldPaused) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.isPaused()) {
                return;
            }
            coopHoldPaused = true;
        } catch (RuntimeException | LinkageError ex) {
            // No sector to hold; the window still runs, there is just no clock to own.
        }
    }

    /**
     * Phase 11 shared pause. Dispatches by role each frame while the session is active:
     * <ul>
     *   <li><b>Host:</b> capture the host's own (vanilla) pause edges as {@code hostPauseIntent},
     *   compute {@code effectivePaused} as the OR of host/guest/combat intents, and apply it to the
     *   sector clock. The Phase 7 {@code TIME_SNAPSHOT} then carries that pause to the guest.</li>
     *   <li><b>Guest:</b> derive the local intent from any open vanilla-blocking screen (plus the
     *   pause-key intent flipped by {@code CoopCampaignInputBlocker}) and forward it to the host via
     *   {@code PAUSE_INTENT} when it changes. The guest never drives {@code setPaused} from its own
     *   intent; its clock follows the host snapshot.</li>
     * </ul>
     */
    private void syncSharedPause() {
        // Phase 21 gate: while the lobby is open the shared-pause machinery stays parked. The clock
        // is held by the owned hold above, and running the intent exchange here would let the guest's
        // own lobby dialog (a blocking screen) publish a PAUSE_INTENT for a world nobody is playing
        // yet. resetSharedPauseState() is safe to reach every lobby frame: it early-returns as soon
        // as there is nothing to clear, and it sends nothing in any case.
        if (!isSessionPlayable()) {
            resetSharedPauseState();
            return;
        }
        if (service.role() == CoopConnectionRole.HOST) {
            syncHostSharedPause();
        } else if (service.role() == CoopConnectionRole.GUEST) {
            // The guest's clock is the host snapshot's to drive; all the release does here is stop
            // this pump from re-asserting the hold (see consumeCoopHoldRelease).
            consumeCoopHoldRelease();
            syncGuestSharedPauseIntent();
        }
    }

    private void syncHostSharedPause() {
        SectorAPI sector;
        try {
            sector = Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return;
        }
        if (sector == null) {
            return;
        }
        try {
            boolean observed = sector.isPaused();
            // Phase 20 live QA (F2): the clock may still be paused by the pump's own no-session hold,
            // and that pause belongs to coop, not to the host player. Consumed here, on the first
            // active frame, because this is the only place that decides what the pause means.
            boolean releasedCoopHold = consumeCoopHoldRelease();
            if (!hostSharedPauseInitialized) {
                // First active frame: seed the host's intent from the current clock state rather than
                // treating it as an edge — unless what we are looking at is our own hold, in which
                // case seeding it would turn "waiting for the guest" into a permanent host pause that
                // only a key press could clear. Anything the player actually asserted during the hold
                // (a pre-hold pause, a vanilla auto-pause) is already in hostPauseIntent or is a
                // pause the hold never claimed, so it survives either way.
                //
                // coopHoldPaused is read as well as the release, because the release can be deferred:
                // consumeCoopHoldRelease refuses while a reconnect window still owns the clock, and on
                // that frame the pause on screen is just as much coop's as it is on the frame the hold
                // ends (Phase 21 red-team blocker 1).
                //
                // By design, a pause the *host player* pressed while the lobby was up is dropped on
                // the release frame. The pause key is consumed by CoopHostPauseInputListener and
                // routed into a shared-pause path that does not run until the session is playable, so
                // there is nothing left to seed from; the host presses it again on a live world. The
                // alternative -- seeding true -- is the F2 latch, and a session stuck paused with no
                // player able to say why is far worse than a lost keystroke.
                pauseCoordinator.setHostPauseIntent(
                        observed && !releasedCoopHold && !coopHoldPaused);
                hostSharedPauseInitialized = true;
            } else if (observed != hostEffectivePauseApplied) {
                // The clock changed without us setting it AND not via the pause key (that is consumed
                // by CoopHostPauseInputListener and routed to onHostPauseKey). So this is vanilla
                // auto-pause (combat/messages); treat it as the host's own pause intent.
                pauseCoordinator.setHostPauseIntent(observed);
            }
            pauseCoordinator.setAllowGuestPause(optionsPolicy.appliedBool(
                    coop.config.CoopOptionsRegistry.ALLOW_GUEST_PAUSE));
            pauseCoordinator.setLiveWorldInCombat(
                    optionsPolicy.appliedBool(coop.config.CoopOptionsRegistry.LIVE_WORLD_IN_COMBAT));
            boolean effective = pauseCoordinator.effectivePaused();
            if (observed != effective) {
                sector.setPaused(effective);
            }
            hostEffectivePauseApplied = effective;
            // Record what the host clock now shows so the host pause key resolves against it.
            pauseCoordinator.setObservedPaused(effective);
            // Phase 25: drive the host's fastForward field from the coordinator (any player may toggle).
            boolean desiredFf = fastForwardLock.isAvailable() && pauseCoordinator.effectiveFastForward();
            if (!fastForwardLock.isAvailable() && pauseCoordinator.effectiveFastForward()) {
                pauseCoordinator.setEffectiveFastForward(false);
            }
            if (fastForwardLock.isAvailable()) {
                fastForwardLock.writeFastForward(desiredFf);
            }
            pauseCoordinator.setObservedFastForward(desiredFf);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply host shared pause", ex);
        }
    }

    private void syncGuestSharedPauseIntent() {
        if (!service.isConnected()) {
            return;
        }
        // Screen pause: a level forwarded only when it changes (open/close of a blocking screen).
        try {
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            // The coop views the player opens to WATCH or TALK do not pause the shared world: chat is
            // a chat, and the intel page is a reading screen. Both are interaction dialogs, so they
            // are subtracted from the menu term rather than added anywhere.
            boolean coopViewOpen = chatDialogs.isShown()
                    || CoopIntelPages.visibleNow(System.currentTimeMillis());
            boolean dialogOrMenu = ui != null && isBlockingDialogOrMenuOpen(ui) && !coopViewOpen;
            // The campaign map is a core tab but not a pause: vanilla keeps time running behind it,
            // and a guest glancing at the map should not stop the partner's galaxy.
            boolean coreTab = ui != null && isPauseWorthyCoreTabOpen(ui);
            boolean anyCoreTab = ui != null && isCoreTabOpen(ui);
            if (!anyCoreTab) {
                // Phase 28 M2, the NEXT_SCREEN_TOGGLE boundary. No core tab is open, so a flip that
                // arrived while one WAS open takes effect now - before the next open, and never
                // underneath one. This is the whole of "a flip does not yank the pause out from
                // under a screen the guest already has open".
                //
                // Core tabs only, not "nothing at all is open": the core tabs are the only thing
                // this key governs. Waiting for an interaction dialog to close as well would park
                // the boundary behind a docked-station conversation that can run for minutes, and
                // that dialog pauses regardless of the option - so crossing the boundary underneath
                // it changes nothing the player can see.
                optionsPolicy.advanceBoundary(coop.config.CoopOptionsRegistry.PAUSE_ON_GUEST_SCREENS);
            }
            // The two hardwired intents are not negotiable: an interaction dialog pauses because the
            // Phase 12 market model trades against open-time state (correctness, not comfort), and
            // the in-game menu pauses because the player has left the game. Only the core tabs -
            // map/fleet/character/refit/cargo/intel, all local-only views - are behind the policy.
            // The bridge lever rides the same level as a screen (Phase 30). Without it the verb only
            // flipped the coordinator's latch and this line recomputed it from the real UI on the
            // very next frame, so a scripted "pause" on the guest was a no-op that reported success.
            boolean screenOpen = bridgePauseIntent || dialogOrMenu || (coreTab && optionsPolicy.appliedBool(
                    coop.config.CoopOptionsRegistry.PAUSE_ON_GUEST_SCREENS));
            boolean changed = pauseCoordinator.updateGuestScreenLevel(screenOpen);
            // Phase 31: the level is repeated until the host has it, not only when it flips. One lost
            // "closed" used to leave the host paused forever with nothing on either screen to explain
            // it; a repeat a second makes the host's idempotent apply heal any desync within a second,
            // and a repeat is also the guest's heartbeat - the host drops an abandoned screen pause
            // after ten seconds of silence, and this is what keeps a live guest from looking dead.
            long now = clockMillis.getAsLong();
            if (changed || pauseCoordinator.guestScreenIntentDue(now)) {
                PauseExplanation why = describeGuestPause();
                pauseCoordinator.markGuestScreenLevelSent(now);
                sendPauseIntent(CoopMessages.PauseSource.SCREEN, screenOpen, why.reason(), why.target(),
                        why.place());
            }
        } catch (RuntimeException | LinkageError ex) {
            // No sector / UI yet; leave the screen level as-is.
        }
        // Manual pause: forwarded on every key press (resolved against the observed pause state) so a
        // host force-clear can never leave the two out of sync.
        if (pauseCoordinator.consumeGuestKeyPress()) {
            boolean allowed = optionsPolicy.appliedBool(coop.config.CoopOptionsRegistry.ALLOW_GUEST_PAUSE);
            if (!allowed) {
                coop.ui.CoopFeed.post("Coop: Host has disabled manual guest pause.", null);
            }
            sendPauseIntent(CoopMessages.PauseSource.KEY, pauseCoordinator.desiredKeyPause(),
                    CoopMessages.PauseReason.KEY, "");
        }
        // Phase 25: guest Shift press toggles global fast-forward immediately.
        if (pauseCoordinator.consumeGuestFastForwardKeyPress()) {
            sendFfIntent(pauseCoordinator.desiredFastForward());
        }
    }

    private void sendFfIntent(boolean fastForward) {
        CoopMessages.Message message = CoopMessages.ffIntent(
                sessionState.sessionId(),
                service.nextSeq(),
                clockMillis.getAsLong(),
                fastForward,
                pauseCoordinator.nextLocalSeq());
        service.send(message);
        log("outbound", message);
    }

    /**
     * Puts one pause intent on the wire, with the optional explanation of WHY when the caller has one.
     *
     * <p>An intent whose reason is {@code NONE} and whose target is blank is built by the shipped
     * single-argument codec path, so it is byte-for-byte the frame the protocol has always sent: the
     * explanation is an addition, never a replacement.
     */
    private void sendPauseIntent(CoopMessages.PauseSource source, boolean paused,
                                 CoopMessages.PauseReason reason, String target) {
        sendPauseIntent(source, paused, reason, target, null);
    }

    /** R8.5: the same intent with the holder's location token; see {@link CoopPausePlace}. */
    private void sendPauseIntent(CoopMessages.PauseSource source, boolean paused,
                                 CoopMessages.PauseReason reason, String target, String place) {
        CoopMessages.Message message = CoopMessages.pauseIntent(
                sessionState.sessionId(),
                service.nextSeq(),
                clockMillis.getAsLong(),
                source,
                paused,
                pauseCoordinator.nextLocalSeq(),
                reason,
                target,
                place);
        service.send(message);
        log("outbound", message);
    }

    /** What the guest is looking at, as the {@code PAUSE_INTENT} explanation: reason plus named target. */
    private record PauseExplanation(CoopMessages.PauseReason reason, String target, String place) {
        static PauseExplanation none() {
            return new PauseExplanation(CoopMessages.PauseReason.NONE, "", "");
        }
    }

    /**
     * Describes the screen the guest is holding the world still with, at the moment the intent is set.
     *
     * <p>Best-effort by design: this rides a cosmetic field, and a campaign battle whose fleet query
     * throws must cost the explanation, never the pause itself. Order matches what the player would
     * say out loud — a fight first, then the conversation or market they have open, then the menu,
     * then the core tab.
     *
     * <p>R8.5 adds the location to every answer, including the ones with no reason: a screen the
     * engine will not name still leaves "Артур · Al Gebbar" as the answer to "where is he".
     */
    private static PauseExplanation describeGuestPause() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return PauseExplanation.none();
            }
            com.fs.starfarer.api.campaign.CampaignUIAPI ui = sector.getCampaignUI();
            String opponent = "";
            try {
                opponent = battleOpponentName(sector.getPlayerFleet());
            } catch (RuntimeException | LinkageError ignored) {
                // No fleet to ask, or no battle: the dialog/menu/tab below is the answer instead.
            }
            com.fs.starfarer.api.campaign.InteractionDialogAPI dialog =
                    ui == null ? null : ui.getCurrentInteractionDialog();
            com.fs.starfarer.api.campaign.econ.MarketAPI dockedMarket = null;
            if (dialog != null) {
                com.fs.starfarer.api.campaign.SectorEntityToken target = dialog.getInteractionTarget();
                dockedMarket = target == null ? null : target.getMarket();
            }
            String place = pausePlace(dockedMarket, sector.getPlayerFleet());
            if (!opponent.isEmpty()) {
                return new PauseExplanation(CoopMessages.PauseReason.COMBAT, opponent, place);
            }
            if (dialog != null) {
                // A docked market dialog is a trade screen to the player, and saying "торговля со
                // станцией «Jangala»" is more use than "диалог с «Jangala»".
                if (dockedMarket != null && dockedMarket.getName() != null
                        && !dockedMarket.getName().trim().isEmpty()) {
                    return new PauseExplanation(CoopMessages.PauseReason.TRADE,
                            dockedMarket.getName().trim(), place);
                }
                com.fs.starfarer.api.campaign.SectorEntityToken target = dialog.getInteractionTarget();
                String name = target == null || target.getName() == null ? "" : target.getName().trim();
                return new PauseExplanation(CoopMessages.PauseReason.DIALOG, name, place);
            }
            if (ui != null && ui.isShowingMenu()) {
                return new PauseExplanation(CoopMessages.PauseReason.SCREEN, "MENU", place);
            }
            com.fs.starfarer.api.campaign.CoreUITabId tab = ui == null ? null : ui.getCurrentCoreTab();
            if (tab != null) {
                return new PauseExplanation(CoopMessages.PauseReason.SCREEN, tab.name(), place);
            }
            // No reason the engine can name, but the place is still true and is the whole answer
            // R8.5 asks for: "Пауза · клиент Артур · Al Gebbar".
            if (!place.isEmpty()) {
                return new PauseExplanation(CoopMessages.PauseReason.NONE, "", place);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A description that cannot be read is not a reason to lose the pause.
        }
        return PauseExplanation.none();
    }

    /**
     * R8.5: the holder's location as a wire token. A docked market wins over the system, because
     * "станция «Кумовская верфь»" is a better answer than the name of the system it orbits; then
     * hyperspace, which is its own place; then the system name.
     *
     * <p>Returns {@code ""} when nothing readable is available, never a guessed name.
     */
    private static String pausePlace(com.fs.starfarer.api.campaign.econ.MarketAPI dockedMarket,
                                     com.fs.starfarer.api.campaign.CampaignFleetAPI fleet) {
        try {
            if (dockedMarket != null && dockedMarket.getName() != null
                    && !dockedMarket.getName().trim().isEmpty()) {
                return CoopPausePlace.station(dockedMarket.getName().trim()).toWire();
            }
            com.fs.starfarer.api.campaign.LocationAPI location =
                    fleet == null ? null : fleet.getContainingLocation();
            if (location == null) {
                return "";
            }
            if (location.isHyperspace()) {
                return CoopPausePlace.hyperspace().toWire();
            }
            String name = location.getName();
            return name == null || name.trim().isEmpty()
                    ? "" : CoopPausePlace.system(name.trim()).toWire();
        } catch (RuntimeException | LinkageError ignored) {
            return "";
        }
    }

    /**
     * The local player's location token, for the host's own pause banner. The same capture as the
     * guest side, minus the docked-market case: a host holding the pause manually or in combat has
     * no interaction dialog to read a station from, and its system or hyperspace is the honest answer.
     */
    private static String localPausePlace() {
        try {
            SectorAPI sector = Global.getSector();
            return sector == null ? "" : pausePlace(null, sector.getPlayerFleet());
        } catch (RuntimeException | LinkageError ignored) {
            return "";
        }
    }

    /** The name of the fleet the local player is fighting, or {@code ""} when not in a battle. */
    private static String battleOpponentName(com.fs.starfarer.api.campaign.CampaignFleetAPI fleet) {
        try {
            com.fs.starfarer.api.campaign.BattleAPI battle = fleet == null ? null : fleet.getBattle();
            if (battle == null) {
                return "";
            }
            java.util.List<com.fs.starfarer.api.campaign.CampaignFleetAPI> others =
                    battle.getOtherSideFor(fleet);
            if (others == null) {
                return "";
            }
            for (com.fs.starfarer.api.campaign.CampaignFleetAPI other : others) {
                if (other != null && other.getName() != null && !other.getName().trim().isEmpty()) {
                    return other.getName().trim();
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // No battle, or an engine that will not answer: the caller falls back to the dialog.
        }
        return "";
    }

    /**
     * The full predicate: every vanilla screen that takes the keyboard away from the campaign.
     *
     * <p><b>Still the whole thing, deliberately.</b> Phase 28 split the shared-pause intent into two
     * terms so {@code coop.pauseOnGuestScreens} can drop the core-tab half, but the guest input
     * blocker's suspend logic ({@code syncGuestInputBlocker}) must keep using all of it: what it
     * asks is "does a screen own the keyboard", which is true whatever the pause policy says. Wiring
     * the option in here instead would trap the guest inside its own dialogs the moment the world
     * was allowed to keep running - the exact failure the suspend logic exists to prevent.
     */
    private static boolean isVanillaBlockingScreenOpen(SectorAPI sector) {
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) {
            return false;
        }
        return isBlockingDialogOrMenuOpen(ui) || isCoreTabOpen(ui);
    }

    /**
     * The half of the predicate that pauses the shared world no matter what the policy says: an
     * interaction dialog (Phase 12 market correctness) or the in-game menu.
     */
    private static boolean isBlockingDialogOrMenuOpen(CampaignUIAPI ui) {
        // Phase 28 review (decompiled CampaignState, 0.98a): opening a core tab from the button bar
        // sets the same dialogType field that isShowingDialog() reads, so a core tab alone reports
        // as "showing dialog". Subtract exactly that case, or coop.pauseOnGuestScreens=false could
        // never stop the guest's screen pause. Keyed on getCurrentInteractionDialog(): a docked
        // market dialog reports a core tab too, and that one must keep pausing (Phase 12 open-time
        // snapshot model). isVanillaBlockingScreenOpen keeps the full union, so the input blocker's
        // suspend logic is unaffected.
        boolean coreTabOnly = ui.getCurrentCoreTab() != null && ui.getCurrentInteractionDialog() == null;
        return (ui.isShowingDialog() && !coreTabOnly) || ui.isShowingMenu();
    }

    /**
     * The half {@code coop.pauseOnGuestScreens} governs: the vanilla core tabs
     * (map/fleet/character/refit/cargo/intel), all of them local-only views.
     */
    private static boolean isCoreTabOpen(CampaignUIAPI ui) {
        return ui.getCurrentCoreTab() != null;
    }

    /**
     * The core tabs that pause when {@code coop.pauseOnGuestScreens} is on. The campaign map is
     * excluded: vanilla runs time behind it, it is the one tab a player opens to look at the galaxy
     * rather than to manage it, and pausing on it froze the partner's world every time somebody
     * checked where they were.
     */
    private static boolean isPauseWorthyCoreTabOpen(CampaignUIAPI ui) {
        com.fs.starfarer.api.campaign.CoreUITabId tab = ui.getCurrentCoreTab();
        return tab != null && tab != com.fs.starfarer.api.campaign.CoreUITabId.MAP;
    }

    private void handlePauseIntent(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        // Phase 18 latency lever: the pause intent rides the same guest->host leg as the interaction
        // claim, so a faithful WAN simulation must delay both. Without this the guest's screen-pause
        // freezes the host within a TIME_SNAPSHOT cadence and the claim race is unreachable by hand
        // on localhost — the exact gap the lever exists to close. Same queue as the claims, so the
        // two release in receive order relative to each other, which is what a real link preserves.
        int delayMillis = CoopDebug.interactionClaimDelayMillis();
        if (delayMillis > 0 && queueDelayedGuestMessage(message, delayMillis)) {
            return;
        }
        applyPauseIntent(message);
    }

    private void applyPauseIntent(CoopMessages.Message message) {
        CoopMessages.Payload payload = CoopMessages.payload(message);
        CoopMessages.PauseSource source = CoopMessages.PauseSource.valueOf(
                payload.requiredString("source"));
        boolean paused = Boolean.parseBoolean(payload.requiredString("paused"));
        long intentSeq = payload.requiredLong("intentSeq");
        // Optional since the reason field exists: an older peer's frame, or one built with nothing to
        // explain, decodes as NONE with an empty target and behaves exactly as before.
        CoopMessages.PauseReason reason = CoopMessages.parsePauseReason(
                payload.optionalString("reason", ""));
        String target = payload.optionalString("target", "");
        // R8.5: optional location token; absent on every frame from a build that predates it.
        String where = payload.optionalString("where", "");
        boolean applied = source == CoopMessages.PauseSource.SCREEN
                ? pauseCoordinator.applyGuestScreenPauseIntent(
                        message.senderId(), paused, intentSeq,
                        // NONE is stored as no explanation at all: it is what an older peer's frame
                        // decodes to, and "NONE" would read as a reason in the HUD.
                        reason == CoopMessages.PauseReason.NONE ? "" : reason.name(), target, where)
                : pauseCoordinator.applyGuestKeyPauseToggle(message.senderId(), paused, intentSeq);
        if (applied) {
            CoopLog.info(CoopNetPump.class, "Coop guest pause intent applied source=" + source
                    + " paused=" + paused + " intentSeq=" + intentSeq
                    + (reason == CoopMessages.PauseReason.NONE ? "" : " reason=" + reason + " target=" + target)
                    + (where.isEmpty() ? "" : " where=" + where));
            // One feed line per CHANGE of who holds the pause and why — never one per message. Since
            // the guest repeats its screen level once a second, keying on the message would write a
            // line a second into the log; keying on the description writes one when the story changes.
            publishPauseChange(message.senderId());
        }
    }

    /**
     * Posts the current pause banner to the feed when it differs from the last one posted.
     *
     * <p>The banner is the signature: it already names the holder, the reason and the target, so two
     * consecutive heartbeats of the same pause produce the same string and therefore no line.
     */
    private void publishPauseChange(String senderId) {
        String line = pauseBannerLine(senderId);
        if (line.equals(lastPostedPauseBanner)) {
            return;
        }
        boolean wasPaused = !lastPostedPauseBanner.isEmpty();
        lastPostedPauseBanner = line;
        if (!line.isEmpty()) {
            coop.ui.CoopFeed.post(line, PAUSE_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
        } else if (wasPaused) {
            String partner = partnerNameForFeed(senderId);
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Coop: " + partner + " is back - the world runs again.",
                            "Coop: " + partner + " вернулся - мир идёт."),
                    null);
        }
    }



    /** A guest's display name for feed lines, falling back to a neutral label. */
    private static String partnerNameForFeed(String playerId) {
        try {
            for (coop.ui.CoopSessionIntelFeed.PlayerRow row : coop.ui.CoopSessionIntelFeed.players()) {
                if (row.playerId().equals(playerId)) {
                    return row.name();
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The roster is cosmetic here; a feed line must never break pause handling.
        }
        return coop.ui.CoopUiLang.tr("the other player", "партнёр");
    }

    // ---- Phase 31: who holds the pause, why, and how to get it back -------------------------------

    /**
     * The HUD's pause banner, or {@code ""} when nobody is holding the world still.
     *
     * <p>This is the answer to "the game is frozen and I cannot tell why": the holder, and what they
     * have open. It rides its own HUD row so the link line keeps its old wording; the two together
     * read "paused by guest's screen" over "Пауза · клиент Артур · бой с «Пиратский крейсер»".
     *
     * <p>Host side only, and that is a consequence of where the information lives: the reason arrives
     * on the guest's {@code PAUSE_INTENT}, which only the host receives. A guest reads the holder
     * from {@code TIME_SNAPSHOT.pausedBy} on the role line, as before.
     */
    public String pauseBannerLine() {
        return pauseBannerLine("");
    }

    /**
     * Same banner, but naming the fed-back holder from {@code senderId} when the caller is handling a
     * message from them (a guest with several guests connected). An empty id falls back to the roster.
     */
    private String pauseBannerLine(String senderId) {
        if (!isGameplaySessionActive() || !pauseCoordinator.effectivePaused()) {
            return "";
        }
        // A reconnect hold is the session's pause, not a player's: the status row already says
        // "guest disconnected, holding", and naming a player there would be a lie.
        if (pauseCoordinator.reconnectHold()) {
            return "";
        }
        String holder = hostPauseHolder();
        if (holder.isEmpty()) {
            return "";
        }
        boolean hostSide = CoopHudState.HOLDER_HOST.equals(holder)
                || CoopHudState.HOLDER_COMBAT.equals(holder);
        String name = "";
        if (!hostSide) {
            String id = senderId == null || senderId.isBlank()
                    ? pauseCoordinator.guestScreenSenderId() : senderId;
            if (id != null && !id.isBlank()) {
                String fromRoster = partnerNameForFeed(id);
                name = fromRoster == null ? "" : fromRoster.trim();
            }
            if (name.isEmpty()) {
                String remote = remoteDisplayName();
                name = remote == null ? "" : remote.trim();
            }
        }
        String author = hostSide
                ? coop.ui.CoopUiLang.tr("host", "хост")
                : name.isEmpty()
                        ? coop.ui.CoopUiLang.tr("guest", "клиент")
                        : coop.ui.CoopUiLang.tr("guest " + name, "клиент " + name);

        CoopMessages.PauseReason reason;
        String target = "";
        String where = "";
        switch (holder) {
            case CoopHudState.HOLDER_GUEST_SCREEN -> {
                reason = CoopMessages.parsePauseReason(pauseCoordinator.guestScreenReason());
                if (reason == CoopMessages.PauseReason.NONE) {
                    // An old peer's frame carries no reason: the source token is still the truth.
                    reason = CoopMessages.PauseReason.SCREEN;
                }
                target = pauseCoordinator.guestScreenTarget();
                where = pauseCoordinator.guestScreenPlace();
            }
            case CoopHudState.HOLDER_GUEST -> reason = CoopMessages.PauseReason.KEY;
            case CoopHudState.HOLDER_COMBAT -> {
                reason = CoopMessages.PauseReason.COMBAT;
                where = localPausePlace();
            }
            default -> reason = CoopMessages.PauseReason.NONE;
        }
        if (where.isEmpty() && hostSide) {
            // R8.5: the host's own manual pause has no dialog to read a station from, but the
            // system it sits in is still the answer to "where is he".
            where = localPausePlace();
        }
        return coop.ui.CoopSessionStatus.formatPauseBanner(author, reason, target,
                CoopPausePlace.fromWire(where), " · ");
    }

    /**
     * Whether the pause this client observes is being held by the OTHER side — which is the only case
     * the "release the partner's pause" control can act on.
     */
    public boolean isPauseHeldByPartner() {
        if (!isGameplaySessionActive() || !service.isConnected()) {
            return false;
        }
        if (service.role() == CoopConnectionRole.HOST) {
            return pauseCoordinator.guestScreenPauseIntent()
                    || (pauseCoordinator.allowGuestPause() && pauseCoordinator.guestKeyPauseIntent());
        }
        if (service.role() == CoopConnectionRole.GUEST) {
            String fromHost = latestTimeSnapshot == null ? "" : latestTimeSnapshot.pausedBy();
            return fromHost != null && fromHost.equals(CoopHudState.HOLDER_HOST);
        }
        return false;
    }

    /**
     * Drops the pause the partner is holding, from the Intel page's button.
     *
     * <p>On the host this clears the guests' screen and manual pause intents directly — the host is
     * the authority and does not need anyone's permission. On a guest it sends the manual-pause toggle
     * that already means "let the world run", which the host honours when {@code allowGuestPause} is
     * on. Neither can clear combat or the reconnect hold: those are correctness holds, not choices.
     *
     * @return true when something was actually released
     */
    public boolean releasePartnerPause() {
        if (!isGameplaySessionActive()) {
            return false;
        }
        if (service.role() == CoopConnectionRole.HOST) {
            boolean held = pauseCoordinator.guestScreenPauseIntent()
                    || (pauseCoordinator.allowGuestPause() && pauseCoordinator.guestKeyPauseIntent());
            if (!held) {
                return false;
            }
            pauseCoordinator.forceClearGuestScreenPauseIntent();
            pauseCoordinator.forceClearGuestKeyPauseIntent();
            CoopLog.info(CoopNetPump.class, "Coop host released the partner's pause from the intel page");
            publishPauseChange("");
            return true;
        }
        if (service.role() == CoopConnectionRole.GUEST && service.isConnected() && isPauseHeldByPartner()) {
            pauseCoordinator.recordGuestPauseKeyPress();
            CoopLog.info(CoopNetPump.class, "Coop guest asked the host to release the shared pause");
            return true;
        }
        return false;
    }

    /**
     * Host only: release a screen pause whose owner has stopped talking.
     *
     * <p>The heartbeat ({@link CoopSharedPauseCoordinator#SCREEN_INTENT_HEARTBEAT_MILLIS}) is what
     * makes silence meaningful: a live guest repeats its level once a second, so
     * {@link CoopSharedPauseCoordinator#ABANDONED_SCREEN_PAUSE_MILLIS} of silence means the screen is
     * not being held by anybody any more. Without this the world stayed frozen behind a screen whose
     * owner had already gone — and the reconnect grace window, which owns the clock in that case, is
     * not always what the player is looking at.
     */
    private void tickAbandonedGuestPause(long nowMillis) {
        if (service.role() != CoopConnectionRole.HOST
                || !isGameplaySessionActive()
                || !service.isConnected()
                || pauseCoordinator.reconnectHold()
                || !pauseCoordinator.guestScreenPauseIntent()) {
            return;
        }
        long silence = linkQuality.tcpSilenceMillis(nowMillis);
        if (!CoopSharedPauseCoordinator.shouldReleaseAbandonedScreenPause(true, silence)) {
            return;
        }
        pauseCoordinator.forceClearGuestScreenPauseIntent();
        lastPostedPauseBanner = "";
        CoopLog.warn(CoopNetPump.class, "Coop released an abandoned guest screen pause after "
                + silence + " ms of silence from the peer");
        coop.ui.CoopFeed.post(
                coop.ui.CoopUiLang.tr("Partner is not answering - the pause is released.",
                        "Партнёр не отвечает — пауза снята."),
                PAUSE_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
    }


    private void handleFfIntent(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        int delayMillis = CoopDebug.interactionClaimDelayMillis();
        if (delayMillis > 0 && queueDelayedGuestMessage(message, delayMillis)) {
            return;
        }
        applyFfIntent(message);
    }

    private void applyFfIntent(CoopMessages.Message message) {
        CoopMessages.Payload payload = CoopMessages.payload(message);
        boolean fastForward = Boolean.parseBoolean(payload.requiredString("fastForward"));
        long intentSeq = payload.requiredLong("intentSeq");
        if (pauseCoordinator.applyGuestFastForwardIntent(message.senderId(), fastForward, intentSeq)) {
            boolean desired = fastForwardLock.isAvailable() && pauseCoordinator.effectiveFastForward();
            if (fastForwardLock.isAvailable()) {
                fastForwardLock.writeFastForward(desired);
            }
            pauseCoordinator.setObservedFastForward(desired);
            nextTimeSnapshotAtMillis = 0L;
            CoopLog.info(CoopNetPump.class, "Coop guest fast-forward intent applied fastForward="
                    + desired + " intentSeq=" + intentSeq);
        }
    }

    private void installPreGameDropInResponder() {
        service.setPreGameLobbyResponder(new CoopNetService.PreGameLobbyResponder() {
            @Override
            public boolean verifyPassword(String password) {
                String expected = lobbyPassword == null ? "" : lobbyPassword.trim();
                String got = password == null ? "" : password.trim();
                return expected.isEmpty() || expected.equals(got);
            }

            @Override
            public CoopNetService.PreGameDropInPlan prepareJoin(String playerName) {
                return prepareJoin(playerName, "");
            }

            @Override
            public CoopNetService.PreGameDropInPlan prepareJoin(String playerName, String playerId) {
                String seed = "";
                try {
                    seed = sectorSeedStringSupplier.get();
                } catch (RuntimeException ignored) {
                }
                if (seed == null || seed.isBlank()) {
                    seed = CoopSeedSync.currentSectorSeedString();
                }
                String size = "normal";
                String age = "mixed";
                try {
                    size = coop.newgame.CoopWorldSettings.currentSectorSize();
                    age = coop.newgame.CoopWorldSettings.currentSectorAge();
                } catch (RuntimeException | LinkageError ignored) {
                }
                int port = service.boundPort();
                coop.ambient.CoopGuestVaultIndex.Pick vaultPick =
                        coop.ambient.CoopTitleScreenBridge.findPlayerSaveZip(playerName, playerId);
                byte[] personal = vaultPick.found()
                        ? coop.ambient.CoopTitleScreenBridge.loadPlayerSaveZipFor(playerName, playerId) : null;
                String hostSave = coop.ambient.CoopTitleScreenBridge.findLatestHostSaveDirPath();
                CoopLog.info(CoopNetPump.class, "Coop drop-in vault lookup for '" + playerName
                        + "' (id=" + playerId + "): "
                        + (vaultPick.found()
                                ? "serving own save " + vaultPick.key() + " (matchedBy="
                                        + vaultPick.matchedBy() + ")"
                                : "no own save [" + vaultPick.candidateSummary() + "]; "
                                        + vaultPick.reason()));
                CoopGuestSaveChoice.Choice choice = CoopGuestSaveChoice.choose(
                        personal != null && personal.length > 0,
                        hostSave != null && !hostSave.isEmpty());
                if (!choice.present()) {
                    CoopLog.warn(CoopNetPump.class, "Coop has no save to serve the dropping-in guest '"
                            + playerName + "': " + choice.reason() + "; it would join without this"
                            + " campaign's world");
                    return new CoopNetService.PreGameDropInPlan(seed, size, age, port, "", null, false);
                }
                if (choice.ownSave()) {
                    String saveName = "save_coop_"
                            + coop.ambient.CoopTitleScreenBridge.sanitizePlayerVaultKey(playerName);
                    return new CoopNetService.PreGameDropInPlan(seed, size, age, port, saveName, personal, true);
                }
                byte[] hostZip = coop.ambient.CoopTitleScreenBridge.packageSaveDirectoryAsZip(hostSave);
                if (hostZip == null || hostZip.length == 0) {
                    CoopLog.warn(CoopNetPump.class, "Coop could not package its own save at " + hostSave
                            + " to serve guest '" + playerName + "'; the guest joins without the host's"
                            + " campaign save");
                }
                return new CoopNetService.PreGameDropInPlan(
                        seed, size, age, port,
                        coop.ambient.CoopTitleScreenBridge.SHARED_SAVE_DIR_NAME, hostZip, false);
            }
        });
    }

    private void resetSharedPauseState() {
        if (pauseCoordinator.reconnectHold()) {
            // Phase 21 made this reachable with a hold standing: a peer that drops while the lobby is
            // still open opens a grace window AND parks the shared-pause machinery on the same frame.
            // The grace hold is the session's, not this frame's, and clearing it here would drop the
            // world's only pause in the middle of a reconnect.
            return;
        }
        // The bridge lever belongs to the session it was pulled in; carrying it across the edge would
        // pause the next one with nothing on screen to explain it.
        bridgePauseIntent = false;
        if (!hostSharedPauseInitialized
                && !pauseCoordinator.guestKeyPauseIntent()
                && !pauseCoordinator.guestScreenPauseIntent()
                && !pauseCoordinator.guestScreenLevel()
                && !pauseCoordinator.eitherInCombat()) {
            return;
        }
        pauseCoordinator.reset();
        hostSharedPauseInitialized = false;
        hostEffectivePauseApplied = false;
        // The feed signature belongs to the session that just ended; carrying it over would silence
        // the first pause line of the next one.
        lastPostedPauseBanner = "";
    }

    private void maybeApplyTimeSnapshot() {
        if (service.role() != CoopConnectionRole.GUEST
                || !isGameplaySessionActive()
                || latestTimeSnapshot == null) {
            return;
        }

        // While the guest has its own interaction dialog open, let vanilla own the local clock. A
        // docked station dialog auto-pauses but briefly advances to process core-tab transitions
        // (e.g. closing the Trade screen and repopulating "You decide to..." options). Coop forcing
        // sector.setPaused(true) every time vanilla tries to advance froze that transition: the
        // trade tab stayed open (getCurrentCoreTab()==CARGO) and the option list never came back.
        // The host still freezes meanwhile because the guest's screen-pause INTENT keeps the host
        // paused, so the two worlds don't drift; the guest re-syncs the moment the dialog closes.
        if (isGuestInteractionDialogOpen()) {
            return;
        }
        // Bannerlord-style live combat world: when the host enters tactical combat, let the guest
        // keep flying / docking / trading / fighting at 1x without forcing the host's paused snapshot.
        if (battleBridge.isRemoteBattleActive()
                && optionsPolicy.appliedBool(coop.config.CoopOptionsRegistry.LIVE_WORLD_IN_COMBAT)) {
            try {
                if (fastForwardLock.isAvailable()) {
                    fastForwardLock.writeFastForward(false);
                }
                pauseCoordinator.setObservedFastForward(false);
            } catch (RuntimeException | LinkageError ignored) {
            }
            return;
        }

        // Phase 7c: read the LOCAL pause state before applying the snapshot. The reconciler's
        // pause-agreement gate discards samples taken across a pause mirror edge (the two clocks are
        // legitimately running at different rates for those frames), and timeLock.apply() below is
        // exactly what closes that edge — reading after it would make the gate a no-op.
        boolean guestPausedAtMeasurement = isSectorPausedForStream();

        try {
            timeLock.apply(latestTimeSnapshot);
            // The guest's clock mirrors the host snapshot; record it so the guest pause key resolves
            // against the observed state instead of blindly toggling a private intent.
            pauseCoordinator.setObservedPaused(latestTimeSnapshot.paused());
            pauseCoordinator.setObservedFastForward(latestTimeSnapshot.fastForward());
            // The snapshot is re-applied every frame, but it is one measurement: feed it to the
            // reconciler once, or the ring fills at frame rate with one stale host stamp against an
            // advancing guest clock and the estimate biases negative by up to a snapshot interval.
            if (latestTimeSnapshot != lastReconciledTimeSnapshot) {
                lastReconciledTimeSnapshot = latestTimeSnapshot;
                if (!clockSessionAligned) {
                    clockSessionAligned = true;
                    CoopClockReconciler.ClockAlignmentResult aligned =
                            clockReconciler.alignOnSessionStart(latestTimeSnapshot.timestampMillis());
                    if (aligned != null) {
                        String hoursTxt = aligned.absGameHours() + " ч";
                        coop.ui.CoopFeed.post(aligned.wasAhead()
                                        ? coop.ui.CoopUiLang.tr(
                                                "Co-op: clock was " + aligned.absGameHours() + "h ahead of host — synced to host time.",
                                                "Кооп: при загрузке часы опережали хоста на " + hoursTxt + " — время выровнено по хосту.")
                                        : coop.ui.CoopUiLang.tr(
                                                "Co-op: clock was " + aligned.absGameHours() + "h behind host — synced to host time.",
                                                "Кооп: при загрузке часы отставали от хоста на " + hoursTxt + " — время выровнено по хосту."),
                                com.fs.starfarer.api.util.Misc.getHighlightColor(),
                                coop.ui.CoopFeed.Severity.IMPORTANT);
                        return;
                    }
                }
                clockReconciler.onSnapshot(latestTimeSnapshot.timestampMillis(),
                        latestTimeSnapshot.paused(), latestTimeSnapshot.fastForward(),
                        guestPausedAtMeasurement);
            }
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply coop time snapshot", ex);
        }
    }

    /**
     * Phase 7c frame entry, guest-only. Also owns the reconciler's two ring-invalidating edges: the
     * session edge (pre-session samples are meaningless) and the guest's interaction-dialog
     * open&rarr;closed edge (vanilla owned the local clock while the dialog was up, so every sample
     * taken before it is stale). The host never ticks: its clock is the authority.
     */
    private void tickClockReconciler(float amount) {
        boolean active = isGameplaySessionActive();
        if (active != clockReconcilerArmed) {
            clockReconcilerArmed = active;
            clockSessionAligned = false;
            clockReconciler.clearSamples();
            clockReconcilerDialogWasOpen = false;
        }
        if (!active || service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        boolean dialogOpen = isGuestInteractionDialogOpen();
        if (clockReconcilerDialogWasOpen && !dialogOpen) {
            clockReconciler.clearSamples();
        }
        clockReconcilerDialogWasOpen = dialogOpen;
        try {
            clockReconciler.tick(amount, isSectorPausedForStream());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to reconcile the guest campaign clock", ex);
        }
    }

    private boolean isGuestInteractionDialogOpen() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return false;
            }
            CampaignUIAPI ui = sector.getCampaignUI();
            return ui != null && ui.getCurrentInteractionDialog() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private void maybeSendTimeSnapshot() {
        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                || !peerProvenForOutbound() || !isGameplaySessionActive()) {
            return;
        }

        long now = clockMillis.getAsLong();
        if (now < nextTimeSnapshotAtMillis) {
            return;
        }

        try {
            CoopTimeLock.TimeSnapshot snapshot = timeLock.capture(now, hostPauseHolder());
            CoopMessages.Message message = CoopMessages.timeSnapshot(
                    sessionState.sessionId(),
                    service.nextSeq(),
                    snapshot.paused(),
                    snapshot.fastForward(),
                    snapshot.timestampMillis(),
                    snapshot.campaignDay(),
                    snapshot.sentAtMillis(),
                    snapshot.pausedBy());
            service.send(message);
            log("outbound", message);
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to capture coop time snapshot", ex);
        } finally {
            nextTimeSnapshotAtMillis = now + CoopTimeLock.SNAPSHOT_INTERVAL_MILLIS;
        }
    }

    private boolean shouldStreamFleet() {
        return service.role() != CoopConnectionRole.NONE
                && service.isConnected()
                && isGameplaySessionActive();
    }

    /**
     * Keeps the mirrors unengageable, every frame, regardless of traffic. The engine's battle gate is
     * {@code canBeEngaged()}, driven by the ~1 s {@code noCombat} fader; the mirror driving paths
     * deliberately do not touch it, so this pass is the whole shield. It runs while paused too
     * ({@link #runWhilePaused()} is true), which is required: the shield must hold across dialogs and
     * pauses.
     *
     * <p>{@code fleetMirror} — the remote <em>player's</em> mirror, present on host and guest alike —
     * is shielded unconditionally: that is the PvP block, and on the host it also keeps the guest's
     * mirror out of NPC battles. The guest's NPC mirrors get the same treatment except for the single
     * fleet the player has explicitly targeted, which is released so the encounter can open at all
     * (see {@link CoopFleetMirror#assertEngagementShield(Object)}).
     */
    private void assertMirrorEngagementShields() {
        // One clock read for the whole pass: the mirrors rate-limit their engine call against it (the
        // noEngaging fader lasts ~1 s, so refreshing it every frame per mirror was pure allocation).
        long now = clockMillis.getAsLong();
        // Release the shield ONLY for the exact fleet the local player clicked/targeted so clicking a
        // partner's mirror fleet can open CoopPartnerCommPlugin (Direct Trade & Comm Link), while
        // keeping every non-targeted mirror shielded against accidental engagement.
        ScreenTargets targets = screenTargets();
        fleetMirror.assertEngagementShield(targets.engagementTarget(), now);
        for (CoopFleetMirror extra : extraPlayerMirrors.values()) {
            extra.assertEngagementShield(targets.engagementTarget(), now);
        }
        // Phase 14b: the remote player's sensor identity has to be re-pinned every frame — the engine
        // rewrites sensor strength from the roster each frame and local terrain re-applies its own
        // detectability mods each frame. See CoopSensorSync.
        fleetMirror.assertSensorState();
        if (npcFleetRegistry.size() == 0) {
            // Host (or a guest before the first NPC_FLEET_SET): nothing further to shield.
            return;
        }
        npcFleetRegistry.assertEngagementShields(targets.engagementTarget(), now);
        // 2026-09-13: the other half of the same sector read. While a dialog IS open the registry
        // holds structural rebuilds of the mirror it opened on — a roster rebuilt underneath an open
        // encounter dialog reads 0% CR for every ship (see CoopFleetMirrorRegistry's class doc).
        npcFleetRegistry.noteDialogInteraction(targets.dialogTarget(), now);
        // Same frame, same clock read: post-battle freezes expire on wall time, not on the host
        // happening to send another NPC_FLEET_SET (it only sends one when its set hash changes, so
        // a lost BATTLE_RESULT used to freeze a mirror indefinitely).
        npcFleetRegistry.expirePendingReconcile(now);
    }

    /**
     * The local player's interaction target, split by whether a dialog owns the screen. Exactly one
     * of the two is ever non-null, and the split is the point:
     *
     * <ul>
     *   <li>{@code engagementTarget} — the fleet the player is <em>walking into</em>, which is what
     *       the engagement shield releases for. Null once a dialog is up: by then the encounter has
     *       been constructed and vanilla's {@code FleetInteractionDialogPluginImpl} — which never
     *       consults the fader — drives the battle, so the shield can go straight back up.</li>
     *   <li>{@code dialogTarget} — the fleet an <em>open</em> dialog is talking to, which is the
     *       window in which a mirror's roster must not be rebuilt underneath it.</li>
     * </ul>
     *
     * <p>Read here rather than in the mirrors or the registry so both stay engine-dumb, and read once
     * per frame rather than twice because this is on the per-frame path.
     */
    private record ScreenTargets(Object engagementTarget, Object dialogTarget) {
    }

    private static final ScreenTargets NO_SCREEN_TARGETS = new ScreenTargets(null, null);

    private ScreenTargets screenTargets() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return NO_SCREEN_TARGETS;
            }
            CampaignFleetAPI player = sector.getPlayerFleet();
            Object playerTarget = player == null ? null : player.getInteractionTarget();
            CampaignUIAPI ui = sector.getCampaignUI();
            InteractionDialogAPI dialog = ui == null ? null : ui.getCurrentInteractionDialog();
            boolean dialogOpen = ui != null && (ui.isShowingDialog() || dialog != null);
            if (!dialogOpen) {
                return new ScreenTargets(playerTarget, null);
            }
            // The dialog's own target first: the player fleet's is cleared on some exit paths while
            // the dialog is still up, and it is the dialog's reference that is showing the 0% CR.
            Object dialogTarget = dialog == null ? null : dialog.getInteractionTarget();
            return new ScreenTargets(null, dialogTarget == null ? playerTarget : dialogTarget);
        } catch (RuntimeException | LinkageError ex) {
            // Hot path, once per frame: an unreadable sector just means "no target this frame".
            return NO_SCREEN_TARGETS;
        }
    }

    private void syncFleetMirror() {
        // Red-team C6: before the teardown check, because a stuck roster is a live-session condition.
        maybeRequestFleetRoster();
        // Tear the mirror fleet down the moment the session is no longer streaming (disconnect,
        // reject, session end) so a stale AI fleet is never left behind in the world.
        if (!shouldStreamFleet()) {
            // Both halves of the roster split reset on the same edge (Phase 20 M4): a new session
            // owes the peer a fresh FLEET_ROSTER, and a cached roster from the last one would be
            // matched against ticks from a different fleet entirely. A resume re-sends FLEET_ROSTER
            // on its own, so resetting these on every link drop costs nothing extra.
            lastSentRosterHash = "";
            rosterCache.reset();
            for (coop.fleet.CoopRosterCache extraCache : extraRosterCaches.values()) {
                extraCache.reset();
            }
            nextRosterRequestAtMillis = 0L;
            if (!reconnect.active()) {
                if (fleetMirror.hasMirrorFleet()) {
                    fleetMirror.dispose();
                }
                for (CoopFleetMirror extra : extraPlayerMirrors.values()) {
                    if (extra.hasMirrorFleet()) {
                        extra.dispose();
                    }
                }
                extraPlayerMirrors.clear();
                extraRosterCaches.clear();
                lastGuestRosterPayloads.clear();
                peerPlayerNames.clear();
                guestReportedPhases.clear();
                guestReportedReadies.clear();
                guestReadyPendingIds.clear();
            }
        }
    }

    private void maybeSendFleetSnapshot() {
        if (!shouldStreamFleet()) {
            return;
        }
        if (!fleetSnapshotCadence.shouldSend(streamClock.gameTimeMillis(),
                clockMillis.getAsLong(), streamClock.isFrozen())) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            CoopFleetSnapshot snapshot = CoopFleetSnapshotFactory.captureLocalPlayer(
                    sector, sessionState.localPlayerId(), sessionState.localName());
            if (snapshot == null) {
                return;
            }
            // Reliable half first: a tick naming a roster the peer has never seen is held, so sending
            // the roster on the same frame the hash changes keeps that window to one round trip.
            maybeSendFleetRoster(snapshot);
            String datagram = datagramRedundancy.compose(
                    sessionToken(),
                    localSenderToken(),
                    CoopMessages.Type.FLEET_SNAPSHOT,
                    streamClock.nextEpoch(), streamClock.gameTimeMillis(),
                    CoopFleetSnapshot.Tick.of(snapshot).encode());
            sendStateDatagram(datagram);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to capture coop fleet snapshot", ex);
        }
    }

    /**
     * Phase 20 M4 roster split, send side: the immutable half of the local fleet goes out on reliable
     * TCP when it changes, and only then. "Changes" covers the session edges too, because
     * {@link #lastSentRosterHash} is cleared whenever this side stops streaming and on an accepted
     * resume — a returning peer has no roster and would otherwise hold its mirror until the local
     * player happened to gain or lose a ship.
     *
     * @return true when a roster went out (test seam)
     */
    boolean maybeSendFleetRoster(CoopFleetSnapshot snapshot) {
        if (snapshot == null || snapshot.fleetHash16().equals(lastSentRosterHash)) {
            return false;
        }
        CoopMessages.Message roster = CoopMessages.fleetRoster(sessionState.sessionId(),
                service.nextSeq(), clockMillis.getAsLong(),
                coop.fleet.CoopFleetRoster.of(snapshot).encode());
        service.send(roster);
        log("outbound", roster);
        lastSentRosterHash = snapshot.fleetHash16();
        CoopLog.info(CoopNetPump.class, "Coop sent FLEET_ROSTER ships=" + snapshot.members().size()
                + " fleetHash16=" + lastSentRosterHash);
        return true;
    }

    /** Host or guest: a peer's roster, cached until its hash changes (Phase 27: multi-guest relay). */
    private void handleFleetRoster(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            return;
        }
        String rawRoster;
        coop.fleet.CoopFleetRoster roster;
        try {
            rawRoster = CoopMessages.parseFleetRoster(message);
            roster = coop.fleet.CoopFleetRoster.decode(rawRoster);
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to decode coop FLEET_ROSTER", ex);
            return;
        }
        String peerId = roster.playerId();
        boolean knownPeer = peerId.equals(sessionState.remotePlayerId())
                || (service.role() == CoopConnectionRole.HOST && sessionState.hasGuest(peerId))
                || (service.role() == CoopConnectionRole.GUEST && peerPlayerNames.containsKey(peerId));
        if (!knownPeer) {
            return;
        }
        rosterCacheFor(peerId).accept(roster);
        if (service.role() == CoopConnectionRole.HOST) {
            lastGuestRosterPayloads.put(peerId, rawRoster);
        }
        CoopLog.info(CoopNetPump.class, "Coop cached FLEET_ROSTER from " + peerId
                + " ships=" + roster.members().size() + " fleetHash16=" + roster.fleetHash16());
        // Phase 27: host relays a guest's roster to all other connected guests so they render each other.
        if (service.role() == CoopConnectionRole.HOST && sessionState.guestCount() > 1) {
            CoopMessages.Message relayRoster = CoopMessages.fleetRoster(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), rawRoster);
            for (String otherGuestId : sessionState.guestIds()) {
                if (!otherGuestId.equals(peerId)) {
                    service.sendTo(otherGuestId, relayRoster);
                }
            }
        }
    }

    /**
     * Phase 7b: while a session is live BOTH roles run vanilla's toggle fast-forward mode and the
     * same {@code campaignSpeedupMult}; when it ends, the local client goes back to whatever the
     * player had. Two branches only — the lock tracks the was-enforcing edge itself.
     */
    private void syncFastForwardLock() {
        if (service.role() != CoopConnectionRole.NONE && isGameplaySessionActive()) {
            fastForwardLock.enforceSessionState();
        } else {
            fastForwardLock.restoreDefaultsIfEnforcing();
        }
    }

    // ---- Phase 17: fleet wipe --------------------------------------------------------------------

    /**
     * Wiped client: notice vanilla's respawn swapping the player fleet out from under us and tell the
     * partner. The mod builds none of the respawn — {@code CampaignState.showShuttleDialog()} already
     * hands back two ships, 80% of the credits, the officers, the skills and the reputation — this is
     * the notification the partner would otherwise never get.
     *
     * <p>The detection is reset whenever the session stops streaming, so a reconnect (or a session that
     * has not started yet) re-seeds the tracked reference instead of banner-ing on the first swap it
     * happens to see.
     */
    private void tickRespawnNotifier() {
        if (!shouldStreamFleet()) {
            respawnNotifier.reset();
            return;
        }
        CoopRespawnNotifier.Respawn respawn =
                respawnNotifier.onFrame(CoopRespawnNotifier.engineProbe(sectorOrNull()));
        if (respawn == null) {
            return;
        }
        String localPlayerId = sessionState.localPlayerId();
        if (localPlayerId == null) {
            return;
        }
        CoopLog.info(CoopNetPump.class, "Coop local fleet was destroyed; vanilla respawn placed it at "
                + (respawn.destinationName().isEmpty() ? "an unknown destination" : respawn.destinationName()));
        try {
            CoopMessages.Message message = CoopMessages.respawnPlayer(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    localPlayerId, respawn.destinationName());
            service.send(message);
            log("outbound", message);
            service.flushOutbound();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send RESPAWN_PLAYER", ex);
        }
    }

    /**
     * Red-team B4: tells the peer this process is about to stop pumping, and stamps the same
     * exemption locally. Flushed inline, because the stall starts as soon as this returns - a notice
     * sitting in the outbound queue while the engine writes a save is worth nothing.
     *
     * <p>Both roles send it; that is the whole point (see {@link CoopStallNotice}). It is separate
     * from {@code SAVE_CHECKPOINT}, whose semantics are untouched: that one orders a coordinated
     * autosave and stays host-only.
     */
    void sendStallNotice(String reason, long expectedMillis) {
        if (service.role() == CoopConnectionRole.NONE || !service.isConnected()
                || !isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.Message notice = CoopMessages.stallNotice(sessionState.sessionId(),
                    service.nextSeq(), clockMillis.getAsLong(), reason, expectedMillis);
            service.send(notice);
            log("outbound", notice);
            service.flushOutbound();
            // Our own silence measurement is about to be an artefact of our own stall as well.
            lastSaveCheckpointAtMillis = clockMillis.getAsLong();
            CoopLog.info(CoopNetPump.class, "Coop announced a local stall (" + reason + ", ~"
                    + expectedMillis + " ms) so the partner does not read it as a dead link");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send STALL_NOTICE", ex);
        }
    }

    /** Peer: it is about to go quiet on purpose. Same exemption stamp a SAVE_CHECKPOINT gives. */
    private void handleStallNotice(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            return;
        }
        lastSaveCheckpointAtMillis = clockMillis.getAsLong();
        CoopLog.info(CoopNetPump.class, "Coop partner announced a stall ("
                + CoopMessages.parseStallReason(message) + ", ~"
                + CoopMessages.parseStallExpectedMillis(message) + " ms); the link-death rule is"
                + " exempt for " + (CoopLinkQuality.DEATH_SAVE_EXEMPT_MILLIS / 1000L) + " s");
    }

    // ---- Phase 20 red-team C6: roster retry -------------------------------------------------------

    /** How often a stuck roster mismatch may ask the peer to re-send. */
    private static final long ROSTER_REQUEST_INTERVAL_MILLIS = 5_000L;

    /**
     * Asks the peer for its {@code FLEET_ROSTER} when the local cache has been stuck on a hash it
     * does not hold (red-team C6).
     *
     * <p>The send side only ever transmits a roster when {@code fleetHash16} changes, so a roster
     * that was dropped - rejected pre-session, lost to a frame that threw, refused by an outbound
     * queue - is never re-sent, and the receiving mirror holds its last roster until the peer happens
     * to gain or lose a ship. {@link coop.fleet.CoopRosterCache} already detects exactly that state
     * (5 s of ticks naming a roster it does not have); this turns the detection into a repair.
     */
    private void maybeRequestFleetRoster() {
        if (!isGameplaySessionActive() || !rosterCache.mismatchLogged()) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (now < nextRosterRequestAtMillis) {
            return;
        }
        nextRosterRequestAtMillis = now + ROSTER_REQUEST_INTERVAL_MILLIS;
        CoopMessages.Message request = CoopMessages.fleetRosterRequest(
                sessionState.sessionId(), service.nextSeq(), now);
        service.send(request);
        log("outbound", request);
        CoopLog.info(CoopNetPump.class, "Coop asked the partner to re-send its FLEET_ROSTER;"
                + " the local cache has been holding a stale roster");
    }

    /**
     * Peer: re-send the roster. Clearing the hash is the whole implementation - the ordinary send
     * path fires on the next fleet tick because it compares against this field.
     */
    private void handleFleetRosterRequest(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            return;
        }
        CoopLog.info(CoopNetPump.class, "Coop partner asked for a FLEET_ROSTER re-send;"
                + " forcing it on the next fleet tick");
        lastSentRosterHash = "";
    }

    /** Partner: banner the wipe, since the only other cue is the mirror teleporting across the sector. */
    private void handleRespawnPlayer(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.Payload payload = CoopMessages.payload(message);
            String playerId = payload.requiredString("playerId");
            String destination = payload.requiredString("destinationName");
            String name = playerId.equals(sessionState.remotePlayerId()) ? sessionState.remoteName() : null;
            if (name == null || name.isEmpty()) {
                name = "Remote player";
            }
            // ASCII only: no vanilla string in data/strings uses an em dash, so the campaign font is
            // not guaranteed to have the glyph and a missing one renders as a box.
            String banner = destination.isEmpty()
                    ? name + "'s fleet was destroyed - respawned elsewhere in the sector"
                    : name + "'s fleet was destroyed - respawned at " + destination;
            CoopLog.info(CoopNetPump.class, "Coop " + banner);
            SectorAPI sector = sectorOrNull();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) {
                ui.addMessage(banner);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply RESPAWN_PLAYER", ex);
        }
    }

    // ---- Phase 16: coordinated saves + guest snapshot -------------------------------------------

    /**
     * Guest &rarr; host, every {@link #GUEST_SNAPSHOT_INTERVAL_MILLIS}: the guest's own campaign state,
     * so the host always has something current to embed when it saves. The first send is due
     * immediately once the session is live, so a host that saves early still gets a real snapshot.
     */
    private void maybeSendGuestSnapshot() {
        if (service.role() != CoopConnectionRole.GUEST || !service.isConnected()
                || !peerProvenForOutbound() || !isGameplaySessionActive()) {
            return;
        }
        long now = clockMillis.getAsLong();
        if (now < nextGuestSnapshotAtMillis) {
            return;
        }
        try {
            CoopGuestSnapshot snapshot = CoopGuestSnapshotFactory.capture(
                    sectorOrNull(),
                    sessionState.sessionId(),
                    sessionState.localPlayerId(),
                    sessionState.localName(),
                    storedCampaignIdSupplier.get(),
                    sessionState.seedString(),
                    now);
            if (snapshot == null) {
                return;
            }
            CoopMessages.Message message = CoopMessages.guestSnapshot(
                    sessionState.sessionId(), service.nextSeq(), now, snapshot.encodeBody());
            service.send(message);
            log("outbound", message);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send the coop guest snapshot", ex);
        } finally {
            nextGuestSnapshotAtMillis = now + GUEST_SNAPSHOT_INTERVAL_MILLIS;
        }
    }

    /**
     * Item 2.3: records that the accepted guest should get its stored fleet back as soon as the
     * session is live, and pins the exact snapshot now.
     *
     * <p><b>Only that guest's own record, and a refusal says so.</b> The lookup is id-then-name
     * through {@link coop.save.CoopGuestSnapshotResolver}; the store no longer answers "whatever is
     * latest" for an id it does not know, because a guest without a personal save now loads the host's
     * save and asks with an id that need not be a key in it. A miss logs the reason and posts one feed
     * line rather than silently restoring nothing — or, worse, someone else's fleet.
     */
    private void armGuestSnapshotRestore(String playerId, String playerName) {
        if (playerId == null || playerId.trim().isEmpty()) {
            CoopLog.warn(CoopNetPump.class, "Coop accepted a guest with no player id, so no stored fleet"
                    + " could be looked up for it; nothing will be restored");
            return;
        }
        coop.save.CoopGuestSnapshotResolver.Match match =
                coop.save.CoopGuestSnapshotStore.findForRestore(
                        playerId, playerName, CoopSeedSync.currentCampaignId());
        if (!match.found()) {
            CoopLog.info(CoopNetPump.class, "Coop has no stored fleet for guest " + playerId
                    + " (name='" + (playerName == null ? "" : playerName.trim()) + "', reason="
                    + match.reason() + "); nothing is sent. A guest that joined with the host's shared"
                    + " save is given this mod's starter fleet by CoopModPlugin (never the host's ships);"
                    + " a guest with its own save keeps its own fleet");
            postFeed(FEED_GUEST_FLEET, clockMillis.getAsLong(),
                    coop.ui.CoopUiLang.tr(
                            "Co-op: no saved fleet for \"" + displayNameOf(playerId, playerName)
                                    + "\" in this campaign yet - if they joined with the host's save they"
                                    + " start with the mod's starter fleet; a guest with their own save"
                                    + " keeps their fleet.",
                            "Кооп: сохранённого флота игрока «" + displayNameOf(playerId, playerName)
                                    + "» в этой кампании пока нет - если он вошёл с сейвом хоста, он"
                                    + " начинает со стартового флота мода; гость со своим сейвом сохраняет"
                                    + " свой флот."),
                    FEED_WARN_COLOR);
            return;
        }
        pendingGuestRestorePlayerId = playerId.trim();
        pendingGuestRestoreSnapshot = match.snapshot();
        CoopLog.info(CoopNetPump.class, "Coop holding a guest fleet restore for " + playerId
                + " until the session is live (matchedBy=" + match.matchedBy()
                + " legacyKey=" + match.legacyKey() + ")");
    }

    /** The guest's lobby name, or its id when no name ever reached this side. */
    private String displayNameOf(String playerId, String playerName) {
        String name = playerName == null ? "" : playerName.trim();
        if (!name.isEmpty()) {
            return name;
        }
        String known = playerId == null ? "" : peerPlayerNames.get(playerId.trim());
        return known == null || known.isEmpty() ? "guest" : known;
    }

    /**
     * Host: sends the armed restore once, on the first live-session frame. Called right after the
     * inbound drain, so a LOBBY_ACCEPT sent this frame is already answered by a guest that is in
     * the campaign rather than on the lobby screen.
     */
    private void maybeSendGuestSnapshotRestore() {
        String playerId = pendingGuestRestorePlayerId;
        if (playerId == null) {
            return;
        }
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()
                || !service.isConnected()) {
            return;
        }
        pendingGuestRestorePlayerId = null;
        coop.save.CoopGuestSnapshot snapshot = pendingGuestRestoreSnapshot;
        pendingGuestRestoreSnapshot = null;
        if (snapshot == null) {
            CoopLog.warn(CoopNetPump.class, "Coop dropped a pending guest fleet restore for " + playerId
                    + ": no snapshot was pinned when the guest was accepted, so there is nothing to send");
            return;
        }
        try {
            CoopMessages.Message message = CoopMessages.guestSnapshotRestore(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    snapshot.encodeBody());
            service.send(message);
            log("outbound", message);
            CoopLog.info(CoopNetPump.class, "Coop sent the stored fleet restore to " + playerId
                    + " (" + snapshot.summary() + ")");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send GUEST_SNAPSHOT_RESTORE", ex);
        }
    }

    /** Host: hold the guest's latest state for the next {@code beforeGameSave()}. */
    private void handleGuestSnapshot(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        try {
            CoopGuestSnapshot snapshot = CoopGuestSnapshot.decodeBody(
                    CoopMessages.requiredPayloadString(message, "body"));
            CoopGuestSnapshotStore.publish(snapshot);
            // Phase 21 red-team item 12: the stats page's net-worth column is credits, and this is the
            // only place the guest's credits ever reach the host. Sampled from the snapshot cadence
            // rather than from the 1 Hz host sample, which has nothing to read them from.
            String guestId = sessionState.remotePlayerId();
            if (guestId != null && !guestId.isEmpty()) {
                sessionStats().noteNetWorth(guestId, (long) snapshot.getCredits());
            }
            if (CoopDebug.diagnosticsEnabled()) {
                CoopLog.info(CoopNetPump.class,
                        "Coop guest snapshot received: " + snapshot.summary());
            }
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply GUEST_SNAPSHOT", ex);
        }
    }

    /**
     * Host side of {@link CoopSaveCheckpoint}: puts a checkpoint on the wire and flushes it straight
     * away. The flush is load-bearing for the session-end checkpoint, which is sent moments before the
     * transport is torn down and would otherwise die in the outbound queue.
     */
    private boolean sendSaveCheckpoint(long checkpointId, String reason) {
        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                || !isGameplaySessionActive()) {
            return false;
        }
        try {
            CoopMessages.Message message = CoopMessages.saveCheckpoint(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    checkpointId, reason);
            service.send(message);
            log("outbound", message);
            service.flushOutbound();
            // Exemption (b) of the link-death rule: both processes stop to write a save around a
            // checkpoint, and a late-game sector save runs well past the 15 s silence threshold.
            lastSaveCheckpointAtMillis = clockMillis.getAsLong();
            // R8.3: the host's save is half of "оба сохранились". The session-end notice is not a
            // save — nothing was written on the way out — so it must not claim one.
            if (!CoopSaveCheckpoint.REASON_SESSION_END.equals(reason)) {
                noteLocalSaveCompleted(reason == null ? CoopSaveStatus.REASON_LOCAL_SAVE : reason);
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send SAVE_CHECKPOINT", ex);
            return false;
        }
    }

    private void handleSaveCheckpoint(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        try {
            // Same exemption stamp as the sender's: the guest is about to stop pumping to write its
            // own coordinated autosave, and so, right now, is the host.
            lastSaveCheckpointAtMillis = clockMillis.getAsLong();
            CoopMessages.Payload payload = CoopMessages.payload(message);
            saveCheckpoint.onCheckpointReceived(
                    payload.requiredLong("checkpointId"),
                    payload.requiredString("reason"),
                    clockMillis.getAsLong());
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply SAVE_CHECKPOINT", ex);
        }
    }

    /**
     * Guest &rarr; host (0.1.1): what became of the checkpoint the host ordered. Flushed inline for
     * the same reason the checkpoint itself is — the frames around a coordinated save are exactly
     * the frames where both processes stop pumping, and a report sitting in the outbound queue
     * behind a save is a report the host reads a second and a half late, if at all.
     *
     * @return true when the report reached the wire, which is what {@link CoopSaveCheckpoint} reads
     *         to decide whether it still owes one
     */
    private boolean sendSaveCheckpointResult(long checkpointId, String outcome, long waitedMillis) {
        if (service.role() != CoopConnectionRole.GUEST || !service.isConnected()
                || !peerProvenForOutbound() || !isGameplaySessionActive()) {
            return false;
        }
        try {
            CoopMessages.Message message = CoopMessages.saveCheckpointResult(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    checkpointId, outcome, waitedMillis);
            service.send(message);
            log("outbound", message);
            service.flushOutbound();
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send SAVE_CHECKPOINT_RESULT", ex);
            return false;
        }
    }

    /**
     * Host: the guest's answer to a checkpoint. Feed lines rather than a dialog — the coordinated
     * save is a background arrangement and none of the three outcomes is worth a modal — but they
     * are on the intel page's event log too (see {@link #postFeed}), which is where a host looks
     * afterwards to work out whether the two saves are paired.
     */
    private void handleSaveCheckpointResult(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        long checkpointId = CoopMessages.parseCheckpointResultId(message);
        String outcome = CoopMessages.parseCheckpointResultOutcome(message);
        long waited = CoopMessages.parseCheckpointResultWaitedMillis(message);
        long now = clockMillis.getAsLong();
        String name = remoteDisplayName();
        switch (outcome) {
            case CoopMessages.CHECKPOINT_RESULT_DEFERRED -> {
                CoopLog.info(CoopNetPump.class, "Coop save checkpoint " + checkpointId
                        + " is parked on the guest behind an open screen (" + waited
                        + " ms so far); it runs when the screen closes");
                postFeed(FEED_SAVE_DEFERRED, now, "Co-op: " + name + " has a screen open; their save"
                        + " will run when it closes.", FEED_WARN_COLOR);
            }
            case CoopMessages.CHECKPOINT_RESULT_SAVED -> {
                CoopLog.info(CoopNetPump.class, "Coop save checkpoint " + checkpointId
                        + " finally saved on the guest after " + waited + " ms behind a screen");
                postFeed(FEED_SAVE_CAUGHT_UP, now, "Co-op: " + name + "'s save caught up.",
                        FEED_GOOD_COLOR);
            }
            case CoopMessages.CHECKPOINT_RESULT_ABANDONED -> {
                CoopLog.warn(CoopNetPump.class, "Coop save checkpoint " + checkpointId
                        + " was never saved on the guest: a screen stayed open for " + waited
                        + " ms. The two saves are out of step until the next host save.");
                postFeed(FEED_SAVE_ABANDONED, now, "Co-op: " + name + " never saved for checkpoint "
                        + checkpointId + "; the two saves are out of step.", FEED_WARN_COLOR);
            }
            default -> CoopLog.warn(CoopNetPump.class, "Coop ignoring SAVE_CHECKPOINT_RESULT with an"
                    + " unknown outcome '" + outcome + "' for checkpoint " + checkpointId);
        }
    }

    // ---- R8.3: "both of us have saved" ------------------------------------------------------------

    /** Feed kinds for the three R8.3 lines; the per-kind rate limit keeps a save pair from spamming. */
    private static final String FEED_SAVE_LOCAL = "saveLocal";
    private static final String FEED_SAVE_REMOTE = "saveRemote";
    private static final String FEED_SAVE_BOTH = "saveBoth";

    /**
     * R8.3: this side has just completed a save — called from the host's checkpoint send and from the
     * guest's {@link #onLocalSaveCompleted()}.
     *
     * <p>The report goes out even when the round is already complete locally: the order of the two
     * saves is not fixed (a guest can press F5 first), and the peer is the only side that knows
     * whether its own half is in. Delivery failures are the sender's problem and are logged, never
     * turned into a UI error — the HUD simply keeps saying "waiting for the partner", which is true.
     */
    private void noteLocalSaveCompleted(String reason) {
        if (service.role() == CoopConnectionRole.NONE || !isGameplaySessionActive()) {
            return;
        }
        long now = clockMillis.getAsLong();
        long saveSeq = saveStatusModel.noteLocalSave(now);
        sendSaveStatus(saveSeq, reason);
        announceSaveStatus(now);
        CoopLog.info(CoopNetPump.class, "Coop local save status: seq=" + saveSeq
                + " reason=" + (reason == null ? "" : reason));
    }

    /**
     * Either direction: "my save finished". Flushed inline for the same reason the checkpoint is —
     * the frames around a save are exactly the frames where both processes stop pumping, and a
     * report sitting in the outbound queue behind a save is read a second and a half late.
     */
    private boolean sendSaveStatus(long saveSeq, String reason) {
        if (service.role() == CoopConnectionRole.NONE || !service.isConnected()
                || !isGameplaySessionActive() || sessionState.sessionId() == null) {
            return false;
        }
        try {
            long now = clockMillis.getAsLong();
            CoopMessages.Message message = CoopMessages.saveStatus(
                    sessionState.sessionId(), service.nextSeq(), now, saveSeq, now, reason);
            service.send(message);
            log("outbound", message);
            service.flushOutbound();
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to send SAVE_STATUS", ex);
            return false;
        }
    }

    /**
     * The partner's save report. A replayed sequence is dropped by the model itself (the message rides
     * the reliable one-shot path, so a socket replacement can deliver it twice), and the feed lines
     * are posted from the announcement the model hands back rather than from the message — one place
     * decides what a player is told.
     */
    private void handleSaveStatus(CoopMessages.Message message) {
        if (service.role() == CoopConnectionRole.NONE || !isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.SaveStatus status = CoopMessages.parseSaveStatus(message);
            if (status == null) {
                return;
            }
            long now = clockMillis.getAsLong();
            if (!saveStatusModel.noteRemoteSave(status.seq(), now)) {
                CoopLog.debug(CoopNetPump.class, "Coop ignoring a repeated save status seq="
                        + status.seq());
                return;
            }
            CoopLog.info(CoopNetPump.class, "Coop partner save status: seq=" + status.seq()
                    + " reason=" + status.reason() + " sentAt=" + status.atMillis());
            announceSaveStatus(now);
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply SAVE_STATUS", ex);
        }
    }

    /** Posts whatever the model says is owed: the side line that opened a round, then "both". */
    private void announceSaveStatus(long now) {
        CoopSaveStatus.Announcement announcement = saveStatusModel.take();
        if (!announcement.any()) {
            return;
        }
        if (announcement.localLine()) {
            postFeed(FEED_SAVE_LOCAL, now, CoopSaveStatus.feedLocalLine(), FEED_GOOD_COLOR);
        }
        if (announcement.partnerLine()) {
            postFeed(FEED_SAVE_REMOTE, now,
                    CoopSaveStatus.feedPartnerLine(remoteDisplayName()), FEED_GOOD_COLOR);
        }
        if (announcement.bothLine()) {
            postFeed(FEED_SAVE_BOTH, now, CoopSaveStatus.feedBothLine(), FEED_GOOD_COLOR);
            CoopLog.info(CoopNetPump.class,
                    "Coop both players have saved; it is safe to leave the session");
        }
    }

    /** R8.3: the HUD row's source. Immutable, so the renderer cannot see a half-updated pair. */
    public CoopSaveStatus.View saveStatus() {
        return saveStatusModel.view();
    }

    /**
     * R8.4: the text behind Intel &rarr; Coop Session &rarr; «Скопировать отчёт».
     *
     * <p>Every value comes from a live source: the build identity and the enabled-mod list from
     * {@link CoopHandshakeManifest#capture()} — the same manifest the handshake compares, so the
     * report can never disagree with what the session was admitted under — the session reading from
     * the pump itself, and the log tail from {@link coop.util.CoopLog}'s ring (the script sandbox
     * forbids reading {@code starsector.log} back). Formatting, truncation and secret scrubbing are
     * {@link coop.ui.CoopReport}'s, which is pure and unit-tested.
     *
     * <p>Called on a button press, from the UI thread: the manifest walk is the only expensive part
     * and it runs once, for a text the player explicitly asked for.
     */
    public String buildSessionReport() {
        String modVersion = "";
        String gitCommit = "";
        String gameVersion = "";
        java.util.List<coop.ui.CoopReport.ModLine> mods = new java.util.ArrayList<>();
        try {
            CoopHandshakeManifest manifest = CoopHandshakeManifest.capture();
            modVersion = manifest.coopBuildVersion();
            gitCommit = manifest.coopGitCommit();
            gameVersion = manifest.gameVersion();
            for (CoopHandshakeManifest.ModEntry entry : manifest.enabledMods()) {
                mods.add(new coop.ui.CoopReport.ModLine(entry.id(), entry.name(), entry.version()));
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop report could not read the build manifest", ex);
        }

        String roleText = service.role() == CoopConnectionRole.HOST ? "HOST"
                : service.role() == CoopConnectionRole.GUEST ? "GUEST" : "NONE";
        String stateText = "";
        try {
            stateText = hudState(false).status();
        } catch (RuntimeException | LinkageError ex) {
            stateText = "";
        }
        int peers = 0;
        try {
            peers = service.role() == CoopConnectionRole.HOST
                    ? sessionState.guests().size()
                    : (service.isConnected() ? 1 : 0);
        } catch (RuntimeException | LinkageError ex) {
            peers = 0;
        }
        boolean paused = false;
        SectorAPI sector = sectorOrNull();
        if (sector != null) {
            try {
                paused = sector.isPaused();
            } catch (RuntimeException | LinkageError ex) {
                paused = false;
            }
        }
        String pauseText = "";
        try {
            pauseText = pauseBannerLine();
        } catch (RuntimeException | LinkageError ex) {
            pauseText = "";
        }

        coop.ui.CoopReport.Session session = new coop.ui.CoopReport.Session(
                roleText, stateText, remoteDisplayName(), peers, paused, pauseText);
        return coop.ui.CoopReport.build(new coop.ui.CoopReport.Data(
                modVersion, gitCommit, gameVersion, mods, session,
                coop.util.CoopLog.recentLines(coop.util.CoopLog.RECENT_CAPACITY)));
    }

    /**
     * Called from {@code CoopModPlugin.afterGameSave()}: on a guest in an active session,
     * packages the just-written save directory and streams it to the host's per-name vault.
     */
    public void onLocalSaveCompleted() {
        // R8.3 first, and ahead of the vault-upload guards: "my save finished" is a fact the partner
        // needs even when the zip upload cannot happen (a link that just dropped, an unreadable save
        // folder), and it is the guest's only save-completion hook — manual F5 and the coordinated
        // autosave both land in afterGameSave, which calls this.
        if (service.role() == CoopConnectionRole.GUEST && isGameplaySessionActive()) {
            noteLocalSaveCompleted(CoopSaveStatus.REASON_LOCAL_SAVE);
        }
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()
                || !service.isConnected() || !peerProvenForOutbound()) {
            return;
        }
        try {
            String dirPath = coop.ambient.CoopTitleScreenBridge.findLatestLocalSaveDirPath();
            if (dirPath == null || dirPath.isEmpty()) {
                return;
            }
            byte[] zip = coop.ambient.CoopTitleScreenBridge.packageSaveDirectoryAsZip(dirPath);
            if (zip == null || zip.length == 0) {
                return;
            }
            String lobbyName = "";
            try {
                lobbyName = coop.ui.CoopInGameLauncherSession.shared().playerName();
            } catch (RuntimeException | LinkageError ignored) {
            }
            if (lobbyName == null || lobbyName.trim().isEmpty()) {
                lobbyName = sessionState.localName();
            }
            if (lobbyName == null || lobbyName.trim().isEmpty()) {
                // Same fallback the title-screen lobby uses on both roles: "User", never the role
                // literal - a guest's vault record under "Guest" would hide a later one under "User".
                lobbyName = "User";
            }
            int totalChunks = (zip.length + LIVE_SAVE_SYNC_CHUNK_BYTES - 1) / LIVE_SAVE_SYNC_CHUNK_BYTES;
            if (totalChunks <= 0 || totalChunks > LIVE_SAVE_SYNC_MAX_CHUNKS) {
                CoopLog.warn(CoopNetPump.class, "Skipping live guest save sync: save zip too large ("
                        + zip.length + " bytes, chunks=" + totalChunks + ")");
                return;
            }
            this.outboundSaveSyncZip = zip;
            this.outboundSaveSyncName = lobbyName.trim();
            this.outboundSaveSyncTransferId = nextSaveSyncTransferId++;
            this.outboundSaveSyncNextChunk = 0;
            this.outboundSaveSyncTotalChunks = totalChunks;
            CoopLog.info(CoopNetPump.class, "Coop queueing live personal save sync player="
                    + outboundSaveSyncName + " bytes=" + zip.length + " chunks=" + totalChunks);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to queue live guest save sync", ex);
        }
    }

    private void tickOutboundPlayerSaveSync() {
        byte[] zip = outboundSaveSyncZip;
        if (zip == null || service.role() != CoopConnectionRole.GUEST
                || !isGameplaySessionActive() || !service.isConnected() || !peerProvenForOutbound()) {
            return;
        }
        int sentThisFrame = 0;
        while (outboundSaveSyncNextChunk < outboundSaveSyncTotalChunks
                && sentThisFrame < LIVE_SAVE_SYNC_CHUNKS_PER_FRAME) {
            int idx = outboundSaveSyncNextChunk++;
            int start = idx * LIVE_SAVE_SYNC_CHUNK_BYTES;
            int len = Math.min(LIVE_SAVE_SYNC_CHUNK_BYTES, zip.length - start);
            byte[] slice = new byte[len];
            System.arraycopy(zip, start, slice, 0, len);
            String b64 = java.util.Base64.getEncoder().encodeToString(slice);
            CoopMessages.Message chunk = CoopMessages.playerSaveSync(
                    sessionState.sessionId(),
                    service.nextSeq(),
                    clockMillis.getAsLong(),
                    outboundSaveSyncName,
                    outboundSaveSyncTransferId,
                    idx,
                    outboundSaveSyncTotalChunks,
                    zip.length,
                    b64);
            service.send(chunk);
            sentThisFrame++;
        }
        if (outboundSaveSyncNextChunk >= outboundSaveSyncTotalChunks) {
            String syncedName = outboundSaveSyncName;
            outboundSaveSyncZip = null;
            outboundSaveSyncNextChunk = 0;
            outboundSaveSyncTotalChunks = 0;
            CoopLog.info(CoopNetPump.class, "Coop completed live personal save sync upload for " + syncedName);
            postFeed(FEED_SAVE_CAUGHT_UP, clockMillis.getAsLong(),
                    coop.ui.CoopUiLang.tr(
                            "Co-op: synced your save to host.",
                            "Кооп: ваш сейв синхронизирован с хостом."),
                    FEED_GOOD_COLOR);
        }
    }

    private void handlePlayerSaveSync(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        try {
            String sender = (message.senderId() == null || message.senderId().isBlank())
                    ? "guest" : message.senderId().trim();
            String playerName = CoopMessages.parsePlayerSaveSyncName(message);
            if (playerName.isBlank()) {
                playerName = remoteDisplayName();
            }
            long transferId = CoopMessages.parsePlayerSaveSyncTransferId(message);
            int idx = CoopMessages.parsePlayerSaveSyncChunkIndex(message);
            int totalChunks = CoopMessages.parsePlayerSaveSyncTotalChunks(message);
            int totalBytes = CoopMessages.parsePlayerSaveSyncTotalBytes(message);
            String b64 = CoopMessages.parsePlayerSaveSyncData(message);
            if (totalChunks <= 0 || totalChunks > LIVE_SAVE_SYNC_MAX_CHUNKS
                    || idx < 0 || idx >= totalChunks || totalBytes <= 0 || b64.isEmpty()) {
                return;
            }
            IncomingSaveSync sync = inboundSaveSyncs.get(sender);
            if (sync == null || sync.transferId != transferId || sync.chunks.length != totalChunks) {
                sync = new IncomingSaveSync(playerName, transferId, totalChunks);
                inboundSaveSyncs.put(sender, sync);
            }
            if (sync.chunks[idx] == null) {
                sync.chunks[idx] = java.util.Base64.getDecoder().decode(b64);
                sync.received++;
            }
            if (sync.received >= sync.chunks.length) {
                inboundSaveSyncs.remove(sender);
                int len = 0;
                for (byte[] ch : sync.chunks) {
                    if (ch == null) {
                        return;
                    }
                    len += ch.length;
                }
                byte[] assembled = new byte[len];
                int pos = 0;
                for (byte[] ch : sync.chunks) {
                    System.arraycopy(ch, 0, assembled, pos, ch.length);
                    pos += ch.length;
                }
                boolean stored = coop.ambient.CoopTitleScreenBridge.storePlayerSaveZip(sync.playerName, assembled);
                // Also key the same bytes by the uploader's install id: the id is stable across
                // renames, so a guest that later announces a different nickname can still be served
                // its own save when the launch names it (title-screen lobby HELLO carries the id).
                boolean idStored = !sender.trim().isEmpty()
                        && !sender.equalsIgnoreCase(sync.playerName)
                        && coop.ambient.CoopTitleScreenBridge.storePlayerSaveZip(sender, assembled);
                if (stored) {
                    CoopLog.info(CoopNetPump.class, "Coop stored live personal save in host vault player="
                            + sync.playerName + " bytes=" + assembled.length
                            + (idStored ? " (also keyed by install id " + sender + ")" : ""));
                    postFeed(FEED_SAVE_CAUGHT_UP, clockMillis.getAsLong(),
                            coop.ui.CoopUiLang.tr(
                                    "Co-op: saved backup for \"" + sync.playerName + "\" on host.",
                                    "Кооп: сейв игрока «" + sync.playerName + "» синхронизирован у хоста."),
                            FEED_GOOD_COLOR);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle PLAYER_SAVE_SYNC", ex);
        }
    }

    /** Guest: retry the parked coordinated autosave until a frame the engine will honour it. */
    private void tickSaveCheckpoint() {
        if (!saveCheckpoint.isAutosavePending()) {
            return;
        }
        if (service.role() != CoopConnectionRole.GUEST) {
            saveCheckpoint.cancel();
            return;
        }
        saveCheckpoint.tick(CoopSaveCheckpoint.engineTarget(sectorOrNull()), clockMillis.getAsLong());
    }

    // ---- 0.1.1: a deliberate quit, told rather than guessed ---------------------------------------

    /**
     * Starts and stops {@link CoopSessionLeaveWatchdog} on the session-active edge.
     *
     * <p>Same shape as {@link #tickClockReconciler}'s arming flag, and for the same reason: there is
     * no session-start callback, only a predicate that changes value on some frame.
     */
    private void tickSessionLeaveWatchdog() {
        boolean active = isGameplaySessionActive();
        if (active == leaveWatchdogArmed) {
            return;
        }
        leaveWatchdogArmed = active;
        try {
            if (leaveWatchdog != null) {
                leaveWatchdog.stop();
                leaveWatchdog = null;
            }
            if (active) {
                // A fresh one per session rather than a restarted one: the departure latch is what
                // stops a watchdog sending twice, and re-arming a latched instance would give the
                // next session a watchdog that can never fire.
                leaveWatchdog = new CoopSessionLeaveWatchdog(this::sendSessionLeaveInline);
                leaveWatchdog.start();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not " + (active ? "start" : "stop")
                    + " the session-leave watchdog; a quit to the menu will look like a dropped"
                    + " link to the partner", ex);
        }
    }

    /**
     * Tells the partner this player is leaving on purpose, written and flushed on the calling
     * thread. Public because {@code CoopModPlugin.onGameLoad} is the other producer: the watchdog
     * catches a quit to the title screen, {@code onGameLoad} catches loading a different save, and
     * whichever notices first is the only one that speaks.
     *
     * <p><b>Called off the campaign thread.</b> The watchdog's poll thread and a JVM shutdown hook
     * both reach this, so it touches the transport and the session record and nothing else — no
     * sector, no UI, no engine call of any kind. {@link CoopNetService#send} and
     * {@link CoopNetService#flushOutbound} take the transport's own lifecycle lock, which is what
     * makes an inline write from another thread safe; this is the same inline-flush path
     * {@link #sendStallNotice} uses from {@code beforeGameSave}.
     */
    public void sendSessionLeaveInline(String reason) {
        synchronized (this) {
            if (sessionLeaveSent) {
                return;
            }
            sessionLeaveSent = true;
        }
        try {
            if (service.role() == CoopConnectionRole.NONE || !service.isConnected()) {
                return;
            }
            CoopMessages.Message leave = CoopMessages.sessionLeave(sessionState.sessionId(),
                    service.nextSeq(), clockMillis.getAsLong(), reason);
            service.send(leave);
            // Same one-line wire trace every other sender writes, so a support log reads the same
            // way for this one. log() only touches statics and the role, which is safe off-thread.
            log("outbound", leave);
            service.flushOutbound();
            CoopLog.info(CoopNetPump.class, "Coop told the partner this player is leaving ("
                    + reason + "); no reconnect grace is owed on the far side");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not announce a deliberate departure", ex);
        }
    }

    /**
     * Peer: it left on purpose. Ends the session now, with an explanation, instead of letting the
     * silence run into a link-death verdict and then a full grace window held for somebody who is
     * standing at their title screen.
     *
     * <p>Two shapes, one outcome. If a grace window is already open — the pre-drop case, where the
     * leave was written just before the socket died and is read on the frame after the window opened
     * — {@link CoopReconnectCoordinator#end} runs the whole teardown through the listener, dialog
     * included. Otherwise the socket is still up and there is no window to close, so the same
     * teardown runs here: {@link #endSessionAfterDrop()} (which is where the unacknowledged-reliable
     * drain and the credit refunds live) and then the dialog.
     */
    /**
     * Host side: "I just loaded campaign X; follow me." Called from {@code CoopModPlugin.onGameLoad}
     * <em>before</em> the transport is shut down, because the load is what ends the session and the
     * notice has to leave on the socket that is still open. Sent once per load; the guest resolves
     * its own save for the campaign and is taken to the load screen.
     */
    public void notifyHostLoadedCampaign(String campaignId, String characterName, String saveDirName) {
        if (campaignId == null || campaignId.isBlank()) {
            return;
        }
        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()) {
            return;
        }
        try {
            CoopMessages.Message message = CoopMessages.sessionLoad(
                    sessionState.sessionId() == null ? "load" : sessionState.sessionId(),
                    service.nextSeq(), clockMillis.getAsLong(),
                    campaignId, characterName, saveDirName);
            service.send(message);
            service.flushOutbound();
            CoopLog.info(CoopNetPump.class, "Coop told the partner about the loaded campaign "
                    + campaignId + " (save=" + saveDirName + ") before tearing the session down");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not announce the loaded campaign", ex);
        }
    }

    /**
     * Guest side: the host loaded another campaign - bring up our own save of it.
     *
     * <p>R2c: this also arms {@link #sessionLoadReminder}. The picker is opened with the reason on
     * screen, but the player can close it, or it can fail to open at all, and then the one line that
     * said which save to load has already scrolled away while the session is dead. The nudge repeats
     * the two facts that matter - campaign and save - if the guest is still in its old campaign a
     * little later (see {@link #tickSessionLoadReminder}).
     */
    private void handleSessionLoad(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type()) || service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        try {
            CoopMessages.SessionLoad load = CoopMessages.parseSessionLoad(message);
            String local = storedCampaignIdSupplier.get();
            if (local != null && local.trim().equals(load.campaignId())) {
                CoopLog.info(CoopNetPump.class, "Coop load follow: already on campaign "
                        + load.campaignId() + "; nothing to do");
                sessionLoadReminder.clear();
                return;
            }
            // Resolved once, then used for both the notice and the nudge: the index read is the same
            // file either way, and the nudge has to name the same save the notice did.
            coop.save.CoopSaveIndexSchema.Row row =
                    coop.save.CoopSaveLoadSync.findLocalSave(load.campaignId());
            coop.save.CoopSaveLoadSync.openLoadFor(row, load.campaignId(), load.characterName());
            if (row == null) {
                // Nothing to load, so nothing to nudge about: the once-only "ask for the save" line
                // above is the whole of what can be said.
                sessionLoadReminder.clear();
            } else {
                sessionLoadReminder.arm(load.campaignId(),
                        coop.save.CoopSaveLoadSync.saveLabel(row), clockMillis.getAsLong());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle SESSION_LOAD", ex);
        }
    }

    /**
     * R2c fallback: posts the "load your save" nudge when the guest is still sitting in its old
     * campaign a while after {@code SESSION_LOAD}.
     *
     * <p>"Still ticking" is the test for "did not load": loading any campaign - the right one or a
     * wrong one - runs {@code CoopModPlugin.onGameLoad}, which tears this pump down. So the only way
     * this frame keeps running is that the player has not loaded yet.
     *
     * <p>The timing is {@link coop.save.CoopSessionLoadReminder}'s, and {@link #postFeed} holds the
     * same 30 s floor per kind, so a frame-by-frame call cannot spam the feed.
     */
    private void tickSessionLoadReminder(long now) {
        String line = sessionLoadReminder.dueText(now);
        if (line != null) {
            postFeed(FEED_SESSION_LOAD, now, line, FEED_WARN_COLOR);
            if (sessionLoadReminder.timedOut()) {
                // R2c timeout: the guest was told three times and is still in its old campaign, so
                // the session is over. Nothing more is said in the feed; the log keeps the fact.
                CoopLog.warn(CoopNetPump.class, "Coop load follow timed out: the partner never loaded"
                        + " campaign " + sessionLoadReminder.campaignId()
                        + " after " + coop.save.CoopSessionLoadReminder.MAX_NUDGES
                        + " notices; this side stays in its own campaign");
            }
        }
    }

    /** Test seam: the SESSION_LOAD nudge, so a test can see whether a message armed it. */
    coop.save.CoopSessionLoadReminder sessionLoadReminderForTests() {
        return sessionLoadReminder;
    }

    private void handleSessionLeave(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            return;
        }
        String reason = CoopMessages.parseSessionLeaveReason(message);
        long now = clockMillis.getAsLong();
        // R2: the host removed this player. The ending is the same one a partner quitting produces -
        // the session is over on this side - but the reason is known exactly, so it replaces the
        // "left the game" line instead of sitting next to it.
        boolean kicked = KICK_REASON.equalsIgnoreCase(reason == null ? "" : reason.trim());
        // Phase 27: in a multi-guest session, one guest leaving removes ONLY that guest and keeps
        // the session running for the host and remaining guests.
        if (service.role() == CoopConnectionRole.HOST && sessionState.guestCount() > 1
                && message.senderId() != null && sessionState.hasGuest(message.senderId())) {
            String departingId = message.senderId();
            String departingName = sessionState.guestDisplayName(departingId);
            removeSingleGuestFromHostSession(departingId, departingName, reason, now);
            return;
        }
        String name = remoteDisplayName();
        CoopLog.warn(CoopNetPump.class, "Coop partner left the game on purpose (" + reason
                + ") as " + service.role() + "; ending the session now rather than holding the world"
                + " for a reconnect that is not coming");
        if (kicked) {
            postFeed(FEED_KICKED, now, coop.ui.CoopUiLang.tr(
                    "Co-op: the host removed you from the session.",
                    "Кооп: хост исключил вас из сессии."), FEED_WARN_COLOR);
        } else {
            postFeed(FEED_PARTNER_LEFT, now, "Co-op: " + name + " left the game.", FEED_WARN_COLOR);
        }
        // Refuse the next drop edge only while this connection is still live. A queued pre-drop
        // leave reaches an already-open grace after its edge was consumed; retaining that latch
        // would incorrectly deny a later session's unrelated reconnect.
        partnerLeftDeliberately = !reconnect.active();
        if (reconnect.active()) {
            // The listener runs releaseReconnectHold, endSessionAfterDrop and the dialog.
            reconnect.end(CoopReconnectCoordinator.REASON_PARTNER_LEFT);
            stopDiallingAfterKick(kicked);
            return;
        }
        String correlationId = desyncCorrelationId();
        // Read before endSessionAfterDrop, exactly as ReconnectListener.onEnded does: that call
        // rewinds the session record and the correlation id goes with it.
        peerDroppedAfterLiveSession = false;
        service.setExpectedSessionToken(null);
        endSessionAfterDrop();
        noteDesync(kicked ? KICK_REASON : CoopReconnectCoordinator.REASON_PARTNER_LEFT,
                coop.ui.CoopDesyncReason.Source.SESSION_RESUME, correlationId);
        stopDiallingAfterKick(kicked);
    }

    /**
     * R2: a kicked guest stops dialling the host.
     *
     * <p>Without this the kick is undone a few hundred milliseconds later: the guest's connect loop is
     * independent of the session and retries every {@code 500 ms}, and the host it retries against is
     * a host that has already rewound its lobby to "waiting for a guest" - so the only thing standing
     * between a removed guest and its old seat is this stop. {@code stopReconnecting} keeps the role
     * and the HUD reading GUEST, so the feed line explaining the kick is not contradicted by a
     * vanished session; a manual rejoin from the menu re-arms the loop as it always did.
     *
     * <p>Only the guest half. A host that receives a {@code SESSION_LEAVE} has nothing to dial.
     */
    private void stopDiallingAfterKick(boolean kicked) {
        if (!kicked || service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        service.stopReconnecting(KICK_REASON);
    }

    /** Phase 27: removes one departing guest without interrupting the rest of a multi-guest session. */
    private void removeSingleGuestFromHostSession(String guestId, String guestName,
                                                  String reason, long now) {
        removeSingleGuestFromHostSession(guestId, guestName, reason, now, FEED_PARTNER_LEFT,
                "Co-op: " + guestName + " left the session.");
    }

    /**
     * The same removal, with the feed line the event deserves.
     *
     * <p>Split out for R2: a kicked guest leaves exactly the way a guest that pressed leave does -
     * same table, same mirrors, same promotion of the next primary - but telling the host "X left the
     * session" for a guest the host just removed would read as though the kick had failed.
     */
    private void removeSingleGuestFromHostSession(String guestId, String guestName, String reason,
                                                  long now, String feedKind, String feedLine) {
        boolean wasPrimary = guestId.equals(sessionState.remotePlayerId());
        sessionState.hostRemoveGuest(guestId);
        pauseCoordinator.removeGuest(guestId);
        // Phase 31: whatever banner that guest's pause put on the HUD is gone with them, and the
        // signature must not silence the next pause line the feed posts.
        lastPostedPauseBanner = "";
        interactionGate.releaseAllForPlayer(guestId);
        lobbyRoster.remove(guestId);
        peerPlayerNames.remove(guestId);
        guestReportedPhases.remove(guestId);
        guestReportedReadies.remove(guestId);
        guestReadyPendingIds.remove(guestId);
        extraRosterCaches.remove(guestId);
        lastGuestRosterPayloads.remove(guestId);
        coop.fleet.CoopGuestMirrorHandle.clearForPlayer(guestId);
        if (wasPrimary) {
            if (fleetMirror.hasMirrorFleet()) {
                fleetMirror.dispose();
            }
            rosterCache.reset();
            String nextPrimary = sessionState.remotePlayerId();
            if (nextPrimary != null) {
                CoopFleetMirror promoted = extraPlayerMirrors.remove(nextPrimary);
                if (promoted != null) {
                    fleetMirror = promoted;
                }
            }
        } else {
            CoopFleetMirror departingMirror = extraPlayerMirrors.remove(guestId);
            if (departingMirror != null && departingMirror.hasMirrorFleet()) {
                departingMirror.dispose();
            }
        }
        // R5-2 M2: a pilot that left must not keep a seat. Its ship goes back to the vanilla AI on
        // the authority's next frame; the pilots that stayed keep their streams and their ships.
        boolean wasLiveCombatPartner = guestId.equals(liveCombatSession.partnerPlayerId());
        liveCombatSession.removeClient(guestId);
        coop.combat.CoopBattleBridge.clearPartnerMirrorFleet(guestId);
        if (wasLiveCombatPartner) {
            String nextLiveCombatPartner = sessionState.remotePlayerId();
            if (nextLiveCombatPartner != null && !nextLiveCombatPartner.isBlank()
                    && liveCombatSession.clients().contains(nextLiveCombatPartner)) {
                // Unaddressed live-combat frames follow a pilot that is still in the battle.
                liveCombatSession.promotePartner(nextLiveCombatPartner,
                        sessionState.guestDisplayName(nextLiveCombatPartner));
            }
        }
        CoopLog.info(CoopNetPump.class, "Coop guest " + guestName + " (" + guestId
                + ") left multi-guest session (" + reason + "); " + sessionState.guestCount()
                + " guest(s) remain");
        postFeed(feedKind, now, feedLine, FEED_WARN_COLOR);
    }

    /**
     * The reason carried on the {@code SESSION_LEAVE} a kicked guest receives, and on the host's log
     * and feed lines. A wire string, so it is spelled once: the guest compares its own receive against
     * it to tell a kick from the host simply quitting.
     */
    public static final String KICK_REASON = "kicked by host";

    /**
     * R2: the host removes one guest from the session (Intel &rarr; Coop Session &rarr; Players).
     *
     * <p><b>Why a leave first, and a close second.</b> A closed socket alone tells the guest nothing
     * but "the link died" - it would sit through the reconnect grace, retry, and either walk back into
     * the lobby or read a bare disconnect. {@code SESSION_LEAVE} already carries a free-form reason
     * and the far side already renders it, so the guest is told <em>why</em> while its socket is still
     * up; the close follows on the same call. The flush between the two is load-bearing: closing a
     * link discards whatever is still queued on it, which is the same defect the terminal-stop linger
     * exists for.
     *
     * <p><b>Only that one link.</b> {@code service.sendTo} falls back to a broadcast when the id names
     * nobody, and a broadcast leave would end every other guest's session too - so the peer table is
     * asked first, and a row whose guest already lost its link is a no-op instead of a session-wide
     * kick.
     *
     * <p><b>What the rest of the session sees.</b> With other guests still connected the guest is
     * removed from the table and the session keeps running for everybody else; when it was the only
     * guest, the drop edge is told no reconnect grace is owed, so the host rewinds to "waiting for
     * guest" and keeps playing - the same shape a guest pressing leave produces.
     *
     * @param guestPlayerId the target's player id, never its display name
     * @return true when the transport actually detached that peer
     */
    public boolean kickGuest(String guestPlayerId) {
        if (service.role() != CoopConnectionRole.HOST || guestPlayerId == null) {
            return false;
        }
        String peerId = guestPlayerId.trim();
        if (peerId.isEmpty() || !sessionState.hasGuest(peerId)) {
            return false;
        }
        if (!service.isPeerAttached(peerId)) {
            CoopLog.info(CoopNetPump.class, "Coop kick ignored for " + peerId
                    + ": no live link is attached for that guest any more");
            return false;
        }
        long now = clockMillis.getAsLong();
        String name = sessionState.guestDisplayName(peerId);
        boolean othersRemain = hasOtherActiveGuest(peerId);
        String removalLine = coop.ui.CoopUiLang.tr(
                "Co-op: " + name + " was removed from the session.",
                "Кооп: " + name + " исключён из сессии.");
        CoopMessages.Message leave = CoopMessages.sessionLeave(sessionState.sessionId(),
                service.nextSeq(), now, KICK_REASON);
        service.sendTo(peerId, leave);
        log("outbound", leave);
        service.flushOutbound();
        // The drop edge reads this before it decides to hold a window: a kicked guest must not get
        // one, or their slot is held for the whole grace and their resume walks back in.
        kickedPeerIds.add(peerId);
        reconnect.resumePeer(peerId);
        if (othersRemain) {
            removeSingleGuestFromHostSession(peerId, name, KICK_REASON, now, FEED_KICKED, removalLine);
        }
        boolean dropped = service.dropGuest(peerId, KICK_REASON);
        if (!othersRemain) {
            // Only once the transport confirms it: a latch set for a kick that never happened would
            // deny the NEXT drop edge its grace window, which is a session ended over a link blip.
            // Set after the call and still before any frame runs, which is where the drop edge reads
            // it.
            partnerLeftDeliberately = dropped;
            if (dropped) {
                postFeed(FEED_KICKED, now, removalLine, FEED_WARN_COLOR);
            }
        }
        CoopLog.warn(CoopNetPump.class, "Coop host kicked guest " + name + " (" + peerId + "); "
                + (othersRemain ? sessionState.guestCount() + " guest(s) remain"
                        : "the lobby goes back to waiting for a guest"));
        return dropped;
    }

    /** R2: the host's guest table for the intel page's Players section; empty on the guest side. */
    private java.util.List<coop.ui.CoopSessionIntelFeed.PlayerRow> intelPlayerRows() {
        if (service.role() != CoopConnectionRole.HOST) {
            return java.util.List.of();
        }
        java.util.List<coop.ui.CoopSessionIntelFeed.PlayerRow> rows = new java.util.ArrayList<>();
        for (coop.session.CoopSessionState.PeerSession peer : sessionState.guests()) {
            rows.add(new coop.ui.CoopSessionIntelFeed.PlayerRow(peer.playerId(), peer.name()));
        }
        return rows;
    }

    private void drainFleetDatagrams() {
        String raw;
        while ((raw = service.pollDatagram()) != null) {
            ingestStateDatagram(raw);
        }
    }

    /**
     * The one apply path for a composed state datagram, whichever transport delivered it: UDP from
     * {@link #drainFleetDatagrams}, or a {@code STATE_DATAGRAM} TCP message while the Phase 20.1
     * fallback is on. Sharing it is the point — a fallback with its own parse/filter/apply code is a
     * second set of semantics that only runs on broken networks, i.e. the one place nobody tests.
     */
    private void ingestStateDatagram(String raw) {
        try {
            CoopMessages.Datagram datagram = CoopMessages.parseDatagram(raw);
            // Wiretap before the session filter and the watermark: a datagram this side decoded
            // but then discarded is exactly what a desync investigation wants to see. Dormant
            // unless -Dcoop.debug.wiretap=true / $coopWiretap.
            wiretap.recordReceive(raw, datagram);
            if (!sessionMatches(datagram.token())) {
                return;
            }
            // Red-team A6/A9: the sender check moved up here from applyFleetSnapshotSection, and it
            // now covers every datagram type rather than only FLEET_SNAPSHOT. Everything below this
            // line stores state under the senderId - CoopDatagramWatermark's per-stream table and
            // CoopLinkQuality's per-sender loss estimate both key on it - so running the check
            // afterwards let anyone who knew the session token grow two unbounded maps under keys of
            // their choosing, and corrupt the real peer's loss figures on the way past.
            if (!isRemoteSender(datagram.senderId())) {
                noteSenderMismatch(datagram.senderId());
                return;
            }
            // The LAST section carries this datagram's own epoch; the earlier one is the redundant
            // copy of the previous send. Counting distinct last-epochs against their span is the raw
            // loss estimate (see CoopLinkQuality).
            if (!datagram.sections().isEmpty()) {
                linkQuality.noteInboundDatagram(datagram.senderId(),
                        datagram.sections().get(datagram.sections().size() - 1).epoch(),
                        clockMillis.getAsLong());
            }
            // Decode BEFORE the watermark filter (Phase 20 M4): an NPC_FLEET_MOTION delta section is
            // coded against the section physically before it in this same datagram, so section 2 only
            // decodes if section 1 was decoded too — even when section 1 was already applied and the
            // watermark is about to drop it.
            List<List<CoopNpcFleetMotion>> motionSections =
                    datagram.type() == CoopMessages.Type.NPC_FLEET_MOTION
                            ? CoopNpcFleetMotion.decodeDatagram(sectionBodies(datagram))
                            : null;
            // Sections at or below the (senderId, type) epoch watermark are dropped here: a reordered
            // datagram applies nothing, a redundant section that already arrived applies nothing,
            // and a redundant section covering a lost packet applies normally (oldest first). Chunks
            // of one tick share an epoch and are accepted once each.
            boolean[] fresh = datagramWatermark.acceptedMask(datagram);
            // Phase 29 M2 jitter sample: one per FLEET_SNAPSHOT datagram whose own (last) section is
            // new. The redundant earlier section is the previous send arriving a second time and
            // would double-count every interval; a whole datagram that is pure duplicate contributes
            // nothing, which is what makes the spacing a measurement of the path.
            if (datagram.type() == CoopMessages.Type.FLEET_SNAPSHOT
                    && fresh.length > 0 && fresh[fresh.length - 1]) {
                linkQuality.noteStateSampleArrival(clockMillis.getAsLong());
            }
            for (int i = 0; i < fresh.length; i++) {
                if (!fresh[i]) {
                    continue;
                }
                CoopMessages.DatagramSection section = datagram.sections().get(i);
                switch (datagram.type()) {
                    case FLEET_SNAPSHOT -> applyFleetSnapshotSection(datagram.senderId(), section);
                    case NPC_FLEET_MOTION -> handleNpcFleetMotion(section, motionSections.get(i));
                    case COMBAT_INPUT, COMBAT_STATE, COMBAT_MISSILE_STATE, COMBAT_BEAMS ->
                            handleLiveCombatDatagram(datagram.type(),
                                    resolvePlayerIdForSenderToken(datagram.senderId()), section.body());
                    default -> { /* ignore unknown datagram types */ }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            // Red-team A11: rate-limited. This used to be a WARN with a full stack trace per packet,
            // which turns one malformed-datagram flood into a log-write denial of service on the
            // campaign thread. The running count is what keeps the rate limit honest.
            datagramDecodeFailureCount++;
            long now = clockMillis.getAsLong();
            if (now >= nextDatagramDecodeLogAtMillis) {
                nextDatagramDecodeLogAtMillis = now + FAILURE_LOG_INTERVAL_MILLIS;
                CoopLog.warn(CoopNetPump.class, "Failed to apply coop fleet datagram ("
                        + datagramDecodeFailureCount + " total)", ex);
            }
        }
    }

    /** Whether {@code senderId} is a known remote coop player's wire token (Phase 27: multi-guest). */
    private boolean isRemoteSender(String senderId) {
        return resolvePlayerIdForSenderToken(senderId) != null;
    }

    private String resolvePlayerIdForSenderToken(String senderToken) {
        if (senderToken == null || senderToken.isEmpty()) {
            return null;
        }
        String expected = remoteSenderToken();
        if (!expected.isEmpty() && expected.equals(senderToken)) {
            return sessionState.remotePlayerId();
        }
        if (service.role() == CoopConnectionRole.HOST) {
            for (coop.session.CoopSessionState.PeerSession peer : sessionState.guests()) {
                if (senderToken.equals(peer.playerId())
                        || senderToken.equals(CoopMessages.wireToken(peer.playerId()))) {
                    return peer.playerId();
                }
            }
        } else if (service.role() == CoopConnectionRole.GUEST) {
            for (String peerId : peerPlayerNames.keySet()) {
                if (senderToken.equals(peerId)
                        || senderToken.equals(CoopMessages.wireToken(peerId))) {
                    return peerId;
                }
            }
        }
        return null;
    }

    private CoopFleetMirror playerMirrorFor(String playerId) {
        if (playerId == null || playerId.equals(sessionState.remotePlayerId())) {
            return fleetMirror;
        }
        return extraPlayerMirrors.computeIfAbsent(playerId, ignored -> new CoopFleetMirror());
    }

    private coop.fleet.CoopRosterCache rosterCacheFor(String playerId) {
        if (playerId == null || playerId.equals(sessionState.remotePlayerId())) {
            return rosterCache;
        }
        return extraRosterCaches.computeIfAbsent(playerId, ignored -> new coop.fleet.CoopRosterCache());
    }

    private String displayNameForPeer(String playerId) {
        if (playerId == null || playerId.equals(sessionState.remotePlayerId())) {
            return sessionState.remoteName();
        }
        if (service.role() == CoopConnectionRole.HOST) {
            return sessionState.guestDisplayName(playerId);
        }
        return peerPlayerNames.getOrDefault(playerId, "Guest");
    }

    private void noteSenderMismatch(String senderId) {
        datagramSenderMismatchCount++;
        long now = clockMillis.getAsLong();
        if (now < nextSenderMismatchLogAtMillis) {
            return;
        }
        nextSenderMismatchLogAtMillis = now + FAILURE_LOG_INTERVAL_MILLIS;
        CoopLog.warn(CoopNetPump.class, "Coop dropped a state datagram from senderId=" + senderId
                + ", which is not this session's partner (" + datagramSenderMismatchCount + " total)");
    }

    /** State datagrams dropped on the sender check; test/bridge read. */
    long datagramSenderMismatchCount() {
        return datagramSenderMismatchCount;
    }

    /** State datagrams that failed to decode; test/bridge read. */
    long datagramDecodeFailureCount() {
        return datagramDecodeFailureCount;
    }

    // ---- Phase 20 red-team A8: sender stream-time validation --------------------------------------

    /**
     * How far ahead of everything already known a sender stream-time stamp may jump: five game
     * minutes. Generous by three orders of magnitude against the 100 ms cadence these stamps arrive
     * on, which is the point - it is a sanity bound, not a jitter filter.
     */
    private static final long MAX_SAMPLE_ADVANCE_MILLIS = 300_000L;

    /**
     * Validates one {@code sentGameTimeMillis} before it is allowed to move the render cursor
     * (red-team A8). {@link coop.fleet.CoopMotionTimeline#noteSample} only ever raises its high-water
     * mark, so a single stamp of {@code Long.MAX_VALUE} parks the cursor at the end of time and every
     * real sample after it is silently older - every mirror freezes for the rest of the session, with
     * nothing in the log. The same field is read off the TCP {@code NPC_FLEET_SET} payload, so the
     * check lives here, at each read, rather than inside the timeline.
     *
     * <p>The <em>first</em> stamp of a session is accepted whatever it says, and cannot be otherwise:
     * the two processes' stream clocks start when their processes did and share no origin, so a host
     * that has been running for three hours legitimately stamps three hours ahead of a guest that
     * just launched. Every stamp after it is bounded against what has already been accepted.
     *
     * @return true when the stamp may be used
     */
    private boolean acceptSampleStamp(long sentGameTimeMillis) {
        if (sentGameTimeMillis < 0L) {
            noteRejectedSampleStamp(sentGameTimeMillis, "negative");
            return false;
        }
        if (latestAcceptedSampleMillis != Long.MIN_VALUE) {
            long ceiling = Math.max(latestAcceptedSampleMillis, streamClock.gameTimeMillis())
                    + MAX_SAMPLE_ADVANCE_MILLIS;
            if (sentGameTimeMillis > ceiling) {
                noteRejectedSampleStamp(sentGameTimeMillis, "more than "
                        + (MAX_SAMPLE_ADVANCE_MILLIS / 1000L) + " s of game time past " + ceiling);
                return false;
            }
        }
        latestAcceptedSampleMillis = Math.max(latestAcceptedSampleMillis, sentGameTimeMillis);
        return true;
    }

    private void noteRejectedSampleStamp(long stamp, String why) {
        rejectedSampleStampCount++;
        long now = clockMillis.getAsLong();
        if (now < nextSampleStampLogAtMillis) {
            return;
        }
        nextSampleStampLogAtMillis = now + FAILURE_LOG_INTERVAL_MILLIS;
        CoopLog.warn(CoopNetPump.class, "Coop dropped a state sample stamped " + stamp
                + " ms (" + why + "); " + rejectedSampleStampCount + " so far this session");
    }

    /** Sample stamps refused by {@link #acceptSampleStamp}; test read. */
    long rejectedSampleStampCount() {
        return rejectedSampleStampCount;
    }

    /**
     * The state-stream router both producers send through ({@link CoopStateStreamSink}): UDP
     * normally, wrapped in a TCP {@code STATE_DATAGRAM} while the fallback is on. The wrapped bytes
     * are the datagram verbatim, so the receiving side is the same code either way.
     */
    void sendStateDatagram(String datagram) {
        if (datagram == null) {
            return;
        }
        if (!stateStreamFallbackActive) {
            int bytes = CoopMessages.utf8Length(datagram);
            // The budget is the sealed size when encryption is on, so a datagram that would not fit
            // the wire once sealed takes the TCP path instead of being dropped by the flush.
            if (bytes <= service.datagramPlaintextBudget()) {
                service.sendDatagram(datagram);
                return;
            }
            escalateOversizedDatagram(datagram, bytes);
            return;
        }
        // The wiretap's send hook lives in the transport's UDP flush, which this path bypasses; call
        // it here so a fallback session still log-diffs against the peer's receive side.
        wiretap.recordSend(datagram, datagram.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        service.send(CoopMessages.stateDatagram(sessionState.sessionId(), service.nextSeq(),
                clockMillis.getAsLong(), datagram));
    }

    /**
     * Phase 20 M4 escalation: a composed datagram above {@link CoopNetService#MAX_DATAGRAM_BYTES}
     * goes out wrapped in TCP rather than as an IP-fragmented UDP packet, which on a lossy path is
     * strictly worse than the reliable wire. This should never fire — the producers pack to fit — so
     * it is logged once per type and counted, which is what turns "never" into evidence.
     *
     * <p>No Deflate layer: the plan lists compression as conditional, and the reliable path is
     * already there. Compressing to sneak under an MTU would trade a bounded, observable behaviour
     * for a size that depends on the payload's entropy.
     */
    private void escalateOversizedDatagram(String datagram, int bytes) {
        CoopMessages.Type type;
        try {
            type = CoopMessages.parseDatagramHeader(datagram).type();
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Coop cannot escalate an unparseable datagram", ex);
            return;
        }
        service.noteDatagramEscalatedToTcp();
        wiretap.recordEscalation(type);
        if (escalationLoggedTypes.add(type)) {
            CoopLog.warn(CoopNetPump.class, "Coop " + type + " composed to " + bytes + " B, above the "
                    + service.datagramPlaintextBudget()
                    + " B UDP budget; routing it over TCP (logged once per type)");
        }
        wiretap.recordSend(datagram, bytes);
        service.send(CoopMessages.stateDatagram(sessionState.sessionId(), service.nextSeq(),
                clockMillis.getAsLong(), datagram));
    }

    /** The section bodies of one datagram, in wire order; the joint motion decode consumes these. */
    private static List<String> sectionBodies(CoopMessages.Datagram datagram) {
        List<String> bodies = new java.util.ArrayList<>(datagram.sections().size());
        for (CoopMessages.DatagramSection section : datagram.sections()) {
            bodies.add(section.body());
        }
        return bodies;
    }

    /**
     * Phase 20 M4: the tick carries no identity of its own, so the sender is the envelope's
     * {@code senderId} — the field the transport validated — rather than a body field a spoofer would
     * get to choose. The roster cache turns the tick back into the snapshot the mirror has always
     * taken; mirror semantics are unchanged by this phase.
     */
    private void applyFleetSnapshotSection(String senderId, CoopMessages.DatagramSection section) {
        String peerId = resolvePlayerIdForSenderToken(senderId);
        if (peerId == null) {
            return;
        }
        if (!acceptSampleStamp(section.sentGameTimeMillis())) {
            return;
        }
        CoopFleetSnapshot.Tick tick = CoopFleetSnapshot.Tick.decode(section.body());
        CoopFleetSnapshot snapshot = rosterCacheFor(peerId).compose(
                tick, peerId, displayNameForPeer(peerId), clockMillis.getAsLong());
        double sampleTimeSeconds = section.sentGameTimeMillis() / 1000.0;
        motionTimeline.noteSample(sampleTimeSeconds);
        playerMirrorFor(peerId).apply(snapshot, localPlayerFactionId(), sampleTimeSeconds);
        // Phase 27: host relays guest A's fleet tick to all other connected guests so they see each other.
        // Re-stamp with the host's stream clock so every guest's shared motionTimeline tracks one axis.
        if (service.role() == CoopConnectionRole.HOST && sessionState.guestCount() > 1) {
            CoopMessages.DatagramSection hostStampedSection = new CoopMessages.DatagramSection(
                    section.epoch(), streamClock.gameTimeMillis(), section.body());
            String relayedDatagram = CoopMessages.datagram(
                    CoopMessages.wireToken(sessionState.sessionId()),
                    senderId,
                    CoopMessages.Type.FLEET_SNAPSHOT,
                    java.util.List.of(hostStampedSection));
            CoopMessages.Message relayMsg = CoopMessages.stateDatagram(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), relayedDatagram);
            for (String otherGuestId : sessionState.guestIds()) {
                if (!otherGuestId.equals(peerId)) {
                    service.sendTo(otherGuestId, relayMsg);
                }
            }
        }
    }

    private void handleNpcFleetMotion(CoopMessages.DatagramSection section,
                                      List<CoopNpcFleetMotion> motions) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        if (!acceptSampleStamp(section.sentGameTimeMillis())) {
            return;
        }
        double sampleTimeSeconds = section.sentGameTimeMillis() / 1000.0;
        motionTimeline.noteSample(sampleTimeSeconds);
        npcFleetRegistry.applyMotion(motions, sampleTimeSeconds);
    }

    /**
     * Phase 29 M1: one cursor read per frame, then every mirror (partner player mirror + NPC mirrors)
     * renders its buffered trajectory at it. The cursor advances by campaign dt — zero while paused,
     * so a shared pause freezes all mirrors in place and unpause resumes without a hop.
     */
    private void advanceMirrorMotion(float amount) {
        double gameDt = isSectorPausedForStream() ? 0.0 : amount;
        double cursor = motionTimeline.advance(gameDt);
        if (Double.isNaN(cursor)) {
            return;
        }
        fleetMirror.advanceMotion(cursor);
        for (CoopFleetMirror extra : extraPlayerMirrors.values()) {
            extra.advanceMotion(cursor);
        }
        npcFleetRegistry.advanceMotion(cursor);
        if (CoopDebug.diagnosticsEnabled()) {
            String report = coop.fleet.CoopMotionSpeedProbe.INSTANCE.maybeReport(clockMillis.getAsLong());
            if (report != null) {
                CoopLog.info(CoopNetPump.class, report);
            }
        }
    }

    private void handleNpcFleetSet(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        try {
            // One payload parse for both fields — the set blob is large and this path is profiled.
            java.util.Map<String, Object> payload = CoopMessages.decodePayload(message);
            String encoded = String.valueOf(payload.getOrDefault("set", ""));
            // The sender's stream-time stamp (Phase 29 M1) so set-fed positions land in the same
            // interpolation buffers the UDP motion sections fill. Validated exactly as the datagram
            // sections' stamps are (red-team A8) - same field, same failure, different wire.
            long stampMillis =
                    payload.get("gameTimeMillis") instanceof Number n ? n.longValue() : 0L;
            if (!acceptSampleStamp(stampMillis)) {
                return;
            }
            double sampleTimeSeconds = stampMillis / 1000.0;
            motionTimeline.noteSample(sampleTimeSeconds);
            // Split-stamped so the profiler can separate decode cost from apply cost; both stamps are
            // 0 and noteNpcSetApply is a no-op when profiling is off.
            long decodeStart = profiler.start();
            CoopNpcFleetSetSnapshot set = CoopNpcFleetSetSnapshot.decode(encoded);
            long applyStart = profiler.start();
            npcFleetRegistry.applySet(set, sampleTimeSeconds);
            profiler.noteNpcSetApply(encoded.length(), decodeStart, applyStart);
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply NPC_FLEET_SET", ex);
        }
    }

    /**
     * Phase 9 NPC fleet replication. The host streams its authoritative NPC population; the guest
     * renders host mirrors and suppresses its own NPC simulation. Mirrors are created/disposed by the
     * NPC_FLEET_SET handler and motion by the datagram drain; this method drives the host sender, the
     * guest suppressor sweep, and session-edge (re)set/teardown.
     *
     * <p><b>A held drop is not a session edge (0.1.2).</b> This used to key its session edges on
     * {@code shouldStreamFleet()}, which is {@code isConnected()} plus a live session record — so a
     * link that dropped inside a {@link CoopReconnectCoordinator} grace window read as a session end
     * and the resume read as a fresh session start. Live evidence, 2026-09-19: nine blips in one
     * session (a player minimising a fullscreen game), and each one disposed every NPC mirror and
     * rebuilt it (271 "Created coop NPC mirror fleet" lines for 104 distinct fleets) while the
     * re-armed suppressor's {@code endGuestBaseIntel} ended all six mirrored hidden bases and
     * {@link #syncBaseReplication()} built them again under new market ids. {@code sessionHeld} below
     * is the same rule {@link #campaignReplicatorShouldBeActive()} already used for the campaign
     * replicator, and {@link CoopBaseAuthority#reset()} already cites for its market-id table.
     *
     * <p><b>The reset split.</b> Session-scoped state — the host replicator's set hashes, the guest
     * spawner suppressor, the threat watcher, the battle-result dedup set, the wiretap accumulators,
     * the mirrors themselves — belongs to the session and is held across the window. Link-scoped
     * state is reset on every link edge, held or not, because all of it would otherwise carry a
     * sample across the stall: the datagram watermark and redundancy depth (the returning peer may be
     * a fresh process whose epochs restart at zero, which a stale high-water mark would swallow
     * whole), the motion timeline (its cursor advances by campaign dt, so a stall leaves it pointing
     * minutes behind the first sample back and every mirror interpolates across the gap), the
     * accepted-stamp high-water mark (same restart-at-zero shape; clearing it re-applies the
     * documented "first stamp of a session is accepted whatever it says" rule to the first stamp
     * after the stall) and the motion speed probe, whose averages the stall would poison.
     *
     * <p>Mirrors need no correction beyond that: the host's resume forces a full rebroadcast and
     * {@link CoopFleetMirrorRegistry#applySet} disposes every mirror missing from the incoming set, so
     * fleets that died or spawned on the host during the stall are reconciled by the first NPC_FLEET_SET.
     */
    private void syncNpcReplication() {
        boolean active = shouldStreamFleet();
        // Non-IDLE coordinator = the session record is being held for a resume, so the link being down
        // says nothing about whether the session is over.
        boolean sessionHeld = reconnect.active();
        if (active && !npcReplicationStreaming) {
            // Fresh session start (first connect, or a new session after a window really expired):
            // rebroadcast the full set and re-arm the guest suppressor. A resume never reaches this
            // branch (sessionHeld keeps npcReplicationStreaming true across the window), so the full
            // reset here - including the guest's presence registration - is always the right call.
            npcFleetReplicator.reset();
            npcFleetSuppressor.reset();
            npcThreatWatcher.reset();
            battleResultReconciler.reset();
            wiretap.sessionStarted();
            npcReplicationStreaming = true;
        } else if (!active && npcReplicationStreaming && !sessionHeld) {
            // Session really ended: drop all guest NPC mirrors so no stale AI fleet is left behind.
            // Evaluated every frame rather than only on the drop edge, so the teardown still runs
            // exactly once when a window expires minutes after isConnected() went false.
            npcFleetRegistry.disposeAll();
            // Final size summary while the numbers still exist — this is the Phase 20.1 histogram.
            wiretap.sessionEnded();
            npcReplicationStreaming = false;
            lastNpcDebug = null;
            lastNpcMirrorCount = -1;
            lastNpcMirrorIdsHash = 0;
        }
        if (active != npcLinkStreaming) {
            // Link edge, both directions and regardless of any hold: nothing that spans the outage may
            // be interpolated or believed. See the reset split in this method's javadoc.
            datagramWatermark.reset();
            datagramRedundancy.reset();
            motionTimeline.reset();
            latestAcceptedSampleMillis = Long.MIN_VALUE;
            coop.fleet.CoopMotionSpeedProbe.INSTANCE.reset();
            npcLinkStreaming = active;
        }
        if (!active) {
            return;
        }
        try {
            if (service.role() == CoopConnectionRole.HOST) {
                // Sub-sections (npc.systemDriver / npc.guestPresence / npc.sendSet / npc.sendMotion)
                // are recorded from inside the replicator through the profiler's static seam.
                npcFleetReplicator.tick();
            } else if (CoopNpcFleetSuppressor.activeForRole(service.role())) {
                long suppressorStart = profiler.start();
                npcFleetSuppressor.tick(Global.getSector(), clockMillis.getAsLong(),
                        slipstreamAuthority.guestSweepSettled());
                profiler.record(SECTION_NPC_SUPPRESSOR, suppressorStart);
            }
            maybeDumpNpcDiagnostics();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync NPC fleet replication", ex);
        }
    }

    /**
     * Phase 13 host-authoritative pirate / Luddic-Path bases. The host polls the two pollable base
     * managers and broadcasts {@code BASE_SET} on set-hash change; the guest reconciles its own intel
     * manager against the last received set (idempotently, on a low-rate tick as well as on arrival).
     *
     * <p>Session-edge behaviour mirrors {@link #syncNpcReplication()}, down to the same
     * {@code sessionHeld} rule: a fresh (re)start re-arms the host rebroadcast so the guest always
     * gets a full set on a fresh connection, while a drop inside a reconnect grace window is not an
     * edge at all. Nothing is torn down when the session ends — unlike NPC mirrors, mirrored bases are
     * ordinary campaign content the guest keeps, and the suppressor's session-start cleanup handles
     * them on the next connect. Holding the edge across the window is what keeps that cleanup from
     * running on a resume, which is what ended and rebuilt six mirrored hidden bases under new market
     * ids on every blip of the 2026-09-19 session.
     */
    private void syncBaseReplication() {
        boolean active = shouldStreamFleet();
        boolean sessionHeld = reconnect.active();
        if (active && !baseReplicationStreaming) {
            baseAuthority.reset();
            baseReplicationStreaming = true;
        } else if (!active && baseReplicationStreaming && !sessionHeld) {
            baseReplicationStreaming = false;
        }
        if (!active) {
            return;
        }
        try {
            if (service.role() == CoopConnectionRole.HOST) {
                baseAuthority.tickHost();
            } else if (CoopBaseAuthority.reconcilesForRole(service.role())) {
                baseAuthority.tickGuest();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync host-authoritative bases", ex);
        }
    }

    /**
     * Phase 12c guest bar-offer suppression. The host's portside bar pool is the only pool, so the
     * guest's {@code BarEventManager} script registration is removed once per session (its
     * sector-memory instance stays — see {@link CoopBarGenerationSuppressor}). Vanilla re-adds the
     * script on every game load, so the session edge re-arms the removal, exactly like the Phase 9
     * fleet spawner suppression.
     */
    private void syncBarGeneration() {
        boolean active = service.isConnected() && isGameplaySessionActive();
        if (active && !barSuppressionArmed) {
            barGenerationSuppressor.reset();
            barSuppressionArmed = true;
        } else if (!active && barSuppressionArmed) {
            barSuppressionArmed = false;
        }
        if (!active || !CoopBarGenerationSuppressor.activeForRole(service.role())) {
            return;
        }
        try {
            barGenerationSuppressor.tick(Global.getSector());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to suppress guest bar event generation", ex);
        }
    }

    private void handleBaseSet(CoopMessages.Message message) {
        if (!CoopBaseAuthority.reconcilesForRole(service.role()) || !isGameplaySessionActive()) {
            return;
        }
        try {
            // Take the session edge eagerly. Inbound dispatch runs before syncBaseReplication() in
            // advance(), so on the session-start frame a BASE_SET can arrive while
            // baseReplicationStreaming is still false — the lazy edge in syncBaseReplication() would
            // then reset() AFTER this apply and wipe the freshly stored set (and the host, whose set
            // hash hasn't changed, never resends). Caught live 2026-08-19.
            if (shouldStreamFleet() && !baseReplicationStreaming) {
                baseAuthority.reset();
                baseReplicationStreaming = true;
            }
            baseAuthority.applySet(CoopMessages.requiredPayloadString(message, "bases"));
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply BASE_SET", ex);
        }
    }

    private void syncEncounterReplication(float amount) {
        boolean active = shouldStreamFleet();
        if (active && !encounterReplicationStreaming) {
            encounterAuthority.reset();
            guestEncounterTrigger.reset();
            encounterReplicationStreaming = true;
        } else if (!active && encounterReplicationStreaming && !reconnect.active()) {
            guestEncounterTrigger.reset();
            encounterReplicationStreaming = false;
        }
        try {
            // Saved despawners must retain the last Guest visit even after a session ends.
            if (service.role() == CoopConnectionRole.HOST) {
                encounterAuthority.updateGuestPresence(reconnect.active());
                if (active) {
                    guestEncounterTrigger.tickHost(amount);
                    encounterAuthority.tickHost();
                } else {
                    encounterAuthority.observeHost();
                }
            } else if (service.role() == CoopConnectionRole.NONE) {
                // A canonical save may be played solo after Host capture replaced native lifetimes.
                encounterAuthority.updateGuestPresence(false);
            } else if (active && service.role() == CoopConnectionRole.GUEST) {
                encounterAuthority.tickGuest();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync abyssal encounters", ex);
        }
    }

    private void handleEncounterSet(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()
                || !java.util.Objects.equals(sessionState.sessionId(), message.sessionId())) return;
        try {
            // Inbound dispatch precedes lifecycle sync; consume the session edge before apply.
            if (shouldStreamFleet() && !encounterReplicationStreaming) {
                encounterAuthority.reset();
                encounterReplicationStreaming = true;
            }
            CoopMessages.Payload payload = CoopMessages.payload(message);
            encounterAuthority.applySet(payload.requiredString("encounters"),
                    payload.raw().containsKey("orbits") ? payload.requiredString("orbits") : null);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply ENC_SET", ex);
        }
    }

    private void syncSlipstreamReplication() {
        boolean active = shouldStreamFleet();
        if (active && !slipstreamReplicationStreaming) {
            slipstreamAuthority.reset();
            slipstreamReplicationStreaming = true;
        } else if (!active && slipstreamReplicationStreaming && !reconnect.active()) {
            slipstreamReplicationStreaming = false;
        }
        if (!active) return;
        try {
            if (service.role() == CoopConnectionRole.HOST) {
                slipstreamAuthority.tickHost();
            } else if (service.role() == CoopConnectionRole.GUEST) {
                slipstreamAuthority.prepareGuest();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync host slipstreams", ex);
        }
    }

    private void syncWreckReplication() {
        boolean active = shouldStreamFleet();
        if (active && !wreckReplicationStreaming) {
            wreckAuthority.reset();
            wreckReplicationStreaming = true;
        } else if (!active && wreckReplicationStreaming && !reconnect.active()) {
            wreckReplicationStreaming = false;
        }
        if (!active) {
            if (service.role() == CoopConnectionRole.GUEST) {
                try { wreckAuthority.observeGuest(); }
                catch (RuntimeException | LinkageError ex) {
                    CoopLog.warn(CoopNetPump.class, "Failed to retain pending wreck salvage", ex);
                }
            }
            return;
        }
        CoopWreckBridge.setGuestMode(service.role() == CoopConnectionRole.GUEST);
        try {
            if (service.role() == CoopConnectionRole.HOST) wreckAuthority.tickHost();
            else if (service.role() == CoopConnectionRole.GUEST) wreckAuthority.tickGuest();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync host hyperspace wrecks", ex);
        }
    }

    private void handleWreck(CoopMessages.Message message) {
        if (!isGameplaySessionActive() || !java.util.Objects.equals(sessionState.sessionId(), message.sessionId())) return;
        boolean guestReport = message.type() == CoopMessages.Type.WRECK_CONSUME
                || message.type() == CoopMessages.Type.WRECK_MUTATION;
        if (guestReport ? service.role() != CoopConnectionRole.HOST : service.role() != CoopConnectionRole.GUEST) return;
        try {
            if (shouldStreamFleet() && !wreckReplicationStreaming) {
                wreckAuthority.reset();
                wreckReplicationStreaming = true;
            }
            switch (message.type()) {
                case WRECK_SET -> wreckAuthority.applySet(CoopMessages.requiredPayloadString(message, "wrecks"), message.seq());
                case WRECK_ADD -> wreckAuthority.applyAdd(CoopMessages.requiredPayloadString(message, "wreck"),
                        CoopMessages.optionalPayloadLong(message, "revision", 0), message.seq());
                case WRECK_REMOVE -> wreckAuthority.applyRemove(CoopMessages.requiredPayloadString(message, "wreckId"), message.seq());
                case WRECK_CONSUME -> wreckAuthority.applyConsume(CoopMessages.requiredPayloadString(message, "wrecks"));
                case WRECK_MUTATION -> wreckAuthority.applyMutation(CoopMessages.requiredPayloadString(message, "mutation"));
                case WRECK_MUTATION_ACK -> wreckAuthority.applyMutationAck(CoopMessages.requiredPayloadString(message, "ack"));
                default -> throw new IllegalArgumentException("Not a wreck message: " + message.type());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply " + message.type(), ex);
        }
    }

    private void syncStormReplication() {
        boolean active = shouldStreamFleet();
        try {
            if (active && (!stormReplicationStreaming
                    || !Objects.equals(stormReplicationSessionId, sessionState.sessionId()))) {
                stormAuthority.reset();
                stormReplicationStreaming = true;
                stormReplicationSessionId = sessionState.sessionId();
            } else if (!active && stormReplicationStreaming && !reconnect.active()) {
                stormAuthority.reset();
                stormReplicationStreaming = false;
                stormReplicationSessionId = null;
            }
            installStormBridge();
            if (active && service.role() == CoopConnectionRole.HOST) stormAuthority.tickHost();
            else if (active && service.role() == CoopConnectionRole.GUEST) stormAuthority.tickGuest();
            else if (service.role() == CoopConnectionRole.GUEST) stormAuthority.observeGuest();
        } catch (RuntimeException | LinkageError ex) {
            if (service.role() == CoopConnectionRole.HOST) {
                stormAuthority.reset();
            }
            long now = clockMillis.getAsLong();
            if (now >= nextStormSyncWarnAtMillis) {
                nextStormSyncWarnAtMillis = now + FAILURE_LOG_INTERVAL_MILLIS;
                CoopLog.warn(CoopNetPump.class, "Failed to sync hyperspace storms", ex);
            }
        }
    }

    private void installStormBridge() {
        CoopConnectionRole role = service.role();
        String sessionId = sessionState.sessionId();
        if ((shouldStreamFleet() || reconnect.active()) && role != CoopConnectionRole.NONE && sessionId != null) {
            if (!Objects.equals(stormBridgeSessionId, sessionId)) {
                stormWorld.uninstall();
                stormBridgeSessionId = sessionId;
            }
            stormWorld.install(this, role == CoopConnectionRole.GUEST, fleetMirror::mirrorFleetOrNull);
        } else {
            stormWorld.uninstall();
            stormBridgeSessionId = null;
        }
    }

    private void handleStorm(CoopMessages.Message message) {
        if (!isGameplaySessionActive()
                || !Objects.equals(sessionState.sessionId(), message.sessionId())) return;
        boolean control = message.type() == CoopMessages.Type.STORM_CONTROL;
        if (control ? service.role() != CoopConnectionRole.HOST : service.role() != CoopConnectionRole.GUEST) return;
        try {
            // Dispatch precedes the first lifecycle tick. Do not discard that first baseline.
            if (shouldStreamFleet() && (!stormReplicationStreaming
                    || !Objects.equals(stormReplicationSessionId, sessionState.sessionId()))) {
                stormAuthority.reset();
                stormReplicationStreaming = true;
                stormReplicationSessionId = sessionState.sessionId();
            }
            installStormBridge();
            switch (message.type()) {
                case STORM_SET -> stormAuthority.applySet(CoopMessages.requiredPayloadString(message, "storm"));
                case STORM_GRID -> stormAuthority.applyGrid(CoopMessages.requiredPayloadString(message, "storm"));
                case STORM_CONTROL -> stormAuthority.applyControl(
                        CoopMessages.requiredPayloadString(message, "control"), sessionState.remotePlayerId());
                default -> throw new IllegalArgumentException("Not a storm message: " + message.type());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply " + message.type(), ex);
        }
    }

    private void syncLightReplication() {
        boolean active = shouldStreamFleet();
        if (active && !lightReplicationStreaming) {
            lightAuthority.reset();
            lightReplicationStreaming = true;
        } else if (!active && lightReplicationStreaming && !reconnect.active()) {
            lightReplicationStreaming = false;
        }
        CoopConnectionRole role = service.role();
        try {
            installLightBridge();
            if (active && role == CoopConnectionRole.HOST) lightAuthority.tickHost();
            else if (active && role == CoopConnectionRole.GUEST) lightAuthority.tickGuest();
            else if (role == CoopConnectionRole.GUEST) lightAuthority.observeGuest();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync abyssal lights", ex);
        }
    }

    private void handleLight(CoopMessages.Message message) {
        if (!isGameplaySessionActive()
                || !Objects.equals(sessionState.sessionId(), message.sessionId())) return;
        boolean request = message.type() == CoopMessages.Type.LIGHT_REQUEST;
        if (request ? service.role() != CoopConnectionRole.HOST
                : service.role() != CoopConnectionRole.GUEST) return;
        try {
            installLightBridge();
            if (request && lightMessageHold.holdConsumptionRequest(lightMessageHoldContext(), message,
                    dispatchingConnectionGeneration, clockMillis.getAsLong())) return;
            // Inbound dispatch runs before lifecycle sync, including the first manifest's frame.
            if (shouldStreamFleet() && !lightReplicationStreaming) {
                lightAuthority.reset();
                lightReplicationStreaming = true;
            }
            switch (message.type()) {
                case LIGHT_SET -> lightAuthority.applySet(CoopMessages.requiredPayloadString(message, "lights"), message.seq());
                case LIGHT_REQUEST -> lightAuthority.applyRequest(
                        CoopMessages.requiredPayloadString(message, "request"), sessionState.remotePlayerId());
                case LIGHT_RESULT -> lightAuthority.applyResult(CoopMessages.requiredPayloadString(message, "result"));
                default -> throw new IllegalArgumentException("Not a light message: " + message.type());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply " + message.type(), ex);
        }
    }

    private void installLightBridge() {
        if (lightMessageHold.isArmed()) lightMessageHold.check(lightMessageHoldContext(), clockMillis.getAsLong());
        CoopConnectionRole role = service.role();
        String actor = sessionState.localPlayerId();
        String sessionId = sessionState.sessionId();
        if ((shouldStreamFleet() || reconnect.active()) && role != CoopConnectionRole.NONE
                && actor != null && !actor.isBlank() && sessionId != null) {
            if (!Objects.equals(lightBridgeSessionId, sessionId)) {
                lightWorld.resetBridge();
                lightBridgeSessionId = sessionId;
            }
            lightWorld.setClaimTokenProbe(this::lightClaimTokenForProbe);
            lightWorld.installBridge(role == CoopConnectionRole.GUEST, actor, this::allowDwellerLightDialog);
            lightBridgeOwner = coop.ambient.CoopLightBridge.interactionOwner();
        } else {
            // A configured but unjoined Guest has no actor yet. Retain the native safety guard
            // without installing a callback that could grant on behalf of a previous session.
            lightWorld.resetBridge();
            lightBridgeOwner = null;
            lightBridgeSessionId = null;
            if (role != CoopConnectionRole.NONE) {
                coop.ambient.CoopLightBridge.setGuestMode(role == CoopConnectionRole.GUEST);
            }
        }
    }

    private void tickSlipstreamFadeControl() {
        CoopConnectionRole role = service.role();
        if (!isGameplaySessionActive() && !reconnect.active()) {
            if (!slipstreamReplicationStreaming
                    && (role == CoopConnectionRole.HOST || role == CoopConnectionRole.GUEST)) {
                // Loaded native objects were preregistered before the first engine frame. Keep
                // their saved grid frozen through the initial lobby, not raw-advancing underneath it.
                CoopSlipstreamWorld.holdLoadedControlled(Global.getSector());
            } else {
                CoopSlipstreamWorld.releaseControlled();
            }
            return;
        }
        if (role != CoopConnectionRole.HOST && role != CoopConnectionRole.GUEST) {
            CoopSlipstreamWorld.releaseControlled();
            return;
        }
        CoopSlipstreamWorld.tickControlled(Global.getSector(), role == CoopConnectionRole.HOST,
                reconnect.active(), role == CoopConnectionRole.GUEST && latestTimeSnapshot != null
                        ? latestTimeSnapshot.paused() : null);
    }

    private void handleStream(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) return;
        try {
            // Dispatch precedes the frame's lifecycle sync, so consume the edge before applying.
            if (shouldStreamFleet() && !slipstreamReplicationStreaming) {
                slipstreamAuthority.reset();
                slipstreamReplicationStreaming = true;
            }
            switch (message.type()) {
                case STREAM_SET -> slipstreamAuthority.applySet(
                        CoopMessages.requiredPayloadString(message, "streams"));
                case STREAM_ADD -> slipstreamAuthority.applyAdd(
                        CoopMessages.requiredPayloadString(message, "stream"));
                case STREAM_REMOVE -> slipstreamAuthority.applyRemove(
                        CoopMessages.requiredPayloadString(message, "streamId"));
                default -> throw new IllegalArgumentException("Not a stream message: " + message.type());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply " + message.type(), ex);
        }
    }

    private void maybeDumpNpcDiagnostics() {
        if (!CoopDebug.diagnosticsEnabled()) {
            return;
        }
        String state;
        if (service.role() == CoopConnectionRole.HOST) {
            state = "host fleets=" + npcFleetReplicator.lastFleetCount()
                    + " hash=" + shortHash(npcFleetReplicator.lastSetHash());
        } else {
            // Pre-check before building anything: size plus a rolling hash of the ids. The set copy
            // and the concat below are only worth paying for when one of them moved (perf audit #16).
            int size = npcFleetRegistry.size();
            int idsHash = npcFleetRegistry.fleetIdsHash();
            if (size == lastNpcMirrorCount && idsHash == lastNpcMirrorIdsHash) {
                maybeDumpVisibilityProbe();
                return;
            }
            lastNpcMirrorCount = size;
            lastNpcMirrorIdsHash = idsHash;
            state = "guest mirrors=" + size + " ids=" + npcFleetRegistry.fleetIds();
        }
        if (!state.equals(lastNpcDebug)) {
            CoopLog.info(CoopNetPump.class, "Coop NPC-set " + state);
            lastNpcDebug = state;
        }
        maybeDumpVisibilityProbe();
    }

    /**
     * Detection-parity probe (CoopDebug only, throttled). Dumps per-fleet sensor profile + the engine's
     * {@code VisibilityLevel} verdict and detection range, keyed by {@code coopFleetId} so the host and
     * guest logs can be diffed line-for-line to see exactly why a fleet visible on the host is not
     * rendered on the guest (not created vs low profile vs weak observer vs out of range).
     */
    private void maybeDumpVisibilityProbe() {
        long now = clockMillis.getAsLong();
        if (now < nextNpcProbeAtMillis) {
            return;
        }
        nextNpcProbeAtMillis = now + 2000L;
        String dump = service.role() == CoopConnectionRole.HOST
                ? CoopFleetVisibilityProbe.dumpHost(Global.getSector())
                : CoopFleetVisibilityProbe.dumpGuest(Global.getSector());
        CoopLog.info(CoopNetPump.class, dump);
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.isEmpty()) {
            return "(none)";
        }
        return hash.length() <= 8 ? hash : hash.substring(0, 8);
    }

    /**
     * Belt-and-braces: {@link CoopNetService} already drops datagrams whose token is not this
     * session's, so nothing that reaches here should fail this. It stays because the pump's own view
     * of the session id is what the apply paths trust, and the two must never disagree silently.
     */
    private boolean sessionMatches(String datagramToken) {
        String token = sessionToken();
        return !token.isEmpty() && token.equals(datagramToken);
    }

    // ---- Phase 20 red-team C10: cached wire tokens ------------------------------------------------
    // wireToken is a SHA-256; these three were recomputed per outbound datagram AND per received
    // section, i.e. tens of hashes a second, for three strings that change only on a session edge.
    // The cache keys on the id itself, so a session edge invalidates it without anyone remembering to.

    /** {@code wireToken(sessionId)}, or "" when there is no session. */
    String sessionToken() {
        String sessionId = sessionState.sessionId();
        if (sessionId == null) {
            cachedSessionId = null;
            cachedSessionToken = "";
            return "";
        }
        if (!sessionId.equals(cachedSessionId)) {
            cachedSessionId = sessionId;
            cachedSessionToken = CoopMessages.wireToken(sessionId);
        }
        return cachedSessionToken;
    }

    /** {@code wireToken(localPlayerId)}, or "" before a role is started. */
    String localSenderToken() {
        String playerId = sessionState.localPlayerId();
        if (playerId == null) {
            cachedLocalPlayerId = null;
            cachedLocalSenderToken = "";
            return "";
        }
        if (!playerId.equals(cachedLocalPlayerId)) {
            cachedLocalPlayerId = playerId;
            cachedLocalSenderToken = CoopMessages.wireToken(playerId);
        }
        return cachedLocalSenderToken;
    }

    /** {@code wireToken(remotePlayerId)}, or "" before a partner is known. */
    String remoteSenderToken() {
        String playerId = sessionState.remotePlayerId();
        if (playerId == null) {
            cachedRemotePlayerId = null;
            cachedRemoteSenderToken = "";
            return "";
        }
        if (!playerId.equals(cachedRemotePlayerId)) {
            cachedRemotePlayerId = playerId;
            cachedRemoteSenderToken = CoopMessages.wireToken(playerId);
        }
        return cachedRemoteSenderToken;
    }

    private String localPlayerFactionId() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector != null && sector.getPlayerFaction() != null) {
                return sector.getPlayerFaction().getId();
            }
        } catch (RuntimeException | LinkageError ex) {
            // fall through to the vanilla player faction id
        }
        return DEFAULT_PLAYER_FACTION_ID;
    }

    private void handleInteractionClaim(CoopMessages.Message message) {
        // Only the host arbitrates. Assign a host receive sequence and accept the first claim per
        // entity; reject later claims with already_claimed_by:<playerId> until the holder releases.
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        int delayMillis = CoopDebug.interactionClaimDelayMillis();
        if (delayMillis > 0 && queueDelayedGuestMessage(message, delayMillis)) {
            return;
        }
        arbitrateInteractionClaim(message);
    }

    /**
     * Phase 18 latency lever. Parks the message with a release stamp instead of sleeping: the pump
     * thread is the campaign thread, so blocking here would stall the whole game rather than
     * simulate a slow link. {@link #drainDelayedGuestMessages()} releases in receive order, which is
     * exactly the ordering {@code CoopInteractionGate} arbitrates on — and, because
     * {@code PAUSE_INTENT} shares the queue, the same relative order a real link would deliver the
     * guest's pause alongside its claim.
     *
     * @return true when the message was parked (the caller must not process it now).
     */
    private boolean queueDelayedGuestMessage(CoopMessages.Message message, int delayMillis) {
        if (delayedInteractionClaims.size() >= MAX_DELAYED_INTERACTION_CLAIMS) {
            CoopLog.warn(CoopNetPump.class, "Coop debug interaction-delay queue is full ("
                    + MAX_DELAYED_INTERACTION_CLAIMS + "); processing " + message.type() + " seq="
                    + message.seq() + " immediately");
            return false;
        }
        long releaseAt = clockMillis.getAsLong() + delayMillis;
        delayedInteractionClaims.addLast(new DelayedInteractionClaim(message, releaseAt));
        CoopLog.info(CoopNetPump.class, "Coop debug delaying " + message.type() + " seq="
                + message.seq() + " by " + delayMillis + "ms ("
                + CoopDebug.INTERACTION_DELAY_PROPERTY + ")");
        return true;
    }

    /** Releases every parked message whose stamp has passed. No-op (one size check) when dormant. */
    private void drainDelayedGuestMessages() {
        if (delayedInteractionClaims.isEmpty()) {
            return;
        }
        long now = clockMillis.getAsLong();
        while (!delayedInteractionClaims.isEmpty()
                && delayedInteractionClaims.peekFirst().releaseAtMillis() <= now) {
            DelayedInteractionClaim due = delayedInteractionClaims.pollFirst();
            try {
                switch (due.message().type()) {
                    case PAUSE_INTENT -> applyPauseIntent(due.message());
                case FF_INTENT -> applyFfIntent(due.message());
                    case INTERACTION_RELEASE -> applyInteractionRelease(due.message());
                    default -> arbitrateInteractionClaim(due.message());
                }
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class, "Coop dropped delayed " + due.message().type()
                        + " seq=" + due.message().seq(), ex);
            }
        }
    }

    private void arbitrateInteractionClaim(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String entityId = payload.requiredString("entityId");
        String entityName = payload.requiredString("entityName");
        String playerId = payload.requiredString("playerId");
        String lightClaimToken = CoopMessages.interactionLightClaimToken(message);
        if (coop.ambient.CoopLightBridge.isCanonicalId(entityId) && lightClaimToken == null) {
            CoopMessages.Message reject = CoopMessages.interactionReject(sessionState.sessionId(),
                    service.nextSeq(), clockMillis.getAsLong(), entityId, "light_claim_token_required");
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            observeLightClaimReply("outbound", reject, false);
            return;
        }
        if (coop.ambient.CoopLightBridge.isCanonicalId(entityId)
                && interactionGate.holderOf(entityId) == null && !lightClaimAvailable.test(entityId)) {
            // A Guest may still see the old native light until the next manifest. Existing owners
            // retain their encounter through native consumption; a fresh dialog cannot claim it.
            CoopMessages.Message reject = CoopMessages.interactionReject(sessionState.sessionId(),
                    service.nextSeq(), clockMillis.getAsLong(), entityId, "light_unavailable", lightClaimToken);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            observeLightClaimReply("outbound", reject, true);
            return;
        }
        CoopInteractionGate.ClaimResult result = interactionGate.arbitrate(entityId, playerId, entityName);
        if (result.accepted()) {
            CoopMessages.Message accept = CoopMessages.interactionAccept(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    entityId, playerId, entityName, result.hostSeq(), lightClaimToken);
            boolean held = lightMessageHold.holdClaimReply(lightMessageHoldContext(), accept,
                    message.senderId(), clockMillis.getAsLong());
            observeLightClaimReply(held ? "outbound_held" : "outbound", accept, true);
            if (!held) {
                service.sendTo(message.senderId(), accept);
                log("outbound", accept);
            }
            CoopLog.info(CoopNetPump.class, "Coop interaction claim accepted entityId=" + entityId
                    + " playerId=" + playerId + " hostSeq=" + result.hostSeq());
        } else {
            CoopMessages.Message reject = CoopMessages.interactionReject(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    entityId, result.rejectReason(), lightClaimToken);
            service.sendTo(message.senderId(), reject);
            log("outbound", reject);
            observeLightClaimReply("outbound", reject, true);
            CoopLog.info(CoopNetPump.class, "Coop interaction claim rejected entityId=" + entityId
                    + " requester=" + playerId + " " + result.rejectReason());
        }
    }

    private void handleInteractionAccept(CoopMessages.Message message) {
        // Guest mirrors the host's authoritative decision. When the accepted player is the remote
        // player, this is what locks the guest out via blockingClaimFor.
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        CoopMessages.Payload payload = CoopMessages.payload(message);
        CoopInteractionClaim claim = new CoopInteractionClaim(
                payload.requiredString("entityId"),
                payload.requiredString("playerId"),
                payload.requiredString("entityName"),
                payload.requiredLong("hostSeq"));
        boolean matched = matchesLightClaimToken(claim.entityId(), CoopMessages.interactionLightClaimToken(message));
        observeLightClaimReply("inbound", message, matched);
        if (coop.ambient.CoopLightBridge.isCanonicalId(claim.entityId())
                && Objects.equals(claim.playerId(), sessionState.localPlayerId())
                && !matched) {
            // A cancelled generation may answer after its RELEASE, or after a new claim for the
            // same light. Releasing here would also release the newer claim on Host.
            return;
        }
        interactionGate.applyAccepted(claim);
        // The host has ruled on this entity, so the wait is over whichever way it went. Nothing is
        // posted for an answer that arrives late: the accept simply leaves the dialog where it is.
        claimWaitTracker.onAnswered(claim.entityId());
    }

    /**
     * Our optimistic local interaction lost the race (Phase 18).
     *
     * <p>Two things deliberately do <em>not</em> happen here. The dialog is not dismissed on this
     * call: we are inside the inbound drain, several pump steps before the interaction gate runs,
     * and tearing the screen down from under a half-processed frame is exactly the kind of
     * mid-frame engine surgery that has bitten this mod before. It is deferred one frame to
     * {@link #forceCloseRejectedDialog}, which re-issues until the dialog is really gone while
     * {@link #applyLocalBlocking} re-asserts the block every frame in the meantime.
     *
     * <p>And {@code localInteractionEntityId} is not cleared. Clearing it was the reject re-claim
     * loop: the per-frame detector then saw an untracked open dialog and claimed it again, every
     * frame, at up to 60 msg/s plus a warn per frame. Keeping it, plus the reject tracker, means
     * one claim and one reject per lost race.
     */
    private void handleInteractionReject(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String entityId = payload.requiredString("entityId");
        String reason = payload.requiredString("reason");
        boolean matched = !coop.ambient.CoopLightBridge.isCanonicalId(entityId)
                || matchesLightClaimToken(entityId, CoopMessages.interactionLightClaimToken(message));
        observeLightClaimReply("inbound", message, matched);
        if (coop.ambient.CoopLightBridge.isCanonicalId(entityId)
                && !matched) {
            return;
        }
        claimWaitTracker.onAnswered(entityId);
        if (rejectTracker.onRejected(entityId)) {
            CoopLog.warn(CoopNetPump.class, "Coop interaction rejected entityId=" + entityId + " "
                    + reason + "; closing the local dialog");
        }
    }

    private void handleInteractionRelease(CoopMessages.Message message) {
        // The debug latency lever delays the guest's CLAIM; a RELEASE that overtook it would be
        // applied to nothing and the delayed claim would then take the entity for good (audit
        // 2026-09-04 #8). Same queue, same relative order a real link would deliver.
        if (service.role() == CoopConnectionRole.HOST) {
            int delayMillis = CoopDebug.interactionClaimDelayMillis();
            if (delayMillis > 0 && queueDelayedGuestMessage(message, delayMillis)) {
                return;
            }
        }
        applyInteractionRelease(message);
    }

    private void applyInteractionRelease(CoopMessages.Message message) {
        CoopMessages.Payload payload = CoopMessages.payload(message);
        String entityId = payload.requiredString("entityId");
        String playerId = payload.requiredString("playerId");
        interactionGate.release(entityId, playerId);
        // Deliberately does NOT cancel a pending forced close. If the winner releases the entity in
        // the same breath as our reject, letting our dialog stay would leave the guest holding an
        // open, unclaimed shop the host is now free to open too - the exact both-in-one-shop state
        // this phase exists to prevent. The dialog closes; re-docking re-claims it cleanly.
    }

    private void syncInteractionGate() {
        if (service.role() == CoopConnectionRole.NONE
                || !service.isConnected()
                || !isGameplaySessionActive()) {
            resetInteractionState();
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            detectLocalInteraction(sector);
            applyLocalBlocking(sector);
            pollClaimWait();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync coop interaction gate", ex);
        }
    }

    /**
     * Phase 20 M6: tell the guest once when the host has not answered its claim within
     * {@code max(1000, 4 x p95 RTT)} ms. The dialog stays open and usable either way — this is an
     * affordance, not a gate. Bypasses {@link #postFeed}'s per-kind rate limit on purpose: the tracker
     * already emits at most one line per claim, and two different docks a few seconds apart are two
     * things the player wants to hear about, not a flap.
     */
    private void pollClaimWait() {
        if (service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        String entityName = claimWaitTracker.pendingEntityName();
        String warning = claimWaitTracker.pollWarning(clockMillis.getAsLong(), p95RttMillisOrZero());
        if (warning == null) {
            return;
        }
        coop.ui.CoopFeed.post(warning, FEED_WARN_COLOR);
        intelFeed.noteEvent(warning + " (" + entityName + ")");
        CoopLog.info(CoopNetPump.class, "Coop interaction claim unanswered after "
                + coop.interaction.CoopClaimWaitTracker.waitThresholdMillis(p95RttMillisOrZero())
                + " ms entity=" + entityName);
    }

    /**
     * Is either client inside a battle right now? The bridge's own flags answer for both sides on both
     * roles; the shared combat pause intent is folded in because on the host it is asserted at
     * {@code BATTLE_BEGIN} time, one step ahead of anything else that could tell us.
     */
    private boolean eitherSideInCombat() {
        return battleBridge.isAnyCoopBattleActive() || pauseCoordinator.eitherInCombat();
    }

    /** The measured p95 RTT with "no sample yet" folded to 0 (the unmeasured/loopback contract). */
    private int p95RttMillisOrZero() {
        Integer p95 = linkQuality.p95RttMillis();
        return p95 == null ? 0 : p95;
    }

    /** A native Dweller ambush must own its shared light before a dialog can start combat. */
    boolean allowDwellerLightDialog(SectorEntityToken entity) {
        if (!shouldStreamFleet() || entity == null || !entity.isAlive()
                || entity.hasTag(com.fs.starfarer.api.impl.campaign.ids.Tags.FADING_OUT_AND_EXPIRING)) return false;
        String id = CoopLightWorld.ownedId(entity);
        String actor = sessionState.localPlayerId();
        if (id == null || actor == null || interactionGate.isBlockedFor(actor)) return false;
        if (id.equals(localInteractionEntityId)) {
            // Manually opened native dialogs already sent their own token. Do not replace that
            // generation with an automatic preclaim while its answer is still in flight.
            return actor.equals(interactionGate.holderOf(id))
                    && (service.role() == CoopConnectionRole.HOST || localLightInteractionToken != null);
        }
        long now = clockMillis.getAsLong();
        if (lightPreclaimEntityId != null && !id.equals(lightPreclaimEntityId)) releaseLightPreclaim();
        if (lightPreclaimEntityId == null) {
            lightPreclaimEntityId = id;
            lightPreclaimToken = UUID.randomUUID().toString();
            lightPreclaimNextSendAt = 0L;
        }
        lightPreclaimTouchedAt = now;
        if (actor.equals(interactionGate.holderOf(id))) return true;
        String name = entity.getName();
        if (name == null || name.isBlank()) name = "Abyssal Light";
        if (service.role() == CoopConnectionRole.HOST) {
            CoopInteractionGate.ClaimResult result = interactionGate.arbitrate(id, actor, name);
            if (!result.accepted()) return false;
            CoopMessages.Message accept = CoopMessages.interactionAccept(sessionState.sessionId(),
                    service.nextSeq(), now, id, actor, name, result.hostSeq());
            service.send(accept);
            log("outbound", accept);
            observeLightClaimReply("outbound_local", accept, false);
            return true;
        }
        if (service.role() == CoopConnectionRole.GUEST && now >= lightPreclaimNextSendAt) {
            CoopMessages.Message claim = CoopMessages.interactionClaim(sessionState.sessionId(),
                    service.nextSeq(), now, id, name, actor, lightPreclaimToken);
            service.send(claim);
            log("outbound", claim);
            claimWaitTracker.onClaimSent(id, name, now);
            lightPreclaimNextSendAt = now + 1_000L;
        }
        return false;
    }

    private void releaseLightPreclaim() {
        if (lightPreclaimEntityId == null) return;
        sendInteractionRelease(lightPreclaimEntityId);
        interactionGate.release(lightPreclaimEntityId, sessionState.localPlayerId());
        lightPreclaimEntityId = null;
        lightPreclaimToken = null;
        lightPreclaimNextSendAt = 0L;
    }

    private boolean matchesLightClaimToken(String entityId, String token) {
        return token != null && (Objects.equals(entityId, lightPreclaimEntityId)
                && token.equals(lightPreclaimToken)
                || Objects.equals(entityId, localInteractionEntityId)
                && token.equals(localLightInteractionToken));
    }

    private void detectLocalInteraction(SectorAPI sector) {
        String currentEntityId = null;
        String currentEntityName = null;
        CampaignUIAPI ui = sector.getCampaignUI();
        InteractionDialogAPI dialog = ui == null ? null : ui.getCurrentInteractionDialog();
        // Every open dialog claims its target, including the fleet dialog the guest opens by
        // engaging an NPC mirror: the mirror is a local entity with its own id, so the claim can
        // never collide with the host's claim on the real fleet and the gate stays out of the
        // engagement's way. (The Phase 14 spectator panel used to be excluded here; it was
        // replaced by banners on 2026-08-19, so there is nothing left to exclude.)
        if (dialog != null) {
            SectorEntityToken target = dialog.getInteractionTarget();
            if (target != null) {
                String sharedWreckId = coop.campaign.CoopWreckWorld.ownedId(target);
                String sharedLightId = CoopLightWorld.ownedId(target);
                currentEntityId = sharedLightId != null ? sharedLightId
                        : sharedWreckId == null ? coop.fleet.CoopEntityIds.keyOf(target) : sharedWreckId;
                currentEntityName = target.getName();
            }
        }
        // Phase 24 colony management. The colony screen is a CORE TAB, not a dialog: reached from the
        // command UI it docks nothing and has no interaction target at all, so the gate never saw it
        // and both players could edit one colony at once - and COLONY_MGMT ships absolute state, so
        // the loser's edit is overwritten with no refund for the credits it charged. One id for both
        // players, deliberately: with no API for "which colony is on screen" the whole editor is the
        // resource, and serialising it is what the plan's "the interaction gate prevents simultaneous
        // editing" criterion asks for. It outranks the dialog target because the tab is what the
        // player is actually editing; the dialog's own claim is re-taken when the tab closes.
        if (isColonyManagementOpen(ui)) {
            currentEntityId = COLONY_MANAGEMENT_ENTITY_ID;
            currentEntityName = COLONY_MANAGEMENT_ENTITY_NAME;
        }

        // Phase 18: a claim the host rejected takes the dialog away again, before any of the
        // claim/release bookkeeping below runs for it.
        if (forceCloseRejectedDialog(ui, dialog, currentEntityId, currentEntityName)) {
            return;
        }

        if (lightPreclaimEntityId != null) {
            if (lightPreclaimEntityId.equals(currentEntityId)) {
                // The native callback already obtained this claim before opening the dialog.
                if (localInteractionEntityId != null && !localInteractionEntityId.equals(currentEntityId)) {
                    sendInteractionRelease(localInteractionEntityId);
                    interactionGate.release(localInteractionEntityId, sessionState.localPlayerId());
                }
                localInteractionEntityId = currentEntityId;
                localLightInteractionToken = lightPreclaimToken;
                lightPreclaimEntityId = null;
                lightPreclaimToken = null;
                lightPreclaimNextSendAt = 0L;
            } else if (currentEntityId == null && clockMillis.getAsLong() >= lightPreclaimTouchedAt
                    && clockMillis.getAsLong() - lightPreclaimTouchedAt <= 2_000L) {
                return;
            } else {
                releaseLightPreclaim();
            }
        }

        if (Objects.equals(currentEntityId, localInteractionEntityId)) {
            return;
        }

        // The local interaction we were tracking has ended (dialog closed or target changed):
        // release the claim and tell the remote client.
        if (localInteractionEntityId != null) {
            sendInteractionRelease(localInteractionEntityId);
            // A Guest light lease is also native-dialog permission. Keeping its own accepted
            // holder after Leave would let the next automatic attempt skip its fresh Host ACK.
            if (service.role() == CoopConnectionRole.HOST
                    || coop.ambient.CoopLightBridge.isCanonicalId(localInteractionEntityId)) {
                interactionGate.release(localInteractionEntityId, sessionState.localPlayerId());
            }
            localInteractionEntityId = null;
            localLightInteractionToken = null;
        }

        // A new local interaction just opened: host arbitrates locally and broadcasts the accept;
        // guest requests the claim from the host. A still-rejected entity is skipped so a dialog
        // that reopens inside the forced-close window cannot restart the claim/reject ping-pong.
        if (currentEntityId != null && !rejectTracker.isRejected(currentEntityId)) {
            beginLocalInteraction(currentEntityId, currentEntityName);
        }
    }

    /**
     * Phase 18 forced close: dismiss the local player's dialog for an entity whose claim the host
     * rejected, on the frame after the reject arrived, and keep re-issuing until it is gone.
     *
     * <p>Narrow by construction — {@link CoopRejectTracker#onFrame} only fires while the dialog
     * currently open is the rejected one, so a dialog on any other entity is never touched.
     *
     * <p>Interaction with the rest of the guest machinery is passive: the input blocker is
     * suspended/unsuspended by {@code syncGuestInputBlocker} from whether a blocking screen is
     * open, so it releases by itself on the frame after the dialog goes; and nothing here touches
     * {@code setPaused} — the guest's screen-pause intent simply stops being sent once the dialog
     * closes, and the host's snapshot resumes driving the guest clock.
     *
     * @return true when a dismissal was issued this frame (the caller skips its claim/release
     *         bookkeeping while the close is in flight).
     */
    private boolean forceCloseRejectedDialog(CampaignUIAPI ui, InteractionDialogAPI dialog,
                                             String openEntityId, String openEntityName) {
        CoopRejectTracker.Action action = rejectTracker.onFrame(openEntityId);
        if (action == CoopRejectTracker.Action.NONE) {
            return false;
        }
        try {
            if (action == CoopRejectTracker.Action.DISMISS_AND_NOTIFY) {
                String name = openEntityName == null || openEntityName.isEmpty()
                        ? "this location" : openEntityName;
                // ASCII only: the campaign font is not guaranteed to carry an em dash (see the
                // Phase 17 respawn banner).
                String banner = remoteDisplayName() + " is using " + name + " - try again shortly";
                if (ui != null) {
                    ui.addMessage(banner);
                }
                CoopLog.info(CoopNetPump.class, "Coop force-closing rejected interaction dialog"
                        + " entityId=" + openEntityId);
                if (dialog != null && ui != null && ui.getCurrentCoreTab() != null) {
                    // Only reachable if the reject landed after the player already opened a core
                    // tab (trade/refit) from the dialog, which the ~100 ms race window makes very
                    // unlikely. Dismiss anyway: an open shop on the losing client is the defect
                    // this phase exists to close. Logged so a live occurrence is not a mystery.
                    CoopLog.warn(CoopNetPump.class, "Coop force-closing a rejected dialog while core"
                            + " tab " + ui.getCurrentCoreTab() + " is open entityId=" + openEntityId);
                }
            }
            if (dialog != null) {
                dialog.dismiss();
            } else if (COLONY_MANAGEMENT_ENTITY_ID.equals(openEntityId)) {
                // The colony editor has no dialog to dismiss, so the equivalent of taking the screen
                // away is switching the core UI off that tab. Re-issued every frame like the dismiss
                // until the tab is really gone, and the player can walk straight back in once the
                // other side lets go.
                leaveColonyManagementTab(ui);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to force-close rejected interaction dialog"
                    + " entityId=" + openEntityId, ex);
        }
        return true;
    }

    /** Whether the vanilla colony-management (OUTPOSTS) core tab is on screen. */
    private static boolean isColonyManagementOpen(CampaignUIAPI ui) {
        return ui != null && ui.getCurrentCoreTab() == com.fs.starfarer.api.campaign.CoreUITabId.OUTPOSTS;
    }

    /**
     * Bounces the local player out of the colony editor after a lost claim. There is no "close the
     * core UI" API, so this switches to the intel tab - the screen the colony list is reached from -
     * rather than leaving the player somewhere they cannot spend credits the peer's state is about
     * to overwrite.
     */
    private void leaveColonyManagementTab(CampaignUIAPI ui) {
        if (!isColonyManagementOpen(ui)) {
            return;
        }
        ui.showCoreUITab(com.fs.starfarer.api.campaign.CoreUITabId.INTEL);
    }

    /** Display name for the player holding the claim we lost; falls back to a neutral label. */
    private String remoteDisplayName() {
        String name = sessionState.remoteName();
        return name == null || name.isEmpty() ? "The other player" : name;
    }

    /**
     * Phase 18: {@code reportPlayerClosedMarket} routed through the campaign replicator. Only a
     * confirmation signal for the reject bookkeeping — see {@link CoopRejectTracker} for why the
     * per-frame observation stays authoritative — and the hook Phase 24's diff-on-close will use.
     */
    private void onLocalMarketClosed(String entityId, String marketId) {
        if (rejectTracker.onDialogClosed(entityId) || rejectTracker.onDialogClosed(marketId)) {
            CoopLog.info(CoopNetPump.class, "Coop rejected interaction cleared by market close"
                    + " marketId=" + marketId);
        }
    }

    private void beginLocalInteraction(String entityId, String entityName) {
        localInteractionEntityId = entityId;
        String localPlayerId = sessionState.localPlayerId();
        if (service.role() == CoopConnectionRole.HOST) {
            CoopInteractionGate.ClaimResult result = interactionGate.arbitrate(entityId, localPlayerId, entityName);
            if (result.accepted()) {
                CoopMessages.Message accept = CoopMessages.interactionAccept(
                        sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                        entityId, localPlayerId, entityName, result.hostSeq());
                service.send(accept);
                log("outbound", accept);
                observeLightClaimReply("outbound_local", accept, false);
            } else if (rejectTracker.onRejected(entityId)) {
                // Phase 18 applied to the host's own lost race. Logging it and leaving the dialog up
                // put both players in the same shop - exactly the state this gate exists to prevent,
                // and the host is the side whose open market screen the guest's re-open re-rolls.
                // The same tracker the guest uses closes it on the next frame, banner included, and
                // localInteractionEntityId stays set so no re-claim loop starts.
                CoopLog.warn(CoopNetPump.class, "Host opened interaction on entityId=" + entityId
                        + " already claimed by " + result.rejectedByPlayerId()
                        + "; closing the local dialog");
            }
        } else {
            localLightInteractionToken = coop.ambient.CoopLightBridge.isCanonicalId(entityId)
                    ? UUID.randomUUID().toString() : null;
            CoopMessages.Message claim = CoopMessages.interactionClaim(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    entityId, entityName, localPlayerId, localLightInteractionToken);
            service.send(claim);
            log("outbound", claim);
            // Phase 20 M6: start the round-trip clock. The dialog is already open (optimistic model);
            // this only decides when the player is told that the confirmation is taking a while.
            claimWaitTracker.onClaimSent(entityId, entityName, clockMillis.getAsLong());
        }
    }

    private void sendInteractionRelease(String entityId) {
        // The player closed the dialog. Whatever the host was going to say about it no longer needs
        // a "still waiting" notice attached to a screen that is gone.
        claimWaitTracker.onAnswered(entityId);
        CoopMessages.Message release = CoopMessages.interactionRelease(
                sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                entityId, sessionState.localPlayerId());
        service.send(release);
        log("outbound", release);
    }

    private void applyLocalBlocking(SectorAPI sector) {
        String localPlayerId = sessionState.localPlayerId();
        CoopInteractionClaim blocking = localPlayerId == null
                ? null
                : interactionGate.blockingClaimFor(localPlayerId);
        if (blocking != null) {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                // Engine-level guard: stop a new interaction dialog from opening this frame.
                ui.setDisallowPlayerInteractionsForOneFrame();
            }
            // Guest-only input lock (consume world input except camera). No-op on host.
            timeLock.setInteractionBlocked(true);
            if (!blocking.entityName().equals(lastBlockedEntityName)) {
                if (ui != null) {
                    ui.addMessage("Remote player is interacting: " + blocking.entityName());
                }
                lastBlockedEntityName = blocking.entityName();
            }
        } else {
            timeLock.setInteractionBlocked(false);
            lastBlockedEntityName = null;
        }
    }

    private void resetInteractionState() {
        lightMessageHold.drop("interaction_state_reset", clockMillis.getAsLong());
        // Session end / disconnect also ends any pending forced close and drops parked claims: the
        // dialog the rejection referred to belongs to a session that no longer exists.
        boolean hadRejection = rejectTracker.clear();
        claimWaitTracker.clear();
        boolean hadDelayedClaims = !delayedInteractionClaims.isEmpty();
        delayedInteractionClaims.clear();
        boolean hadLightPreclaim = lightPreclaimEntityId != null;
        lightPreclaimEntityId = null;
        lightPreclaimToken = null;
        localLightInteractionToken = null;
        lightPreclaimNextSendAt = 0L;
        // The gate itself is asked, not just the four side flags. A remote claim accepted inside
        // this frame's inbound drain is recorded in the gate and in none of them (applyLocalBlocking
        // has not run for it yet), so a link that dies on that same frame used to skip the clear and
        // carry the claim into the next session, where it blocked every local interaction.
        if (localInteractionEntityId == null && lastBlockedEntityName == null
                && !hadRejection && !hadDelayedClaims && !hadLightPreclaim && interactionGate.isEmpty()) {
            return;
        }
        localInteractionEntityId = null;
        lastBlockedEntityName = null;
        interactionGate.clear();
        try {
            timeLock.setInteractionBlocked(false);
        } catch (RuntimeException ex) {
            // No active sector to clear the blocker on; the blocker is removed by syncGuestInputBlocker.
        }
    }

    private String lastDialogDebug = "";

    /**
     * Dormant diagnostic (guest only), off unless {@link CoopDebug#diagnosticsEnabled()}: logs the
     * interaction-dialog + coop gate/pause state whenever it changes, to investigate why a guest's
     * station dialog options fail to repopulate after exiting the trade core tab. {@code hasOptions()}
     * distinguishes a population failure (false) from a pure render glitch (true).
     */
    private void debugDialogState() {
        if (!CoopDebug.diagnosticsEnabled()
                || service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) {
                return;
            }
            InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
            String state;
            if (dialog == null) {
                state = "dialog=none"
                        + " coreTab=" + ui.getCurrentCoreTab()
                        + " showDialog=" + ui.isShowingDialog()
                        + " showMenu=" + ui.isShowingMenu()
                        + " paused=" + sector.isPaused();
            } else {
                SectorEntityToken target = dialog.getInteractionTarget();
                boolean hasOptions = false;
                try {
                    hasOptions = dialog.getOptionPanel() != null && dialog.getOptionPanel().hasOptions();
                } catch (RuntimeException ignored) {
                    // option panel not ready this frame
                }
                String localPlayerId = sessionState.localPlayerId();
                CoopInteractionClaim blocking = localPlayerId == null
                        ? null : interactionGate.blockingClaimFor(localPlayerId);
                state = "dialog=" + (target == null ? "null" : target.getId())
                        + " hasOptions=" + hasOptions
                        + " coreTab=" + ui.getCurrentCoreTab()
                        + " showDialog=" + ui.isShowingDialog()
                        + " paused=" + sector.isPaused()
                        + " inFastAdvance=" + sector.isInFastAdvance()
                        + " blocked=" + (blocking != null)
                        + " screenOwnsInput=" + isVanillaBlockingScreenOpen(sector)
                        + " trackedEntity=" + localInteractionEntityId;
            }
            if (!state.equals(lastDialogDebug)) {
                CoopLog.info(CoopNetPump.class, "Coop dialog-debug " + state);
                lastDialogDebug = state;
            }
        } catch (RuntimeException | LinkageError ex) {
            // diagnostics must never disrupt the pump
        }
    }

    /**
     * Phase 14 solo own-fleet combat. Drives the battle lifecycle on the engaging client, the shared
     * combat pause intent on the host, and the spectator status panel on whichever client is not
     * fighting. Runs while paused (the spectator's world is paused by definition) and while the
     * session is down, so the bridge can log a discarded battle result and release the panel.
     */
    private void tickBattleBridge() {
        try {
            battleBridge.tickCampaign(Global.getSector(), isGameplaySessionActive(), clockMillis.getAsLong());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to tick coop battle bridge", ex);
        }
    }

    private void handleBattleMessage(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            CoopLog.warn(CoopNetPump.class,
                    "Coop ignoring pre-session battle message type=" + message.type());
            return;
        }
        battleBridge.handle(message);
    }

    /**
     * Phase 15 host side: the guest fought a battle and is reporting its campaign consequences. Only
     * the host integrates — {@code BATTLE_RESULT} is a guest&rarr;host report, never a broadcast.
     */
    private void handleBattleResult(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.HOST || !isGameplaySessionActive()) {
            return;
        }
        try {
            CoopMessages.Payload payload = CoopMessages.payload(message);
            CoopBattleResult result = CoopBattleResult.decode(
                    payload.requiredString("battleId"),
                    payload.requiredString("engagingPlayerId"),
                    payload.requiredString("outcome"),
                    (int) payload.requiredLong("engagingFleetSize"),
                    payload.requiredString("body"));
            String guestId = message.senderId() != null && !message.senderId().isBlank()
                    ? message.senderId() : result.engagingPlayerId();
            // Task R3: the commission bounty reads the host's still-live fleets, so it must run
            // before both the person/system bounty settlement (which can despawn a bounty target)
            // and the reconciler. Its own battle-id ledger makes a re-delivery free.
            campaignReplicator.onGuestBattleResultForCommission(result, guestId);
            // Phase 34: evaluate and settle host person/system bounties BEFORE the reconciler
            // despawns the destroyed fleets, or PersonBountyIntel ends as END_OTHER with no payout.
            bountyAuthority().onGuestBattleResultPreReconcile(
                    result, sessionState.sessionId(), guestId);
            // Dedup guarantee: apply() is the battle-id ledger and returns false for a repeat, so a
            // resent BATTLE_RESULT cannot double-count the guest's battle.
            if (battleResultReconciler.apply(result)) {
                noteBattleForStats(result);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply BATTLE_RESULT", ex);
        }
    }

    // ---- Phase 33: AI-ally battles ---------------------------------------------------------------

    /**
     * The piloting side, once per frame: ask the partner's mirror whether vanilla pulled it into a
     * battle here, and whether that battle has finished.
     *
     * <p>Both halves are one-shot by construction - {@code takeAllyBattleJoin} and
     * {@code takeAllyBattleOutcome} hand their value over once per battle and then answer null - so
     * this is a poll rather than a listener, and a frame that has nothing to report costs two null
     * checks.
     *
     * <p><b>Why a poll at all.</b> The 2026-09-20 spike measured the join landing on the guest's
     * engine only after the encounter dialog closed, because no per-frame mod code runs under a
     * blocking screen. There is no callback for "vanilla added a fleet to a battle", so the mirror
     * watches its own {@code getBattle()} and the pump reads what it saw the next frame it gets one.
     *
     * <p><b>R9.3: two callers, not one.</b> This used to run only from the campaign slot, immediately
     * behind {@link #tickBattleBridge()} - and the campaign slot is exactly what stops for the
     * duration of the battle being reported, so the join and the result always arrived after the
     * fight. The combat frame now calls it too (the bridge forwards its frame through
     * {@link coop.combat.CoopBattleBridge#setAllyBattlePoller(Runnable)}), and that is where the
     * events of a battle actually happen. The campaign slot keeps its own call: a battle can also be
     * resolved on a frame that resumes the campaign, and taking the outcome there is what releases
     * the mirror's member-state freeze before the snapshot apply, so the owner's next snapshot lands
     * in the same frame instead of one later.
     */
    private void tickAllyBattle() {
        if (!isGameplaySessionActive()) {
            return;
        }
        try {
            // R9.3: the edges are detected by this poll, not by taking the event. It used to run only
            // inside the campaign shields pass, i.e. never during the battle it reports - so the
            // combat frame has to drive it here, before the join/outcome are taken.
            fleetMirror.pollAllyBattleSurface();
            coop.combat.CoopAllyBattleJoin join = fleetMirror.takeAllyBattleJoin();
            if (join != null) {
                sendAllyBattleJoin(join);
            }
            coop.combat.CoopAllyBattleOutcome outcome = fleetMirror.takeAllyBattleOutcome();
            if (outcome != null) {
                sendAllyBattleResult(outcome);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to poll the coop ally battle surface", ex);
        }
    }

    private void sendAllyBattleJoin(coop.combat.CoopAllyBattleJoin join) {
        long now = clockMillis.getAsLong();
        // R9.4: the partner's fleet is fighting on this side, so this battle's ordinary loot is
        // shared under coop.lootSplit when it ends.
        allyJoinedLocalBattle = true;
        CoopMessages.Message message = CoopMessages.allyBattleJoin(sessionState.sessionId(),
                service.nextSeq(), now, join.ownerPlayerId(), sessionState.localPlayerId(),
                join.enemySummary());
        service.send(message);
        service.flushOutbound();
        CoopLog.info(CoopNetPump.class, "Coop ALLY_BATTLE_JOIN sent owner=" + join.ownerPlayerId()
                + " enemy=" + (join.enemySummary().isEmpty() ? "(unnamed)" : join.enemySummary()));
    }

    /**
     * Sent whether or not the battle cost the owner anything. An empty outcome is the owner's only
     * word that the fight is over - the alternative is a HUD line about a battle that never gets an
     * ending - and it is cheap: one message per battle, not per frame.
     */
    private void sendAllyBattleResult(coop.combat.CoopAllyBattleOutcome outcome) {
        long now = clockMillis.getAsLong();
        // The same shape the credit ledger mints, for the same reason: nextSeq restarts at 1 on a
        // fresh service, so the session id is what keeps a rejoined session from reusing an id the
        // owner already applied.
        String ledgerId = sessionState.sessionId() + "-" + sessionState.localPlayerId()
                + "-" + service.nextSeq();
        CoopMessages.Message message = CoopMessages.allyBattleResult(sessionState.sessionId(),
                service.nextSeq(), now, ledgerId, sessionState.localPlayerId(), outcome);
        service.send(message);
        service.flushOutbound();
        CoopLog.info(CoopNetPump.class, "Coop ALLY_BATTLE_RESULT sent ledger=" + ledgerId
                + " owner=" + outcome.ownerPlayerId()
                + " destroyed=" + outcome.destroyedMemberIds().size()
                + " survivors=" + outcome.survivors().size()
                + (outcome.isEmpty() ? " (nothing to apply; the owner still gets its banner)" : ""));
    }

    private final coop.chat.CoopChatService chatService = new coop.chat.CoopChatService();


    /** Host &rarr; guest fleet/cargo/credits/officer restore from {@code coop.guestFleetSnapshots}. */
    private void handleGuestSnapshotRestore(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type()) || service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        if (!guestFreshlyAdoptedCampaign
                && !coop.ui.CoopInGameLauncherSession.shared().loadedHostSharedSave()) {
            // A guest that kept its own save already has its fleet; overwriting it with whatever the
            // host stored last session would silently roll back progress. A guest that loaded the
            // host's shared save, however, has the HOST's fleet even when the save already carried
            // the host's campaign id (so no id adoption happened) - it must accept the restore.
            if (CoopDebug.diagnosticsEnabled()) {
                CoopLog.info(CoopNetPump.class, "Coop ignoring GUEST_SNAPSHOT_RESTORE: this campaign"
                        + " was not adopted this launch and the loaded save is not the host's");
            }
            return;
        }
        guestFreshlyAdoptedCampaign = false;
        try {
            coop.save.CoopGuestSnapshot snapshot =
                    coop.save.CoopGuestSnapshot.decodeBody(CoopMessages.parseBody(message));
            if (snapshot == null) {
                return;
            }
            // Whose fleet is this, on this side? The host resolves by the id it accepted, but a host
            // save can still hold a record for a different player, and applying it would replace this
            // guest's ships and credits with someone else's. Refuse loudly instead.
            String myId = coop.save.CoopGuestSnapshotResolver.normalizeId(sessionState.localPlayerId());
            String myName = coop.save.CoopGuestSnapshotResolver.identifyingName(sessionState.localName());
            String snapshotId = coop.save.CoopGuestSnapshotResolver.normalizeId(snapshot.getPlayerId());
            String snapshotName = coop.save.CoopGuestSnapshotResolver.identifyingName(snapshot.getPlayerName());
            boolean mine = (!myId.isEmpty() && myId.equals(snapshotId))
                    || (!myName.isEmpty() && !snapshotName.isEmpty()
                            && myName.equalsIgnoreCase(snapshotName));
            if (!mine) {
                CoopLog.warn(CoopNetPump.class, "Coop ignored a fleet snapshot that belongs to another"
                        + " player: local id=" + myId + " name='" + myName + "', snapshot id="
                        + snapshotId + " name='" + snapshotName + "'; this guest's fleet was left alone");
                postFeed(FEED_GUEST_FLEET, clockMillis.getAsLong(),
                        coop.ui.CoopUiLang.tr(
                                "Co-op: the host sent a fleet that is not yours - ignored, your fleet was"
                                        + " left alone.",
                                "Кооп: хост прислал чужой флот - пропущено, ваш флот не тронут."),
                        FEED_WARN_COLOR);
                return;
            }
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            if (sector != null) {
                coop.save.CoopGuestSnapshotRestorer.RestoreReport report =
                        coop.save.CoopGuestSnapshotRestorer.restore(
                                snapshot, coop.save.CoopGuestSnapshotRestorer.liveTarget(sector));
                if (report.applied()) {
                    CoopLog.info(CoopNetPump.class, "Coop applied the host's guest fleet restore: ships="
                            + report.shipsRestored() + " credits=" + Math.round(report.creditsRestored()));
                    coop.ui.CoopFeed.post("Co-op: restored your saved fleet (" + report.shipsRestored()
                                    + " ships, " + Math.round(report.creditsRestored()) + " credits).",
                            null, coop.ui.CoopFeed.Severity.IMPORTANT);
                } else {
                    CoopLog.warn(CoopNetPump.class, "Coop received this guest's fleet snapshot but"
                            + " could not apply it (no player fleet or no cargo yet); nothing was changed");
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply GUEST_SNAPSHOT_RESTORE", ex);
        }
    }



    /** Host &rarr; guest whitelisted Galatia ({@code $ga*}) and Sindrian Diktat ({@code $sd*}) flags. */
    private void handleStoryState(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type()) || service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        try {
            storyAuthority().applyGuestBody(CoopMessages.parseBody(message));
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply STORY_STATE", ex);
        }
    }

    /** Lazily created story-flag sync authority; mirrors {@link #bountyAuthority()}. */
    private coop.campaign.CoopStorySyncAuthority storyAuthority() {
        if (storyAuthority == null) {
            storyAuthority = new coop.campaign.CoopStorySyncAuthority(
                    clockMillis,
                    body -> {
                        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                                || !isGameplaySessionActive()) {
                            return;
                        }
                        CoopMessages.Message msg = CoopMessages.storyState(
                                sessionState.sessionId(), service.nextSeq(),
                                clockMillis.getAsLong(), body);
                        service.send(msg);
                        log("outbound", msg);
                    });
        }
        return storyAuthority;
    }

    private void syncStoryReplication() {
        boolean streaming = shouldStreamFleet();
        boolean sessionHeld = streaming || reconnect.active();
        if (!sessionHeld) {
            if (storyReplicationStreaming) {
                if (storyAuthority != null) {
                    storyAuthority.dispose();
                }
                storyReplicationStreaming = false;
            }
            return;
        }
        if (!storyReplicationStreaming) {
            storyReplicationStreaming = true;
            if (storyAuthority != null) {
                storyAuthority.rearmBroadcast();
            }
        }
        if (!streaming) {
            return;
        }
        if (service.role() == CoopConnectionRole.HOST && peerProvenForOutbound()) {
            storyAuthority().tickHost();
        }
    }

    /** Bidirectional direct player-to-player trade frame (two-phase, see {@link coop.trade.CoopTradeSession}). */
    void handleTradeSync(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            coop.trade.CoopTradeSession.WireFrame frame =
                    coop.trade.CoopTradeSession.decodeOffer(CoopMessages.parseBody(message));
            if (frame == null) {
                return;
            }
            String localId = sessionState.localPlayerId();
            String remoteId = frame.playerId().isEmpty()
                    ? (message.senderId() == null ? "partner" : message.senderId()) : frame.playerId();
            if (localId.equals(remoteId)) {
                return;
            }
            String remoteName = sessionState.guestDisplayName(remoteId);
            boolean abortFrame = coop.trade.CoopTradeSession.ACTION_ABORT.equals(frame.action())
                    || coop.trade.CoopTradeSession.ACTION_CANCEL.equals(frame.action());
            if (abortFrame) {
                if (activeTradeSession != null && activeTradeSession.tradeId().equals(frame.tradeId())) {
                    // Rolls this side's half back if it had already been applied: an abort after a
                    // commit must not leave one fleet holding the goods. The echoed ABORT is how the
                    // partner learns its own frame landed and stops repeating it.
                    for (String wire : activeTradeSession.abortFromRemote(remoteId, tradeBridge(),
                            frame.reason())) {
                        sendTradeFrame(remoteId, wire);
                    }
                    if (!tradeDialogs.isShown()) {
                        tradeDialogs.close();
                        coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                        remoteName + " cancelled the trade.",
                                        remoteName + " отменил обмен."),
                                null, coop.ui.CoopFeed.Severity.IMPORTANT);
                    }
                }
                return;
            }
            boolean newlyOpened = false;
            if (activeTradeSession == null || !activeTradeSession.tradeId().equals(frame.tradeId())) {
                // A trade for a different id replaces whatever this machine was in the middle of. The
                // previous one is retired first — rolled back and announced — because simply dropping
                // the reference leaves the old partner able to confirm a trade that no longer exists
                // here, and leaves this fleet holding a half that nobody will ever settle.
                retireActiveTrade(localId, "superseded");
                activeTradeSession = new coop.trade.CoopTradeSession(frame.tradeId(), remoteId, localId);
                activeTradeBridge = new coop.trade.CoopTradeTransfer(coop.trade.CoopTradeFleet.local());
                newlyOpened = true;
            }
            // The session owns the handshake: it answers with the frames this client must send back
            // (READY / COMMITTED / ABORT / ACK), and never applies anything on CONFIRM alone.
            for (String wire : activeTradeSession.onRemote(remoteId, frame.action(), frame.reason(),
                    frame.offer(), frame.pairDigest(), tradeBridge())) {
                sendTradeFrame(remoteId, wire);
            }
            if (newlyOpened) {
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                remoteName + " opened a direct trade with you!",
                                remoteName + " предлагает обмен!"),
                        com.fs.starfarer.api.util.Misc.getHighlightColor(),
                        coop.ui.CoopFeed.Severity.IMPORTANT);
            }
            coop.trade.CoopTradeSession.State st = activeTradeSession.state();
            if (st == coop.trade.CoopTradeSession.State.OPEN
                    || st == coop.trade.CoopTradeSession.State.LOCKED
                    || st == coop.trade.CoopTradeSession.State.READY) {
                if (dialogSpectatorDialogs.isRequested()) {
                    dialogSpectatorDialogs.close();
                }
                // R6.1: the native observation window holds the same exclusive dialog slot.
                if (nativeWatchDialog != null) {
                    coop.ui.CoopDialogSpectatorNativePlugin openNative = nativeWatchDialog;
                    nativeWatchDialog = null;
                    openNative.close();
                }
                openTradeDialog(activeTradeSession, localId, remoteId);
            } else if (st == coop.trade.CoopTradeSession.State.COMMITTED && !tradeDialogs.isShown()) {
                tradeDialogs.close();
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Trade with " + remoteName + " completed!",
                                "Обмен с " + remoteName + " успешно завершён!"),
                        com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                        coop.ui.CoopFeed.Severity.IMPORTANT);
            } else if (st == coop.trade.CoopTradeSession.State.CANCELLED && !tradeDialogs.isShown()) {
                // A phase refused locally while the dialog was still queued behind another screen.
                tradeDialogs.close();
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Trade with " + remoteName + " was cancelled ("
                                        + activeTradeSession.cancelReason() + ").",
                                "Обмен с " + remoteName + " отменён ("
                                        + activeTradeSession.cancelReason() + ")."),
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle TRADE_SYNC", ex);
        }
    }

    /** Host or guest: nearby partner offers to reinforce a battle within {@code coop.allyJoinRange}. */
    void handleAllyJoinOffer(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            coop.combat.CoopAllyReinforceCoordinator.JoinOffer offer =
                    coop.combat.CoopAllyReinforceCoordinator.decodeOffer(CoopMessages.parseBody(message));
            if (offer == null) {
                return;
            }
            // R5-2 M3: an offer addressed to another guest can reach this screen (a broadcast from
            // a pre-R5 peer, or a unicast the transport had to broadcast). Never show somebody
            // else's invitation as if it were ours.
            String localId = sessionState.localPlayerId();
            if (!offer.recipientPlayerId().isEmpty()
                    && !offer.recipientPlayerId().equals(localId)) {
                return;
            }
            if (!allyJoinMayRequest()) {
                return;
            }
            coop.ui.CoopAllyJoinDialogPlugin plugin = new coop.ui.CoopAllyJoinDialogPlugin(
                    offer, (choice, scope) -> onLocalAllyJoinDecision(offer, choice, scope),
                    localPlayerName(service.role()));
            allyJoinDialogs.request(plugin);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle ALLY_JOIN_OFFER", ex);
        }
    }

    private void onLocalAllyJoinDecision(coop.combat.CoopAllyReinforceCoordinator.JoinOffer offer,
                                         coop.combat.CoopAllyReinforceCoordinator.JoinChoice choice,
                                         coop.combat.CoopAllyDeployFilter.ShipScope scope) {
        allyJoinDialogs.close();
        allyReinforce.noteLocalChoice(choice);
        lastAllyJoinOfferId = offer.offerId();
        String localId = sessionState.localPlayerId();
        // The host cannot see which of the mirror's hulls is the one we are flying, so a one-ship
        // join names the hull explicitly. It is a hint on the wire: an old host ignores the field,
        // a new host falls back to the mirror's flagship and then the first deployable ship.
        String flagshipHullId = scope == coop.combat.CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY
                ? localFlagshipHullId() : "";
        coop.combat.CoopAllyReinforceCoordinator.JoinReply reply =
                new coop.combat.CoopAllyReinforceCoordinator.JoinReply(
                        offer.offerId(), localId, choice, scope, flagshipHullId);
        String encoded = coop.combat.CoopAllyReinforceCoordinator.encodeReply(reply);
        CoopMessages.Message msg = CoopMessages.allyJoinReply(
                sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), encoded);
        if (service.role() == CoopConnectionRole.HOST && !offer.fighterPlayerId().isEmpty()) {
            service.sendTo(offer.fighterPlayerId(), msg);
        } else {
            service.send(msg);
        }
        CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_REPLY sending offer=" + offer.offerId()
                + " choice=" + choice + " scope=" + scope
                + (flagshipHullId.isEmpty() ? "" : " flagshipHull=" + flagshipHullId));
        switch (choice) {
            case JOIN_LIVE_COMBAT -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                    "Co-op: joining " + offer.fighterName() + "'s battle — live real-time ship piloting will start!",
                    "Кооп: входим в бой с " + offer.fighterName() + " — скоро откроется живое управление кораблём!"),
                    com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                    coop.ui.CoopFeed.Severity.IMPORTANT);
            case JOIN_AI -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                    "Co-op: joining " + offer.fighterName() + "'s battle as an AI ally — you will watch as an observer.",
                    "Кооп: входим в бой с " + offer.fighterName() + " как ИИ-союзник — ты будешь смотреть бой наблюдателем."),
                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
            case DECLINE -> coop.ui.CoopFeed.post(
                    "Co-op: declined battle reinforcement.",
                    null, coop.ui.CoopFeed.Severity.INFO);
        }
    }

    /**
     * Fighting side receives the partner's choice and pulls their mirror into the battle if accepted.
     *
     * <p><b>Every path answers.</b> The three refusals this used to take silently ({@code battle ==
     * null} because the fight had ended, no mirror in the location, {@code join} refused) now send an
     * {@code ALLY_JOIN_RESULT} naming the reason, and the success path sends {@code JOINED} with the
     * number of ships. The guest had already told its own player "joining ...", so silence was
     * indistinguishable from a join still travelling — and with the drop-in bug on top of it, it
     * stayed that way for the whole battle.
     */
    void handleAllyJoinReply(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        String partnerId = "";
        String offerId = "";
        try {
            coop.combat.CoopAllyReinforceCoordinator.JoinReply reply =
                    coop.combat.CoopAllyReinforceCoordinator.decodeReply(CoopMessages.parseBody(message));
            if (reply == null) {
                return;
            }
            offerId = reply.offerId();
            partnerId = reply.partnerPlayerId().isEmpty()
                    ? (message.senderId() == null ? sessionState.remotePlayerId() : message.senderId())
                    : reply.partnerPlayerId();
            // R5-2 M3: the offer ledger is keyed by (replier, offer), so a reply can only retire
            // the invitation addressed to its sender.
            allyReinforce.consumeOutgoingOffer(partnerId, reply.offerId());
            // 0.4.5: the guest's ship-count choice travels with the reply. Record it before any
            // authority frame can deploy, so the drop-in loop and the mid-battle path both read the
            // same request. An old peer's reply decodes to WHOLE_FLEET — the behaviour it had.
            coop.combat.CoopBattleBridge.notePartnerDeployRequest(
                    partnerId, reply.scope(), reply.flagshipHullId());
            CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_REPLY offer=" + offerId + " from "
                    + describeAlly(partnerId) + ": choice=" + reply.choice()
                    + " scope=" + reply.scope()
                    + (reply.flagshipHullId().isEmpty() ? ""
                    : " flagshipHull=" + reply.flagshipHullId()));
            if (!reply.choice().joinsBattle()) {
                CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_REPLY offer=" + offerId + " from "
                        + describeAlly(partnerId) + ": declined; answering DECLINED");
                sendAllyJoinResult(partnerId, offerId,
                        coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.DECLINED,
                        "the invitation was declined");
                coop.ui.CoopFeed.post("Co-op: partner declined to join this battle.",
                        null, coop.ui.CoopFeed.Severity.INFO);
                return;
            }
            // R7.0: a battle run by the 3D Sector mod has no vanilla ships to seat or stream.
            // Refuse before any mirror hull is pulled into it, and answer with its own outcome so
            // the guest's feed says what happened instead of blaming its fleet (JOIN_FAILED).
            if (reply.choice() == coop.combat.CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT) {
                coop.combat.live.CoopStarsector3DGuard.Decision threeD =
                        coop.combat.live.CoopStarsector3DGuard.decision();
                if (refusedByThreeDFuse(threeD, "ally join", "")) {
                    sendAllyJoinResult(partnerId, offerId,
                            coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.LIVE_3D_UNAVAILABLE,
                            coop.combat.live.CoopStarsector3DGuard.blockedDetail());
                    return;
                }
                coop.combat.live.CoopStarsector3DGuard.logDecision(threeD, "ally join", "");
            }
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.BattleAPI battle = player == null ? null : player.getBattle();
            if (battle == null || player.getContainingLocation() == null) {
                String detail = battle == null
                        ? "no battle is running on this side any more"
                        : "this side has no current location for the fight";
                CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_REPLY offer=" + offerId + " from "
                        + describeAlly(partnerId) + ": " + detail + "; answering NO_BATTLE");
                sendAllyJoinResult(partnerId, offerId,
                        coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.NO_BATTLE, detail);
                coop.ui.CoopFeed.post("Co-op: " + displayNameFor(partnerId)
                                + " accepted, but this battle is already over.",
                        null, coop.ui.CoopFeed.Severity.INFO);
                return;
            }
            // R5-2 M3: the replier's OWN mirror, not the first player-mirror in the location. The
            // old scan broke on the first one, so with two guests the second reply joined the first
            // guest's fleet again and its own ships never entered the fight.
            CampaignFleetAPI mirror = findPartnerMirrorFleet(partnerId);
            if (mirror == null) {
                String detail = "no mirror fleet for you is in this system";
                CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_REPLY offer=" + offerId
                        + " for " + describeAlly(partnerId) + ": " + detail
                        + "; answering NO_MIRROR");
                sendAllyJoinResult(partnerId, offerId,
                        coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.NO_MIRROR, detail);
                coop.ui.CoopFeed.post("Co-op: " + displayNameFor(partnerId)
                                + " accepted, but their mirror fleet is not in this system.",
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                return;
            }
            if (!coop.combat.CoopAllyReinforceCoordinator.joinMirrorIntoBattle(battle, mirror)) {
                String detail = mirror.getName() + " could not be pulled into the battle";
                CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_REPLY offer=" + offerId
                        + " could not pull mirror " + mirror.getName() + " into the battle for "
                        + describeAlly(partnerId) + "; answering JOIN_FAILED");
                sendAllyJoinResult(partnerId, offerId,
                        coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.JOIN_FAILED, detail);
                coop.ui.CoopFeed.post("Co-op: " + mirror.getName()
                                + " could not join your battle (already engaged elsewhere).",
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                return;
            }
            // The live-combat authority needs to know which side-0 ships belong to THIS player.
            coop.combat.CoopBattleBridge.notePartnerMirrorFleet(partnerId, mirror);
            if (reply.choice() == coop.combat.CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT) {
                // R5-2 M2: arm this guest without dropping one that joined before it.
                liveCombatSession.armAuthorityForClient(partnerId,
                        sessionState.guestDisplayName(partnerId));
            } else if (reply.choice() == coop.combat.CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI) {
                // JOIN_AI: the fleet joins as an AI ally and the guest watches from a seat-less arena.
                liveCombatSession.armObserverForClient(partnerId,
                        sessionState.guestDisplayName(partnerId));
            }
            int ships = mirrorShipCount(mirror, reply.scope(), reply.flagshipHullId());
            // The hulls themselves go in on the first authority combat frame (and every second
            // after, until they are all present) — see ensurePartnerMirrorsSpawned. Nothing here
            // can spawn into an engine that does not exist yet.
            sendAllyJoinResult(partnerId, offerId,
                    coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.JOINED,
                    String.valueOf(ships));
            coop.ui.CoopFeed.post("Co-op: " + mirror.getName() + " joined your battle ("
                            + reply.choice().name() + ", " + reply.scope().name() + ", "
                            + ships + " ship(s))!",
                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle ALLY_JOIN_REPLY", ex);
            // A handler that threw is still a refusal the guest must not be left guessing about.
            sendAllyJoinResult(partnerId, offerId,
                    coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.JOIN_FAILED,
                    "the fighting side failed to process the join");
        }
    }

    /**
     * Guest side: what the fighting side actually did with the invitation this player accepted. The
     * local line said "joining ..." when the choice was made, so this is what turns it into an
     * outcome — including the two cases that used to be silence: the battle ended before the reply
     * landed, and the mirror could not be pulled in.
     *
     * <p>Package-private and driven directly by tests, exactly like {@link #handleAllyJoinReply}.
     */
    void handleAllyJoinResult(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            coop.combat.CoopAllyReinforceCoordinator.JoinResult result =
                    coop.combat.CoopAllyReinforceCoordinator.decodeResult(CoopMessages.parseBody(message));
            if (result == null) {
                return;
            }
            if (!result.offerId().isEmpty() && !lastAllyJoinOfferId.isEmpty()
                    && !result.offerId().equals(lastAllyJoinOfferId)) {
                CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_RESULT for offer " + result.offerId()
                        + " ignored: this player answered " + lastAllyJoinOfferId
                        + " (a leftover from an earlier battle)");
                return;
            }
            String fighter = displayNameFor(message.senderId());
            CoopLog.info(CoopNetPump.class, "Coop ALLY_JOIN_RESULT offer=" + result.offerId()
                    + " outcome=" + result.outcome() + " detail=" + result.detail()
                    + " from " + describeAlly(message.senderId()));
            switch (result.outcome()) {
                case JOINED -> {
                    int ships = parseCountOrZero(result.detail());
                    String en = ships > 0
                            ? "Co-op: fleet is in the fight (" + ships + " ship(s))."
                            : "Co-op: fleet is in the fight.";
                    String ru = ships > 0
                            ? "Кооп: флот в бою (" + ships + " кораблей)."
                            : "Кооп: флот в бою.";
                    coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(en, ru),
                            null, coop.ui.CoopFeed.Severity.IMPORTANT);
                }
                case NO_BATTLE -> {
                    coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                    "Co-op: " + fighter + "'s battle is already over — nothing to join.",
                                    "Кооп: бой " + fighter + " уже кончился — входить некуда."),
                            null, coop.ui.CoopFeed.Severity.IMPORTANT);
                    // The prompt, if it is somehow still up, is now lying about the state.
                    if (allyJoinDialogs.isRequested()) {
                        allyJoinDialogs.close();
                    }
                }
                case NO_MIRROR -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: your mirror fleet was not found in " + fighter + "'s system.",
                                "Кооп: ваш зеркальный флот не найден в системе " + fighter + "."),
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                case JOIN_FAILED -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: your fleet could not join " + fighter + "'s battle"
                                        + (result.detail().isEmpty() ? "" : " (" + result.detail() + ")") + ".",
                                "Кооп: ваш флот не смог войти в бой " + fighter
                                        + (result.detail().isEmpty() ? "" : " (" + result.detail() + ")") + "."),
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                case LIVE_3D_UNAVAILABLE -> {
                    // R7.0: the same line the fighting side's own feed carries, in this client's
                    // language. The generic JOIN_FAILED wording would blame the fleet, and the
                    // fleet is fine - the battle is a 3D one the co-op arena cannot fly.
                    coop.ui.CoopFeed.post(coop.combat.live.CoopStarsector3DGuard.blockedFeedLine(),
                            FEED_BAD_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
                    if (allyJoinDialogs.isRequested()) {
                        allyJoinDialogs.close();
                    }
                }
                case DECLINED -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: " + fighter + " noted that you are staying out of this battle.",
                                "Кооп: " + fighter + " учёл, что вы не участвуете в этом бою."),
                        null, coop.ui.CoopFeed.Severity.INFO);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle ALLY_JOIN_RESULT", ex);
        }
    }

    // ---- R5: PvP training arena --------------------------------------------------------------

    /**
     * Host side: whether the Intel page should offer a duel right now. A live gameplay session, a
     * connected host, exactly one guest (a duel is two players by definition) and no battle on either
     * side. Derived every frame rather than cached, so the button cannot outlive the state it needs.
     */
    boolean isPvpAvailable() {
        try {
            if (service.role() != CoopConnectionRole.HOST || sessionState.guestCount() != 1) {
                return false;
            }
            return coop.pvp.CoopPvpPolicy.mayOfferArena(
                    isGameplaySessionActive(),
                    service.isConnected(),
                    battleBridge.isAnyCoopBattleActive()
                            || liveCombatSession.role() != coop.combat.live.CoopLiveCombatSession.Role.NONE,
                    pvpInvites.isPending(clockMillis.getAsLong()));
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Host side: the "PvP duel" button. Opens the hull picker; sends nothing until the guest accepts. */
    void requestPvpSetupDialog() {
        if (!isPvpAvailable()) {
            return;
        }
        String guestId = sessionState.guestIds().isEmpty() ? "" : sessionState.guestIds().get(0);
        if (guestId.isEmpty()) {
            return;
        }
        java.util.List<coop.ui.CoopPvpSetupDialogPlugin.HullChoice> hulls = pvpHullChoices();
        if (hulls.isEmpty()) {
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: no combat ship is ready for a duel - bring a warship out of refit first.",
                            "Кооп: нет боевого корабля для дуэли - сначала выведите корабль из ремонта."),
                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
            return;
        }
        if (!pvpMayRequest()) {
            return;
        }
        coop.ui.CoopPvpSetupDialogPlugin plugin = new coop.ui.CoopPvpSetupDialogPlugin(
                hulls, sessionState.guestDisplayName(guestId),
                (host, guest) -> sendPvpOffer(guestId, host, guest),
                () -> pvpSetupDialogs.close());
        pvpSetupDialogs.request(plugin);
    }

    /** The player's own warships that can be put in a duel, one record each. Read-only. */
    java.util.List<coop.ui.CoopPvpSetupDialogPlugin.HullChoice> pvpHullChoices() {
        java.util.List<coop.ui.CoopPvpSetupDialogPlugin.HullChoice> out = new java.util.ArrayList<>();
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            if (player == null || player.getFleetData() == null) {
                return out;
            }
            for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                    : player.getFleetData().getMembersListCopy()) {
                if (member == null || member.isFighterWing() || member.isMothballed()
                        || member.isCivilian()) {
                    continue;
                }
                String variantId = member.getVariant() == null
                        || member.getVariant().getHullVariantId() == null
                        ? "" : member.getVariant().getHullVariantId().trim();
                if (variantId.isEmpty()) {
                    continue;
                }
                try {
                    if (!member.canBeDeployedForCombat()) {
                        continue;
                    }
                } catch (RuntimeException | LinkageError ignored) {
                    // A hull that will not answer is offered anyway; the battle decides.
                }
                out.add(new coop.ui.CoopPvpSetupDialogPlugin.HullChoice(
                        member.getId(), member.getShipName(), variantId, member.isFlagship()));
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop PvP: could not read the player's hulls", ex);
        }
        return out;
    }

    /** Host side: records the offer, sends it to the guest and waits. Nothing starts here. */
    private void sendPvpOffer(String guestId,
                              coop.ui.CoopPvpSetupDialogPlugin.HullChoice host,
                              coop.ui.CoopPvpSetupDialogPlugin.HullChoice guest) {
        pvpSetupDialogs.close();
        try {
            long now = clockMillis.getAsLong();
            pvpInviteSeq++;
            coop.pvp.CoopPvpInvite invite = new coop.pvp.CoopPvpInvite(
                    coop.pvp.CoopPvpInvite.newInviteId(sessionState.sessionId(), pvpInviteSeq),
                    sessionState.localPlayerId(), guestId,
                    host.variantId(), guest.variantId(), host.label(), guest.label(), now);
            if (!pvpInvites.open(invite, now)) {
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: the duel invitation could not be built.",
                                "Кооп: приглашение на дуэль не удалось собрать."),
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                return;
            }
            pvpHostMemberId = host.memberId();
            pvpGuestMemberId = guest.memberId();
            pvpExpiryNotified = false;
            CoopMessages.Message message = CoopMessages.pvpInvite(
                    sessionState.sessionId(), service.nextSeq(), now,
                    coop.pvp.CoopPvpInvite.encodeOffer(invite));
            service.sendTo(guestId, message);
            service.flushOutbound();
            CoopLog.info(CoopNetPump.class, "Coop PvP: offer " + invite.inviteId() + " sent to "
                    + describeAlly(guestId) + " hostShip=" + host.variantId()
                    + " guestShip=" + guest.variantId());
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: duel invitation sent to " + sessionState.guestDisplayName(guestId)
                                    + " - waiting for an answer.",
                            "Кооп: приглашение на дуэль отправлено "
                                    + sessionState.guestDisplayName(guestId) + " - ждём ответ."),
                    com.fs.starfarer.api.util.Misc.getHighlightColor(),
                    coop.ui.CoopFeed.Severity.IMPORTANT);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop PvP: could not send the duel invitation", ex);
        }
    }

    /**
     * One {@code PVP_INVITE} frame: an offer on the guest's machine, an answer on the host's. The
     * body says which; the role is checked too, so a reply cannot be mistaken for an offer.
     */
    void handlePvpInvite(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        String body = CoopMessages.parseBody(message);
        if (body == null || body.isBlank()) {
            return;
        }
        try {
            if (service.role() == CoopConnectionRole.GUEST) {
                coop.pvp.CoopPvpInvite offer = coop.pvp.CoopPvpInvite.decodeOffer(body);
                if (offer != null) {
                    handlePvpOffer(offer, message.senderId());
                }
                return;
            }
            coop.pvp.CoopPvpInvite.Reply reply = coop.pvp.CoopPvpInvite.decodeReply(body);
            if (reply != null) {
                handlePvpReply(reply, message.senderId());
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle PVP_INVITE", ex);
        }
    }

    /** Guest side: the guest is asked. Refused automatically if they are in no state to fight. */
    private void handlePvpOffer(coop.pvp.CoopPvpInvite offer, String senderId) {
        String localId = sessionState.localPlayerId();
        if (!offer.guestPlayerId().isEmpty() && !offer.guestPlayerId().equals(localId)) {
            return; // somebody else's duel
        }
        if (!isGameplaySessionActive()) {
            answerPvpOffer(offer, false, "not in a gameplay session");
            return;
        }
        if (battleBridge.isAnyCoopBattleActive()
                || liveCombatSession.role() != coop.combat.live.CoopLiveCombatSession.Role.NONE) {
            answerPvpOffer(offer, false, "already in a battle");
            return;
        }
        if (!pvpMayRequest()) {
            answerPvpOffer(offer, false, "another screen is open");
            return;
        }
        String hostName = displayNameFor(offer.hostPlayerId());
        if (hostName == null || hostName.isBlank()) {
            hostName = displayNameFor(senderId);
        }
        coop.ui.CoopPvpInviteDialogPlugin plugin = new coop.ui.CoopPvpInviteDialogPlugin(
                offer, hostName, accepted -> answerPvpOffer(offer, accepted,
                        accepted ? "" : "declined by the guest"));
        pvpInviteDialogs.request(plugin);
        CoopLog.info(CoopNetPump.class, "Coop PvP: offer " + offer.inviteId() + " from "
                + describeAlly(offer.hostPlayerId()) + " shown to the local player");
    }

    /** Guest side: sends the one answer the host acts on. */
    private void answerPvpOffer(coop.pvp.CoopPvpInvite offer, boolean accepted, String reason) {
        pvpInviteDialogs.close();
        try {
            CoopMessages.Message reply = CoopMessages.pvpInvite(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    coop.pvp.CoopPvpInvite.encodeReply(new coop.pvp.CoopPvpInvite.Reply(
                            offer.inviteId(),
                            accepted ? coop.pvp.CoopPvpInvite.Kind.ACCEPT
                                    : coop.pvp.CoopPvpInvite.Kind.DECLINE,
                            accepted ? "" : reason)));
            if (!offer.hostPlayerId().isEmpty()) {
                service.sendTo(offer.hostPlayerId(), reply);
            } else {
                service.send(reply);
            }
            service.flushOutbound();
            CoopLog.info(CoopNetPump.class, "Coop PvP: answered offer " + offer.inviteId()
                    + " with " + (accepted ? "ACCEPT" : "DECLINE (" + reason + ")"));
            if (accepted) {
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: you accepted the duel - the arena is being prepared.",
                                "Кооп: вы приняли дуэль - арена готовится."),
                        com.fs.starfarer.api.util.Misc.getHighlightColor(),
                        coop.ui.CoopFeed.Severity.IMPORTANT);
            } else {
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: duel declined.",
                                "Кооп: дуэль отклонена."),
                        null, coop.ui.CoopFeed.Severity.INFO);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop PvP: could not answer the duel invitation", ex);
        }
    }

    /** Host side: the guest answered. The only path that may start the arena is an ACCEPT. */
    private void handlePvpReply(coop.pvp.CoopPvpInvite.Reply reply, String senderId) {
        long now = clockMillis.getAsLong();
        coop.pvp.CoopPvpInviteLedger.Answer answer = reply.accepted()
                ? pvpInvites.accept(reply.inviteId(), senderId, now)
                : pvpInvites.decline(reply.inviteId(), senderId, now);
        CoopLog.info(CoopNetPump.class, "Coop PvP: reply " + reply.kind() + " for offer "
                + reply.inviteId() + " from " + describeAlly(senderId) + " -> " + answer
                + (reply.reason().isEmpty() ? "" : " (" + reply.reason() + ")"));
        switch (answer) {
            case ACCEPTED -> {
                coop.pvp.CoopPvpInvite accepted = pvpInvites.consumeAccepted();
                if (accepted == null) {
                    return;
                }
                launchPvpArena(accepted);
            }
            case DECLINED -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: the duel was declined.",
                            "Кооп: дуэль отклонена."),
                    null, coop.ui.CoopFeed.Severity.INFO);
            case EXPIRED -> coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: the duel invitation expired before an answer.",
                            "Кооп: приглашение на дуэль истекло без ответа."),
                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
            case STALE, WRONG_PLAYER, INVALID -> CoopLog.info(CoopNetPump.class,
                    "Coop PvP: reply ignored (" + answer + "); no arena is started by it");
            default -> {
            }
        }
    }

    /**
     * Host side: builds the throwaway fleets and starts the battle. Both fleets are created in memory
     * and never added to a star system, exactly like the guest's puppet arena, so nothing about them
     * can reach a save. The session is armed <em>before</em> {@code startBattle}, because the first
     * combat frame is what sends the guest its INIT.
     */
    private void launchPvpArena(coop.pvp.CoopPvpInvite accepted) {
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            com.fs.starfarer.api.campaign.CampaignUIAPI ui =
                    sector == null ? null : sector.getCampaignUI();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            if (ui == null || player == null) {
                CoopLog.warn(CoopNetPump.class, "Coop PvP: no campaign UI to start the arena");
                return;
            }
            com.fs.starfarer.api.fleet.FleetMemberAPI hostMember =
                    pvpFindMember(player, pvpHostMemberId);
            com.fs.starfarer.api.fleet.FleetMemberAPI guestMember =
                    pvpFindMember(player, pvpGuestMemberId);
            if (hostMember == null || guestMember == null) {
                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                "Co-op: that hull is no longer in your fleet - the duel was not started.",
                                "Кооп: этого корабля больше нет во флоте - дуэль не началась."),
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                return;
            }
            coop.pvp.CoopPvpSetup setup = new coop.pvp.CoopPvpSetup(
                    accepted.inviteId(), sessionState.localPlayerId(), accepted.guestPlayerId(),
                    accepted.hostShipVariantId(), accepted.guestShipVariantId(),
                    coop.pvp.CoopPvpSetup.TEAM_A, coop.pvp.CoopPvpSetup.TEAM_B,
                    coop.pvp.CoopPvpSetup.DEFAULT_TIME_LIMIT_SECONDS);
            if (!liveCombatSession.armAuthorityForPvp(setup)) {
                CoopLog.warn(CoopNetPump.class, "Coop PvP: the session refused the duel setup");
                return;
            }
            // A fresh arena: forget any verdict the previous duel left on the overlay.
            pvpOverlay.prepareForBattle();
            pvpArmedAtMillis = clockMillis.getAsLong();
            pvpGuestMemberId = "";
            pvpHostMemberId = "";
            com.fs.starfarer.api.campaign.CampaignFleetAPI allies =
                    com.fs.starfarer.api.Global.getFactory().createEmptyFleet("player", "PvP Duel", true);
            com.fs.starfarer.api.campaign.CampaignFleetAPI enemies =
                    com.fs.starfarer.api.Global.getFactory().createEmptyFleet("pirates", "PvP Opponent", true);
            try {
                com.fs.starfarer.api.characters.PersonAPI commander = sector.getPlayerPerson();
                if (commander == null) {
                    commander = com.fs.starfarer.api.Global.getFactory().createPerson();
                    commander.getStats().getCommandPoints().setBaseValue(5f);
                }
                allies.setCommander(commander);
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class, "Coop PvP: no commander for the duel fleet", ex);
            }
            com.fs.starfarer.api.fleet.FleetMemberAPI hostCopy = pvpCloneMember(hostMember, true);
            com.fs.starfarer.api.fleet.FleetMemberAPI guestCopy = pvpCloneMember(guestMember, true);
            if (hostCopy == null || guestCopy == null) {
                CoopLog.warn(CoopNetPump.class, "Coop PvP: could not copy the chosen hulls");
                return;
            }
            allies.getFleetData().addFleetMember(hostCopy);
            enemies.getFleetData().addFleetMember(guestCopy);
            com.fs.starfarer.api.campaign.LocationAPI loc = player.getContainingLocation();
            if (loc == null) {
                loc = sector.getHyperspace();
            }
            float px = player.getLocation() == null ? 0f : player.getLocation().x;
            float py = player.getLocation() == null ? 0f : player.getLocation().y;
            if (loc != null) {
                // A location reference for the backdrop only; addEntity is deliberately never called.
                allies.setContainingLocation(loc);
                enemies.setContainingLocation(loc);
            }
            allies.setLocation(px, py);
            enemies.setLocation(px, py);
            com.fs.starfarer.api.combat.BattleCreationContext ctx =
                    new com.fs.starfarer.api.combat.BattleCreationContext(
                            allies, com.fs.starfarer.api.fleet.FleetGoal.ATTACK,
                            enemies, com.fs.starfarer.api.fleet.FleetGoal.ATTACK);
            ctx.objectivesAllowed = false;
            ctx.aiRetreatAllowed = false;
            ctx.enemyDeployAll = true;
            ctx.fightToTheLast = true;
            CoopLog.info(CoopNetPump.class, "Coop PvP: starting the training arena " + accepted.inviteId()
                    + " hostShip=" + hostMember.getVariant().getHullVariantId()
                    + " guestShip=" + guestMember.getVariant().getHullVariantId()
                    + " limit=" + setup.timeLimitSeconds() + "s");
            ui.startBattle(ctx);
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: PvP arena - " + accepted.hostShipName() + " against "
                                    + accepted.guestShipName() + ". Training fight: no campaign effects.",
                            "Кооп: PvP-арена - " + accepted.hostShipName() + " против "
                                    + accepted.guestShipName() + ". Тренировочный бой: без последствий"
                                    + " для кампании."),
                    com.fs.starfarer.api.util.Misc.getHighlightColor(),
                    coop.ui.CoopFeed.Severity.IMPORTANT);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop PvP: could not start the training arena", ex);
            liveCombatSession.endBattle();
        }
    }

    /** The player's member with this id, or null when the fleet changed since the dialog was built. */
    private static com.fs.starfarer.api.fleet.FleetMemberAPI pvpFindMember(
            com.fs.starfarer.api.campaign.CampaignFleetAPI fleet, String memberId) {
        if (fleet == null || fleet.getFleetData() == null || memberId == null
                || memberId.isBlank()) {
            return null;
        }
        for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                : fleet.getFleetData().getMembersListCopy()) {
            if (member != null && memberId.equals(member.getId())) {
                return member;
            }
        }
        return null;
    }

    /**
     * A throwaway copy of one chosen hull. The variant is cloned, so fitting the duel ship cannot
     * touch the campaign ship's variant; the member is created by the factory and belongs only to
     * the synthetic fleet.
     */
    private static com.fs.starfarer.api.fleet.FleetMemberAPI pvpCloneMember(
            com.fs.starfarer.api.fleet.FleetMemberAPI source, boolean flagship) {
        if (source == null || source.getVariant() == null) {
            return null;
        }
        com.fs.starfarer.api.combat.ShipVariantAPI variant = source.getVariant().clone();
        if (variant == null) {
            return null;
        }
        com.fs.starfarer.api.fleet.FleetMemberAPI copy =
                com.fs.starfarer.api.Global.getFactory().createFleetMember(
                        com.fs.starfarer.api.fleet.FleetMemberType.SHIP, variant);
        if (copy == null) {
            return null;
        }
        try {
            copy.setShipName(source.getShipName());
            copy.setFlagship(flagship);
        } catch (RuntimeException | LinkageError ignored) {
            // Cosmetic naming; the hull still fights.
        }
        return copy;
    }

    /** Per-frame: expiry, the two dialog controllers and the one-time expiry notice. */
    void tickPvp() {
        long now = clockMillis.getAsLong();
        pvpInvites.expire(now);
        if (pvpInvites.stateAt(now) == coop.pvp.CoopPvpInviteLedger.State.EXPIRED
                && !pvpExpiryNotified) {
            pvpExpiryNotified = true;
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: the duel invitation expired - offer it again when ready.",
                            "Кооп: приглашение на дуэль истекло - предложите снова, когда будете готовы."),
                    null, coop.ui.CoopFeed.Severity.INFO);
        }
        if (pvpSetupDialogs.isRequested() && !pvpMayRequest()) {
            pvpSetupDialogs.close();
        } else {
            pvpSetupDialogs.tick();
        }
        if (pvpInviteDialogs.isRequested() && !pvpMayRequest()) {
            pvpInviteDialogs.close();
        } else {
            pvpInviteDialogs.tick();
        }
    }

    /** One arbiter order for both PvP dialogs: they rank where the ally-join prompt does. */
    private boolean pvpMayRequest() {
        return coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.PVP,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null,
                lobbyDialogs.isRequested() ? coop.ui.CoopDialogArbiter.LOBBY : null,
                connectingDialogs.isRequested() ? coop.ui.CoopDialogArbiter.CONNECTING : null,
                markDialogs.isRequested() ? coop.ui.CoopDialogArbiter.MARK : null,
                allyRecoveryDialogs.isRequested() ? coop.ui.CoopDialogArbiter.ALLY_RECOVERY : null,
                allyJoinDialogs.isRequested() ? coop.ui.CoopDialogArbiter.ALLY_JOIN : null,
                dialogSpectatorDialogs.isRequested()
                        ? coop.ui.CoopDialogArbiter.DIALOG_SPECTATOR : null);
    }

    /** Host side: one answer to one accepted invitation, unicast to its player when we can address it. */
    private void sendAllyJoinResult(String partnerId, String offerId,
                                    coop.combat.CoopAllyReinforceCoordinator.JoinOutcome outcome,
                                    String detail) {
        try {
            CoopMessages.Message result = CoopMessages.allyJoinResult(
                    sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(),
                    coop.combat.CoopAllyReinforceCoordinator.encodeResult(
                            new coop.combat.CoopAllyReinforceCoordinator.JoinResult(
                                    offerId, outcome, detail)));
            if (service.role() == CoopConnectionRole.HOST
                    && partnerId != null && !partnerId.isBlank()) {
                service.sendTo(partnerId, result);
            } else {
                service.send(result);
            }
            service.flushOutbound();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class,
                    "Co-op could not send ALLY_JOIN_RESULT (" + outcome + ")", ex);
        }
    }

    /** "player=guest-a", or "the partner" when there is no id to name. */
    private static String describeAlly(String playerId) {
        return playerId == null || playerId.isBlank() ? "the partner" : "player=" + playerId;
    }

    /**
     * R7.0: the one place that turns the {@link coop.combat.live.CoopStarsector3DGuard} answer into
     * player-visible behaviour. Returns true when live piloting must not start for this battle; the
     * caller's only remaining job is to stop what it was about to do (send the refusal, or drop the
     * INIT). The log line and the feed sentence are posted here so all three gates - the guest's
     * {@code COMBAT_INIT}, the pre-battle ally join and the mid-battle one - say the same thing.
     *
     * @param decision the already-read answer, so a caller that also needs the WARN for an opted-in
     *                 3D battle does not read the mod list and the option twice
     * @param where    the call site, for the log
     * @param battleId the battle's id when one is known, otherwise {@code ""}
     */
    private static boolean refusedByThreeDFuse(
            coop.combat.live.CoopStarsector3DGuard.Decision decision,
            String where, String battleId) {
        if (decision == null || !decision.blocksLivePiloting()) {
            return false;
        }
        coop.combat.live.CoopStarsector3DGuard.logDecision(decision, where, battleId);
        // A plain colour, not Misc.getNegativeHighlightColor(): Misc's own static initializer reads
        // SettingsAPI, and this path is exercised headlessly by the pump tests.
        coop.ui.CoopFeed.post(coop.combat.live.CoopStarsector3DGuard.blockedFeedLine(),
                FEED_BAD_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
        return true;
    }

    /**
     * Ships that will actually join a battle out of a mirror fleet: mothballed hulls excluded,
     * civilian ones too unless {@code coop.allyDeployShips=all} — the same rule
     * {@code CoopBattleBridge.deployPartnerMirrorIfMissing} deploys by, so the "joined your battle
     * (N ships)" line and the ALLY_JOIN_RESULT count name the fleet the partner really gets. A
     * one-ship request therefore reports 1, not the fleet's size. 0 when the roster cannot be read.
     */
    private static int mirrorShipCount(CampaignFleetAPI mirror,
            coop.combat.CoopAllyDeployFilter.ShipScope scope, String flagshipHullId) {
        int count = 0;
        try {
            if (mirror == null || mirror.getFleetData() == null
                    || mirror.getFleetData().getMembersListCopy() == null) {
                return 0;
            }
            coop.combat.CoopAllyDeployFilter.Mode mode =
                    coop.combat.CoopAllyDeployFilter.configuredMode();
            java.util.List<coop.combat.CoopAllyDeployFilter.Candidate> roster =
                    new java.util.ArrayList<>();
            for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                    : mirror.getFleetData().getMembersListCopy()) {
                roster.add(coop.combat.CoopAllyDeployFilter.candidateOf(member));
            }
            count = coop.combat.CoopAllyDeployFilter
                    .selectForDeploy(roster, mode, scope, flagshipHullId).size();
        } catch (RuntimeException | LinkageError ignored) {
            // diagnostic/cosmetic only
        }
        return count;
    }

    private static int parseCountOrZero(String raw) {
        try {
            return Math.max(0, Integer.parseInt(raw == null ? "" : raw.trim()));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /**
     * Host side drop-in: makes every joining partner's mirrored ships exist in this engine.
     *
     * <p>Called on every authority combat frame and gated inside: the spawn is idempotent (hull ids
     * already in {@code engine.getShips()} are skipped), so the only thing that keeps repeating is
     * the decision, and that runs at most once a second and only while something is still missing or
     * no client has a pilot seat at all. Package-private so the pump test can drive it without a
     * live combat engine.
     *
     * @return how many ships this call spawned across all owners
     */
    int ensurePartnerMirrorsSpawned(com.fs.starfarer.api.combat.CombatEngineAPI engine, long nowMillis) {
        if (engine == null) {
            return 0;
        }
        try {
            java.util.List<String> owners = coop.combat.CoopBattleBridge.mirrorDeployTargets(
                    liveCombatSession.clients());
            boolean anyMissing = false;
            int missingTotal = 0;
            for (String owner : owners) {
                int missing = coop.combat.CoopBattleBridge
                        .missingPartnerMirrorMemberIds(engine, owner).size();
                if (missing > 0) {
                    anyMissing = true;
                    missingTotal += missing;
                }
            }
            boolean pilotsEmpty = liveCombatSession.pilots().isEmpty();
            if (!mirrorDeployAttemptLogged && (anyMissing || pilotsEmpty)) {
                mirrorDeployAttemptLogged = true;
                CoopLog.info(CoopNetPump.class, "Co-op drop-in: authority frame with pilots="
                        + liveCombatSession.pilots() + " clients=" + liveCombatSession.clients()
                        + " owners=" + owners + " missingMirrorShips=" + missingTotal
                        + (anyMissing ? "" : " (every mirror hull is already in the engine)"));
            }
            if (!anyMissing && !pilotsEmpty) {
                return 0;
            }
            if (nowMillis < nextMirrorDeployAtMillis) {
                return 0;
            }
            nextMirrorDeployAtMillis = nowMillis + MIRROR_DEPLOY_RETRY_MILLIS;
            int spawned = 0;
            for (String owner : owners) {
                spawned += coop.combat.CoopBattleBridge.deployPartnerMirrorIfMissing(engine, owner);
            }
            return spawned;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Co-op drop-in deployment failed", ex);
            return 0;
        }
    }

    /**
     * Handles {@code ALLY_JOIN_REPLY} arriving AFTER the fighter has already clicked into combat:
     * hot-deploys the partner's mirrored ships onto Side 0 if they weren't pulled in before start,
     * and arms {@link coop.combat.live.CoopLiveCombatAuthority} so the partner joins live mid-battle.
     */
    private void handleMidBattleAllyJoinReply(com.fs.starfarer.api.combat.CombatEngineAPI engine,
                                              CoopMessages.Message message) {
        if (engine == null || droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            coop.combat.CoopAllyReinforceCoordinator.JoinReply reply =
                    coop.combat.CoopAllyReinforceCoordinator.decodeReply(CoopMessages.parseBody(message));
            if (reply == null) {
                return;
            }
            String partnerId = reply.partnerPlayerId().isEmpty()
                    ? (message.senderId() == null ? sessionState.remotePlayerId() : message.senderId())
                    : reply.partnerPlayerId();
            allyReinforce.consumeOutgoingOffer(partnerId, reply.offerId());
            if (!reply.choice().joinsBattle()) {
                return;
            }
            // R7.0: same fuse as the pre-battle path. A mid-battle join in a 3D battle would deploy
            // mirror hulls into a simulation the co-op arena cannot drive, so it is refused before
            // the deployment, with the reason on both feeds.
            if (reply.choice() == coop.combat.CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT) {
                coop.combat.live.CoopStarsector3DGuard.Decision threeD =
                        coop.combat.live.CoopStarsector3DGuard.decision();
                if (refusedByThreeDFuse(threeD, "mid-battle join", "")) {
                    sendAllyJoinResult(partnerId, reply.offerId(),
                            coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.LIVE_3D_UNAVAILABLE,
                            coop.combat.live.CoopStarsector3DGuard.blockedDetail());
                    return;
                }
                coop.combat.live.CoopStarsector3DGuard.logDecision(threeD, "mid-battle join", "");
            }
            coop.combat.CoopBattleBridge.notePartnerDeployRequest(
                    partnerId, reply.scope(), reply.flagshipHullId());
            CoopLog.info(CoopNetPump.class, "Coop mid-battle ALLY_JOIN_REPLY offer="
                    + reply.offerId() + " from " + describeAlly(partnerId)
                    + ": choice=" + reply.choice() + " scope=" + reply.scope()
                    + (reply.flagshipHullId().isEmpty() ? ""
                    : " flagshipHull=" + reply.flagshipHullId()));
            String partnerName = sessionState.guestDisplayName(partnerId);

            // Mark the mirror fleet BEFORE anything else: the live authority decides "is this ship
            // the partner's?" from this set, and the mid-battle path used to skip it, so the joiner
            // arrived with initialPilotNetId=0 and nothing to fly.
            CampaignFleetAPI midBattleMirror = findPartnerMirrorFleet(partnerId);
            if (midBattleMirror != null) {
                coop.combat.CoopBattleBridge.notePartnerMirrorFleet(partnerId, midBattleMirror);
            }
            // If the fighter entered combat before the partner clicked Join, put the partner's
            // mirrored hulls into this engine now. Idempotent: a hull that is already in the sim is
            // skipped, and this used to be skipped entirely whenever any allied ship existed — which
            // is always, because the owner's own fleet is allied too.
            int deployed = coop.combat.CoopBattleBridge.deployPartnerMirrorIfMissing(engine, partnerId);

            if (reply.choice() == coop.combat.CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT) {
                liveCombatSession.armAuthorityForClient(partnerId, partnerName);
                try {
                    if (engine.getCombatUI() != null) {
                        engine.getCombatUI().addMessage(0,
                                com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                                coop.ui.CoopUiLang.tr(
                                        partnerName + " joined live combat!",
                                        partnerName + " подключился к живому бою!"));
                    }
                } catch (RuntimeException | LinkageError ignored) {
                }
            } else if (reply.choice() == coop.combat.CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI) {
                // Mid-battle JOIN_AI: the fleet arrives on the ally side and the guest gets an
                // observer arena from the next frame's late INIT (seat 0, observer=true).
                liveCombatSession.armObserverForClient(partnerId, partnerName);
                try {
                    if (engine.getCombatUI() != null) {
                        engine.getCombatUI().addMessage(0,
                                com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                                coop.ui.CoopUiLang.tr(
                                        partnerName + " is watching the battle as an observer.",
                                        partnerName + " смотрит бой наблюдателем."));
                    }
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
            // The pre-battle handler cannot answer a mid-battle join (it runs on campaign frames),
            // so the answer is produced here: the guest is still sitting on its "joining ..." line.
            sendAllyJoinResult(partnerId, reply.offerId(),
                    coop.combat.CoopAllyReinforceCoordinator.JoinOutcome.JOINED,
                    String.valueOf(deployed));
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle mid-battle ALLY_JOIN_REPLY", ex);
        }
    }

    /** The partner's mirror fleet in the current location, or null. Shared by the live-join paths. */
    private CampaignFleetAPI findPartnerMirrorFleet(String partnerId) {
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
            if (player == null || player.getContainingLocation() == null) {
                return null;
            }
            for (CampaignFleetAPI f : player.getContainingLocation().getFleets()) {
                if (f == null || f == player || f.getMemoryWithoutUpdate() == null) {
                    continue;
                }
                if (!f.getMemoryWithoutUpdate().getBoolean(coop.fleet.CoopMirrorTags.PLAYER_MIRROR_TAG)) {
                    continue;
                }
                String ownerId = f.getMemoryWithoutUpdate().getString(
                        coop.fleet.CoopMirrorTags.PLAYER_MIRROR_OWNER_ID);
                if (ownerId == null || ownerId.isBlank() || ownerId.equals(partnerId)) {
                    return f;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
        return null;
    }

    // ---- R6.4: native fleet cards for the partner's mirror ---------------------------------------

    /** Feed colour for the cards' confirmations and refusals; the same cyan the UI uses for targets. */
    private static final java.awt.Color PARTNER_FLEET_FEED_COLOR = new java.awt.Color(130, 225, 255);

    /**
     * R6.4: opens the engine's own fleet-info cards for the partner's mirror fleet.
     *
     * <p><b>What it is.</b> {@code VisualPanelAPI.showFleetInfo(title, fleet, caption, null)} — the
     * passive card view vanilla uses when a player inspects a fleet. The overload without a
     * {@code FleetEncounterContextPlugin} does not create a battle, unlike
     * {@code FleetInteractionDialogPluginImpl}, whose {@code init()} forms a {@code BattleAPI} and
     * pulls nearby fleets in. Everything the roster replicates (fits, hullmods, weapon groups, CR)
     * is therefore what the cards show.
     *
     * <p><b>Three entry points, one method.</b> The Intel page's "Partner's Fleet" button, the F9
     * polling below, and the "Show Partner's Fleet" option of the native station observer all land
     * here. When the observer window is the one on screen it is closed first and the cards are opened
     * through {@link #partnerFleetCardsDialogs}, which retries until the engine releases the dialog
     * slot.
     *
     * <p><b>Nothing to show is a feed line, not an exception.</b> No live session, no player fleet,
     * or no mirror in this system posts
     * {@link coop.ui.CoopPartnerFleetCards#noFleetLine()} and answers false.
     *
     * @return true when the cards were put on screen or queued behind the engine's dialog slot
     */
    public boolean showPartnerFleetInfo() {
        try {
            if (!isGameplaySessionActive()) {
                return false;
            }
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui == null) {
                return false;
            }
            coop.ui.CoopPartnerFleetCards.Candidate target = coop.ui.CoopPartnerFleetCards.pick(
                    partnerFleetCandidates(sector), sessionState.remotePlayerId());
            if (target == null) {
                CoopFeed.post(coop.ui.CoopPartnerFleetCards.noFleetLine(), PARTNER_FLEET_FEED_COLOR,
                        CoopFeed.Severity.IMPORTANT);
                notePartnerFleetFirstUse();
                return false;
            }
            // A window can only be in the way when it is our own read-only observer: F9 and the Intel
            // button are both unreachable while a dialog owns the screen. Closing it is safe — it has
            // no pending action, and its own option set is rebuilt from our read-only shell.
            if (ui.isShowingDialog()) {
                com.fs.starfarer.api.campaign.InteractionDialogAPI open = ui.getCurrentInteractionDialog();
                if (open == null || nativeWatchDialog == null || open.getPlugin() != nativeWatchDialog) {
                    CoopFeed.post(CoopUiLang.tr(
                                    "Close the open window first — the partner's fleet cards open on the"
                                            + " campaign map.",
                                    "Сначала закройте открытое окно — карточки флота напарника"
                                            + " открываются на карте."),
                            PARTNER_FLEET_FEED_COLOR, CoopFeed.Severity.IMPORTANT);
                    return false;
                }
                coop.ui.CoopDialogSpectatorNativePlugin watcher = nativeWatchDialog;
                nativeWatchDialog = null;
                watcher.close();
            }
            CampaignFleetAPI fleet = (CampaignFleetAPI) target.fleet();
            coop.ui.CoopPartnerFleetInfoDialogPlugin plugin =
                    new coop.ui.CoopPartnerFleetInfoDialogPlugin(
                            coop.ui.CoopPartnerFleetCards.title(target), fleet,
                            coop.ui.CoopPartnerFleetCards.caption(target),
                            this::forgetPartnerFleetCardsWindow);
            boolean shown = false;
            try {
                shown = ui.showInteractionDialog(plugin, fleet);
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class, "Coop could not open the partner fleet cards", ex);
            }
            if (!shown) {
                // The engine is still tearing the observation window down; the controller retries on
                // its own cadence and is what makes this work on the frame after a close.
                partnerFleetCardsDialogs.request(plugin);
                partnerFleetCardsDialogs.tick();
            }
            notePartnerFleetFirstUse();
            CoopLog.info(CoopNetPump.class, "Coop opened the partner fleet cards for "
                    + coop.ui.CoopPartnerFleetCards.describe(target) + " shown=" + shown);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop failed to open the partner fleet cards", ex);
            return false;
        }
    }

    /**
     * Whether {@link #showPartnerFleetInfo()} would open a card right now: a live session and a
     * partner mirror standing in the local player's location.
     *
     * <p>Cached for {@link #PARTNER_FLEET_AVAILABILITY_TTL_MILLIS} because the native observer asks
     * once per frame for its option panel, and each answer walks the location's fleet list and copies
     * rosters. A quarter-second staleness cannot be seen: the mirror crosses a system boundary once
     * every few minutes.
     */
    public boolean isPartnerFleetInfoAvailable() {
        long now = clockMillis.getAsLong();
        if (partnerFleetAvailableAtMillis != 0L && now >= partnerFleetAvailableAtMillis
                && now - partnerFleetAvailableAtMillis < PARTNER_FLEET_AVAILABILITY_TTL_MILLIS) {
            return partnerFleetAvailable;
        }
        boolean value = false;
        try {
            if (isGameplaySessionActive()) {
                value = coop.ui.CoopPartnerFleetCards.pick(partnerFleetCandidates(Global.getSector()),
                        sessionState.remotePlayerId()) != null;
            }
        } catch (RuntimeException | LinkageError ex) {
            value = false;
        }
        partnerFleetAvailable = value;
        partnerFleetAvailableAtMillis = now;
        return value;
    }

    /** How long {@link #isPartnerFleetInfoAvailable()} may answer from the last scan. */
    private static final long PARTNER_FLEET_AVAILABILITY_TTL_MILLIS = 500L;

    /**
     * The cards window closed — by the player, by Escape, or because the mirror died. Dropping the
     * controller's request here is what stops it from reopening a window the player just dismissed.
     */
    private void forgetPartnerFleetCardsWindow() {
        partnerFleetCardsDialogs.close();
    }

    /**
     * Every mirror this client knows about, as the cards' choice needs it: the session's partners in
     * the remote one's own order, each resolved to the fleet at its current position.
     *
     * <p>A mirror in another system is included on purpose (with {@code inCurrentLocation} false) so
     * the caller can tell "the partner exists but is elsewhere" from "no mirror has arrived yet" —
     * both end in the same feed line, but only the first is worth the diagnostic log.
     */
    private java.util.List<coop.ui.CoopPartnerFleetCards.Candidate> partnerFleetCandidates(SectorAPI sector) {
        java.util.List<coop.ui.CoopPartnerFleetCards.Candidate> out = new java.util.ArrayList<>();
        CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
        com.fs.starfarer.api.campaign.LocationAPI here =
                player == null ? null : player.getContainingLocation();
        for (String playerId : partnerPlayerIds()) {
            CampaignFleetAPI fleet = findPartnerMirrorFleet(playerId);
            if (fleet == null) {
                fleet = partnerMirrorElsewhere(playerId);
            }
            if (fleet == null) {
                continue;
            }
            boolean inHere = false;
            int members = 0;
            float x = 0f;
            float y = 0f;
            String systemName = "";
            try {
                com.fs.starfarer.api.campaign.LocationAPI location = fleet.getContainingLocation();
                inHere = here != null && location == here;
                if (location != null && location.getName() != null) {
                    systemName = location.getName();
                }
                if (fleet.getFleetData() != null) {
                    members = fleet.getFleetData().getMembersListCopy().size();
                }
                org.lwjgl.util.vector.Vector2f position = fleet.getLocation();
                if (position != null) {
                    x = position.x;
                    y = position.y;
                }
            } catch (RuntimeException | LinkageError ex) {
                // A mirror that cannot answer for itself is not worth aborting the card lookup over;
                // it simply arrives with a zero position and no roster.
            }
            out.add(new coop.ui.CoopPartnerFleetCards.Candidate(playerId, displayNameForPeer(playerId),
                    fleet, members, systemName, x, y, inHere));
        }
        return out;
    }

    /** The session's partners, remote one first; a host with several guests lists every guest once. */
    private java.util.List<String> partnerPlayerIds() {
        java.util.List<String> ids = new java.util.ArrayList<>();
        String remote = sessionState.remotePlayerId();
        if (remote != null && !remote.isBlank()) {
            ids.add(remote);
        }
        try {
            if (service.role() == CoopConnectionRole.HOST) {
                for (String guestId : sessionState.guestIds()) {
                    if (guestId != null && !guestId.isBlank() && !ids.contains(guestId)) {
                        ids.add(guestId);
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The local side's own id is still in the list; a guest table that cannot be read costs
            // the extra players' cards, not the partner's.
        }
        return ids;
    }

    /**
     * The player's mirror wherever it is, without a location scan: used only to report "elsewhere"
     * for a mirror {@link #findPartnerMirrorFleet} did not find in this system.
     */
    private CampaignFleetAPI partnerMirrorElsewhere(String playerId) {
        try {
            CoopFleetMirror mirror = playerId == null || playerId.equals(sessionState.remotePlayerId())
                    ? fleetMirror : extraPlayerMirrors.get(playerId);
            CampaignFleetAPI live = mirror == null ? null : mirror.mirrorFleetOrNull();
            return live != null && live.isAlive() ? live : null;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * The one-time feed line that teaches F9. Posted on the first press of the key or the first
     * successful open from any entry point, because the help list is the only other place the key is
     * written down and a player who has just used it is the one who will remember it.
     */
    private void notePartnerFleetFirstUse() {
        if (partnerFleetHotkeyHintPosted) {
            return;
        }
        partnerFleetHotkeyHintPosted = true;
        CoopFeed.post(CoopUiLang.tr(
                        "F9 - the partner's fleet as the game's own cards (hull, weapons, mods, CR);"
                                + " nothing is bought and no battle starts.",
                        "F9 - флот напарника родными карточками игры (корпус, оружие, моды, CR);"
                                + " ничего не покупается, бой не начинается."),
                PARTNER_FLEET_FEED_COLOR, CoopFeed.Severity.IMPORTANT);
    }

    /**
     * R6.4: F9. Polled rather than installed as a {@code CampaignInputListener} for the same reason
     * F7 is: the key is not an engine-bindable control, and the poll is skipped whenever a dialog or
     * menu owns the screen, which is exactly when a new interaction dialog cannot open anyway.
     * Edge-triggered so a held key opens one card window, not sixty a second.
     */
    private void pollPartnerFleetHotkey() {
        try {
            if (!org.lwjgl.input.Keyboard.isCreated()) {
                return;
            }
            boolean down = org.lwjgl.input.Keyboard.isKeyDown(org.lwjgl.input.Keyboard.KEY_F9);
            boolean pressed = down && !partnerFleetKeyWasDown;
            partnerFleetKeyWasDown = down;
            if (!pressed || !isGameplaySessionActive()) {
                return;
            }
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getCampaignUI() == null) {
                return;
            }
            if (sector.getCampaignUI().isShowingDialog() || sector.getCampaignUI().isShowingMenu()) {
                return;
            }
            showPartnerFleetInfo();
        } catch (Throwable ignored) {
            // Headless tests or LWJGL unavailable.
        }
    }

    // ---- R8.1: marking a spot for the partner ----------------------------------------------------

    /** Feed colour for both directions of a mark: the amber of "look over here", not of a fault. */
    private static final java.awt.Color MAP_MARK_FEED_COLOR = new java.awt.Color(255, 210, 140);

    /**
     * R8.1, the F10 half: mark the spot the local player is pointing at and send it to the partner.
     *
     * <p><b>Which spot.</b> No reflection and no cursor raycast exists in this API build, so the
     * point comes from the two things the engine already exposes about "what the player means":
     *
     * <ol>
     *   <li>the <em>target of the open interaction dialog</em>
     *   ({@code InteractionDialogAPI.getInteractionTarget()}) - the station, planet or fleet the
     *   player is looking at, which is the case this key is pressed in most often;</li>
     *   <li>otherwise the <em>current course target</em>
     *   ({@code CampaignUIAPI.getCurrentCourseTarget()}) - what was last right-clicked on the
     *   campaign map, i.e. the destination the player set;</li>
     *   <li>otherwise the fleet's own location, so the key always produces something rather than
     *   silently doing nothing.</li>
     * </ol>
     *
     * <p>There is no supported way to read the raw cursor position in map coordinates (checked
     * against {@code CampaignUIAPI} and the obfuscated map classes; the pointer lives inside the
     * renderer and reading it would need reflection, which the script sandbox refuses at runtime).
     * That limit is stated in the feature's reply rather than worked around.
     *
     * @return true when a mark was actually sent
     */
    public boolean requestPartnerMapMark() {
        long now = clockMillis.getAsLong();
        try {
            if (service.role() == CoopConnectionRole.NONE || !isGameplaySessionActive()
                    || !service.isConnected() || !peerProvenForOutbound()
                    || sessionState.sessionId() == null) {
                // No session is not an error: the HUD is installed solo too, and a key that posts
                // "you have no partner" to a single player is noise about a feature they may not
                // even be using.
                return false;
            }
            CoopMapPoint point = collectMapMarkPoint();
            if (point == null) {
                CoopFeed.post(CoopUiLang.tr(
                                "Nothing to mark here - open a station, planet or fleet, or set a course on the map.",
                                "Здесь нечего отмечать - откройте станцию, планету или флот либо задайте курс на карте."),
                        MAP_MARK_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
                return false;
            }
            CoopMessages.Message outgoing = CoopMessages.mapMark(sessionState.sessionId(),
                    service.nextSeq(), now, point.locationId(), point.x(), point.y(), point.label(),
                    now, safeLocalDisplayName());
            service.send(outgoing);
            log("outbound", outgoing);
            String own = coop.ui.CoopMapMarkText.ownFeedLine(point.label(), point.locationName());
            CoopFeed.post(own, MAP_MARK_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
            coop.ui.CoopHudNotice.show(own, now);
            // R9: the same mark as a chat line, so its coordinates are one click away in the window.
            postMarkChatLine(safeLocalDisplayName(), point.label(), point.locationName(),
                    point.x(), point.y());
            CoopLog.info(CoopNetPump.class, "Coop map mark sent: label=" + point.label()
                    + " location=" + point.locationId() + " x=" + point.x() + " y=" + point.y());
            noteMapMarkFirstUse();
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not send a map mark", ex);
            return false;
        }
    }

    /** One marked spot as the sender gathers it, before the codec truncates the label. */
    private record CoopMapPoint(String locationId, String locationName, float x, float y, String label) {
    }

    /**
     * R8.4: whether a mark from this seat can actually reach somebody. The same five conditions
     * {@link #requestPartnerMapMark()} checks, exposed so the HUD can hide the PING button instead of
     * offering a mode that would silently swallow map clicks in a solo session.
     *
     * @return true when {@link #requestMapMarkAt} would have a session to send into
     */
    public boolean canSendMapMark() {
        try {
            return service.role() != CoopConnectionRole.NONE && isGameplaySessionActive()
                    && service.isConnected() && peerProvenForOutbound()
                    && sessionState.sessionId() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * R8.4: mark an explicit point — the mouse half of R8.1. Same {@code MAP_MARK} message, same
     * relay, same TTL as the F10 key; the only difference is where the point comes from: the caller
     * converts the cursor's screen position with the campaign viewport, so "there, under the mouse"
     * on empty space can be marked, which the F10 key's dialog/course/fleet fallbacks cannot express.
     *
     * <p>The location is the player's own — the campaign map shows one location at a time, so the
     * system the sender is standing in is the system the mark belongs to. When even that cannot be
     * read the id goes out empty: the codec accepts it and the receiver still draws the point, which
     * is the point of the message.
     *
     * <p>Deliberately silent on failure. No session, no viewport and a rate-limited click all return
     * false without a feed line: ping mode's whole interaction is a click on the map, and a toast per
     * dropped sample would be noise over the map the player is aiming at.
     *
     * @param x     world x, already converted from screen coordinates
     * @param y     world y, already converted from screen coordinates
     * @param label the entity's name, or {@code "x, y"}; truncated by the codec
     * @return true when the message went out
     */
    public boolean requestMapMarkAt(float x, float y, String label) {
        String locationId = "";
        String locationNameText = "";
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI where =
                    player == null ? null : player.getContainingLocation();
            if (where != null) {
                locationId = where.getId() == null ? "" : where.getId();
                locationNameText = locationName(where);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A mark without a location is still a point the partner can look at.
        }
        return requestMapMarkAt(x, y, label, locationId, locationNameText);
    }

    /**
     * R10.5: the same mark, aimed at an explicit location rather than the player's own. The
     * defence button marks the colony's system while the player may still be in another one, and a
     * mark that named the player's current system would point the partner at the wrong place.
     */
    public boolean requestMapMarkAt(float x, float y, String label, String locationId) {
        String name = "";
        try {
            SectorAPI sector = Global.getSector();
            com.fs.starfarer.api.campaign.StarSystemAPI system =
                    sector == null || locationId == null || locationId.isEmpty()
                            ? null : sector.getStarSystem(locationId);
            name = system == null ? "" : locationName(system);
        } catch (RuntimeException | LinkageError ignored) {
            name = "";
        }
        return requestMapMarkAt(x, y, label, locationId, name);
    }

    private boolean requestMapMarkAt(float x, float y, String label, String locationId,
                                     String locationNameText) {
        long now = clockMillis.getAsLong();
        try {
            if (!canSendMapMark()) {
                return false;
            }
            String safeLocationId = locationId == null ? "" : locationId;
            String safeLabel = label == null ? "" : label.trim();
            CoopMessages.Message outgoing = CoopMessages.mapMark(sessionState.sessionId(),
                    service.nextSeq(), now, safeLocationId, x, y, safeLabel,
                    now, safeLocalDisplayName());
            service.send(outgoing);
            log("outbound", outgoing);
            String own = coop.ui.CoopMapMarkText.ownFeedLine(safeLabel, locationNameText);
            CoopFeed.post(own, MAP_MARK_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
            coop.ui.CoopHudNotice.show(own, now);
            postMarkChatLine(safeLocalDisplayName(), safeLabel, locationNameText, x, y);
            CoopLog.info(CoopNetPump.class, "Coop map mark sent from the cursor: label=" + safeLabel
                    + " location=" + safeLocationId + " x=" + x + " y=" + y);
            noteMapMarkFirstUse();
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not send a cursor map mark", ex);
            return false;
        }
    }

    /**
     * Host-only fan-out for a guest's {@code MAP_MARK} (multi-guest tail of R8.1).
     *
     * <p><b>Why the host and nothing else.</b> {@code requestPartnerMapMark()} sends through
     * {@code service.send(...)}: the host's copy is a broadcast and already reaches every guest, but a
     * guest's copy has exactly one peer — the host. With a second and third guest seated, a mark from
     * one of them was invisible to the others. The host is the only seat that sees every mark, so it
     * is the only relay, and a guest can never relay (its role check fails) — which is the loop guard
     * by construction, with no flag on the wire and no new message type.
     *
     * <p>The body is forwarded verbatim, so {@code senderName} stays the player who pressed the key
     * and the receiver's feed line reads «Артур отметил», not the host's name. The message is
     * re-stamped with the <em>original</em> sender id for the same reason (the transport leaves an
     * already-stamped message alone), matching the Phase 27 fleet-snapshot relay.
     */
    private void relayMapMarkToOtherGuests(CoopMessages.Message message, CoopMessages.MapMark mark) {
        if (service.role() != CoopConnectionRole.HOST || mark == null) {
            return;
        }
        String senderId = message == null ? null : message.senderId();
        if (senderId == null || senderId.isEmpty()) {
            return;
        }
        // The host's own mark went out as a broadcast; only a guest's copy needs fanning out.
        String localId = sessionState.localPlayerId();
        if (senderId.equals(localId)) {
            return;
        }
        java.util.List<String> guestIds = sessionState.guestIds();
        if (guestIds.size() < 2) {
            return;
        }
        try {
            long now = clockMillis.getAsLong();
            CoopMessages.Message relay = CoopMessages.mapMark(
                    sessionState.sessionId(), service.nextSeq(), now,
                    mark.locationId(), mark.x(), mark.y(), mark.label(),
                    mark.createdAtMillis(), mark.senderName()).withSenderId(senderId);
            int forwarded = 0;
            for (String otherGuestId : guestIds) {
                if (otherGuestId != null && !otherGuestId.isEmpty()
                        && !otherGuestId.equals(senderId)) {
                    service.sendTo(otherGuestId, relay);
                    forwarded++;
                }
            }
            if (forwarded > 0) {
                CoopLog.info(CoopNetPump.class, "Coop relayed a map mark from " + senderId
                        + " to " + forwarded + " other guest(s)");
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to relay MAP_MARK", ex);
        }
    }

    /**
     * What the player is pointing at, in the order documented on {@link #requestPartnerMapMark()}.
     * Every engine read is wrapped: the key is pressed while playing, and a mark must not be able to
     * cost a frame or a dialog.
     *
     * @return the point, or null when there is no sector, no fleet and no target
     */
    private CoopMapPoint collectMapMarkPoint() {
        SectorAPI sector;
        try {
            sector = Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        if (sector == null) {
            return null;
        }
        SectorEntityToken target = null;
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null && ui.isShowingDialog()) {
                InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
                target = dialog == null ? null : dialog.getInteractionTarget();
            }
            if (target == null && ui != null) {
                // The map's course target: what the player last right-clicked, i.e. the spot they
                // mean when the key is pressed on the campaign screen.
                target = ui.getCurrentCourseTarget();
            }
        } catch (RuntimeException | LinkageError ignored) {
            target = null;
        }
        try {
            CampaignFleetAPI player = sector.getPlayerFleet();
            if (target != null && target != player) {
                com.fs.starfarer.api.campaign.LocationAPI where = target.getContainingLocation();
                org.lwjgl.util.vector.Vector2f position = target.getLocation();
                if (where != null && position != null) {
                    String name = entityName(target);
                    return new CoopMapPoint(where.getId(), locationName(where), position.x, position.y,
                            name);
                }
            }
            com.fs.starfarer.api.campaign.LocationAPI own =
                    player == null ? null : player.getContainingLocation();
            org.lwjgl.util.vector.Vector2f position = player == null ? null : player.getLocation();
            if (own != null && position != null) {
                // The label is the bare name - "(hyperspace)" belongs in the location field of the
                // feed line, not in the name of the spot the player marked.
                String label = rawLocationName(own);
                return new CoopMapPoint(own.getId(), locationName(own), position.x, position.y, label);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not read the spot for a map mark", ex);
        }
        return null;
    }

    private static String entityName(SectorEntityToken token) {
        try {
            String name = token.getName();
            return name == null || name.isBlank() ? "" : name.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** A location's name, honoring the hyperspace case the way the marker's log line does. */
    private static String locationName(com.fs.starfarer.api.campaign.LocationAPI location) {
        try {
            String name = location.getName();
            return coop.mark.CoopMarkFormat.location(name, location.isHyperspace());
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** A location's bare name, for use as a mark's own label. */
    private static String rawLocationName(com.fs.starfarer.api.campaign.LocationAPI location) {
        try {
            String name = location.getName();
            return name == null ? "" : name.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * R9: one mark, posted into the chat window as a line that carries its coordinates.
     *
     * <p>This is what makes a ping clickable: the receiver sees
     * {@code [Артур] отметил: Derinkuyu [Al Gebbar 1250, -340]} and a click on the tail copies the
     * numbers (or lays in a course, when the mark names an entity). Stored through
     * {@link coop.chat.CoopChatService#record}, so a burst of pings never eats either side's chat
     * budget.
     */
    private void postMarkChatLine(String senderName, String label, String placeName,
                                  float x, float y) {
        try {
            String name = label == null || label.isBlank()
                    ? CoopUiLang.tr(coop.ui.CoopMapMark.UNNAMED_LABEL_EN,
                    coop.ui.CoopMapMark.UNNAMED_LABEL_RU)
                    : label.trim();
            String text = CoopUiLang.tr("marked: " + name, "отметил: " + name);
            coop.chat.CoopChatService.ChatMessage line = new coop.chat.CoopChatService.ChatMessage(
                    "mark", senderName, text, clockMillis.getAsLong(),
                    coop.chat.CoopChatSpot.at(placeName, x, y));
            if (chatService.record(line) != null) {
                coop.ui.CoopChatWindow.noteMessage();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not post a map mark into the chat window", ex);
        }
    }

    /**
     * The partner's mark landed. Session-gated like the log marker - a pre-session frame must not
     * put a line on a HUD belonging to no session - and a malformed body is a dropped frame, not an
     * exception: the reader is {@link CoopMessages#parseMapMark}.
     */
    private void handleMapMark(CoopMessages.Message message) {
        if (!isGameplaySessionActive()) {
            if (!preSessionCampaignDropWarned) {
                preSessionCampaignDropWarned = true;
                CoopLog.warn(CoopNetPump.class,
                        "Coop ignoring pre-session campaign message type=" + message.type());
            }
            return;
        }
        try {
            CoopMessages.MapMark mark = CoopMessages.parseMapMark(message);
            if (mark == null) {
                return;
            }
            long now = clockMillis.getAsLong();
            // Multi-guest (R8.1 tail): a guest's mark reaches the host only — its broadcast has one
            // peer — so the host forwards it to every OTHER guest. Before the local apply, because
            // the relay is about the other seats and must happen even when this host cannot draw it.
            relayMapMarkToOtherGuests(message, mark);
            partnerMark = mark;
            partnerMarkReceivedAtMillis = now;
            coop.ui.CoopMapMark.View view = partnerMapMark(now);
            if (view == null) {
                return;
            }
            String line = coop.ui.CoopMapMarkText.feedLine(view);
            CoopFeed.post(line, MAP_MARK_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
            // R9: into the chat window too, with the coordinates the receiver can click.
            postMarkChatLine(view.senderName(), mark.label(), view.systemName(),
                    mark.x(), mark.y());
            // The same text on the HUD for a few seconds: the feed lives in the intel screen, and
            // the whole point of a mark is that it arrives while the receiver is flying.
            coop.ui.CoopHudNotice.show(line, now);
            CoopLog.info(CoopNetPump.class, "Coop map mark received: "
                    + coop.ui.CoopMapMarkText.describe(view));
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply MAP_MARK", ex);
        }
    }

    /**
     * R8.1: the partner's mark as this side sees it, or null when there is none, it has expired, or
     * there is no local fleet to measure from. Cosmetic and cheap: no traffic, no measurement.
     */
    public coop.ui.CoopMapMark.View partnerMapMark(long nowMillis) {
        CoopMessages.MapMark mark = partnerMark;
        if (mark == null || !coop.ui.CoopMapMark.isFresh(partnerMarkReceivedAtMillis, nowMillis)) {
            return null;
        }
        coop.ui.CoopMapMark.Owner own = ownMapFrame();
        if (own == null) {
            return null;
        }
        return coop.ui.CoopMapMark.view(mark, own, markSystemName(mark.locationId()),
                partnerMarkReceivedAtMillis);
    }

    /** The local fleet as the two "where" features need it, or null when there is no fleet yet. */
    private coop.ui.CoopMapMark.Owner ownMapFrame() {
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI location =
                    player == null ? null : player.getContainingLocation();
            org.lwjgl.util.vector.Vector2f position = player == null ? null : player.getLocation();
            if (location == null || position == null) {
                return null;
            }
            return new coop.ui.CoopMapMark.Owner(location.getId(),
                    location.getName() == null ? "" : location.getName(),
                    location.isHyperspace(), position.x, position.y);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * A marked location's name, resolved from its id: the local location when it is the local one,
     * else the star system of that id. Answers {@code ""} for anything this sector cannot name - the
     * rows then say "unknown system" rather than inventing one.
     */
    private String markSystemName(String locationId) {
        if (locationId == null || locationId.isBlank()) {
            return "";
        }
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return "";
            }
            CampaignFleetAPI player = sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI own =
                    player == null ? null : player.getContainingLocation();
            if (own != null && locationId.equals(own.getId())) {
                return own.getName() == null ? "" : own.getName();
            }
            com.fs.starfarer.api.campaign.StarSystemAPI system = sector.getStarSystem(locationId);
            return system == null || system.getName() == null ? "" : system.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * R8.1 discovery: F10 is written down in the help list, and this one-off line in the feed is the
     * other half - posted on the first successful press, when the player is looking at the result.
     */
    private void noteMapMarkFirstUse() {
        if (mapMarkHotkeyHintPosted) {
            return;
        }
        mapMarkHotkeyHintPosted = true;
        CoopFeed.post(CoopUiLang.tr(
                        "F10 - mark a spot for the partner: the open dialog's target, or your course on the map.",
                        "F10 - метка напарнику: цель открытого диалога или ваш курс на карте."),
                MAP_MARK_FEED_COLOR, coop.ui.CoopFeed.Severity.IMPORTANT);
    }

    // ---- R8.2: where the partner is --------------------------------------------------------------

    /**
     * R8.2: one row answering "where is my partner", from the partner's mirror fleet.
     *
     * <p><b>No new traffic.</b> The mirror already stands in this engine - it is the same fleet the
     * {@code F9} cards and the arena seats are built from - so the row reads its containing location
     * and position and sends nothing. That is also why the row has three answers rather than a
     * guess: a mirror in this system gives a distance, a mirror in another system gives a system
     * name, and no mirror at all gives "no data".
     *
     * <p><b>At most once a second.</b> The HUD ticks at 10 Hz, so the scan and the geometry are
     * cached for {@link #PARTNER_WHERE_REFRESH_MILLIS}: a row that changes every second is as live as
     * a stationary fleet can be, and the mirror lookup stays off nine frames out of ten.
     *
     * <p><b>Whose row it is.</b> The session's remote partner - the same player {@code F9} prefers
     * - not "the first guest in the list". A host with several guests gets one row, because two
     * lines that each say "somebody is here" answer nothing; a per-guest row is a later decision,
     * not something to guess at from the mirror order.
     *
     * @return the row's data, or null when there is no session (draw nothing)
     */
    public coop.ui.CoopPartnerWhere partnerWhere() {
        if (service.role() == CoopConnectionRole.NONE || !isGameplaySessionActive()) {
            partnerWhereCache = null;
            partnerWhereComputedAtMillis = 0L;
            return null;
        }
        long now = clockMillis.getAsLong();
        coop.ui.CoopPartnerWhere cached = partnerWhereCache;
        if (cached != null && now >= partnerWhereComputedAtMillis
                && now - partnerWhereComputedAtMillis < PARTNER_WHERE_REFRESH_MILLIS) {
            return cached;
        }
        partnerWhereComputedAtMillis = now;
        partnerWhereCache = computePartnerWhere();
        return partnerWhereCache;
    }

    // ---- R10: the Colonies section --------------------------------------------------------------

    /**
     * The rows the Coop Session "Colonies" section draws.
     *
     * <p>Every figure is a read of the local engine plus the session's own knowledge of where the
     * two players are; nothing is requested from the partner, because both engines already hold the
     * same replicated colony state and a second source would be a second truth.
     */
    private java.util.List<coop.colony.CoopColonyBoard.Row> colonyRows() {
        String localId = sessionState.localPlayerId();
        String localName = sessionState.localName();
        String partnerId = sessionState.remotePlayerId() == null
                ? "" : sessionState.remotePlayerId();
        String partnerName = sessionState.remoteName() == null ? "" : sessionState.remoteName();
        String localSystem = localSystemName();
        String partnerSystem = "";
        try {
            coop.ui.CoopPartnerWhere where = partnerWhere();
            if (where != null && where.known()) {
                partnerSystem = where.systemName();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The rows still render; the "players here" column says nobody rather than guessing.
        }
        java.util.List<coop.colony.CoopColonyBoard.Row> rows = coop.colony.CoopColonyBoard.rows(
                localId, localName, partnerId, partnerName, localSystem, partnerSystem,
                campaignReplicator.colonySharedEverywhere(),
                campaignReplicator.colonyContributionsForUi(),
                campaignReplicator.incomingColonyVoteForUi());
        java.util.List<coop.colony.CoopColonyBoard.Row> annotated =
                new java.util.ArrayList<>(rows.size());
        for (coop.colony.CoopColonyBoard.Row row : rows) {
            annotated.add(row.withSessionNotes(
                    campaignReplicator.colonyEditRequestFor(row.marketId()),
                    campaignReplicator.defenceClaimFor(row.marketId())));
        }
        return annotated;
    }

    /**
     * One Colonies-section press.
     *
     * <p>Everything except the defence marker is a replicator decision; the marker is sent here
     * because {@code MAP_MARK} is this pump's channel and the R10.5 button is "mark the colony and
     * say I am going", not a new kind of location message.
     */
    private boolean handleColonyAction(String marketId, String action) {
        if (marketId == null || marketId.isEmpty() || action == null) {
            return false;
        }
        try {
            switch (action) {
                case "request-edit":
                    return campaignReplicator.requestColonyEdit(marketId);
                case "grant-edit":
                    return campaignReplicator.setColonyShared(marketId, true);
                case "revoke-edit":
                    return campaignReplicator.setColonyShared(marketId, false);
                case "take-governor":
                    return campaignReplicator.setColonyGovernor(marketId, true);
                case "pass-governor":
                    return campaignReplicator.setColonyGovernor(marketId, false);
                case "defend": {
                    boolean claimed = campaignReplicator.claimColonyDefence(marketId);
                    if (claimed) {
                        markColonyDefence(marketId);
                    }
                    return claimed;
                }
                case "claim-system":
                    return campaignReplicator.setSystemClaim(systemIdForMarket(marketId), true);
                case "release-system":
                    return campaignReplicator.setSystemClaim(systemIdForMarket(marketId), false);
                case "refund-half":
                    return campaignReplicator.refundHalfOfPartnerContribution(marketId) > 0;
                case "vote-yes":
                    return campaignReplicator.answerIncomingColonyVote(true);
                case "vote-no":
                    return campaignReplicator.answerIncomingColonyVote(false);
                default:
                    return false;
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class,
                    "Coop could not run the colony action " + action + " on " + marketId, ex);
            return false;
        }
    }

    /** R10.5: puts the partner's map on the colony (R8.1's mark) with a defence label. */
    private void markColonyDefence(String marketId) {
        try {
            com.fs.starfarer.api.campaign.econ.MarketAPI market =
                    coop.colony.CoopColonyManagement.resolveMarket(marketId);
            com.fs.starfarer.api.campaign.StarSystemAPI system =
                    market == null ? null : market.getStarSystem();
            if (system == null || system.getLocation() == null) {
                return;
            }
            String label = coop.ui.CoopUiLang.tr("Defend: ", "Защита: ")
                    + (market.getName() == null ? marketId : market.getName());
            requestMapMarkAt(system.getLocation().x, system.getLocation().y, label,
                    system.getId() == null ? "" : system.getId());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not mark the colony defence", ex);
        }
    }

    private String systemIdForMarket(String marketId) {
        try {
            com.fs.starfarer.api.campaign.econ.MarketAPI market =
                    coop.colony.CoopColonyManagement.resolveMarket(marketId);
            com.fs.starfarer.api.campaign.StarSystemAPI system =
                    market == null ? null : market.getStarSystem();
            return system == null || system.getId() == null ? "" : system.getId();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** The system this client's fleet is in, or {@code ""}. */
    private String localSystemName() {
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI player = sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI where =
                    player == null ? null : player.getContainingLocation();
            return where == null || where.getName() == null ? "" : where.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private coop.ui.CoopPartnerWhere computePartnerWhere() {
        String name = safeRemoteDisplayName();
        try {
            String partnerId = sessionState.remotePlayerId();
            CampaignFleetAPI mirror = findPartnerMirrorFleet(partnerId);
            if (mirror == null) {
                mirror = partnerMirrorElsewhere(partnerId);
            }
            if (mirror == null) {
                return coop.ui.CoopPartnerWhere.noMirror(name);
            }
            com.fs.starfarer.api.campaign.LocationAPI theirLocation = mirror.getContainingLocation();
            coop.ui.CoopMapMark.Owner own = ownMapFrame();
            if (theirLocation == null || own == null) {
                return coop.ui.CoopPartnerWhere.noMirror(name);
            }
            boolean same = !own.locationId().isEmpty()
                    && own.locationId().equals(theirLocation.getId());
            float distance = 0f;
            if (same) {
                org.lwjgl.util.vector.Vector2f position = mirror.getLocation();
                if (position != null) {
                    float dx = position.x - own.x();
                    float dy = position.y - own.y();
                    distance = (float) Math.sqrt((double) dx * dx + (double) dy * dy);
                }
            }
            return coop.ui.CoopPartnerWhere.at(name,
                    theirLocation.getName() == null ? "" : theirLocation.getName(),
                    same, theirLocation.isHyperspace(), distance);
        } catch (RuntimeException | LinkageError ex) {
            return coop.ui.CoopPartnerWhere.noMirror(name);
        }
    }

    /** This side's own display name for a mark, guarded: a name lookup must not cost the press. */
    private String safeLocalDisplayName() {
        try {
            String name = sessionState.localName();
            return name == null ? "" : name;
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /** Bidirectional in-game co-op text chat message (host relays to other guests). */
    private void handleChatMsg(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            coop.chat.CoopChatService.ChatMessage decoded =
                    coop.chat.CoopChatService.decode(CoopMessages.parseBody(message));
            if (decoded == null) {
                return;
            }
            coop.chat.CoopChatService.ChatMessage accepted = chatService.accept(
                    decoded.senderId(), decoded.senderName(), decoded.text(),
                    clockMillis.getAsLong(), decoded.spot());
            if (accepted != null) {
                // R9: the HUD window counts it while collapsed; the feed keeps the transcript too.
                coop.ui.CoopChatWindow.noteMessage();
                coop.ui.CoopFeed.post("[Chat] " + accepted.senderName() + ": " + accepted.text(),
                        null, coop.ui.CoopFeed.Severity.IMPORTANT);
                if (service.role() == CoopConnectionRole.HOST) {
                    String encodedChat = coop.chat.CoopChatService.encode(accepted);
                    for (String peerId : sessionState.guestIds()) {
                        if (peerId != null && !peerId.equals(message.senderId())) {
                            service.sendTo(peerId, CoopMessages.chatMsg(
                                    sessionState.sessionId(), service.nextSeq(),
                                    clockMillis.getAsLong(), encodedChat));
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle CHAT_MSG", ex);
        }
    }


    /** Phase 34: lazily created integration; the first frame a session runs pays the cost. */
    private coop.campaign.CoopBountyAuthority bountyAuthority() {
        if (bountyAuthority == null) {
            bountyAuthority = new coop.campaign.CoopBountyAuthority(
                    clockMillis,
                    body -> {
                        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                                || !isGameplaySessionActive()) {
                            return;
                        }
                        CoopMessages.Message msg = CoopMessages.bountySet(
                                sessionState.sessionId(), service.nextSeq(),
                                clockMillis.getAsLong(), body);
                        service.send(msg);
                        log("outbound", msg);
                    },
                    (recipientId, ledgerId, amount, reason) -> {
                        if (service.role() != CoopConnectionRole.HOST || !service.isConnected()
                                || !isGameplaySessionActive()) {
                            return;
                        }
                        CoopMessages.Message grant = CoopMessages.creditsGrant(
                                sessionState.sessionId(), service.nextSeq(),
                                clockMillis.getAsLong(), ledgerId, amount, reason);
                        if (recipientId != null && !recipientId.isBlank()) {
                            service.sendTo(recipientId, grant);
                        } else {
                            service.send(grant);
                        }
                        log("outbound", grant);
                    });
        }
        return bountyAuthority;
    }

    private void syncBountyReplication() {
        boolean streaming = shouldStreamFleet();
        boolean sessionHeld = streaming || reconnect.active();
        if (!sessionHeld) {
            if (bountyReplicationStreaming) {
                if (bountyAuthority != null) {
                    bountyAuthority.dispose();
                }
                bountyReplicationStreaming = false;
            }
            return;
        }
        if (!bountyReplicationStreaming) {
            bountyReplicationStreaming = true;
            if (bountyAuthority != null) {
                bountyAuthority.rearmBroadcast();
            }
        }
        if (!streaming) {
            return;
        }
        if (service.role() == CoopConnectionRole.HOST && peerProvenForOutbound()) {
            bountyAuthority().tickHost();
        }
    }

    private void handleBountySet(CoopMessages.Message message) {
        if (service.role() != CoopConnectionRole.GUEST || !isGameplaySessionActive()) {
            return;
        }
        try {
            String body = CoopMessages.payload(message).requiredString("body");
            bountyAuthority().applyGuestSet(body);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle BOUNTY_SET", ex);
        }
    }

    /**
     * Owner side: the partner's engine has this player's fleet in a fight. One HUD line, because the
     * campaign is about to stop and the owner deserves to know whose battle stopped it.
     */
    private void handleAllyBattleJoin(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        CoopMessages.AllyBattleJoin join;
        try {
            join = CoopMessages.parseAllyBattleJoin(message);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to read an ALLY_BATTLE_JOIN", ex);
            return;
        }
        if (!isLocalAllyOwner(join.ownerPlayerId(), message.type())) {
            return;
        }
        String pilot = displayNameFor(join.pilotPlayerId());
        String line = join.enemySummary().isEmpty()
                ? "Your fleet is fighting alongside " + pilot
                : "Your fleet is fighting alongside " + pilot + " against " + join.enemySummary();
        coop.ui.CoopHudNotice.show(line);
        CoopLog.info(CoopNetPump.class, "Coop ALLY_BATTLE_JOIN pilot=" + join.pilotPlayerId()
                + " enemy=" + (join.enemySummary().isEmpty() ? "(unnamed)" : join.enemySummary()));
    }

    /**
     * Owner side: apply what the partner's battle did to this player's real fleet, once per ledger
     * id, then say so on the HUD and - when something actually changed - in the campaign feed.
     *
     * <p>The feed line goes through {@link coop.ui.CoopFeed} directly rather than through
     * {@link #postFeed}. That helper exists to keep a flapping link from spamming the feed and
     * carries a thirty second minimum per kind; two battles inside thirty seconds is an ordinary
     * afternoon, and swallowing the second one would lose the only record of what it cost.
     */
    private void handleAllyBattleResult(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        CoopMessages.AllyBattleResult result;
        try {
            result = CoopMessages.parseAllyBattleResult(message);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to read an ALLY_BATTLE_RESULT", ex);
            return;
        }
        if (!isLocalAllyOwner(result.outcome().ownerPlayerId(), message.type())) {
            return;
        }
        if (!appliedAllyLedgerIds.add(result.ledgerId())) {
            CoopLog.info(CoopNetPump.class, "Coop ALLY_BATTLE_RESULT already applied ledger="
                    + result.ledgerId() + "; nothing changed");
            return;
        }
        while (appliedAllyLedgerIds.size() > ALLY_LEDGER_CAPACITY) {
            java.util.Iterator<String> oldest = appliedAllyLedgerIds.iterator();
            oldest.next();
            oldest.remove();
        }
        // Item 2.5: read the wrecks off the owner's real fleet BEFORE the loss applier removes them;
        // afterwards the members are gone and there is nothing left to name.
        java.util.List<coop.combat.CoopAllyWreckRecovery.RecoverableShip> wrecks =
                recoverableWrecks(result.outcome());
        java.util.Map<String, Long> partnerShares = lootSharesFor(wrecks);
        String pilot = displayNameFor(result.pilotPlayerId());
        coop.combat.CoopAllyLossApplier.Report report;
        try {
            report = coop.combat.CoopAllyLossApplier.apply(result.outcome(), allyFleetOps.get());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to apply an ALLY_BATTLE_RESULT ledger="
                    + result.ledgerId(), ex);
            return;
        }
        String banner = coop.combat.CoopAllyLossApplier.banner(pilot, report);
        coop.ui.CoopHudNotice.show(banner);
        if (report.changedAnything()) {
            coop.ui.CoopFeed.post(banner, FEED_WARN_COLOR);
        }
        CoopLog.info(CoopNetPump.class, "Coop ALLY_BATTLE_RESULT applied ledger=" + result.ledgerId()
                + " pilot=" + result.pilotPlayerId()
                + " removed=" + report.removed()
                + " damaged=" + report.damaged().size());
        if (!report.unknownIds().isEmpty() || report.failedWrites() > 0) {
            // Either the two engines disagree about this fleet's roster or the engine refused a
            // write. Both mean the owner's fleet is not what the battle left, and the next snapshot
            // will not fix it: the owner is the snapshot's source.
            CoopLog.warn(CoopNetPump.class, "Coop ALLY_BATTLE_RESULT ledger=" + result.ledgerId()
                    + " did not apply in full: unknownIds=" + report.unknownIds()
                    + " failedWrites=" + report.failedWrites());
        }
        armWreckRecovery(wrecks, partnerShares);
    }

    /**
     * Item 2.5: the owner-side wrecks named by an {@code ALLY_BATTLE_RESULT}, read from the real
     * fleet while the members still exist. Ships the applier could not match are skipped - the
     * outcome already reports those separately.
     */
    private java.util.List<coop.combat.CoopAllyWreckRecovery.RecoverableShip> recoverableWrecks(
            coop.combat.CoopAllyBattleOutcome outcome) {
        if (outcome == null || outcome.recoverableDestroyedIds().isEmpty()) {
            return java.util.List.of();
        }
        java.util.List<coop.combat.CoopAllyWreckRecovery.RecoverableShip> wrecks =
                new java.util.ArrayList<>();
        try {
            com.fs.starfarer.api.campaign.CampaignFleetAPI fleet =
                    com.fs.starfarer.api.Global.getSector().getPlayerFleet();
            if (fleet == null || fleet.getFleetData() == null) {
                return java.util.List.of();
            }
            java.util.Set<String> wanted =
                    new java.util.HashSet<>(outcome.recoverableDestroyedIds());
            for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                    : fleet.getFleetData().getMembersListCopy()) {
                if (member == null || member.isFighterWing() || !wanted.contains(member.getId())) {
                    continue;
                }
                String hullId = member.getHullSpec() == null ? "" : member.getHullSpec().getHullId();
                String variantId = member.getVariant() == null ? "" : member.getVariant().getHullVariantId();
                int dmods = 0;
                try {
                    dmods = com.fs.starfarer.api.impl.campaign.DModManager.getNumDMods(member.getVariant());
                } catch (RuntimeException | LinkageError ignored) {
                    // A member without a readable variant simply has no existing D-mods counted.
                }
                int supplies = 1;
                try {
                    supplies = Math.max(1, Math.round(member.getHullSpec().getSuppliesToRecover()));
                } catch (RuntimeException | LinkageError ignored) {
                    // Fall back to one supply rather than to a free recovery.
                }
                wrecks.add(new coop.combat.CoopAllyWreckRecovery.RecoverableShip(
                        member.getId(), hullId, variantId, member.getShipName(), dmods, supplies));
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not read recoverable wrecks off the fleet", ex);
            return java.util.List.of();
        }
        return wrecks;
    }

    /**
     * Item 2.4: with {@code coop.lootSplit=equal} the recovering owner owes the partner half of each
     * hull's base value; {@code pilot-keeps} owes nothing. The splitter keeps the rounding rule in
     * one place, so the amount the dialog shows is the amount the ledger sends.
     */
    private java.util.Map<String, Long> lootSharesFor(
            java.util.List<coop.combat.CoopAllyWreckRecovery.RecoverableShip> wrecks) {
        if (wrecks.isEmpty()) {
            return java.util.Map.of();
        }
        String policy = "equal";
        try {
            policy = optionsPolicy.applied(coop.config.CoopOptionsRegistry.LOOT_SPLIT);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not read coop.lootSplit; using equal", ex);
        }
        java.util.Map<String, Long> shares = new java.util.HashMap<>();
        for (coop.combat.CoopAllyWreckRecovery.RecoverableShip wreck : wrecks) {
            long value = hullValueOf(wreck);
            long share = coop.rewards.CoopRewardSplitter
                    .splitSalvageCredits(value, participantCount(), policy).remoteShare();
            if (share > 0L) {
                shares.put(wreck.memberId(), share);
            }
        }
        return shares;
    }

    /** Base value of the hull behind a wreck, or 0 when the engine will not say. */
    private long hullValueOf(coop.combat.CoopAllyWreckRecovery.RecoverableShip wreck) {
        try {
            com.fs.starfarer.api.campaign.CampaignFleetAPI fleet =
                    com.fs.starfarer.api.Global.getSector().getPlayerFleet();
            for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                    : fleet.getFleetData().getMembersListCopy()) {
                if (member != null && member.getId().equals(wreck.memberId())
                        && member.getHullSpec() != null) {
                    return Math.max(0L, Math.round(member.getHullSpec().getBaseValue()));
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not price a recoverable wreck", ex);
        }
        return 0L;
    }

    private int participantCount() {
        try {
            return Math.max(2, sessionState.maxGuests() + 1);
        } catch (RuntimeException | LinkageError ex) {
            return 2;
        }
    }

    private void armWreckRecovery(
            java.util.List<coop.combat.CoopAllyWreckRecovery.RecoverableShip> wrecks,
            java.util.Map<String, Long> partnerShares) {
        if (wrecks.isEmpty()) {
            return;
        }
        try {
            com.fs.starfarer.api.campaign.CampaignFleetAPI fleet =
                    com.fs.starfarer.api.Global.getSector().getPlayerFleet();
            if (fleet == null) {
                return;
            }
            pendingWreckRecovery = new coop.ui.CoopAllyRecoveryDialogPlugin(wrecks,
                    coop.combat.CoopAllyWreckRecovery.liveTarget(fleet), partnerShares,
                    this::onAllyWreckRecovered);
            CoopLog.info(CoopNetPump.class, "Coop " + wrecks.size()
                    + " allied wreck(s) can be recovered; offering the dialog");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not arm the wreck-recovery dialog", ex);
        }
    }

    private void maybeRequestWreckRecovery() {
        if (!isGameplaySessionActive()) {
            pendingWreckRecovery = null;
            allyRecoveryDialogs.close();
            return;
        }
        if (pendingWreckRecovery != null && !allyRecoveryDialogs.isRequested()) {
            if (allyRecoveryMayRequest()) {
                coop.ui.CoopAllyRecoveryDialogPlugin plugin = pendingWreckRecovery;
                pendingWreckRecovery = null;
                allyRecoveryDialogs.request(plugin);
            }
        }
        allyRecoveryDialogs.tick();
    }

    private boolean allyRecoveryMayRequest() {
        return coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.ALLY_RECOVERY,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null,
                lobbyDialogs.isRequested() ? coop.ui.CoopDialogArbiter.LOBBY : null,
                connectingDialogs.isRequested() ? coop.ui.CoopDialogArbiter.CONNECTING : null,
                markDialogs.isRequested() ? coop.ui.CoopDialogArbiter.MARK : null);
    }

    /**
     * Item 2.4: pays the partner's half through the ordinary credit ledger. {@code send()} debits
     * this wallet and emits a {@code CREDITS_GRANT} with a fresh ledger id, so a reconnect cannot
     * double-pay it and a discarded frame is refunded by the existing discard listener.
     */
    private void onAllyWreckRecovered(String memberId, long partnerShare) {
        if (partnerShare <= 0L) {
            return;
        }
        coop.campaign.CoopCreditTransfer transfer = coop.campaign.CoopCreditTransfer.active();
        if (transfer == null) {
            CoopLog.warn(CoopNetPump.class, "Coop recovered " + memberId
                    + " but no credit transfer is installed for the loot split");
            return;
        }
        int amount = (int) Math.min(partnerShare, coop.campaign.CoopCreditTransfer.MAX_AMOUNT);
        coop.campaign.CoopCreditTransfer.Result result = transfer.send(amount);
        CoopLog.info(CoopNetPump.class, "Coop loot split sent " + amount + " credits to the partner"
                + " for recovered " + memberId + " result=" + result);
    }

    /**
     * The pre-session gate the dispatch switch's {@code default} branch applies, stated here because
     * these two types have their own cases and would otherwise inherit nothing. Same one warn per
     * session: a peer speaking campaign vocabulary before the lobby, handshake and seed lock have run
     * on this connection is worth a line, not a line per frame.
     */
    private boolean droppedBeforeTheSession(CoopMessages.Type type) {
        if (isGameplaySessionActive()) {
            return false;
        }
        if (!preSessionCampaignDropWarned) {
            preSessionCampaignDropWarned = true;
            CoopLog.warn(CoopNetPump.class, "Coop ignoring pre-session campaign message type=" + type);
        }
        return true;
    }

    /**
     * Whether an ally message is addressed to this player. N-guest scaffolding: today the only two
     * ids in a session are the local one and the partner's, so a third id is a bug rather than a
     * neighbour's battle - but the check is by id, not by role, so the day a second guest exists
     * this routes instead of mis-applying.
     */
    private boolean isLocalAllyOwner(String ownerPlayerId, CoopMessages.Type type) {
        String local = sessionState.localPlayerId();
        if (local != null && local.equals(ownerPlayerId)) {
            return true;
        }
        CoopLog.debug(CoopNetPump.class, "Coop ignoring " + type + " for owner=" + ownerPlayerId
                + "; this client is " + local);
        return false;
    }

    /** A player id as a person: the two names the session knows, or the raw id for anything else. */
    private String displayNameFor(String playerId) {
        if (playerId == null || playerId.isEmpty()) {
            return "your partner";
        }
        if (playerId.equals(sessionState.localPlayerId())) {
            String local = sessionState.localName();
            return local == null || local.isEmpty() ? playerId : local;
        }
        if (playerId.equals(sessionState.remotePlayerId())) {
            return remoteDisplayName();
        }
        return playerId;
    }

    /** Production {@link #allyFleetOps}: the local player's real fleet, or null when there is none. */
    private static coop.combat.CoopAllyLossApplier.PlayerFleetOps localPlayerFleetOps() {
        SectorAPI sector = Global.getSector();
        return coop.combat.CoopAllyLossApplier.ops(sector == null ? null : sector.getPlayerFleet());
    }

    /** Test seam for {@link #allyFleetOps}; the real applier still runs against what this returns. */
    void installAllyFleetOpsForTest(Supplier<coop.combat.CoopAllyLossApplier.PlayerFleetOps> ops) {
        this.allyFleetOps = Objects.requireNonNull(ops, "ops");
    }

    /**
     * The local client just finished piloting a battle. The host integrates it in-process; the guest
     * freezes the mirrors it beat and reports to the host. There is deliberately no path where a
     * client sends itself a {@code BATTLE_RESULT}.
     */
    private void onLocalBattleResult(CoopBattleResult result) {
        try {
            if (service.role() == CoopConnectionRole.HOST) {
                // Dedup guarantee: apply() is the battle-id ledger and returns false for a repeat.
                if (battleResultReconciler.apply(result)) {
                    noteBattleForStats(result);
                }
                return;
            }
            long now = clockMillis.getAsLong();
            for (String coopFleetId : result.involvedFleetIds()) {
                npcFleetRegistry.markPendingReconcile(coopFleetId, now);
            }
            service.send(CoopMessages.battleResult(sessionState.sessionId(), service.nextSeq(), now,
                    result.battleId(), result.engagingPlayerId(), result.outcome(),
                    result.engagingFleetSize(), result.encodeBody()));
            service.flushOutbound();
            CoopLog.info(CoopNetPump.class, "Coop BATTLE_RESULT sent battleId=" + result.battleId()
                    + " destroyed=" + result.destroyedFleetIds().size()
                    + " survivors=" + result.survivingFleets().size());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to dispatch the local coop battle result", ex);
        }
    }

    /**
     * The local client has just started piloting a battle against these host fleets. The guest
     * freezes their mirrors immediately — see {@code CoopBattleBridge.BattleFleetListener} for the
     * drain-ordering reason this cannot wait for the battle to end. The host has nothing to do here:
     * it fights the real fleets and vanilla keeps them correct.
     */
    private void onLocalBattleBegun(List<String> coopFleetIds) {
        // Phase 21, both roles: the pre-battle roster is the only unambiguous point to read the
        // fleet from, and the host fights its own battles here too.
        captureRosterBeforeBattle();
        // R9.4: and the other side's roster, priced, for the ordinary-loot split.
        captureEnemyHullsForLoot(coopFleetIds);
        if (service.role() == CoopConnectionRole.HOST) {
            return;
        }
        long now = clockMillis.getAsLong();
        for (String coopFleetId : coopFleetIds) {
            try {
                npcFleetRegistry.markPendingReconcile(coopFleetId, now);
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class,
                        "Failed to freeze the mirror of coopFleetId=" + coopFleetId, ex);
            }
        }
    }

    /**
     * A battle just ended, with the host {@code coopFleetId}s it involved. Fired well ahead of the
     * result itself so neither side acts on stale pacing state while reconciliation is in flight.
     *
     * <p>The host restarts those fleets' engage cooldowns whichever side fought — a fleet the guest
     * just beat must not re-fire {@code ENGAGE_GUEST} into the reconciliation gap. The guest freezes
     * mirrors only for battles <em>it</em> fought: a fleet the host fought is already reconciled in
     * the host's own world, so its next {@code NPC_FLEET_SET} is the truth and must be applied, not
     * held back.
     */
    private void onBattleConcluded(List<String> coopFleetIds, boolean localBattle) {
        long now = clockMillis.getAsLong();
        // Phase 21: arm the hull-loss diff. It settles on a later frame, once the recovery screen is
        // gone -- see maybeSettleShipLosses.
        armShipLossDiff();
        // R9.4: if the partner's fleet fought on this side, the loot policy applies to what this
        // battle destroyed. Armed here and settled with the same "screen closed" gate as the hull-loss
        // diff, because post-battle salvage is exactly what changes between the two moments.
        if (localBattle && allyJoinedLocalBattle) {
            lootSplitPending = true;
        }
        allyJoinedLocalBattle = false;
        boolean host = service.role() == CoopConnectionRole.HOST;
        if (!host && !localBattle) {
            return;
        }
        for (String coopFleetId : coopFleetIds) {
            try {
                if (host) {
                    npcThreatWatcher.noteBattleConcluded(coopFleetId, now);
                } else {
                    npcFleetRegistry.markPendingReconcile(coopFleetId, now);
                }
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class,
                        "Failed to note the end of a coop battle for coopFleetId=" + coopFleetId, ex);
            }
        }
    }

    private static SectorAPI sectorOrNull() {
        try {
            return Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * Whether stream time should hold this frame. No sector (title screen, teardown) counts as
     * paused: stamps must only advance while the campaign world actually moves, or the receiver's
     * interpolation cursor would chase time that no fleet motion ever filled.
     */
    private static boolean isSectorPausedForStream() {
        SectorAPI sector = sectorOrNull();
        if (sector == null) {
            return true;
        }
        try {
            return sector.isPaused();
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    /**
     * Phase 14 host-side synthesis against the guest mirror: the {@code ENGAGE_GUEST} handoff, the
     * injected {@code INTERCEPT} chase, the customs {@code DIALOG_BEGIN}, and the load-bearing
     * battle-eject recovery. Host-only; the guest has no mirror of itself to defend.
     */
    private void tickNpcThreatWatcher() {
        if (!shouldStreamFleet() || service.role() != CoopConnectionRole.HOST) {
            return;
        }
        try {
            npcThreatWatcher.tick(Global.getSector(), clockMillis.getAsLong(),
                    battleBridge.isAnyCoopBattleActive());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to tick coop NPC threat watcher", ex);
        }
    }

    private void syncCampaignReplicator() {
        // Register the Phase 12 campaign event listener once the session is active and tear it down
        // (clearing all replicated state) when the session ends, mirroring the fleet-mirror lifecycle.
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) {
                return;
            }
            boolean active = campaignReplicatorShouldBeActive();
            if (active && !campaignReplicator.isRegistered()) {
                campaignReplicator.registerOn(sector);
            } else if (!active && campaignReplicator.isRegistered()) {
                campaignReplicator.dispose(sector);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync coop campaign replicator", ex);
        }
    }

    /**
     * Whether the campaign replicator belongs on the sector this frame; package private as the test
     * seam for the grace rule.
     *
     * <p>A reconnect window is deliberately <em>not</em> a teardown. {@code dispose} is session-end
     * work — it drops the world/colony/salvage baselines and ends every mirrored expedition warning —
     * and running it for a three-second blip took the guest's read, unstarred warning entries away and
     * gave them back on resume as fresh, re-starred interrupts. The session record is alive for the
     * whole window (that is what the window is), so the replicator stays with it.
     */
    boolean campaignReplicatorShouldBeActive() {
        return (service.isConnected() || reconnect.active()) && isGameplaySessionActive();
    }

    private void syncGuestInputBlocker() {
        boolean connectedActive = service.isConnected() && isGameplaySessionActive();
        boolean guest = service.role() == CoopConnectionRole.GUEST && connectedActive;
        boolean host = service.role() == CoopConnectionRole.HOST && connectedActive;
        try {
            timeLock.syncGuestInputBlocker(guest);
            // Phase 11: the host needs its pause-key interceptor so the shared clock never flickers.
            timeLock.syncHostInputListener(host);
            // Suspend the guest blocker's consumption while a vanilla blocking screen owns the
            // keyboard, so the guest can advance/dismiss its own interaction dialog (spacebar to the
            // options, ESC to leave). The shared screen-pause already stops both clocks there.
            if (guest) {
                timeLock.setInputBlockerSuspended(isGuestScreenOwningInput());
            }
            // Both roles: either player may be the one who sees something wrong.
            timeLock.syncMarkInputListener(connectedActive, this::onMarkKey);
            // Item 5 / 0.2.21: the chat hotkey (coop.chatKey, default F8). Same lifecycle as the
            // marker key; the dialog itself yields to any higher-priority controller.
            timeLock.syncChatInputListener(connectedActive, this::requestChatDialog);
            syncMarkSession();
        } catch (RuntimeException ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to sync coop campaign input listeners", ex);
        }
    }

    // ---- in-game log markers ----------------------------------------------------------------------

    /** The marker counter is per session: a new session id starts again at {@code #1}. */
    private void syncMarkSession() {
        String session = sessionState.sessionId() == null ? "" : sessionState.sessionId();
        if (session.equals(markSessionKey)) {
            return;
        }
        markSessionKey = session;
        markDialogs.close();
        markService.reset();
        coop.ui.CoopHudNotice.clear();
        // R8.1/R8.2: the partner of the previous session is not this session's partner. A mark left
        // on screen would point at a place the new one has never been, and the "where" row would
        // keep the old name until the next mirror arrived.
        partnerMark = null;
        partnerMarkReceivedAtMillis = 0L;
        partnerWhereCache = null;
        partnerWhereComputedAtMillis = 0L;
    }

    /** The marker key went down. Wrapped: a marker must never cost the frame it was pressed on. */
    private void onMarkKey() {
        try {
            markService.onKeyPressed();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop log marker failed", ex);
        }
    }

    private String markRole() {
        return service.role() == CoopConnectionRole.GUEST
                ? coop.mark.CoopMarkFormat.ROLE_GUEST : coop.mark.CoopMarkFormat.ROLE_HOST;
    }

    private String markSessionId() {
        return sessionState.sessionId();
    }

    private long markSeq() {
        return service.nextSeq();
    }

    private void markSend(CoopMessages.Message message) {
        service.send(message);
        log("outbound", message);
    }

    /**
     * What the world looked like on the frame the key went down: the campaign day, where the local
     * player's fleet is, and whether the campaign map is free enough to put a note box on.
     *
     * <p>Every read is wrapped and every failure degrades to "unknown" rather than going up the
     * stack. The marker is pressed when something is already wrong, which is the worst possible
     * moment for the diagnostic aid to be the thing that throws.
     */
    private coop.mark.CoopMarkService.World markWorld() {
        SectorAPI sector;
        try {
            sector = Global.getSector();
        } catch (RuntimeException | LinkageError ex) {
            return coop.mark.CoopMarkService.World.unknown();
        }
        if (sector == null) {
            return coop.mark.CoopMarkService.World.unknown();
        }
        float day = 0f;
        try {
            // One monotonic number rather than the cycle/month/day triple, the same on both installs
            // modulo whatever drift the reconciler has not taken out yet, because lining the two
            // logs up is the entire job. Built from the calendar fields: a cycle is twelve 30-day
            // months. getElapsedDaysSince(0L) is not usable here; the engine treats a zero
            // timestamp as "never" and answers Float.MAX_VALUE (live-verified 2026-09-19, both logs
            // carried a 39-digit day).
            com.fs.starfarer.api.campaign.CampaignClockAPI clock = sector.getClock();
            if (clock != null) {
                day = clock.getCycle() * 360f + (clock.getMonth() - 1) * 30f + (clock.getDay() - 1)
                        + clock.getHour() / 24f;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Keep 0: a marker with no day still marks the spot in both files.
        }
        String location = "unknown";
        try {
            com.fs.starfarer.api.campaign.CampaignFleetAPI fleet = sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI containing =
                    fleet == null ? null : fleet.getContainingLocation();
            if (containing != null) {
                location = coop.mark.CoopMarkFormat.location(containing.getName(),
                        containing.isHyperspace());
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Keep "unknown".
        }
        boolean mapFree;
        try {
            mapFree = !isVanillaBlockingScreenOpen(sector) && !battleBridge.isAnyCoopBattleActive();
        } catch (RuntimeException | LinkageError ex) {
            mapFree = false;
        }
        return new coop.mark.CoopMarkService.World(day, location, mapFree);
    }

    /**
     * Asks for the note box, unless a higher-ranked coop dialog is already asking for the slot. A
     * marker never waits its turn: the line it exists for is already written, and a box that opened
     * minutes later would be attached to something the player has stopped thinking about.
     */
    private void requestMarkNoteBox(String markerId) {
        if (!markMayRequest()) {
            markService.onNoteBoxClosed();
            return;
        }
        markDialogs.request(new coop.ui.CoopMarkDialog(markerId, this::onMarkNoteDone));
    }

    private void onMarkNoteDone(String markerId, String note) {
        markService.onNoteEntered(markerId, note);
        markDialogs.close();
    }

    private boolean markMayRequest() {
        return coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.MARK,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null,
                lobbyDialogs.isRequested() ? coop.ui.CoopDialogArbiter.LOBBY : null,
                connectingDialogs.isRequested() ? coop.ui.CoopDialogArbiter.CONNECTING : null);
    }

    /**
     * One {@code showInteractionDialog} attempt for the note box, and a yield if anything that
     * outranks it turned up while it was waiting. Closing reports a cancel, so the service is never
     * left holding a marker whose box has gone.
     */
    private void tickMarkDialog() {
        if (markDialogs.isRequested() && !markMayRequest()) {
            markDialogs.close();
            return;
        }
        markDialogs.tick();
    }

    // ---- test seams -------------------------------------------------------------------------------

    void noteLastAllyJoinOfferForTest(String offerId) {
        lastAllyJoinOfferId = offerId == null ? "" : offerId;
    }

    java.util.Set<String> liveCombatClientsForTest() {
        return liveCombatSession.clients();
    }

    java.util.Set<String> liveCombatObserversForTest() {
        return liveCombatSession.observers();
    }

    private boolean allyJoinMayRequest() {
        return coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.ALLY_JOIN,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null,
                lobbyDialogs.isRequested() ? coop.ui.CoopDialogArbiter.LOBBY : null,
                connectingDialogs.isRequested() ? coop.ui.CoopDialogArbiter.CONNECTING : null,
                markDialogs.isRequested() ? coop.ui.CoopDialogArbiter.MARK : null,
                allyRecoveryDialogs.isRequested() ? coop.ui.CoopDialogArbiter.ALLY_RECOVERY : null);
    }

    /**
     * Detects when the local player enters a pre-battle encounter and prompts every partner in the
     * same system within {@code coop.allyJoinRange} (default 3,000 su) to join interactively.
     *
     * <p>R5-2 M3: one invitation per mirror fleet, addressed to that fleet's owner, so with two
     * guests the second one is actually asked. Each player is invited at most once per battle
     * ({@link #lastOfferedBattleByPlayer}) and not while an earlier invitation is still
     * outstanding; the two gates are per player, so one guest's prompt never gags the next guest's.
     * A 1:1 session keeps the pre-R5 path verbatim: first mirror in range, one broadcast offer.
     *
     * <p>Package-private so the pump test can drive the scan without a live campaign frame.
     */
    void tickAllyReinforce() {
        long now = clockMillis.getAsLong();
        allyReinforce.expireStaleOffers(now);
        if (allyJoinDialogs.isRequested() && !allyJoinMayRequest()) {
            allyJoinDialogs.close();
        } else {
            allyJoinDialogs.tick();
        }
        if (!isGameplaySessionActive()) {
            lastOfferedBattle = null;
            lastOfferedBattleByPlayer.clear();
            return;
        }
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI player =
                    sector == null ? null : sector.getPlayerFleet();
            if (player == null) {
                return;
            }
            com.fs.starfarer.api.campaign.BattleAPI battle = player.getBattle();
            if (battle == null) {
                lastOfferedBattle = null;
                lastOfferedBattleByPlayer.clear();
                return;
            }
            com.fs.starfarer.api.campaign.LocationAPI loc = player.getContainingLocation();
            if (loc == null) {
                return;
            }
            int rangeSu = coop.combat.CoopAllyReinforceCoordinator.configuredJoinRangeSu();
            String enemySummary = battle.getNonPlayerSide() != null && !battle.getNonPlayerSide().isEmpty()
                    ? String.valueOf(battle.getNonPlayerSide().get(0).getNameWithFaction())
                    : "hostile fleet";
            String fighterId = sessionState.localPlayerId();
            String fighterName = sessionState.localName();

            // Pre-R5 1:1 path, kept verbatim: the single peer gets the single broadcast offer.
            if (sessionState.totalPlayerCount() <= 2) {
                if (battle == lastOfferedBattle) {
                    return;
                }
                lastOfferedBattle = battle;
                for (com.fs.starfarer.api.campaign.CampaignFleetAPI fleet : loc.getFleets()) {
                    if (fleet == null || fleet == player
                            || (fleet.getBattle() != null && fleet.getBattle() != battle)) {
                        continue;
                    }
                    if (fleet.getMemoryWithoutUpdate() == null
                            || !fleet.getMemoryWithoutUpdate().getBoolean(coop.fleet.CoopMirrorTags.PLAYER_MIRROR_TAG)) {
                        continue;
                    }
                    float dist = com.fs.starfarer.api.util.Misc.getDistance(
                            player.getLocation(), fleet.getLocation());
                    if (!coop.combat.CoopAllyReinforceCoordinator.isWithinJoinRange(dist, rangeSu)) {
                        continue;
                    }
                    coop.combat.CoopAllyReinforceCoordinator.JoinOffer offer = allyReinforce.createOffer(
                            fighterId, fighterName, enemySummary, dist, now);
                    CoopMessages.Message msg = CoopMessages.allyJoinOffer(
                            sessionState.sessionId(), service.nextSeq(), now,
                            coop.combat.CoopAllyReinforceCoordinator.encodeOffer(offer));
                    service.send(msg);
                    coop.ui.CoopFeed.post("Co-op: sent battle join prompt to nearby partner ("
                                    + Math.round(dist) + " su).",
                            null, coop.ui.CoopFeed.Severity.INFO);
                    break;
                }
                return;
            }

            // R5-2 M3: a multi-guest session addresses one offer per mirror owner. A mirror with
            // no owner tag cannot be addressed at all, so it is skipped rather than broadcast and
            // opened as everybody's invitation.
            java.util.List<coop.combat.CoopAllyReinforceCoordinator.JoinTarget> mirrors =
                    new java.util.ArrayList<>();
            for (com.fs.starfarer.api.campaign.CampaignFleetAPI fleet : loc.getFleets()) {
                if (fleet == null || fleet == player
                        || (fleet.getBattle() != null && fleet.getBattle() != battle)) {
                    continue;
                }
                com.fs.starfarer.api.campaign.rules.MemoryAPI memory = fleet.getMemoryWithoutUpdate();
                if (memory == null
                        || !memory.getBoolean(coop.fleet.CoopMirrorTags.PLAYER_MIRROR_TAG)) {
                    continue;
                }
                String ownerId = memory.getString(coop.fleet.CoopMirrorTags.PLAYER_MIRROR_OWNER_ID);
                if (ownerId == null || ownerId.isBlank()) {
                    CoopLog.info(CoopNetPump.class, "Coop ally join: mirror fleet "
                            + fleet.getName() + " has no owner id; not addressable in a"
                            + " multi-guest session");
                    continue;
                }
                float dist = com.fs.starfarer.api.util.Misc.getDistance(
                        player.getLocation(), fleet.getLocation());
                mirrors.add(new coop.combat.CoopAllyReinforceCoordinator.JoinTarget(
                        ownerId.trim(), dist));
            }
            for (coop.combat.CoopAllyReinforceCoordinator.JoinTarget target
                    : coop.combat.CoopAllyReinforceCoordinator.joinOfferTargets(mirrors, rangeSu)) {
                if (lastOfferedBattleByPlayer.get(target.playerId()) == battle) {
                    continue;
                }
                if (allyReinforce.hasOutstandingOfferFor(target.playerId())) {
                    continue;
                }
                coop.combat.CoopAllyReinforceCoordinator.JoinOffer offer =
                        allyReinforce.createOffer(fighterId, target.playerId(), fighterName,
                                enemySummary, target.distanceSu(), now);
                CoopMessages.Message msg = CoopMessages.allyJoinOffer(
                        sessionState.sessionId(), service.nextSeq(), now,
                        coop.combat.CoopAllyReinforceCoordinator.encodeOffer(offer));
                service.sendTo(target.playerId(), msg);
                lastOfferedBattleByPlayer.put(target.playerId(), battle);
                coop.ui.CoopFeed.post("Co-op: sent battle join prompt to "
                                + sessionState.guestDisplayName(target.playerId()) + " ("
                                + Math.round(target.distanceSu()) + " su).",
                        null, coop.ui.CoopFeed.Severity.INFO);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop ally reinforcement check failed", ex);
        }
    }

    /**
     * Opens (or collapses) the in-game co-op chat <b>window</b> — from F8, Intel, or the Partner Comm
     * Link. R9: no interaction dialog is involved any more, so there is no dialog slot to arbitrate
     * and nothing to wait for; the world keeps running behind the window.
     */
    private void requestChatDialog() {
        if (service == null || !isGameplaySessionActive()) {
            return;
        }
        try {
            coop.ui.CoopChatWindow.toggle();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop chat window could not be toggled", ex);
        }
    }

    private void sendLocalChatMessage(String text) {
        if (!isGameplaySessionActive()) {
            return;
        }
        long now = clockMillis.getAsLong();
        coop.chat.CoopChatSpot spot = chatSpotForOutgoing();
        coop.chat.CoopChatService.ChatMessage accepted = chatService.accept(
                sessionState.localPlayerId(), sessionState.localName(), text, now, spot);
        if (accepted == null) {
            return;
        }
        coop.ui.CoopChatWindow.noteMessage();
        coop.ui.CoopFeed.post("[Chat] " + accepted.senderName() + ": " + accepted.text(),
                null, coop.ui.CoopFeed.Severity.IMPORTANT);
        service.send(CoopMessages.chatMsg(
                sessionState.sessionId(), service.nextSeq(), now,
                coop.chat.CoopChatService.encode(accepted)));
    }

    /**
     * R9: the spot an outgoing message carries, or null.
     *
     * <p>The window makes the coordinates clickable only when the line is <em>about</em> a place, and
     * the one place a player is talking about mid-session is the partner's live mark - "regroup
     * there", sent while the mark is up. No mark, no tail: a chat where every line carries coordinates
     * would be a wall of them, and no information.
     */
    private coop.chat.CoopChatSpot chatSpotForOutgoing() {
        try {
            long now = clockMillis.getAsLong();
            CoopMessages.MapMark mark = partnerMark;
            if (mark == null || !coop.ui.CoopMapMark.isFresh(partnerMarkReceivedAtMillis, now)) {
                return null;
            }
            return coop.chat.CoopChatSpot.at(markSystemName(mark.locationId()), mark.x(), mark.y());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** Opens the direct player-to-player trade dialog from Intel or Partner Comm Link. */
    private void requestTradeDialog(String explicitPartnerId) {
        if (!isGameplaySessionActive()) {
            return;
        }
        String localId = sessionState.localPlayerId();
        String partnerId = (explicitPartnerId != null && !explicitPartnerId.isBlank()
                && !explicitPartnerId.trim().equals(localId))
                ? explicitPartnerId.trim()
                : sessionState.remotePlayerId();
        if (partnerId == null || partnerId.isBlank()) {
            partnerId = "partner";
        }
        boolean reuseExisting = activeTradeSession != null
                && activeTradeSession.state() != coop.trade.CoopTradeSession.State.COMMITTED
                && activeTradeSession.state() != coop.trade.CoopTradeSession.State.CANCELLED
                && (partnerId.equals(activeTradeSession.partnerId())
                || partnerId.equals(activeTradeSession.initiatorId()));
        if (!reuseExisting) {
            // "Trade with Partner" replaces whatever trade this machine was in: the old one is rolled
            // back and its partner told, never just forgotten (the dialog path used to drop the
            // session and send a bare CANCEL that skipped the rollback).
            retireActiveTrade(localId, "superseded");
            activeTradeSession = new coop.trade.CoopTradeSession(
                    "trade-" + clockMillis.getAsLong(), localId, partnerId);
            activeTradeBridge = new coop.trade.CoopTradeTransfer(coop.trade.CoopTradeFleet.local());
            sendTradeFrame(partnerId, coop.trade.CoopTradeSession.encodeOffer(
                    activeTradeSession.tradeId(), localId, "OPEN",
                    coop.trade.CoopTradeSession.Offer.EMPTY));
        }
        if (dialogSpectatorDialogs.isRequested()) {
            dialogSpectatorDialogs.close();
        }
        openTradeDialog(activeTradeSession, localId, partnerId);
    }

    /**
     * Ends the live direct trade without a replacement: the local half is rolled back and the partner
     * is told, and the session is parked so the frame tick keeps repeating the ABORT until it is
     * acknowledged. Every path that drops a session — a new trade, a different trade id arriving, the
     * player starting another one — goes through here, because a session that is merely forgotten
     * leaves the other side able to lock and confirm a trade this machine no longer has.
     */
    private void retireActiveTrade(String localId, String reason) {
        coop.trade.CoopTradeSession session = activeTradeSession;
        if (session == null) {
            return;
        }
        coop.trade.CoopTradeSession.TradeBridge bridge = tradeBridge();
        String partner = session.otherPlayerId(localId);
        activeTradeSession = null;
        activeTradeBridge = null;
        List<String> frames = session.localAbort(localId, bridge, reason);
        for (String wire : frames) {
            sendTradeFrame(partner, wire);
        }
        if (!frames.isEmpty()) {
            // The abort is still owed until the partner echoes it; the frame tick keeps repeating it.
            retiredTradeSessions.add(session);
            while (retiredTradeSessions.size() > 3) {
                retiredTradeSessions.remove(0);
            }
        }
        tradeDialogs.close();
    }

    /**
     * One tick of the trade retransmission loop: repeats whatever phase frame the partner has not
     * acknowledged, for the live trade and for any recently retired one whose ABORT is still out
     * there. Polled rather than per-frame — a phase frame is minutes of no news away from needing a
     * second copy, and this runs in the same frame path as everything else.
     */
    private void tickTradeSession() {
        long now = clockMillis.getAsLong();
        if (now < nextTradeResendAtMillis) {
            return;
        }
        String localId = sessionState.localPlayerId();
        if (localId == null || localId.isBlank()) {
            return;
        }
        boolean sent = false;
        coop.trade.CoopTradeSession active = activeTradeSession;
        if (active != null) {
            sent |= repeatTradePhase(active, localId);
        }
        for (int i = retiredTradeSessions.size() - 1; i >= 0; i--) {
            coop.trade.CoopTradeSession retired = retiredTradeSessions.get(i);
            if (!repeatTradePhase(retired, localId)) {
                retiredTradeSessions.remove(i);
            } else {
                sent = true;
            }
        }
        nextTradeResendAtMillis = now + (sent
                ? TRADE_RESEND_INTERVAL_MILLIS : TRADE_IDLE_POLL_MILLIS);
    }

    /** @return true when a frame went out, so the caller keeps the tight retry cadence */
    private boolean repeatTradePhase(coop.trade.CoopTradeSession session, String localId) {
        String wire = session.unacknowledgedPhaseFrame(localId);
        if (wire == null) {
            return false;
        }
        sendTradeFrame(session.otherPlayerId(localId), wire);
        return true;
    }

    /** The live direct-trade session, or null. Package-visible for the trade pump tests. */
    coop.trade.CoopTradeSession activeTradeSessionForTest() {
        return activeTradeSession;
    }

    /** Swaps the live session so a test can drive phases without a dialog. Package-visible. */
    void setActiveTradeSessionForTest(coop.trade.CoopTradeSession session) {
        activeTradeSession = session;
        activeTradeBridge = null;
    }

    /** One retransmission tick, exactly as the frame path runs it (timing gate disabled). */
    void tickTradeSessionForTest() {
        nextTradeResendAtMillis = 0L;
        tickTradeSession();
    }

    private void openTradeDialog(coop.trade.CoopTradeSession session, String localId, String partnerId) {
        if (tradeDialogs.isRequested()
                && tradeDialogs.pending() instanceof coop.ui.CoopTradeDialogPlugin existing
                && existing.tradeId().equals(session.tradeId())) {
            return;
        }
        String partnerName = sessionState.guestDisplayName(partnerId);
        coop.ui.CoopTradeDialogPlugin plugin = new coop.ui.CoopTradeDialogPlugin(
                session,
                localId,
                partnerName,
                wire -> sendTradeFrame(partnerId, wire),
                tradeBridge(),
                tradeDialogs::close);
        tradeDialogs.request(plugin);
    }

    private void sendTradeFrame(String partnerId, String wire) {
        CoopMessages.Message msg = CoopMessages.tradeSync(
                sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), wire);
        if (service.role() == CoopConnectionRole.HOST
                && partnerId != null && !partnerId.isBlank() && !"partner".equals(partnerId)) {
            service.sendTo(partnerId, msg);
        } else {
            service.send(msg);
        }
    }

    /**
     * The engine half of the active trade. Created on demand because a frame can arrive before the
     * dialog is shown (the partner may confirm while this side's dialog is queued behind a market
     * screen), and rebuilt with every new session so a journal never outlives its trade.
     */
    private coop.trade.CoopTradeSession.TradeBridge tradeBridge() {
        if (activeTradeBridge == null) {
            activeTradeBridge = new coop.trade.CoopTradeTransfer(coop.trade.CoopTradeFleet.local());
        }
        return activeTradeBridge;
    }

    private void tickCommsDialogs() {
        chatDialogs.tick();
        tradeDialogs.tick();
        tickTradeSession();
        partnerFleetCardsDialogs.tick();
        tickLiveCombatCampaign();
    }

    // ---- Native real-time co-op physical combat wiring ------------------------------------------

    private static boolean isLiveCombatMessageType(CoopMessages.Type type) {
        return switch (type) {
            case COMBAT_INIT, COMBAT_SPAWN, COMBAT_STATE, COMBAT_INPUT, COMBAT_ARMOR_DELTA,
                 COMBAT_PROJ_SPAWN, COMBAT_PROJ_HIT, COMBAT_MISSILE_STATE, COMBAT_BEAMS,
                 COMBAT_EVENT -> true;
            default -> false;
        };
    }

    private coop.combat.live.CoopLiveCombatAuthority ensureLiveCombatAuthority() {
        if (liveCombatAuthority == null) {
            liveCombatAuthority = new coop.combat.live.CoopLiveCombatAuthority(
                    liveCombatSession, liveCombatTransport(), clockMillis, sessionState.localName());
        }
        return liveCombatAuthority;
    }

    private coop.combat.live.CoopLiveCombatClient ensureLiveCombatClient() {
        if (liveCombatClient == null) {
            liveCombatClient = new coop.combat.live.CoopLiveCombatClient(
                    liveCombatSession, liveCombatTransport(), sessionState.localName());
            // The arena needs to know whether the socket is up: a partner pausing looks like a stall,
            // a dead link does not, and only the second one means the battle is gone for good.
            liveCombatClient.setLinkAliveCheck(service::isConnected);
        }
        return liveCombatClient;
    }

    /**
     * R5-2 M2: whose mirror ships are whose. {@code null} means "the 1:1 path, unchanged" - one
     * client (or none), so the caller keeps the exact pre-R5 member set the battle bridge built. A
     * map means several clients: each is resolved from the mirror fleet its join came from, and a
     * client with nothing to fly simply has no entry.
     */
    private java.util.Map<String, java.util.Set<String>> liveCombatMemberIdsByPlayer() {
        java.util.Set<String> clients = liveCombatSession.clients();
        if (clients.size() <= 1) {
            return null;
        }
        java.util.Map<String, java.util.Set<String>> byPlayer = new java.util.LinkedHashMap<>();
        for (String client : clients) {
            java.util.Set<String> ids = liveCombatMemberIdsOf(client);
            if (!ids.isEmpty()) {
                byPlayer.put(client, ids);
            }
        }
        return byPlayer;
    }

    /** Member ids of one client's mirror fleet: the bridge's recorded set, else the fleet's owner tag. */
    private java.util.Set<String> liveCombatMemberIdsOf(String playerId) {
        java.util.Set<String> recorded = coop.combat.CoopBattleBridge.partnerMirrorMemberIds(playerId);
        if (!recorded.isEmpty()) {
            return new java.util.LinkedHashSet<>(recorded);
        }
        com.fs.starfarer.api.campaign.CampaignFleetAPI mirror = findPartnerMirrorFleet(playerId);
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        try {
            if (mirror != null && mirror.getFleetData() != null) {
                for (com.fs.starfarer.api.fleet.FleetMemberAPI member
                        : mirror.getFleetData().getMembersListCopy()) {
                    if (member != null && member.getId() != null && !member.getId().isEmpty()) {
                        ids.add(member.getId());
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A degraded mock fleet owns nothing it can name; the authority will just not seat it.
        }
        return ids;
    }

    /**
     * The live-combat transport. Package-private rather than private so the routing tests can drive
     * it against {@code RecordingNetService}: "addressed" versus "broadcast" is decided right here,
     * and that decision is the one thing R5-2 has to prove.
     */
    coop.combat.live.CoopLiveCombatAuthority.Transport liveCombatTransport() {
        return new coop.combat.live.CoopLiveCombatAuthority.Transport() {
            @Override
            public void sendTcp(CoopMessages.Type type, String body) {
                sendLiveCombatTcp("", type, body);
            }

            @Override
            public void sendTcp(String peerId, CoopMessages.Type type, String body) {
                sendLiveCombatTcp(peerId, type, body);
            }

            @Override
            public void sendUdp(CoopMessages.Type type, String body, long nowMillis) {
                sendLiveCombatUdp("", type, body, nowMillis);
            }

            @Override
            public void sendUdp(String peerId, CoopMessages.Type type, String body, long nowMillis) {
                sendLiveCombatUdp(peerId, type, body, nowMillis);
            }
        };
    }

    /**
     * A blank {@code peerId} is the pre-R5 1:1 path verbatim: on a host, {@code sendTo} the partner
     * when its id is known, otherwise {@code send} (the socket decides). A named peer is a real
     * unicast through the same {@link CoopNetService#sendTo} a kick uses, so no other client
     * receives the frame.
     */
    private void sendLiveCombatTcp(String peerId, CoopMessages.Type type, String body) {
        if (!service.isConnected() || body == null) {
            return;
        }
        CoopMessages.Message msg = buildLiveCombatMessage(type, body);
        if (msg == null) {
            return;
        }
        String targetPeer = peerId == null || peerId.isBlank()
                ? liveCombatSession.partnerPlayerId() : peerId.trim();
        if (service.role() == CoopConnectionRole.HOST
                && targetPeer != null && !targetPeer.isBlank()) {
            service.sendTo(targetPeer, msg);
        } else {
            service.send(msg);
        }
    }

    /** UDP half of {@link #sendLiveCombatTcp}: blank peer keeps the 1:1 broadcast, else unicast. */
    private void sendLiveCombatUdp(String peerId, CoopMessages.Type type, String body, long nowMillis) {
        if (!service.isConnected() || body == null) {
            return;
        }
        long epoch = ++liveCombatUdpEpoch;
        String token = sessionToken();
        String sender = localSenderToken();
        CoopMessages.DatagramSection section =
                new CoopMessages.DatagramSection(epoch, nowMillis, 0, body);
        String wire = CoopMessages.datagram(token, sender, type, java.util.List.of(section));
        if (peerId == null || peerId.isBlank()) {
            sendStateDatagram(wire);
        } else {
            sendStateDatagramTo(peerId.trim(), wire);
        }
    }

    /**
     * Unicast form of {@link #sendStateDatagram}: the same size budget and the same TCP fallback,
     * but only the named peer's queue is fed. The oversized escalation keeps using the broadcast
     * helper because it has no addressed {@code STATE_DATAGRAM} form yet; it is the rare path and
     * reads the same on both peers.
     */
    private void sendStateDatagramTo(String peerId, String datagram) {
        if (datagram == null) {
            return;
        }
        if (peerId == null || peerId.isBlank() || service.role() != CoopConnectionRole.HOST) {
            sendStateDatagram(datagram);
            return;
        }
        if (!stateStreamFallbackActive) {
            int bytes = CoopMessages.utf8Length(datagram);
            if (bytes <= service.datagramPlaintextBudget()) {
                service.sendDatagramTo(peerId, datagram);
                return;
            }
            escalateOversizedDatagram(datagram, bytes);
            return;
        }
        wiretap.recordSend(datagram, datagram.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        service.sendTo(peerId, CoopMessages.stateDatagram(sessionState.sessionId(), service.nextSeq(),
                clockMillis.getAsLong(), datagram));
    }

    private CoopMessages.Message buildLiveCombatMessage(CoopMessages.Type type, String body) {
        String sid = sessionState.sessionId();
        long seq = service.nextSeq();
        long now = clockMillis.getAsLong();
        return switch (type) {
            case COMBAT_INIT -> CoopMessages.combatInit(sid, seq, now, body);
            case COMBAT_SPAWN -> CoopMessages.combatSpawn(sid, seq, now, body);
            case COMBAT_STATE -> CoopMessages.combatState(sid, seq, now, body);
            case COMBAT_INPUT -> CoopMessages.combatInput(sid, seq, now, body);
            case COMBAT_ARMOR_DELTA -> CoopMessages.combatArmorDelta(sid, seq, now, body);
            case COMBAT_PROJ_SPAWN -> CoopMessages.combatProjSpawn(sid, seq, now, body);
            case COMBAT_PROJ_HIT -> CoopMessages.combatProjHit(sid, seq, now, body);
            case COMBAT_MISSILE_STATE -> CoopMessages.combatMissileState(sid, seq, now, body);
            case COMBAT_BEAMS -> CoopMessages.combatBeams(sid, seq, now, body);
            case COMBAT_EVENT -> CoopMessages.combatEvent(sid, seq, now, body);
            default -> null;
        };
    }

    private void handleLiveCombatMessage(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        liveCombatSession.noteRx(message.type().name());
        String body = CoopMessages.parseBody(message);
        if (body == null || body.isBlank()) {
            return;
        }
        try {
            switch (message.type()) {
                case COMBAT_INIT -> {
                    coop.combat.live.CoopCombatNetCodec.CombatInit init =
                            coop.combat.live.CoopCombatNetCodec.decodeInit(body);
                    if (init != null) {
                        // R5-2 M2: an INIT for another pilot is not ours. The authority addresses one
                        // per client, so this only fires when two battles raced onto the same link;
                        // taking it would hand us somebody else's seat and ship ids.
                        String myPlayerId = sessionState.localPlayerId();
                        if (myPlayerId != null && !myPlayerId.isBlank()
                                && !init.partnerPlayerId().isBlank()
                                && !myPlayerId.equals(init.partnerPlayerId())) {
                            CoopLog.info(CoopNetPump.class,
                                    "Coop live combat: COMBAT_INIT is for another pilot ("
                                            + init.partnerPlayerId() + "), ignoring battle="
                                            + init.battleId());
                            return;
                        }
                        // R7.0: a battle the 3D Sector mod is running has no vanilla ships for this
                        // arena to drive. With coop.integration.starsector3d off, the INIT is not
                        // accepted, no puppet arena is launched, and both the log and the feed say
                        // why; the campaign keeps running. With the option on, the pre-R7 behaviour
                        // is kept and the acceptance below logs it as unsupported.
                        coop.combat.live.CoopStarsector3DGuard.Decision threeD =
                                coop.combat.live.CoopStarsector3DGuard.decision();
                        if (refusedByThreeDFuse(threeD, "COMBAT_INIT", init.battleId())) {
                            return;
                        }
                        // A duplicate INIT used to reset the client and re-arm the launch while the
                        // arena was already live: the next frame deleted every streamed ship as a
                        // "marker" and re-entered startBattle. Ignore it while our arena runs —
                        // unless it is the authority retrying with a seat we never had (its mirror
                        // hulls were not in its sim when the first INIT went out), which is a seat
                        // upgrade, not a reset.
                        if (liveCombatSession.isClientArenaActive()
                                && init.battleId().equals(liveCombatSession.battleId())) {
                            int seat = init.initialPilotNetId();
                            if (seat > 0 && liveCombatSession.pilotedShipNetId() <= 0) {
                                // R8.9: a seat arriving at a camera is the authority handing back a
                                // hull the reconnect could not find at first. An observer the player
                                // chose never gets one of these (the authority skips observers when
                                // it seats), so this turns the rebuilt arena into a cockpit rather
                                // than overriding a deliberate choice.
                                boolean wasObserver = liveCombatSession.isObserverClient();
                                if (wasObserver) {
                                    liveCombatSession.takeSeatInObserverArena(seat);
                                } else {
                                    liveCombatSession.setPilotedShipNetId(seat);
                                }
                                CoopLog.info(CoopNetPump.class,
                                        "Coop live combat: took a late pilot seat netId=" + seat
                                                + " on battle=" + init.battleId()
                                                + (wasObserver ? " (observer arena upgraded to a cockpit)"
                                                : " without resetting the arena"));
                                coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                                "A ship was assigned to you mid-battle (netId " + seat + ").",
                                                "Вам выдали корабль по ходу боя (netId " + seat + ")."),
                                        com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                                        coop.ui.CoopFeed.Severity.IMPORTANT);
                                return;
                            }
                            CoopLog.info(CoopNetPump.class,
                                    "Coop live combat: duplicate COMBAT_INIT ignored battle="
                                            + init.battleId() + " seat=" + seat
                                            + " currentSeat=" + liveCombatSession.pilotedShipNetId());
                            return;
                        }
                        if (liveCombatSession.role()
                                == coop.combat.live.CoopLiveCombatSession.Role.AUTHORITY) {
                            CoopLog.warn(CoopNetPump.class,
                                    "Coop live combat: COMBAT_INIT arrived while this side is the authority"
                                            + " - ignored battle=" + init.battleId());
                            return;
                        }
                        liveCombatClientSawCombatFrame = false;
                        if (liveCombatClient != null) {
                            liveCombatClient.resetState();
                        }
                        coop.combat.live.CoopStarsector3DGuard.logDecision(threeD,
                                "COMBAT_INIT accepted", init.battleId());
                        liveCombatSession.acceptClientInit(init, message.senderId());
                        if (init.observer()) {
                            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                            "Observer: entering " + init.authorityName()
                                                    + "'s battle to watch. Your fleet fights under AI command.",
                                            "Наблюдатель: входим в бой " + init.authorityName()
                                                    + ", чтобы смотреть. Твоим флотом командует ИИ."),
                                    com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                                    coop.ui.CoopFeed.Severity.IMPORTANT);
                        } else if (init.initialPilotNetId() > 0) {
                            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                            "Entering live real-time co-op battle with " + init.authorityName() + "!",
                                            "Входим в живой кооп-бой с " + init.authorityName() + "!"),
                                    com.fs.starfarer.api.util.Misc.getPositiveHighlightColor(),
                                    coop.ui.CoopFeed.Severity.IMPORTANT);
                        } else {
                            // Never open a battle we cannot steer: a seat of zero would hand the player
                            // a dummy flagship that vanilla calls "not ready for battle".
                            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                                            "Co-op: " + init.authorityName()
                                                    + " is finding a ship for you - holding the battle.",
                                            "Кооп: " + init.authorityName()
                                                    + " ищет для тебя корабль - бой пока не открываем."),
                                    null, coop.ui.CoopFeed.Severity.IMPORTANT);
                        }
                    }
                }
                case COMBAT_SPAWN -> liveCombatSession.enqueueSpawn(
                        coop.combat.live.CoopCombatNetCodec.decodeSpawn(body));
                case COMBAT_ARMOR_DELTA -> liveCombatSession.enqueueArmorDelta(
                        coop.combat.live.CoopCombatNetCodec.decodeArmorDelta(body));
                case COMBAT_PROJ_SPAWN -> liveCombatSession.enqueueProjSpawns(
                        coop.combat.live.CoopCombatNetCodec.decodeProjSpawns(body));
                case COMBAT_PROJ_HIT -> liveCombatSession.enqueueProjHits(
                        coop.combat.live.CoopCombatNetCodec.decodeProjHits(body));
                case COMBAT_EVENT -> liveCombatSession.enqueueEvent(
                        coop.combat.live.CoopCombatNetCodec.decodeEvent(body), message.senderId());
                case COMBAT_INPUT, COMBAT_STATE, COMBAT_MISSILE_STATE, COMBAT_BEAMS ->
                        handleLiveCombatDatagram(message.type(), message.senderId(), body);
                default -> {
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle live combat message " + message.type(), ex);
        }
    }

    private void handleLiveCombatDatagram(CoopMessages.Type type, String senderId, String body) {
        if (body == null || body.isBlank()) {
            return;
        }
        liveCombatSession.noteRx(type.name());
        try {
            switch (type) {
                case COMBAT_INPUT -> liveCombatSession.acceptPilotInput(senderId,
                        coop.combat.live.CoopCombatNetCodec.decodeInput(body), clockMillis.getAsLong());
                case COMBAT_STATE -> liveCombatSession.enqueueState(
                        coop.combat.live.CoopCombatNetCodec.decodeShipState(body));
                case COMBAT_MISSILE_STATE -> liveCombatSession.enqueueMissiles(
                        coop.combat.live.CoopCombatNetCodec.decodeMissileState(body));
                case COMBAT_BEAMS -> liveCombatSession.enqueueBeams(
                        coop.combat.live.CoopCombatNetCodec.decodeBeams(body));
                default -> {
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to decode live combat datagram " + type, ex);
        }
    }

    private void tickLiveCombatCampaign() {
        if (!isGameplaySessionActive() || !service.isConnected()) {
            if (liveCombatSession.role() != coop.combat.live.CoopLiveCombatSession.Role.NONE) {
                // R8.9: remember what the drop took away. A guest that was flying (or watching) a
                // battle and lost the link has an arena to get back to; a guest that was on the map
                // has nothing, and must not be given a "battle is over" line for a reconnect that
                // cost it nothing.
                if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.CLIENT) {
                    clientArenaLostToDrop = true;
                }
                if (liveCombatAuthority != null) liveCombatAuthority.resetState();
                if (liveCombatClient != null) liveCombatClient.resetState();
                liveCombatSession.reset();
                // R5: a session that ended mid-invitation has no arena to start and no result to
                // read; both are per-session facts and must not outlive it.
                pvpOverlay.reset();
                pvpInvites.reset();
                pvpAuthoritySawCombatFrame = false;
                if (pvpSetupDialogs.isRequested()) {
                    pvpSetupDialogs.close();
                }
                if (pvpInviteDialogs.isRequested()) {
                    pvpInviteDialogs.close();
                }
                coop.combat.CoopBattleBridge.clearPartnerMirrorFleet();
                liveCombatClientSawCombatFrame = false;
            }
            return;
        }
        // R5: the host's return from a training duel. The campaign pump only runs outside combat, so
        // a training battle that has already shown a combat frame and is being ticked here is over:
        // both sides have read (or are reading) the verdict, and the synthetic fleets are gone with
        // the engine. Release the session so the next battle - real or another duel - starts clean.
        if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.AUTHORITY
                && liveCombatSession.isTrainingBattle() && pvpAuthoritySawCombatFrame) {
            pvpAuthoritySawCombatFrame = false;
            pvpArmedAtMillis = 0L;
            pvpOverlay.reset();
            if (liveCombatAuthority != null) {
                // Best-effort end-of-battle frame: a guest that somehow never saw the verdict leaves
                // the arena instead of sitting in a silent one; a guest that did see it ignores this
                // (its overlay owns the exit until acknowledged).
                liveCombatAuthority.finishBattle();
            }
            liveCombatSession.endBattle();
            pvpInvites.reset();
            CoopLog.info(CoopNetPump.class, "Coop PvP: back on the campaign map; the training arena"
                    + " is over and nothing about it is left in either campaign");
            postFeed(FEED_BATTLE_REENTRY, clockMillis.getAsLong(),
                    coop.ui.CoopUiLang.tr("Coop: the PvP arena is over - back in the campaign.",
                            "Кооп: PvP-арена окончена - снова в кампании."),
                    FEED_GOOD_COLOR);
            return;
        }
        // R5: an armed duel that never produced a battle. `startBattle` can be refused by a screen
        // that is not the campaign (an open interaction dialog, a load in progress); without this the
        // session would stay "training", and the next ordinary campaign battle would then skip its
        // whole campaign half. Bounded, loud, and only a release - the host can simply offer again.
        if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.NONE
                && liveCombatSession.isPvpBattle()) {
            long now = clockMillis.getAsLong();
            if (pvpArmedAtMillis == 0L) {
                pvpArmedAtMillis = now;
            }
            if (now - pvpArmedAtMillis > PVP_ARM_TIMEOUT_MILLIS) {
                pvpArmedAtMillis = 0L;
                pvpOverlay.reset();
                pvpInvites.reset();
                liveCombatSession.endBattle();
                CoopLog.warn(CoopNetPump.class, "Coop PvP: the arena did not start within "
                        + PVP_ARM_TIMEOUT_MILLIS + " ms; the training arm is released");
                postFeed(FEED_BATTLE_REENTRY, now,
                        coop.ui.CoopUiLang.tr(
                                "Coop: the PvP arena did not start - staying in the campaign.",
                                "Кооп: PvP-арена не началась - остаёмся в кампании."),
                        FEED_WARN_COLOR);
            }
            return;
        }
        pvpArmedAtMillis = 0L;
        // If we are back on the campaign screen AFTER the puppet combat arena ran, clean up the client session
        if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.CLIENT
                && liveCombatClientSawCombatFrame) {
            liveCombatClientSawCombatFrame = false;
            if (liveCombatClient != null) {
                liveCombatClient.resetState();
            }
            liveCombatSession.endBattle();
            pvpOverlay.reset();
            return;
        }
        // R8.9: the session is live again after a drop. If the authority still has a battle, its
        // rebuild INIT is either already accepted (above) or on the wire; this decides what to say,
        // and when to stop waiting for an arena that no longer exists.
        tickBattleReentry(clockMillis.getAsLong());

        // An arena that never reached a combat frame leaves role=CLIENT with clientArenaActive=true
        // forever, and every later real battle is then treated as a puppet arena (no BATTLE_BEGIN,
        // deployment screen suppressed). Give the launch a deadline and put the session back.
        if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.CLIENT
                && liveCombatSession.isClientArenaActive()
                && !liveCombatClientSawCombatFrame
                && liveCombatArenaLaunchedAtMillis > 0L
                && clockMillis.getAsLong() - liveCombatArenaLaunchedAtMillis
                        > LIVE_COMBAT_ARENA_LAUNCH_TIMEOUT_MILLIS) {
            liveCombatArenaLaunchedAtMillis = 0L;
            CoopLog.warn(CoopNetPump.class, "Coop live combat: arena launch timed out after "
                    + LIVE_COMBAT_ARENA_LAUNCH_TIMEOUT_MILLIS + " ms; releasing the client session");
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Live co-op battle did not start here; staying in the campaign.",
                            "Живой кооп-бой здесь не начался; остаёмся в кампании."),
                    com.fs.starfarer.api.util.Misc.getNegativeHighlightColor(),
                    coop.ui.CoopFeed.Severity.IMPORTANT);
            if (liveCombatClient != null) {
                liveCombatClient.resetState();
            }
            liveCombatSession.reset();
        }
        // A seat-less INIT opened nobody's arena; give the authority a bounded window to seat us.
        if (liveCombatSession.role() == coop.combat.live.CoopLiveCombatSession.Role.CLIENT
                && liveCombatSession.isWaitingForSeat()
                && liveCombatSession.seatWaitExpired(clockMillis.getAsLong(),
                        LIVE_COMBAT_SEAT_WAIT_MILLIS)) {
            liveCombatSession.clearSeatWait();
            CoopLog.warn(CoopNetPump.class, "Coop live combat: no pilot seat after "
                    + LIVE_COMBAT_SEAT_WAIT_MILLIS + " ms; staying in the campaign");
            coop.ui.CoopFeed.post(coop.ui.CoopUiLang.tr(
                            "Co-op: the host could not put you in a ship for this battle - staying in the campaign.",
                            "Кооп: хост не смог посадить тебя в корабль - остаёмся в кампании."),
                    com.fs.starfarer.api.util.Misc.getNegativeHighlightColor(),
                    coop.ui.CoopFeed.Severity.IMPORTANT);
            if (liveCombatClient != null) {
                liveCombatClient.resetState();
            }
            liveCombatSession.reset();
            return;
        }
        // Pending client arena launch triggered by COMBAT_INIT
        coop.combat.live.CoopCombatNetCodec.CombatInit init = liveCombatSession.consumePendingClientLaunch();
        if (init != null) {
            launchLiveCombatClientArena(init);
        }
    }

    /**
     * R8.9: arm the post-reconnect battle reentry. Called once, from the guest's resume edge; the
     * frame that follows decides what actually happened (an INIT, a battle still running, or a fight
     * that ended while the link was down).
     */
    private void armBattleReentry(long nowMillis) {
        battleReentryArmedAtMillis = nowMillis <= 0L ? 1L : nowMillis;
        CoopLog.info(CoopNetPump.class, "Coop battle reentry armed after a resume;"
                + " waiting up to " + BATTLE_REENTRY_WAIT_MILLIS
                + " ms for the authority to hand this guest its arena back");
    }

    private void clearBattleReentry(String reason) {
        if (battleReentryArmedAtMillis == 0L) {
            return;
        }
        battleReentryArmedAtMillis = 0L;
        CoopLog.info(CoopNetPump.class, "Coop battle reentry cleared: " + reason);
    }

    /**
     * R8.9, once per campaign frame while armed: put the guest back into the battle the authority is
     * still fighting, or say honestly that there is nothing left to return to.
     *
     * <p>The decision itself is {@link coop.combat.live.CoopBattleReentry} - a pure function of this
     * frame's facts, tested as a table. What lives here is only the wiring: which facts to read, which
     * feed line to post, and the one-way clear once the question is answered.
     */
    private void tickBattleReentry(long nowMillis) {
        if (battleReentryArmedAtMillis == 0L) {
            return;
        }
        if (service.role() != CoopConnectionRole.GUEST) {
            clearBattleReentry("this side is not a guest");
            return;
        }
        boolean initForBattle = liveCombatSession.role()
                == coop.combat.live.CoopLiveCombatSession.Role.CLIENT;
        boolean waitExpired = coop.combat.live.CoopBattleReentry.waitExpired(
                battleReentryArmedAtMillis, nowMillis, BATTLE_REENTRY_WAIT_MILLIS);
        coop.combat.live.CoopBattleReentry.Action action = coop.combat.live.CoopBattleReentry.decide(
                new coop.combat.live.CoopBattleReentry.Evidence(
                        true,
                        liveCombatSession.isClientArenaOpen(),
                        battleBridge.isLocalBattleActive(),
                        battleBridge.isRemoteBattleActive(),
                        initForBattle,
                        liveCombatSession.isObserverClient(),
                        liveCombatSession.pilotedShipNetId(),
                        clientArenaLostToDrop),
                waitExpired);
        switch (action) {
            case NONE -> clearBattleReentry(initForBattle
                    ? "the arena is already open" : "there was nothing to return to");
            case WAIT_FOR_INIT -> {
                // Still waiting: the INIT may be one round trip (or one authority combat frame) away.
            }
            case REJOIN_AS_PILOT -> {
                postFeed(FEED_BATTLE_REENTRY, nowMillis,
                        coop.ui.CoopUiLang.tr("Co-op: back in the battle - rebuilding your arena.",
                                "Кооп: снова в бою - собираем арену заново."),
                        FEED_GOOD_COLOR);
                clientArenaLostToDrop = false;
                clearBattleReentry("rejoined as a pilot");
            }
            case REJOIN_AS_OBSERVER -> {
                postFeed(FEED_BATTLE_REENTRY, nowMillis,
                        coop.ui.CoopUiLang.tr(
                                "Co-op: back in the battle - your seat is gone, watching as an observer.",
                                "Кооп: снова в бою - твоего корабля нет, смотрим наблюдателем."),
                        FEED_WARN_COLOR);
                clientArenaLostToDrop = false;
                clearBattleReentry("rejoined as an observer");
            }
            case GIVE_UP -> {
                boolean stillFighting = battleBridge.isRemoteBattleActive();
                String line = stillFighting
                        ? coop.ui.CoopUiLang.tr(
                                "Co-op: the battle is still running but your arena could not be"
                                        + " rebuilt - staying in the campaign.",
                                "Кооп: бой еще идет, но арену не удалось собрать заново - остаемся"
                                        + " в кампании.")
                        : coop.ui.CoopUiLang.tr(
                                "Co-op: the battle ended while you were reconnecting - staying in"
                                        + " the campaign.",
                                "Кооп: бой закончился, пока не было связи - остаемся в кампании.");
                postFeed(FEED_BATTLE_REENTRY_LOST, nowMillis, line, FEED_BAD_COLOR);
                clientArenaLostToDrop = false;
                clearBattleReentry("gave up: " + (stillFighting
                        ? "no arena was sent" : "the battle was over"));
            }
        }
    }

    /**
     * R8.9, authority half: a peer's session resumed while this side is in a live battle. Re-send
     * that peer its {@code COMBAT_INIT} and every spawn the battle has already announced, so its
     * arena is rebuilt on the same battle and it takes its own seat back.
     *
     * <p>Whichever role holds the authority uses this: the host calls it when it accepts a guest's
     * resume, and a guest that is itself running the battle calls it from its own resume edge (in
     * that direction the host is the client, and the host's arena is the one that died).
     *
     * <p>Refused silently when there is no battle here: a reconnect into a campaign map is the common
     * case and needs no combat traffic at all.
     */
    private void resendLiveCombatInitAfterResume(String peerId) {
        if (liveCombatSession.role() != coop.combat.live.CoopLiveCombatSession.Role.AUTHORITY
                || liveCombatAuthority == null) {
            return;
        }
        try {
            String playerId = peerId == null || peerId.isBlank()
                    ? liveCombatSession.partnerPlayerId() : peerId.trim();
            if (playerId.isEmpty()) {
                return;
            }
            if (!liveCombatAuthority.resendInitForReconnectedClient(playerId)) {
                return;
            }
            String name = displayNameFor(playerId);
            postFeed(FEED_BATTLE_REENTRY, clockMillis.getAsLong(),
                    coop.ui.CoopUiLang.tr(
                            "Co-op: " + name + " is back - sending the battle to them again.",
                            "Кооп: " + name + " вернулся - снова отправляем ему бой."),
                    FEED_GOOD_COLOR);
            CoopLog.info(CoopNetPump.class, "Coop live combat: a resumed peer (" + playerId
                    + ") is being put back into the running battle " + liveCombatSession.battleId());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class,
                    "Coop could not re-send the running battle to a resumed peer", ex);
        }
    }


    /**
     * Launches an isolated native {@code CombatEngineAPI} puppet arena on the joining partner using
     * temporary in-memory fleets (never placed in any star system so campaign state stays untouched).
     */
    private void launchLiveCombatClientArena(coop.combat.live.CoopCombatNetCodec.CombatInit init) {
        try {
            liveCombatArenaLaunchedAtMillis = clockMillis.getAsLong();
            if (init.isPvp()) {
                // R5: a duel's arena gets a clean result screen; the previous verdict (if any) is not
                // this battle's.
                pvpOverlay.prepareForBattle();
            }
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui == null) {
                return;
            }
            if (dialogSpectatorDialogs.isRequested()) {
                dialogSpectatorDialogs.close();
            }
            if (allyJoinDialogs.isRequested()) {
                allyJoinDialogs.close();
            }
            if (chatDialogs.isRequested()) {
                chatDialogs.close();
            }
            if (tradeDialogs.isRequested()) {
                tradeDialogs.close();
            }
            // R6.4: a card window must not outlive the campaign map it is drawn over.
            if (partnerFleetCardsDialogs.isRequested()) {
                partnerFleetCardsDialogs.close();
            }
            CampaignFleetAPI localPlayerFleet = sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI loc =
                    localPlayerFleet == null ? null : localPlayerFleet.getContainingLocation();
            if (loc == null) {
                loc = sector.getHyperspace();
            }
            float px = (localPlayerFleet != null && localPlayerFleet.getLocation() != null)
                    ? localPlayerFleet.getLocation().x : 0f;
            float py = (localPlayerFleet != null && localPlayerFleet.getLocation() != null)
                    ? localPlayerFleet.getLocation().y : 0f;

            CampaignFleetAPI dummyAllies = Global.getFactory().createEmptyFleet("player", "Co-op Live", true);
            CampaignFleetAPI dummyEnemies = Global.getFactory().createEmptyFleet("pirates", "Opposing", true);
            // A fleet with no commander has no command-point pool, and the arena then opened with
            // 0 CP instead of the vanilla 5. The commander must be the player's own person so the
            // pool comes from their skills; a throwaway person is the fallback for a campaign that
            // has no player person yet (and gets an explicit 5 there, because vanilla would derive
            // it from that person's stats).
            try {
                com.fs.starfarer.api.characters.PersonAPI commander = sector.getPlayerPerson();
                if (commander == null) {
                    commander = Global.getFactory().createPerson();
                    commander.getStats().getCommandPoints().setBaseValue(5f);
                    CoopLog.info(CoopNetPump.class,
                            "Coop live combat arena: no player person; using a throwaway commander with 5 CP");
                }
                dummyAllies.setCommander(commander);
                float cp = dummyAllies.getCommanderStats() == null ? -1f
                        : dummyAllies.getCommanderStats().getCommandPoints().getModifiedValue();
                CoopLog.info(CoopNetPump.class,
                        "Coop live combat arena: dummy ally fleet commander="
                                + (commander == null ? "<none>" : commander.getNameString())
                                + " commandPoints=" + cp);
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopNetPump.class,
                        "Coop could not assign a commander to the live combat arena fleet", ex);
            }
            // BattleCreationPluginImpl.createMap() reads playerFleet.getContainingLocation() to build
            // the arena backdrop. Assign the location reference WITHOUT calling loc.addEntity(...) so
            // these temporary fleets never appear on the campaign map or inside saves.
            if (loc != null) {
                dummyAllies.setContainingLocation(loc);
                dummyEnemies.setContainingLocation(loc);
            }
            dummyAllies.setLocation(px, py);
            dummyEnemies.setLocation(px, py);
            // Minimal starter marker ship on each side (removed by initPuppetArena, or by the client's
            // sweep once it has actually deployed). The ally marker MUST be flagged as an ally: a
            // non-ally flagship of the player's fleet is what vanilla's CombatFleetManager promotes to
            // the engine's player ship, and in the observer arena that made the camera/HUD read as
            // "I am stuck to the host commander's flagship" - a hull the player does not fly and must
            // not see as theirs.
            String markerVariant = Global.getSettings().doesVariantExist("hound_Standard")
                    ? "hound_Standard" : "shuttle_Standard";
            try {
                com.fs.starfarer.api.fleet.FleetMemberAPI allyMarker =
                        dummyAllies.getFleetData().addFleetMember(markerVariant);
                coop.combat.live.CoopArenaMarker.neutralise(allyMarker);
                dummyEnemies.getFleetData().addFleetMember(markerVariant);
            } catch (RuntimeException ignored) {
            }
            com.fs.starfarer.api.combat.BattleCreationContext ctx =
                    new com.fs.starfarer.api.combat.BattleCreationContext(
                            dummyAllies, com.fs.starfarer.api.fleet.FleetGoal.ATTACK,
                            dummyEnemies, com.fs.starfarer.api.fleet.FleetGoal.ATTACK);
            ctx.objectivesAllowed = false;
            ctx.aiRetreatAllowed = false;
            ctx.enemyDeployAll = false;
            ctx.fightToTheLast = true;
            ui.startBattle(ctx);
            // Belt and braces: the plugin's init normally runs first and suppresses the deployment
            // dialog there; if this build hands the engine over synchronously, do it again here.
            // MethodHandle, not getClass().getMethod(...): the game's script loader refuses
            // java.lang.reflect for mod classes, so the reflective version threw SecurityException
            // on every arena launch and the second chance never existed.
            try {
                com.fs.starfarer.api.combat.CombatEngineAPI started = Global.getCombatEngine();
                if (started != null) {
                    java.lang.invoke.MethodHandle setter = java.lang.invoke.MethodHandles.publicLookup()
                            .findVirtual(started.getClass(), "setShowDeploymentDialog",
                                    java.lang.invoke.MethodType.methodType(void.class, boolean.class));
                    setter.invoke(started, false);
                }
            } catch (Throwable ignored) {
                // The plugin init path is the one that matters; this is only a second chance.
            }
            CoopLog.info(CoopNetPump.class, "Coop launched native live combat puppet arena for battleId="
                    + init.battleId());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not launch live combat puppet arena", ex);
            liveCombatSession.endBattle();
        }
    }

    /** Speaker-side BG3 option vote banner for {@link coop.ui.CoopLinkHud}. */
    public String dialogVoteBanner(long nowMillis) {
        return dialogSpectatorState.speakerVoteBanner(nowMillis);
    }

    /**
     * Clickable top-center HUD prompt shown when the local player minimized the live spectator
     * window while the partner is still in a dialog in the same star system.
     */
    public String dialogSpectatorRejoinBanner() {
        if (!isGameplaySessionActive() || !service.isConnected() || reconnect.active()
                || dialogSpectatorDialogs.isRequested()) {
            return "";
        }
        return dialogSpectatorState.spectatorRejoinBanner(currentLocalStarSystemId());
    }

    /** True when the partner has an active open dialog and the spectator window is currently closed. */
    public boolean isDialogSpectatorRejoinAvailable() {
        return isGameplaySessionActive() && service.isConnected() && !reconnect.active()
                && !dialogSpectatorDialogs.isRequested()
                && dialogSpectatorState.hasActiveRemoteDialog();
    }

    /** Short speaker + target label for the Comm Link / Intel rejoin button, or {@code ""} if none. */
    public String dialogSpectatorRejoinLabel() {
        return dialogSpectatorState.activeRemoteDialogLabel();
    }

    /**
     * Reopens the live partner dialog spectator window after the player previously dismissed it.
     * The next {@link #tickDialogSpectator()} frame creates and displays a fresh spectator plugin.
     */
    public boolean requestReopenDialogSpectator() {
        if (!isGameplaySessionActive() || !service.isConnected() || reconnect.active()) {
            return false;
        }
        return dialogSpectatorState.requestReopenDismissed();
    }

    private String currentLocalStarSystemId() {
        try {
            SectorAPI sector = Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI localFleet =
                    sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI localLoc =
                    localFleet == null ? null : localFleet.getContainingLocation();
            return (localLoc != null && !localLoc.isHyperspace() && localLoc.getId() != null)
                    ? localLoc.getId().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void resetDialogSpectator() {
        localSpectatedDialogRef = null;
        localSpectatedDialogId = "";
        lastDialogSyncStructuralKey = "";
        lastDialogSyncWireKey = "";
        nextDialogSyncAtMillis = 0L;
        nextDialogHeartbeatAtMillis = 0L;
        dialogSpectatorState.reset();
        if (dialogSpectatorDialogs.isRequested()) {
            dialogSpectatorDialogs.close();
        }
        if (nativeWatchDialog != null) {
            coop.ui.CoopDialogSpectatorNativePlugin open = nativeWatchDialog;
            nativeWatchDialog = null;
            open.close();
        }
        nativeWatchFallbackNotedFor = "";
        nativeWatchRefusedDialog = "";
    }

    private boolean dialogSpectatorMayRequest() {
        // R6.4: the partner fleet cards replace the observer window they were opened from. Without
        // this gate the spectator's auto-pull would reopen its window on the very next frame and the
        // two would spend the session swapping the dialog slot.
        if (partnerFleetCardsDialogs.isRequested()) {
            return false;
        }
        return coop.ui.CoopDialogArbiter.mayRequest(coop.ui.CoopDialogArbiter.DIALOG_SPECTATOR,
                reconnectDialogs.isRequested() ? coop.ui.CoopDialogArbiter.RECONNECT : null,
                desyncDialogs.isRequested() ? coop.ui.CoopDialogArbiter.DESYNC : null,
                lobbyDialogs.isRequested() ? coop.ui.CoopDialogArbiter.LOBBY : null,
                connectingDialogs.isRequested() ? coop.ui.CoopDialogArbiter.CONNECTING : null,
                markDialogs.isRequested() ? coop.ui.CoopDialogArbiter.MARK : null,
                allyRecoveryDialogs.isRequested() ? coop.ui.CoopDialogArbiter.ALLY_RECOVERY : null,
                allyJoinDialogs.isRequested() ? coop.ui.CoopDialogArbiter.ALLY_JOIN : null,
                chatDialogs.isRequested() ? coop.ui.CoopDialogArbiter.CHAT : null,
                tradeDialogs.isRequested() ? coop.ui.CoopDialogArbiter.TRADE : null);
    }

    /**
     * Symmetric Baldur's Gate 3-style live dialog spectating (Host &lt;-&gt; Guest):
     * broadcasts any open gameplay {@code InteractionDialog} (text, options, hover, live mouse
     * cursor) to partner(s) and automatically opens {@link coop.ui.CoopDialogSpectatorPlugin}
     * when a partner is speaking.
     */
    private void tickDialogSpectator() {
        if (!isGameplaySessionActive() || !service.isConnected() || reconnect.active()) {
            if (localSpectatedDialogRef != null || dialogSpectatorDialogs.isRequested()
                    || dialogSpectatorState.activeRemoteDialog() != null) {
                resetDialogSpectator();
            }
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui == null) {
                return;
            }
            long now = clockMillis.getAsLong();
            // Phase 31: the observation window must never outlive the conversation it shows. The
            // speaker closing it and the peer vanishing are handled where they happen; this is the
            // third event - the speaker stopped refreshing it - and it is the one that used to leave
            // the host staring at an empty dialog until Esc happened to work.
            if (dialogSpectatorDialogs.isRequested()
                    && dialogSpectatorState.shouldSpectatorClose(now, true)) {
                if (dialogSpectatorState.remoteDialogStale(now)) {
                    CoopLog.info(CoopNetPump.class,
                            "Coop closed the dialog spectator: no update from the partner for "
                                    + coop.ui.CoopDialogSpectatorState.REMOTE_DIALOG_TTL_MILLIS + " ms");
                    dialogSpectatorState.clearRemoteDialog();
                }
                dialogSpectatorDialogs.close();
            }
            // R6.1: the native window's own advance() closes it on the same three events, but the
            // pump also clears the state the reopen decision reads — otherwise a stale payload would
            // make every frame open a window the wrapper immediately closes again.
            if (nativeWatchDialog != null
                    && dialogSpectatorState.shouldSpectatorClose(now, dialogSpectatorPartnerPresent())) {
                if (dialogSpectatorState.remoteDialogStale(now)) {
                    CoopLog.info(CoopNetPump.class,
                            "Coop closed the native dialog spectator: no update from the partner for "
                                    + coop.ui.CoopDialogSpectatorState.REMOTE_DIALOG_TTL_MILLIS + " ms");
                    dialogSpectatorState.clearRemoteDialog();
                }
                coop.ui.CoopDialogSpectatorNativePlugin openNative = nativeWatchDialog;
                nativeWatchDialog = null;
                openNative.close();
            }
            com.fs.starfarer.api.campaign.CampaignFleetAPI localFleet = sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI localLoc =
                    localFleet == null ? null : localFleet.getContainingLocation();
            String localSystemId = (localLoc != null && !localLoc.isHyperspace()
                    && localLoc.getId() != null) ? localLoc.getId().trim() : "";

            com.fs.starfarer.api.campaign.InteractionDialogAPI current = ui.getCurrentInteractionDialog();
            com.fs.starfarer.api.campaign.CoreUITabId coreTab = ui.getCurrentCoreTab();
            boolean dialogOpen = !localSystemId.isEmpty() && current != null
                    && coop.ui.CoopDialogSpectatorState.isSpectatablePlugin(current.getPlugin());
            boolean fleetOrRefitOpen = !localSystemId.isEmpty()
                    && (coreTab == com.fs.starfarer.api.campaign.CoreUITabId.FLEET
                    || coreTab == com.fs.starfarer.api.campaign.CoreUITabId.REFIT);
            boolean spectatable = dialogOpen || fleetOrRefitOpen;

            // R6.1: a native window the engine took away (a transition, another plugin, a dismiss we
            // never asked for) must not be remembered as ours — that would keep the observer from
            // reopening a window over a dialog that is still live.
            if (nativeWatchDialog != null && !nativeWatchStillOpen(ui)) {
                // Only a dialog that is still there but is not ours means the engine replaced us; a
                // null dialog is just the window being gone and must not disable the native path.
                com.fs.starfarer.api.campaign.InteractionDialogAPI onScreen = null;
                try {
                    onScreen = ui.getCurrentInteractionDialog();
                } catch (RuntimeException | LinkageError ignored) {
                }
                if (onScreen != null) {
                    coop.ui.CoopDialogSpectatorState.SyncPayload live =
                            dialogSpectatorState.activeRemoteDialog();
                    if (live != null && live.open()) {
                        nativeWatchRefusedDialog = live.dialogId();
                    }
                }
                nativeWatchDialog = null;
            }

            // 1. Speaker broadcast (only inside a star system; never in hyperspace).
            if (spectatable) {
                Object sourceKey = dialogOpen ? current : coreTab;
                if (sourceKey != localSpectatedDialogRef) {
                    localSpectatedDialogRef = sourceKey;
                    localSpectatedDialogId = sessionState.localPlayerId() + "-dlg-" + (++localSpectatedDialogSeq);
                    lastDialogSyncStructuralKey = "";
                    lastDialogSyncWireKey = "";
                    nextDialogSyncAtMillis = 0L;
                    nextDialogHeartbeatAtMillis = 0L;
                    dialogSpectatorState.clearIncomingVote();
                }
                coop.ambient.CoopDialogSpectatorBridge.CapturedDialog cap =
                        coop.ambient.CoopDialogSpectatorBridge.capture(dialogOpen ? current : null, coreTab);
                if (cap != null) {
                    java.util.List<coop.ui.CoopDialogSpectatorState.OptionView> opts =
                            new java.util.ArrayList<>(cap.options().size());
                    for (coop.ambient.CoopDialogSpectatorBridge.CapturedOption co : cap.options()) {
                        opts.add(new coop.ui.CoopDialogSpectatorState.OptionView(co.text(), co.enabled()));
                    }
                    java.util.List<coop.ui.CoopDialogSpectatorState.TradeItemView> tradeItems =
                            new java.util.ArrayList<>(cap.tradeItems().size());
                    for (coop.ambient.CoopDialogSpectatorBridge.CapturedTradeItem ti : cap.tradeItems()) {
                        tradeItems.add(new coop.ui.CoopDialogSpectatorState.TradeItemView(
                                ti.commodityId(), ti.name(), ti.qty(), ti.buyPrice(), ti.sellPrice(), ti.submarket()));
                    }
                    java.util.List<coop.ui.CoopDialogSpectatorState.CommEntryView> commEntries =
                            new java.util.ArrayList<>(cap.commEntries().size());
                    for (coop.ambient.CoopDialogSpectatorBridge.CapturedCommEntry ce : cap.commEntries()) {
                        commEntries.add(new coop.ui.CoopDialogSpectatorState.CommEntryView(
                                ce.name(), ce.post(), ce.faction(), ce.portraitSprite()));
                    }
                    coop.ui.CoopDialogSpectatorState.SyncPayload payload =
                            new coop.ui.CoopDialogSpectatorState.SyncPayload(
                                    localSpectatedDialogId,
                                    sessionState.localPlayerId(),
                                    sessionState.localName(),
                                    localSystemId,
                                    cap.viewMode(),
                                    true,
                                    cap.targetName(),
                                    cap.subHeader(),
                                    cap.paragraphs(),
                                    opts,
                                    tradeItems,
                                    commEntries,
                                    cap.hoveredOptionIndex(),
                                    cap.cursorNormX(),
                                    cap.cursorNormY(),
                                    dialogSpectatorState.incomingVotedIndexFor(localSpectatedDialogId),
                                    dialogSpectatorState.incomingVoterNameFor(localSpectatedDialogId),
                                    new coop.ui.CoopDialogSpectatorNativeState.TargetRef(
                                            coop.ui.CoopDialogSpectatorNativeState.TargetKind
                                                    .fromWire(cap.targetKind()),
                                            cap.targetId()));
                    String structural = payload.structuralKey();
                    String wireKey = structural + "|" + Math.round(payload.cursorNormX() * 50f)
                            + "," + Math.round(payload.cursorNormY() * 50f);
                    boolean structuralChanged = !structural.equals(lastDialogSyncStructuralKey);
                    boolean cursorDue = now >= nextDialogSyncAtMillis && !wireKey.equals(lastDialogSyncWireKey);
                    boolean heartbeatDue = now >= nextDialogHeartbeatAtMillis;
                    if (structuralChanged || cursorDue || heartbeatDue) {
                        lastDialogSyncStructuralKey = structural;
                        lastDialogSyncWireKey = wireKey;
                        nextDialogSyncAtMillis = now + 125L;
                        nextDialogHeartbeatAtMillis = now + 1_500L;
                        service.send(CoopMessages.dialogSync(
                                sessionState.sessionId(), service.nextSeq(), now,
                                coop.ui.CoopDialogSpectatorState.encodeSync(payload)));
                    }
                }
            } else if (localSpectatedDialogRef != null) {
                coop.ui.CoopDialogSpectatorState.SyncPayload closed =
                        new coop.ui.CoopDialogSpectatorState.SyncPayload(
                                localSpectatedDialogId,
                                sessionState.localPlayerId(),
                                sessionState.localName(),
                                localSystemId,
                                "DIALOG",
                                false,
                                "",
                                "",
                                java.util.List.of(),
                                java.util.List.of(),
                                java.util.List.of(),
                                java.util.List.of(),
                                -1, 0.5f, 0.5f, -1, "");
                service.send(CoopMessages.dialogSync(
                        sessionState.sessionId(), service.nextSeq(), now,
                        coop.ui.CoopDialogSpectatorState.encodeSync(closed)));
                localSpectatedDialogRef = null;
                localSpectatedDialogId = "";
                lastDialogSyncStructuralKey = "";
                lastDialogSyncWireKey = "";
                nextDialogSyncAtMillis = 0L;
                nextDialogHeartbeatAtMillis = 0L;
                dialogSpectatorState.clearIncomingVote();
            }

            // 2. Spectator auto-pull (ONLY when both players are inside the exact same star system).
            boolean canSpectateHere = dialogSpectatorState.shouldAutoOpenSpectator(localSystemId);
            if (dialogSpectatorDialogs.isRequested()) {
                if (!dialogSpectatorMayRequest() || !canSpectateHere) {
                    dialogSpectatorDialogs.close();
                } else {
                    dialogSpectatorDialogs.tick();
                }
            } else if (!spectatable && canSpectateHere
                    && dialogSpectatorMayRequest()
                    && current == null && !ui.isShowingDialog() && !ui.isShowingMenu()) {
                // R6.1: the engine's own window at the partner's target, when it can be opened and
                // made read-only. Everything that cannot (a fleet target, a core tab, a target this
                // side does not have) falls through to the reproduced window below, unchanged.
                if (nativeWatchDialog == null && openNativeDialogSpectator(ui)) {
                    return;
                }
                coop.ui.CoopDialogSpectatorPlugin plugin = new coop.ui.CoopDialogSpectatorPlugin(
                        dialogSpectatorState,
                        this::sendDialogSpectatorVote,
                        dialogSpectatorDialogs::close);
                dialogSpectatorDialogs.request(plugin);
                dialogSpectatorDialogs.tick();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop dialog spectator tick failed", ex);
        }
    }

    /**
     * R6.1: opens the engine's own dialog at the partner's target and hands it to
     * {@link coop.ui.CoopDialogSpectatorNativePlugin}, which keeps the option panel at a single
     * "Close". Returns true only when the window is up <em>and</em> ours; every failure is a normal,
     * logged fallback to the reproduced window.
     */
    private boolean openNativeDialogSpectator(CampaignUIAPI ui) {
        coop.ui.CoopDialogSpectatorState.SyncPayload remote = dialogSpectatorState.activeRemoteDialog();
        if (remote == null || !remote.open()) {
            return false;
        }
        if (remote.dialogId().equals(nativeWatchRefusedDialog)) {
            // This dialog already had a native window the engine refused to keep up; do not retry.
            return false;
        }
        coop.ui.CoopDialogSpectatorNativeState.TargetRef ref = remote.target();
        com.fs.starfarer.api.campaign.SectorEntityToken target = resolveNativeWatchTarget(ref);
        coop.ui.CoopDialogSpectatorNativeState.Decision decision =
                coop.ui.CoopDialogSpectatorNativeState.decide(remote.viewMode(), ref, target != null);
        if (!decision.nativeAllowed()) {
            noteNativeWatchFallback(remote, decision.refusal());
            return false;
        }
        boolean shown;
        try {
            // The one-argument form: it runs the engine's plugin picker, which is what makes the
            // result the real vanilla dialog rather than a reproduction.
            shown = ui.showInteractionDialog(target);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not open the native observation window", ex);
            noteNativeWatchFallback(remote,
                    coop.ui.CoopDialogSpectatorNativeState.Refusal.UNRESOLVED);
            return false;
        }
        if (!shown) {
            noteNativeWatchFallback(remote,
                    coop.ui.CoopDialogSpectatorNativeState.Refusal.UNRESOLVED);
            return false;
        }
        com.fs.starfarer.api.campaign.InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
        if (dialog == null) {
            return false;
        }
        com.fs.starfarer.api.campaign.InteractionDialogPlugin enginePlugin;
        try {
            enginePlugin = dialog.getPlugin();
        } catch (RuntimeException | LinkageError ex) {
            enginePlugin = null;
        }
        if (enginePlugin == null) {
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
            noteNativeWatchFallback(remote,
                    coop.ui.CoopDialogSpectatorNativeState.Refusal.UNRESOLVED);
            return false;
        }
        coop.ui.CoopDialogSpectatorNativePlugin wrapper = new coop.ui.CoopDialogSpectatorNativePlugin(
                enginePlugin,
                dialog,
                dialogSpectatorState,
                remote.dialogId(),
                remote.speakerName(),
                this::dialogSpectatorPartnerPresent,
                this::forgetNativeWatchDialog,
                this::isPartnerFleetInfoAvailable,
                this::showPartnerFleetInfo);
        try {
            dialog.setPlugin(wrapper);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not take over the native observation window", ex);
        }
        if (dialog.getPlugin() != wrapper) {
            // Without the wrapper there is no way to police the option panel, and a vanilla dialog
            // whose options can be pressed is a trade, a jump or a battle the observer never chose.
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
            noteNativeWatchFallback(remote,
                    coop.ui.CoopDialogSpectatorNativeState.Refusal.UNRESOLVED);
            return false;
        }
        nativeWatchDialog = wrapper;
        nativeWatchFallbackNotedFor = "";
        CoopLog.info(CoopNetPump.class, "Coop opened the native read-only observation window at "
                + ref.kind() + " " + ref.id());
        return true;
    }

    /** Whether the dialog on screen is still our wrapper (the engine may replace or dismiss it). */
    private boolean nativeWatchStillOpen(CampaignUIAPI ui) {
        try {
            com.fs.starfarer.api.campaign.InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
            return dialog != null && dialog.getPlugin() == nativeWatchDialog;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Forgets a closed native window; the plugin calls this once, from whichever path closed it. */
    private void forgetNativeWatchDialog() {
        nativeWatchDialog = null;
    }

    /** The same three-events test the reproduced window uses, against this session's live state. */
    private boolean dialogSpectatorPartnerPresent() {
        try {
            return isGameplaySessionActive() && service.isConnected() && !reconnect.active();
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    /**
     * Resolves the speaker's target on this side. Only market and entity targets are ever opened
     * natively (fleets are refused by the policy), so this never looks for a fleet.
     */
    private com.fs.starfarer.api.campaign.SectorEntityToken resolveNativeWatchTarget(
            coop.ui.CoopDialogSpectatorNativeState.TargetRef ref) {
        if (ref == null || ref.id().isEmpty() || ref.isFleet()) {
            return null;
        }
        try {
            return coop.fleet.CoopEntityIds.byId(Global.getSector(), ref.id());
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Coop could not resolve a native observation target", ex);
            return null;
        }
    }

    /**
     * One feed line per remote dialog that had a target we could not open natively. Silent for
     * targetless dialogs (bars, quests, intel): those never had a world object to open, so
     * "native view unavailable" would be noise rather than information.
     */
    private void noteNativeWatchFallback(coop.ui.CoopDialogSpectatorState.SyncPayload remote,
                                         coop.ui.CoopDialogSpectatorNativeState.Refusal refusal) {
        if (remote == null || remote.dialogId().isEmpty()
                || refusal == coop.ui.CoopDialogSpectatorNativeState.Refusal.NO_TARGET) {
            return;
        }
        if (remote.dialogId().equals(nativeWatchFallbackNotedFor)) {
            return;
        }
        nativeWatchFallbackNotedFor = remote.dialogId();
        CoopLog.info(CoopNetPump.class, "Coop native observation window refused: " + refusal
                + " for " + remote.target().kind() + " " + remote.target().id());
        coop.ui.CoopFeed.post(
                coop.ui.CoopUiLang.tr(
                        "Native view of this dialog is not available — showing the read-only mirror.",
                        "Нативный просмотр этого диалога недоступен — показано окно только для чтения."),
                new java.awt.Color(150, 200, 230), coop.ui.CoopFeed.Severity.INFO);
    }

    private void sendDialogSpectatorVote(int optionIndex, String optionText) {
        if (!isGameplaySessionActive() || !service.isConnected()) {
            return;
        }
        coop.ui.CoopDialogSpectatorState.SyncPayload remote = dialogSpectatorState.activeRemoteDialog();
        if (remote == null || !remote.open()) {
            return;
        }
        long now = clockMillis.getAsLong();
        coop.ui.CoopDialogSpectatorState.VotePayload vote = new coop.ui.CoopDialogSpectatorState.VotePayload(
                remote.dialogId(), sessionState.localName(), optionIndex, optionText);
        CoopMessages.Message msg = CoopMessages.dialogVote(
                sessionState.sessionId(), service.nextSeq(), now,
                coop.ui.CoopDialogSpectatorState.encodeVote(vote));
        if (service.role() == CoopConnectionRole.HOST && !remote.speakerId().isEmpty()) {
            service.sendTo(remote.speakerId(), msg);
        } else {
            service.send(msg);
        }
        String optDisplay = (optionText == null || optionText.isBlank())
                ? ("#" + (optionIndex + 1)) : optionText.trim();
        coop.ui.CoopFeed.post(
                coop.ui.CoopUiLang.tr(
                        "[Vote] You suggested: \"" + optDisplay + "\"",
                        "[Голос] Вы посоветовали: «" + optDisplay + "»"),
                new java.awt.Color(110, 255, 165), coop.ui.CoopFeed.Severity.INFO);
    }

    private void handleDialogSync(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            String body = CoopMessages.parseBody(message);
            coop.ui.CoopDialogSpectatorState.SyncPayload payload =
                    coop.ui.CoopDialogSpectatorState.decodeSync(body);
            if (payload == null) {
                return;
            }
            if (!payload.speakerId().isEmpty()
                    && payload.speakerId().equals(sessionState.localPlayerId())) {
                return;
            }
            dialogSpectatorState.applyRemoteSync(payload, clockMillis.getAsLong());
            if (!payload.open() && dialogSpectatorDialogs.isRequested()) {
                dialogSpectatorDialogs.close();
            }
            // R6.1: the native window closes on the same frame the "speaker closed it" frame arrives.
            if (!payload.open() && nativeWatchDialog != null) {
                coop.ui.CoopDialogSpectatorNativePlugin openNative = nativeWatchDialog;
                nativeWatchDialog = null;
                openNative.close();
            }
            // Host relays a guest's dialog to any other connected guests (3+ player sessions).
            if (service.role() == CoopConnectionRole.HOST) {
                long now = clockMillis.getAsLong();
                for (String peerId : sessionState.guestIds()) {
                    if (peerId != null && !peerId.equals(message.senderId())
                            && !peerId.equals(payload.speakerId())) {
                        service.sendTo(peerId, CoopMessages.dialogSync(
                                sessionState.sessionId(), service.nextSeq(), now, body));
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle DIALOG_SYNC", ex);
        }
    }

    private void handleDialogVote(CoopMessages.Message message) {
        if (droppedBeforeTheSession(message.type())) {
            return;
        }
        try {
            String body = CoopMessages.parseBody(message);
            // R10: colony governance rides DIALOG_VOTE (a request/answer pair that is worthless once
            // stale, exactly what this control channel already carries). Recognised by its own
            // prefix before the dialog-vote decoder, so a governance body never reaches the
            // spectator state machine and a spectator vote never reaches the colony code.
            if (coop.colony.CoopColonyWire.isGovernance(body)) {
                campaignReplicator.handleColonyGovernance(message.senderId(), body);
                return;
            }
            coop.ui.CoopDialogSpectatorState.VotePayload vote =
                    coop.ui.CoopDialogSpectatorState.decodeVote(body);
            if (vote == null) {
                return;
            }
            // If a guest is the speaker in a multi-guest session, route the vote straight to them.
            if (service.role() == CoopConnectionRole.HOST
                    && !vote.dialogId().equals(localSpectatedDialogId)) {
                coop.ui.CoopDialogSpectatorState.SyncPayload remote = dialogSpectatorState.activeRemoteDialog();
                if (remote != null && remote.dialogId().equals(vote.dialogId())
                        && !remote.speakerId().isEmpty()
                        && !remote.speakerId().equals(message.senderId())) {
                    service.sendTo(remote.speakerId(), CoopMessages.dialogVote(
                            sessionState.sessionId(), service.nextSeq(), clockMillis.getAsLong(), body));
                }
                return;
            }
            long now = clockMillis.getAsLong();
            dialogSpectatorState.recordIncomingVote(vote, now);
            lastDialogSyncStructuralKey = "";
            nextDialogSyncAtMillis = 0L;
            try {
                SectorAPI sector = Global.getSector();
                CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
                com.fs.starfarer.api.campaign.InteractionDialogAPI current =
                        ui == null ? null : ui.getCurrentInteractionDialog();
                coop.ambient.CoopDialogSpectatorBridge.flashVotedOption(current, vote.optionIndex());
            } catch (Throwable ignored) {
            }
            String banner = dialogSpectatorState.speakerVoteBanner(now);
            if (!banner.isEmpty()) {
                coop.ui.CoopFeed.post(banner, new java.awt.Color(110, 255, 165),
                        coop.ui.CoopFeed.Severity.IMPORTANT);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopNetPump.class, "Failed to handle DIALOG_VOTE", ex);
        }
    }

    /** Test read: whether the marker note box is being asked for. */
    boolean markDialogRequestedForTest() {
        return markDialogs.isRequested();
    }

    /** Test read: the marker service, for the counter and the two-halves protocol. */
    coop.mark.CoopMarkService markServiceForTest() {
        return markService;
    }

    private boolean isGuestScreenOwningInput() {
        try {
            SectorAPI sector = Global.getSector();
            return sector != null && isVanillaBlockingScreenOpen(sector);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isGameplaySessionActive() {
        return sessionState.handshakeValidated() && sessionState.seedLong() != null;
    }

    /**
     * Heartbeat, both roles (Phase 20.1 M2 added the host half). The guest's ping has always been the
     * half-open-connection detector; the host now pings too because RTT is measured by whoever sent
     * the ping, and a host with no RTT sample cannot fill in its own HUD or {@code LINK_STATUS}.
     */
    private void maybeSendPing() {
        if (service.role() == CoopConnectionRole.NONE || !service.isConnected()) {
            return;
        }
        if (sessionState.connectionState() != CoopLobbyState.NONE
                && !sessionState.handshakeValidated()) {
            return;
        }
        // No seed-lock-phase suppression: the host holds paused through seed lock, which is exactly
        // the window where a half-open connection would otherwise stay invisible. Pre-lobby
        // suppression (above) stays.

        long now = clockMillis.getAsLong();
        if (now < nextPingAtMillis) {
            return;
        }

        CoopMessages.Message ping = CoopMessages.ping(sessionState.sessionId(), service.nextSeq(), now);
        service.send(ping);
        linkQuality.notePingSent(ping.seq(), now);
        log("outbound", ping);
        nextPingAtMillis = now + PING_INTERVAL_MILLIS;
    }

    /** Times the PONG against the PING it answers; an unmatched seq contributes no sample. */
    private void handlePong(CoopMessages.Message message) {
        linkQuality.notePongReceived(CoopMessages.requiredPayloadLong(message, "pingSeq"),
                clockMillis.getAsLong());
    }

    /** Stores the peer's report; read by the fallback rule and the connection doctor. */
    private void handleLinkStatus(CoopMessages.Message message) {
        peerLinkStatus = CoopMessages.parseLinkStatus(message);
        peerLinkStatusAtMillis = clockMillis.getAsLong();
        peerCadenceTier = peerLinkStatus.cadenceTier();
        // Applied on arrival rather than at the next 1 s tick: the host pulls a LINK_STATUS forward
        // precisely so the guest can follow the tier immediately, and waiting out the tick would
        // spend most of the saving it was sent to buy. The guest's own fallback still outranks it.
        if (service.role() == CoopConnectionRole.GUEST && !stateStreamFallbackActive) {
            applyCadenceTier(peerCadenceTier, "host set " + peerCadenceTier.hz() + " Hz", true,
                    peerLinkStatusAtMillis);
        }
        // Phase 20.6: the partner's own reading, so the page can answer "does my partner see the
        // same numbers" without either player having to read a log.
        intelFeed.notePeerLink(peerLinkStatus);
    }

    /** The peer's latest report, or null when none has arrived; test/bridge read. */
    CoopMessages.LinkStatus peerLinkStatus() {
        return peerLinkStatus;
    }

    /** Whether the state streams are currently wrapped in TCP; test/bridge read. */
    boolean stateStreamFallbackActive() {
        return stateStreamFallbackActive;
    }

    /** The interval both state streams are currently sending at; test read. */
    long stateStreamIntervalMillis() {
        return fleetSnapshotCadence.intervalMillis();
    }

    /** The receive-side epoch watermark, so tests can assert a datagram reached the apply path. */
    CoopDatagramWatermark datagramWatermark() {
        return datagramWatermark;
    }

    /** The guest NPC mirror registry; test read for the reconnect-grace hold. */
    CoopFleetMirrorRegistry npcFleetRegistryForTest() {
        return npcFleetRegistry;
    }

    /**
     * Test seam: swaps in a registry built over fake mirrors, so a test can watch what a drop does
     * and does not dispose without standing up an engine fleet.
     */
    void installNpcFleetRegistryForTest(CoopFleetMirrorRegistry registry) {
        this.npcFleetRegistry = Objects.requireNonNull(registry, "registry");
    }

    /** The partner player's mirror; test read for the reconnect-grace hold. */
    CoopFleetMirror fleetMirrorForTest() {
        return fleetMirror;
    }

    /**
     * Test seam: swaps in a fake player mirror, so a test can watch what a drop does and does not
     * dispose without standing up an engine fleet.
     */
    void installFleetMirrorForTest(CoopFleetMirror mirror) {
        this.fleetMirror = Objects.requireNonNull(mirror, "mirror");
    }

    /** R9.3: the bridge the constructor wired the ally poll into, for the combat-frame timing test. */
    CoopBattleBridge battleBridgeForTest() {
        return battleBridge;
    }

    /** R8.9: arm the reentry exactly as the guest's resume edge does, without a socket to drop. */
    void armBattleReentryForTest(long nowMillis) {
        armBattleReentry(nowMillis);
    }

    /** R8.9: what the armed stamp reads, so a test can prove the wait was cleared. */
    long battleReentryArmedAtForTest() {
        return battleReentryArmedAtMillis;
    }

    /** R8.9: stand in for the drop that took a client arena down. */
    void noteClientArenaLostToDropForTest() {
        clientArenaLostToDrop = true;
    }

    /** The guest spawner suppressor; test read for the once-per-session arming. */
    CoopNpcFleetSuppressor npcFleetSuppressorForTest() {
        return npcFleetSuppressor;
    }

    /** Session-scoped NPC streaming flag: true through a reconnect grace, false once it is over. */
    boolean npcReplicationStreamingForTest() {
        return npcReplicationStreaming;
    }

    /** Session-scoped base streaming flag: true through a reconnect grace, false once it is over. */
    boolean baseReplicationStreamingForTest() {
        return baseReplicationStreaming;
    }

    /** The host-authoritative base replicator; test read for the stored desired set. */
    CoopBaseAuthority baseAuthorityForTest() {
        return baseAuthority;
    }

    void setSlipstreamAuthorityForTest(CoopSlipstreamAuthority authority) {
        slipstreamAuthority = java.util.Objects.requireNonNull(authority, "authority");
    }

    void setWreckAuthorityForTest(CoopWreckAuthority authority) {
        wreckAuthority = java.util.Objects.requireNonNull(authority, "authority");
    }

    void setEncounterAuthorityForTest(CoopEncounterAuthority authority) {
        encounterAuthority = java.util.Objects.requireNonNull(authority, "authority");
    }

    void setLightAuthorityForTest(CoopLightAuthority authority) {
        lightAuthority = Objects.requireNonNull(authority, "authority");
    }

    void setStormAuthorityForTest(CoopStormAuthority authority) {
        stormAuthority = Objects.requireNonNull(authority, "authority");
    }

    boolean stormReplicationStreamingForTest() {
        return stormReplicationStreaming;
    }

    void setLightClaimAvailabilityForTest(java.util.function.Predicate<String> available) {
        lightClaimAvailable = Objects.requireNonNull(available, "available");
    }

    boolean lightReplicationStreamingForTest() {
        return lightReplicationStreaming;
    }

    boolean wreckReplicationStreamingForTest() {
        return wreckReplicationStreaming;
    }

    boolean slipstreamReplicationStreamingForTest() {
        return slipstreamReplicationStreaming;
    }

    /** The peer's cached fleet roster (Phase 20 M4); test/bridge read. */
    coop.fleet.CoopRosterCache rosterCache() {
        return rosterCache;
    }

    /** The 16-hex hash of the last roster this side sent; test read. */
    String lastSentRosterHash() {
        return lastSentRosterHash;
    }

    private void sendPong(CoopMessages.Message ping) {
        CoopMessages.Message pong = CoopMessages.pong(
                ping.sessionId(),
                service.nextSeq(),
                clockMillis.getAsLong(),
                ping.seq());
        // A pong answers one ping: it is only meaningful to the peer whose RTT sample it closes.
        service.sendTo(ping.senderId(), pong);
        log("outbound", pong);
    }

    // ---- Phase 20.1 M2 link supervision ---------------------------------------------------------

    /**
     * Once a frame: feed the transport's UDP stamp into the measurement, then on a 1 s tick run the
     * UDP-blocked and degraded rules, and on a 5 s tick ship a {@code LINK_STATUS}.
     *
     * <p>Nothing here can end a session. See {@link CoopLinkQuality} for why silence is not evidence
     * of death in this codebase.
     */
    private void tickLinkSupervision() {
        if (!linkSupervisionArmed) {
            return;
        }
        long now = clockMillis.getAsLong();
        CoopDatagramStats stats = service.datagramStats();
        if (stats.lastInboundDatagramAtMillis() > 0L) {
            // Only the transport knows which datagrams actually came off the UDP socket; ones that
            // arrived wrapped in TCP must not count as evidence that UDP works, or the fallback could
            // never be left.
            linkQuality.noteUdpInbound(stats.lastInboundDatagramAtMillis());
        }

        if (now >= nextLinkEvalAtMillis) {
            nextLinkEvalAtMillis = now + LINK_EVAL_INTERVAL_MILLIS;
            // The wire can change under an armed session only on a relay redial, which replaces the
            // slot without a gameplay edge; re-reading the transport keeps the rule honest.
            linkQuality.setUdpPathUnavailable(service.relayTransportActive());
            boolean fallback = linkQuality.evaluateFallback(now, peerUdpInboundOkOrNull(now));
            applyStateStreamFallback(fallback, linkQuality.fallbackReason(), true, now);
            // Order matters: the fallback flag is an input to the tier, and the tier is what actually
            // sets the intervals. Running the cadence pick in the same tick is what makes the
            // TCP-wrapped mode present as the pinned floor tier rather than as a second mechanism.
            tickCadence(now, fallback);
            tickInterpolationDelay(now);
            tickDegradedNotice(now);
            maybeLogCombatSampleDrops(now);
            maybeLogGuestDoctor(now, stats);
            maybeDeclareLinkDead(now);
        }

        if (now >= nextLinkStatusAtMillis) {
            nextLinkStatusAtMillis = now + LINK_STATUS_INTERVAL_MILLIS;
            sendLinkStatus(now, stats);
        }
    }

    /**
     * Arms and disarms the supervision on the gameplay-session edge. Runs near the TOP of the frame,
     * before the inbound drain: arming clears the peer's last report and the measurements, and doing
     * that after the drain would throw away a {@code LINK_STATUS} that arrived on the very frame the
     * session went live.
     */
    private void syncLinkSupervisionArming() {
        boolean active = service.role() != CoopConnectionRole.NONE && isGameplaySessionActive();
        if (active == linkSupervisionArmed) {
            return;
        }
        long now = clockMillis.getAsLong();
        linkSupervisionArmed = active;
        // Phase 28 M2: the peer on the other side of this edge has been told nothing, so the next
        // frame owes it the whole policy. On the way out, a guest also forgets the host's rules -
        // a campaign that keeps running solo must not still be living under a policy nobody is
        // broadcasting (and whose default is the safe, pre-Phase-28 behaviour).
        lastSentOptionsVersion = -1;
        lastSentOptionsAppliedVersion = -1;
        if (!active && service.role() != CoopConnectionRole.HOST) {
            optionsPolicy.clearSyncedView();
            lastAnnouncedOptionsVersion = -1;
        }
        // Silent on both edges: a session starting or ending is not a connection event the player
        // needs a banner for.
        applyStateStreamFallback(false, active ? "session started" : "session ended", false, now);
        resetLinkSupervision(now);
        // R2b: a relay session has no UDP path at all, so the stream is on TCP from its first frame
        // rather than after the ordinary ten seconds of measured silence. Set after the reset (the
        // flag describes the wire, not the measurement) and evaluated immediately so the very first
        // state datagram of the session is already wrapped.
        boolean relayOnly = active && service.relayTransportActive();
        linkQuality.setUdpPathUnavailable(relayOnly);
        if (relayOnly) {
            linkQuality.evaluateFallback(now, null);
            // No "UDP blocked" banner: this session was never on UDP, and a warning about a fault
            // that did not happen would be noise on every relay session. The HUD's transport token
            // and the INFO line below say the same thing without alarming anyone.
            applyStateStreamFallback(true, linkQuality.fallbackReason(), false, now);
            CoopLog.info(CoopNetPump.class, "Coop state stream pinned to TCP for the relay session"
                    + " (UDP cannot traverse the relay)");
        }
        if (active) {
            nextLinkStatusAtMillis = now + LINK_STATUS_INTERVAL_MILLIS;
            nextLinkEvalAtMillis = now + LINK_EVAL_INTERVAL_MILLIS;
        }
    }

    private void resetLinkSupervision(long now) {
        linkQuality.reset(now);
        peerLinkStatus = null;
        peerLinkStatusAtMillis = 0L;
        guestDoctorLogged = false;
        feedNextAtMillis.clear();
        // Phase 29 M2: a session edge is not a connection event, so the tier goes back to default
        // silently. Without this the next session would inherit the dead link's floor and spend its
        // first thirty seconds at 5 Hz for no reason.
        cadenceController.reset();
        peerCadenceTier = CoopCadenceTier.DEFAULT;
        applyCadenceTier(CoopCadenceTier.DEFAULT, "session edge", false, now);
        interpolationDelayMillis = Math.round(coop.fleet.CoopMotionTimeline.DELAY_SECONDS * 1000.0);
        interpolationDelayChangedAtMillis = 0L;
        motionTimeline.setDelaySeconds(coop.fleet.CoopMotionTimeline.DELAY_SECONDS);
    }

    /**
     * Phase 29 M2 cadence pick, on the 1 s supervision tick.
     *
     * <p>The host evaluates and announces; the guest applies. A tier change on the host pulls the
     * next {@code LINK_STATUS} forward to <em>now</em> rather than waiting up to five seconds for the
     * regular one: for those seconds the two ends would otherwise be sending at different rates, and
     * the whole symmetry argument rests on them not doing that.
     *
     * <p>The guest's own fallback outranks the announcement. It is the only tier decision the guest
     * makes, and it is not really a decision — a stream wrapped in TCP on this side is at the floor
     * whatever the host believes about its own path.
     */
    private void tickCadence(long now, boolean fallbackActive) {
        if (service.role() == CoopConnectionRole.HOST) {
            CoopCadenceController.Decision decision = cadenceController.evaluate(now,
                    linkQuality.medianRttMillis(), linkQuality.lossPercent(now),
                    service.outboundBacklogged(), fallbackActive);
            if (decision.changed()) {
                applyCadenceTier(decision.tier(), decision.reason(), true, now);
                nextLinkStatusAtMillis = now;
            }
        } else if (service.role() == CoopConnectionRole.GUEST) {
            if (fallbackActive) {
                applyCadenceTier(CoopCadenceTier.FLOOR, CoopCadenceController.REASON_FALLBACK,
                        true, now);
            } else {
                applyCadenceTier(peerCadenceTier, "host set " + peerCadenceTier.hz() + " Hz",
                        true, now);
            }
        }
        applyRedundancyDepth(now);
    }

    /**
     * Phase 29 M2 redundancy-depth escape hatch. A second previous section goes on the wire only
     * while all three hold: the floor tier is in force, the loss that justifies it has actually been
     * measured, and the path is still UDP.
     *
     * <p>Loss is taken as the worse of this side's measurement and the peer's reported one, because
     * redundancy protects the <em>outbound</em> direction and only the peer measures that. A missing
     * or stale peer report leaves the local figure, which on a symmetric path is the same story.
     *
     * <p>The two exclusions are not symmetry for its own sake. On the TCP fallback the transport is
     * already reliable, so a third copy is pure duplicated bytes through a head-of-line-blocked
     * socket; and a floor tier chosen because the outbound queue is backed up would be made strictly
     * worse by sending more per datagram.
     */
    private void applyRedundancyDepth(long now) {
        int loss = linkQuality.lossPercent(now);
        if (peerLinkStatus != null && now - peerLinkStatusAtMillis <= PEER_LINK_STATUS_FRESH_MILLIS) {
            loss = Math.max(loss, peerLinkStatus.lossPercent());
        }
        boolean deep = stateStreamTier == CoopCadenceTier.FLOOR
                && !stateStreamFallbackActive
                && loss >= CoopCadenceController.DOWNSHIFT_LOSS_PERCENT;
        int depth = deep ? CoopDatagramRedundancy.MAX_DEPTH : CoopDatagramRedundancy.DEFAULT_DEPTH;
        datagramRedundancy.setDepth(depth);
        npcFleetReplicator.setRedundancyDepth(depth);
    }

    /**
     * The single point where a cadence tier becomes the intervals both state streams send at
     * (Phase 29 M2). Idempotent: the guest calls it every tick with whatever the host announced, and
     * a tier that has not moved costs one comparison.
     *
     * @param announce false on the session edges, where the change is bookkeeping rather than an
     *                 event a player wants a banner for
     */
    private void applyCadenceTier(CoopCadenceTier tier, String reason, boolean announce, long now) {
        if (tier == null || tier == stateStreamTier) {
            return;
        }
        boolean up = tier.ordinal() > stateStreamTier.ordinal();
        stateStreamTier = tier;
        fleetSnapshotCadence.setIntervalMillis(tier.intervalMillis());
        npcFleetReplicator.setMotionIntervalMillis(tier.intervalMillis());
        if (!announce) {
            return;
        }
        CoopLog.info(CoopNetPump.class, "Coop state stream cadence -> " + tier.hz() + " Hz ("
                + tier.intervalMillis() + " ms, " + tier + ") as " + service.role()
                + "; reason=" + reason
                + " rttP50=" + linkQuality.medianRttMillis()
                + " loss=" + linkQuality.lossPercent(now) + "%"
                + " backlog=" + service.outboundQueueDepth()
                + " fallback=" + stateStreamFallbackActive);
        postFeed(up ? FEED_CADENCE_UP : FEED_CADENCE_DOWN, now,
                "Co-op: state stream " + tier.hz() + " Hz - " + reason,
                up ? FEED_GOOD_COLOR : FEED_WARN_COLOR);
    }

    /**
     * Phase 29 M2 adaptive interpolation delay, on the same 1 s tick and on both roles. Mirror's
     * dynamic-adjustment form without its ceiling: two of the peer's send intervals — the Valve rule
     * the M1 constant came from — plus one standard deviation of measured inter-arrival jitter,
     * clamped to [{@link coop.fleet.CoopMotionTimeline#MIN_DELAY_SECONDS},
     * {@link coop.fleet.CoopMotionTimeline#MAX_DELAY_SECONDS}]. Both terms are whole milliseconds
     * already, so no rounding is involved.
     *
     * <p>The interval is the <em>peer's</em> announced tier, because the delay sizes a buffer of what
     * the peer sends. On a clean link at the default tier that is 200 ms plus whatever residual sigma
     * the estimator is reading, and at the floor tier 400 ms plus the same.
     *
     * <p><b>Why there is no ceiling.</b> The first M2 build rounded the buffer up to whole send
     * intervals. Sends happen on ~16 ms campaign frames, so even a loopback session measures 8-11 ms
     * of sigma by construction, and rounding up turned that into a third whole interval: a clean
     * session went 200 -> 300 ms within a second of starting, on both sides. Jitter is paid for in
     * milliseconds now, not in intervals.
     *
     * <p>Two hysteresis rules keep the cursor from chasing the target it is measured against: a new
     * value has to differ from the applied one by at least {@link #INTERP_DELAY_STEP_MILLIS}, and any
     * value is held {@link #INTERP_DELAY_HOLD_MILLIS}. The first value of a session is exempt from
     * both, so a session settles on its measured buffer immediately instead of sitting on the initial
     * constant until something moves a full step. With no ceiling there is no clamp-bound exception
     * either: the targets are continuous in sigma, so a delay parked on the floor tier's 400 ms is
     * one 25 ms step from moving, where whole-interval targets left it 100 ms — half an interval —
     * from the nearest reachable neighbour and pinned there.
     */
    private void tickInterpolationDelay(long now) {
        applyInterpolationDelayTarget(now, interpolationDelayTargetMillis(
                peerCadenceTier.intervalMillis(), linkQuality.jitterStdDevMillis()));
    }

    /**
     * The delay the peer's send {@code intervalMillis} and the measured {@code jitterMillis} ask for,
     * clamped. Pure, and the test seam for the formula.
     *
     * <p><b>Unit note.</b> The interval is stream (game) milliseconds and the sigma is wall
     * milliseconds, and the sum is spent on the cursor's game-time axis. Under fast-forward that
     * makes the sigma term buy proportionally less buffer than a wall-time reading of it suggests.
     * Left as it is on purpose: the certified Phase 29 M2 formula is {@code 2*interval + sigma}, the
     * conversion would need the campaign speed multiplier in force at sample time (which moves every
     * frame and is not carried on the arrival path), and the term it would scale is the small one.
     */
    static long interpolationDelayTargetMillis(long intervalMillis, long jitterMillis) {
        long minDelay = Math.round(coop.fleet.CoopMotionTimeline.MIN_DELAY_SECONDS * 1000.0);
        long maxDelay = Math.round(coop.fleet.CoopMotionTimeline.MAX_DELAY_SECONDS * 1000.0);
        long target = 2L * intervalMillis + Math.max(0L, jitterMillis);
        return Math.max(minDelay, Math.min(maxDelay, target));
    }

    /**
     * The hysteresis half: adopts {@code target} when the step and the hold both allow it. Package
     * private so the hysteresis can be driven with exact targets in tests.
     */
    void applyInterpolationDelayTarget(long now, long target) {
        if (target == interpolationDelayMillis) {
            return;
        }
        boolean firstOfSession = interpolationDelayChangedAtMillis == 0L;
        if (!firstOfSession) {
            if (Math.abs(target - interpolationDelayMillis) < INTERP_DELAY_STEP_MILLIS) {
                return;
            }
            if (now - interpolationDelayChangedAtMillis < INTERP_DELAY_HOLD_MILLIS) {
                return;
            }
        }
        interpolationDelayMillis = target;
        interpolationDelayChangedAtMillis = now;
        motionTimeline.setDelaySeconds(target / 1000.0);
        CoopLog.info(CoopNetPump.class, "Coop interpolation delay -> " + target
                + " ms (peer " + peerCadenceTier.hz() + " Hz, jitter sigma "
                + linkQuality.jitterStdDevMillis() + " ms)");
    }

    /** The interpolation delay currently in force, in milliseconds; test/bridge read. */
    long interpolationDelayMillis() {
        return interpolationDelayMillis;
    }

    /** The tier this side's state streams are sending at; test/bridge read. */
    CoopCadenceTier stateStreamTier() {
        return stateStreamTier;
    }

    /** The tier the peer last announced; test read. */
    CoopCadenceTier peerCadenceTier() {
        return peerCadenceTier;
    }

    /** The NPC motion stream's send interval; test read that the two cadences move together. */
    long npcMotionIntervalMillis() {
        return npcFleetReplicator.motionIntervalMillis();
    }

    /** The state streams' redundancy depth; test read. */
    int stateStreamRedundancyDepth() {
        return datagramRedundancy.depth();
    }

    /** The peer's UDP reading while it is still fresh enough to mean anything, else null. */
    private Boolean peerUdpInboundOkOrNull(long now) {
        if (peerLinkStatus == null || now - peerLinkStatusAtMillis > PEER_LINK_STATUS_FRESH_MILLIS) {
            return null;
        }
        return peerLinkStatus.udpInboundOk();
    }

    /**
     * Applies a fallback transition: the transport the state streams ride on changes, the transition
     * is logged with its numbers, and the player gets one feed line.
     *
     * <p><b>What this method no longer does (Phase 29 M2): set the send intervals.</b> The reduced
     * rate on the TCP path used to be a second cadence mechanism living here, with its own pair of
     * constants and its own recovery edge. It is now the floor tier of
     * {@link CoopCadenceController}, pinned for as long as {@link #stateStreamFallbackActive} holds
     * and released through the same thirty-second clean window as any other downshift — so the
     * degraded mode has no code path of its own to develop its own bugs in. All that is left here is
     * the transport and the announcement.
     */
    private void applyStateStreamFallback(boolean active, String reason, boolean announce, long now) {
        if (active == stateStreamFallbackActive) {
            return;
        }
        stateStreamFallbackActive = active;
        if (!announce) {
            return;
        }
        CoopLog.info(CoopNetPump.class, "Coop state stream "
                + (active ? "switching to TCP fallback" : "returning to UDP")
                + " (" + reason
                + "; udpSilence=" + linkQuality.udpSilenceMillis(now)
                + " ms tcpSilence=" + linkQuality.tcpSilenceMillis(now)
                + " ms peerUdpOk=" + peerUdpInboundOkOrNull(now) + ")");
        if (active) {
            postFeed(FEED_FALLBACK, now,
                    "Co-op: UDP blocked on this connection - partner updates now travel over TCP.",
                    FEED_WARN_COLOR);
        } else {
            postFeed(FEED_FALLBACK_RECOVERED, now,
                    "Co-op: UDP path recovered - partner updates back to normal.", FEED_GOOD_COLOR);
        }
    }

    /** Degraded/recovered banner for the feed; the sustain windows live in {@link CoopLinkQuality}. */
    private void tickDegradedNotice(long now) {
        boolean was = linkQuality.degraded();
        boolean isDegraded = linkQuality.evaluateDegraded(now);
        if (was == isDegraded) {
            return;
        }
        if (isDegraded) {
            Integer rtt = linkQuality.rttMillis();
            postFeed(FEED_DEGRADED, now, "Co-op: connection degraded ("
                    + (rtt == null ? "rtt unknown" : rtt + " ms")
                    + ", " + linkQuality.lossPercent(now) + "% loss).", FEED_BAD_COLOR);
        } else {
            postFeed(FEED_DEGRADED_RECOVERED, now, "Co-op: connection recovered.", FEED_GOOD_COLOR);
        }
    }

    /**
     * One INFO line per battle for the RTT samples that battle cost us (S5-A), so a smoke log can show
     * the filter working instead of only the absence of a bad number.
     *
     * <p>It waits {@link #COMBAT_SAMPLE_SETTLE_MILLIS} past the end of the fight rather than firing on
     * the edge: the PONGs for PINGs sent during the battle arrive in the seconds just after it, and
     * they are the point of the filter. Once the settle has passed no further sample can be discarded
     * for this reason, so there is nothing left to accumulate and the line cannot repeat.
     */
    private void maybeLogCombatSampleDrops(long now) {
        if (eitherSideInCombat()) {
            return;
        }
        long endedAt = battleBridge.lastCombatEndedAtMillis();
        if (endedAt <= 0L || now - endedAt < COMBAT_SAMPLE_SETTLE_MILLIS) {
            return;
        }
        int dropped = linkQuality.drainCombatDroppedSamples();
        if (dropped <= 0) {
            return;
        }
        CoopLog.info(CoopNetPump.class, "Coop RTT sample discarded: peer in combat ("
                + dropped + " dropped this battle); battle ended " + (now - endedAt)
                + " ms ago, rtt=" + linkQuality.rttMillis()
                + " p95Rtt=" + linkQuality.p95RttMillis());
    }

    /**
     * The guest's one-shot connection doctor: logged as soon as inbound UDP is observed, or after
     * {@link #GUEST_DOCTOR_DEADLINE_MILLIS} without any. A guest whose router eats UDP otherwise sees
     * nothing but a partner mirror that never moves.
     */
    private void maybeLogGuestDoctor(long now, CoopDatagramStats stats) {
        if (guestDoctorLogged || service.role() != CoopConnectionRole.GUEST) {
            return;
        }
        boolean udpObserved = stats.lastInboundDatagramAtMillis() >= linkQuality.resetAtMillis()
                && stats.lastInboundDatagramAtMillis() > 0L;
        if (!udpObserved && now - linkQuality.resetAtMillis() < GUEST_DOCTOR_DEADLINE_MILLIS) {
            return;
        }
        guestDoctorLogged = true;
        CoopLog.info(CoopNetPump.class, CoopConnectionDoctor.guestReport(
                guestConnectHost, guestConnectPort, service.isConnected(), udpObserved,
                linkQuality.snapshot(now), stats));
    }

    /**
     * Phase 20.2 link death. A half-open TCP socket after a NAT drop is not reported by the OS for one
     * to two minutes; that is a minute of a session that looks alive, sends into a black hole, and (on
     * the host) blocks the guest's reconnect with "Host already has an active connection". Declaring
     * it dead ourselves and closing it turns that into the ordinary disconnect edge: the guest's
     * 500 ms retry starts now, and the host opens its grace window while there is still a session
     * worth resuming.
     *
     * <p>The exemptions live in {@link CoopLinkQuality#evaluateLinkDeath}; what this supplies is the
     * evidence. The peer's combat state comes from the battle bridge rather than the shared combat
     * pause intent, because that intent is computed host-side only and the guest needs the same
     * answer. Runs on the 1 s supervision cadence, so the log line cannot repeat at frame rate.
     */
    private void maybeDeclareLinkDead(long now) {
        if (!service.isConnected() || !isGameplaySessionActive() || reconnect.active()) {
            return;
        }
        boolean peerInCombat = battleBridge.isRemoteBattleActive() || pauseCoordinator.eitherInCombat();
        CoopLinkQuality.DeathVerdict verdict =
                linkQuality.evaluateLinkDeath(now, peerInCombat, lastSaveCheckpointAtMillis);
        if (!verdict.dead()) {
            return;
        }
        CoopLog.info(CoopNetPump.class,
                "Coop declaring the TCP link dead and closing it as " + service.role()
                        + "; " + verdict.describe());
        service.dropActiveConnection(verdict.describe());
    }

    private void sendLinkStatus(long now, CoopDatagramStats stats) {
        // Phase 20.6: the intel page is fed on the LINK_STATUS cadence rather than per frame, which
        // is the whole reason 20.6 was scheduled to ride 20.1 — the data source already exists at
        // exactly the rate a page wants to be refreshed at.
        intelFeed.publishSession(service.role(), hudState(false).status(), remoteDisplayName());
        intelFeed.publishLink(linkQuality.snapshot(now), linkQuality.transport(),
                stateStreamTier.hz());
        if (!service.isConnected()) {
            return;
        }
        CoopMessages.Message status = CoopMessages.linkStatus(sessionState.sessionId(),
                service.nextSeq(), now, linkQuality.snapshot(now), linkQuality.transport(),
                stateStreamTier.hz(), stats);
        service.send(status);
        log("outbound", status);
    }

    /** Posts one feed notice per kind per {@link #FEED_MIN_INTERVAL_MILLIS}; a flapping link cannot spam. */
    private void postFeed(String kind, long now, String text, java.awt.Color color) {
        Long allowedAt = feedNextAtMillis.get(kind);
        if (allowedAt != null && now < allowedAt) {
            return;
        }
        feedNextAtMillis.put(kind, now + FEED_MIN_INTERVAL_MILLIS);
        coop.ui.CoopFeed.post(text, color);
        // Phase 20.6: the feed line scrolls away, the intel page's event log does not. Hooked here
        // rather than at each call site so a transition can never post a banner without also being
        // recorded — the two are the same event by construction. The kind and the colour go with it
        // for the bridge's `feed` verb, which needs to say which transition a line was and how it was
        // drawn; the page still renders the line alone.
        intelFeed.noteEvent(kind, text, color);
    }

    /**
     * Inbound logging, level-gated by how much the sender has proved (red-team A4).
     *
     * <p>Before a peer is accepted, <em>anything</em> on this socket came from whoever managed to
     * connect: one INFO line per message is a log-write amplifier a stranger drives for free, on the
     * campaign thread, at whatever rate it can send frames. So the pre-acceptance default is DEBUG
     * (suppressed at Starsector's default level), with an exception for the control-plane types that
     * are the only things worth reading in that window and that arrive a handful of times per
     * connection. Once the session is live nothing changes: the existing high-frequency rule applies
     * and every INFO line the smoke tests read is still there.
     */
    private void logInbound(CoopMessages.Message message) {
        if (isGameplaySessionActive() || (peerAccepted() && isControlPlane(message.type()))) {
            log("inbound", message);
            return;
        }
        CoopLog.debug(CoopNetPump.class, "Coop net " + service.role() + " inbound "
                + message.type() + " seq=" + message.seq());
    }

    /** True once the lobby has taken this peer into the session's guest/host slot. */
    private boolean peerAccepted() {
        CoopLobbyState state = sessionState.connectionState();
        return state == CoopLobbyState.HOST_CONNECTED || state == CoopLobbyState.GUEST_CONNECTED;
    }

    /** Lobby / handshake / seed lock / resume: the pre-session control plane. */
    static boolean isControlPlane(CoopMessages.Type type) {
        return switch (type) {
            case LOBBY_HELLO, LOBBY_CHALLENGE, LOBBY_ACCEPT, LOBBY_REJECT,
                 HANDSHAKE_MANIFEST, HANDSHAKE_RESULT,
                 SEED_LOCK_REQUEST, SEED_LOCK_ACK, SEED_LOCK_REJECT,
                 SESSION_RESUME_REQUEST, SESSION_RESUME_ACCEPT,
                 SESSION_RESUME_REJECT -> true;
            default -> false;
        };
    }

    /**
     * Whether a message that would make this side <em>answer</em> may be handled (red-team A4).
     *
     * <p>{@code PING} and {@code SESSION_RESUME_REQUEST} are the two types whose handlers reply
     * unconditionally, with no coalesce key, to whoever sent them. From a peer that has neither
     * proved itself in the lobby nor a grace window to resume into, that is a reply channel a
     * stranger opens by connecting, and every reply it earns is a permanent entry in an outbound
     * queue that never drops.
     *
     * <p>The gate is "has the lobby accepted this peer", not "is the session live": the seed-lock
     * window sits between those two, both roles legitimately ping through it, and it is precisely
     * the window where a half-open connection would otherwise stay invisible.
     */
    private boolean mayAnswerUnprovenPeer(CoopMessages.Type type) {
        if (peerAccepted() || isGameplaySessionActive() || reconnect.active()) {
            return true;
        }
        unprovenPeerAnswersRefused++;
        if (!unprovenPeerRefusalLogged) {
            unprovenPeerRefusalLogged = true;
            CoopLog.warn(CoopNetPump.class, "Coop refusing to answer " + type
                    + " from a peer with no session and no reconnect grace window"
                    + " (logged once per connection)");
        }
        return false;
    }

    /** Answers refused by {@link #mayAnswerUnprovenPeer}; test read. */
    long unprovenPeerAnswersRefused() {
        return unprovenPeerAnswersRefused;
    }

    private void log(String direction, CoopMessages.Message message) {
        String line = "Coop net " + service.role() + " " + direction + " "
                + message.type() + " seq=" + message.seq();
        // Heartbeat/state traffic (ping/pong, 5 Hz time snapshots) is high-frequency and uninteresting
        // once a session is established, so log it at DEBUG (suppressed by Starsector's default level).
        // Lobby/handshake/seed-lock/disconnect are low-frequency, one-shot, and stay at INFO.
        if (isHighFrequency(message.type())) {
            CoopLog.debug(CoopNetPump.class, line);
        } else {
            CoopLog.info(CoopNetPump.class, line);
        }
    }

    /** An inbound claim parked by the Phase 18 latency lever, with the frame stamp it is due at. */
    private record DelayedInteractionClaim(CoopMessages.Message message, long releaseAtMillis) {
    }

    static boolean isHighFrequency(CoopMessages.Type type) {
        return type == CoopMessages.Type.PING
                || type == CoopMessages.Type.PONG
                || type == CoopMessages.Type.LINK_STATUS
                || type == CoopMessages.Type.STATE_DATAGRAM
                || type == CoopMessages.Type.TIME_SNAPSHOT
                || type == CoopMessages.Type.FLEET_SNAPSHOT
                || type == CoopMessages.Type.NPC_FLEET_MOTION
                || type == CoopMessages.Type.STORM_GRID
                || type == CoopMessages.Type.STORM_CONTROL
                || type == CoopMessages.Type.STREAM_ADD
                || type == CoopMessages.Type.BATTLE_STATUS
                || type == CoopMessages.Type.DIALOG_SYNC
                // R4-2: periodic background chatter every 30 s; INFO would put two lines a minute in
                // every session log for a comparison that normally has nothing to say.
                || type == CoopMessages.Type.WORLD_FINGERPRINT
                // Ally economy: one sample every two seconds per side is a stream, not an event.
                || type == CoopMessages.Type.ALLY_ECONOMY;
    }
}

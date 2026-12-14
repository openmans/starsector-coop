package coop.combat.live;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.CollisionClass;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.CombatUIAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MissileAIPlugin;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAIConfig;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.loading.WeaponSlotAPI;
import coop.combat.live.CoopCombatNetCodec.ArmorCell;
import coop.combat.live.CoopCombatNetCodec.ArmorDelta;
import coop.combat.live.CoopCombatNetCodec.BeamStateBatch;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.MissileSample;
import coop.combat.live.CoopCombatNetCodec.MissileStateBatch;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.combat.live.CoopCombatNetCodec.ProjectileHit;
import coop.combat.live.CoopCombatNetCodec.ProjectileHitBatch;
import coop.combat.live.CoopCombatNetCodec.ProjectileSpawn;
import coop.combat.live.CoopCombatNetCodec.ProjectileSpawnBatch;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.combat.live.CoopCombatNetCodec.ShipStateBatch;
import coop.combat.live.CoopCombatNetCodec.ShipStateSample;
import coop.combat.live.CoopCombatNetCodec.SlotWeapon;
import coop.combat.live.CoopCombatNetCodec.TimeFlow;
import coop.pvp.CoopPvpResult;
import coop.net.CoopMessages;
import coop.combat.CoopAllyDeployFilter;
import coop.combat.CoopReinforcement;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;
import org.lwjgl.util.vector.Vector2f;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Joining partner's real-time puppet combat client. Runs inside an isolated Starsector
 * {@link CombatEngineAPI}, captures live piloting inputs ({@link CoopCombatInputCapture}) at up to
 * 60 Hz over UDP, and mirrors every ship, fighter, shield, armor cell, flux bar, ship system,
 * turret, ballistic/energy projectile, guided missile, beam, explosion, and combat pause directly
 * from the authoritative combat host.
 */
public final class CoopLiveCombatClient {

    private static final long INPUT_INTERVAL_MILLIS = 16L; // ~60 Hz live input stream
    private static final String PUPPET_IMMUNITY_ID = "coop_live_puppet_immunity";
    /**
     * The hull damage multiplier a projected hull gets instead of a clean zero.
     *
     * <p>Zero immunity is not free: {@code Ship.isHullDamageable()} is literally
     * {@code getHullDamageTakenMult().getModifiedValue() > 0f} ({@code starfarer_obf.jar},
     * {@code Ship.isHullDamageable} at offset 0), and {@code Ship.isTargetable()} opens with
     * "not hull-damageable → not targetable" (offset 15). Every puppet was therefore untargetable in
     * vanilla: the pilot's target key press was dropped by {@code CombatState.processInput} (offsets
     * 3532-3541) before it ever reached {@code setShipTarget}, which is the 0.5.4 report ("only my
     * own summoned ships can be picked") and the reason the 0.5.3 log holds 66 weapon-group lines and
     * not one target line.
     *
     * <p>A hair of hull damage keeps the hull targetable while staying invisible in play: armour,
     * shield and EMP taken multipliers are still exactly zero, so nothing reaches the hull through
     * them, and the hull's hit points are re-written from the authority's stream on every state
     * sample ({@code applyShipStates}) — a local chip cannot accumulate. Deaths still come from the
     * stream plus {@link #applyPuppetDeathOnce}, which lifts this key before it deals its damage.
     */
    static final float PUPPET_HULL_DAMAGE_EPSILON = 1e-5f;
    /**
     * Stat keys for replicated time flow. Both are removed and re-written every state frame (see
     * {@link CoopTimeFlow}), so the product is always the authority's number and never a sum of the
     * two sides' own effects.
     */
    private static final String ENGINE_TIME_KEY = "coop_engine_time";
    private static final String PUPPET_TIME_KEY = "coop_timeflow";
    private static final String HUD_STATUS_KEY = "coop_live_combat_status";
    /**
     * Floor for a projected hull's CR at instantiation. Vanilla's default deployment threshold is 10%
     * ({@code noDeployCRPercent}); a hull that instantiates below it is penalised as a ship fielded
     * far under strength. The authority's real CR overwrites this immediately after the spawn.
     */
    private static final float MIN_DEPLOYABLE_CR = 0.1f;
    // The observer camera's zoom levels and rect arithmetic live in CoopObserverCamera: viewMult is
    // world units per screen pixel and vanilla derives it from the rect width, so the two have to be
    // written as one `set(...)` call (see the class comment there).

    private static final class ShipInterpTarget {
        float x, y, vx, vy, facing, angVel;
        long receivedAtMillis;
    }

    private static final ShipAIPlugin DUMMY_SHIP_AI = new ShipAIPlugin() {
        private final ShipwideAIFlags flags = new ShipwideAIFlags();
        private final ShipAIConfig cfg = new ShipAIConfig();
        @Override public void setDoNotFireDelay(float amount) {}
        @Override public void forceCircumstanceEvaluation() {}
        @Override public void advance(float amount) {}
        @Override public boolean needsRefit() { return false; }
        @Override public ShipwideAIFlags getAIFlags() { return flags; }
        @Override public void cancelCurrentManeuver() {}
        @Override public ShipAIConfig getConfig() { return cfg; }
    };

    private static final MissileAIPlugin DUMMY_MISSILE_AI = amount -> {};

    private final CoopLiveCombatSession session;
    private final CoopLiveCombatAuthority.Transport transport;
    private final String localDisplayName;
    private final CoopCombatInputCapture inputCapture = new CoopCombatInputCapture();
    private final CoopCombatBeamRenderer beamRenderer = new CoopCombatBeamRenderer();

    /** How often the arena says whether ship states are still arriving. */
    private static final long HEALTH_INTERVAL_MILLIS = 5_000L;
    /** A state gap longer than this reads as a stalled stream, not a hitch. */
    private static final long STATE_STALL_MILLIS = 3_000L;
    /**
     * A single puppet with no sample for this long, while the stream itself is healthy, is no longer
     * in the authority's engine: its removal event was lost. Reaped instead of left frozen.
     */
    private static final long STALE_PUPPET_MILLIS = 6_000L;

    private boolean arenaInitialized;
    /** R5: the duel's battle-end hold has been applied to this arena's engine. */
    private boolean pvpDoNotEndApplied;
    /**
     * R11: while the sandbox panel is open the pilot is typing into it, not flying. A neutral packet
     * is still sent every interval so the authority's remote-pilot AI does not time the seat out and
     * fall back to vanilla AI - the hull coasts, the seat stays.
     */
    private boolean inputSuppressed;
    /** First streamed ship and the first-frame stamp: the two numbers a stuck-arena log needs. */
    private boolean firstSpawnLogged;
    private boolean noSpawnWarned;
    /** One line per arena when the authority never gave us a seat — the observer story, told once. */
    private boolean noSeatLogged;
    /** How long after the arena opens to keep quiet about a missing seat (the INIT may still follow). */
    private static final long NO_SEAT_LOG_AFTER_MILLIS = 2_000L;
    private long arenaStartedAtMillis;
    private long nextInputAtMillis;
    /** Null means "unknown": the arena then only warns, it never leaves on its own. */
    private java.util.function.BooleanSupplier linkAliveCheck;
    private boolean abandonedForDeadLink;
    /** A dead link plus this much silence means the battle on the other side is gone for good. */
    private static final long DEAD_LINK_ABANDON_MILLIS = 8_000L;

    /** Stream health: the last ship-state batch, and when we last said something about it. */
    private long lastStateBatchAtMillis;
    private long nextHealthAtMillis;
    private boolean stateStallWarned;
    private int lastStateTickSeq = -1;
    private int lastMissileTickSeq = -1;
    private int lastBeamTickSeq = -1;
    /** The engine-wide time ratio this arena currently carries, for the log and for release. */
    private float appliedEngineTimeRatio = 1f;

    /** Shots this client's own hull put into its engine, and the authority's shots it received. */
    private final CoopFireRateProbe localFireProbe = new CoopFireRateProbe();
    private int authorityShotsThisWindow;

    private final Map<Integer, ShipAPI> shipsByNetId = new HashMap<>();
    private final Map<Integer, ShipInterpTarget> interpTargets = new HashMap<>();

    /**
     * R11.2: the puppet a net id names, or null. The sandbox reads it to point an observer's camera
     * at a hull the panel lists by net id - the client's own map is the only place a guest can
     * resolve that id to a {@code ShipAPI}.
     */
    public ShipAPI shipOfNetId(int netId) {
        return netId <= 0 ? null : shipsByNetId.get(netId);
    }
    /**
     * Every spawn frame this arena has been told about, and whether the puppet actually exists -
     * see {@link CoopSpawnLedger}. A spawn is announced once, so a creation that fails (null fleet
     * manager, unbuildable variant, null from the engine) used to cost that hull the whole battle
     * with nothing in the log: enemy hulls would simply never appear, or appear and never move
     * because their state samples were dropped for a netId the client did not know.
     */
    private final CoopSpawnLedger spawns = new CoopSpawnLedger();
    /** Last reason a spawn failed, printed once per netId so a stubborn hull is one line, not a flood. */
    private final Set<Integer> spawnFailureLogged = new HashSet<>();
    /**
     * R9.1: module frames held because their parent station has not arrived yet, keyed by the module's
     * own netId. Cleared per arena. The ledger holds the same frames out of its retry path (see
     * {@link CoopSpawnLedger#defer}), so a module is not built as a stray hull while it waits.
     */
    private final Map<Integer, CoopSpawnPlan.PendingModule> pendingModules = new HashMap<>();
    /** Per parent netId: child-module indices already bound to a streamed module frame. */
    private final Map<Integer, Set<Integer>> claimedChildModules = new HashMap<>();
    /** One line per arena when the engine's own station deployment supplied the modules. */
    private boolean moduleAttachLogged;
    /** One line per module built without its parent, so a stray hull always has a reason in the log. */
    private final Set<Integer> moduleFallbackLogged = new HashSet<>();
    /** One line per fighter that had to keep the wing shape; see {@link #spawnSingleFighterCraft}. */
    private final Set<Integer> fighterWingFallbackLogged = new HashSet<>();
    /** NetIds whose state samples arrived with no puppet and no spawn frame: only a replay fixes those. */
    private boolean replayWarned;
    /** One line per arena if the engine and the stream ever disagree about a hull's side. */
    private boolean ownerMismatchLogged;
    private final Map<Integer, DamagingProjectileAPI> projectilesById = new HashMap<>();
    /**
     * Projectiles stopped on the surface they are about to cross, waiting for the authority's hit
     * packet (see {@link CoopProjectileImpact}). Visual only: the client's shots carry no damage.
     */
    private final CoopProjectileImpact.Holds projectileHolds = new CoopProjectileImpact.Holds();
    /** Engine of the frame in progress; the state-flag backstop needs it without a frame argument. */
    private transient CombatEngineAPI currentEngine;
    /** NetIds already shown dying, so a repeated DEAD/HULK sample cannot re-explode a wreck. */
    private final Set<Integer> deathVisualApplied = new HashSet<>();
    /**
     * Ownership of every streamed hull, straight from {@code ShipSpawn}: the observer camera follows
     * the player's own ships and nothing else. Kept for the whole battle (a netId is never reused),
     * so a hull that dies still answers "whose was it" instead of flipping the fallback on.
     */
    private final Map<Integer, String> ownerPlayerIdByNetId = new HashMap<>();
    private final Map<Integer, Integer> teamByNetId = new HashMap<>();
    /** Observer camera: the own hull it follows; {@link CoopObserverFocus#OVERVIEW} = wide shot. */
    private int observerFocusNetId = CoopObserverFocus.OVERVIEW;
    /** Edge latch for the observer's focus keys, polled as a backstop for events the game ate. */
    private boolean prevObserverFocusKeyDown;
    /** The same latch for {@code [}: the cycle has a direction back too. */
    private boolean prevObserverFocusPrevDown;
    /** The key behind the last focus step, so the log line names what the observer actually pressed. */
    private int lastObserverFocusKey;
    /** One line per arena when the co-op client takes the viewport: proves the mode reached the camera. */
    private boolean observerCameraLogged;
    /** Whether the viewport is under the observer camera's external control right now. */
    private boolean observerViewportHeld;
    /**
     * The focus the last camera log line described. {@code Integer.MIN_VALUE} = nothing logged yet, so
     * the first frame reports where the camera went even before the first key press.
     */
    private int observerCameraFocusLogged = Integer.MIN_VALUE;
    /** Set by a focus press, cleared by the frame that shows and logs its camera. */
    private boolean observerFocusNoticePending;
    /** A viewport that refuses the camera is worth one WARN per arena, not one per frame. */
    private boolean observerCameraRefusedWarned;
    /** One line per arena naming the hull vanilla thinks the observer is flying. */
    private boolean observerShipBindingLogged;
    /** Starter/marker hulls the stream does not know, removed once they actually deploy. */
    private int starterMarkersSwept;
    /** How long after the arena opens to keep looking for the delayed marker deployment. */
    private static final long STARTER_MARKER_SWEEP_MILLIS = 15_000L;
    /** The seat this client last flew, so a switch is reported exactly once (event or spawn path). */
    private int appliedSeatNetId = -1;

    // ---- R12: reinforcement of a one-hull join ---------------------------------------------------

    /** How long a request may stay unanswered before its hull can be offered again. */
    private static final long REINFORCE_VERDICT_WAIT_MILLIS = 4_000L;
    /** How often the arena looks for a hull this engine deployed on its own. */
    private static final long REINFORCE_SCAN_MILLIS = 1_000L;
    /** One press, one request: the F5 key repeats every frame while held. */
    private static final long REINFORCE_PRESS_COOLDOWN_MILLIS = 400L;
    /**
     * The arena's own dummy/marker hulls exist in the first frames; a hull the player's engine
     * deploys on this side later is what "call reinforcements" looks like in a puppet arena. Hulls
     * already present during this grace window are arena furniture and never become a request.
     */
    private static final long REINFORCE_LOCAL_DEPLOY_GRACE_MILLIS = 4_000L;
    /** What a request sent for a campaign hull remembers until the verdict names it in another id space. */
    private record InFlight(String hullId, long atMillis) {
    }
    /** {@code campaign memberId -> the request that went out}; released by the authority's verdict. */
    private final Map<String, InFlight> reinforcementInFlight = new LinkedHashMap<>();
    /**
     * Campaign members already in this fight (a granted reinforcement, or a hull the authority
     * said was already present). Skipped when the player asks for "the next hull", so repeated
     * presses walk the fleet instead of re-offering a ship that is already there. The verdict names
     * an authority mirror id, so the client also settles the campaign id whose request was in
     * flight for that hull.
     */
    private final Set<String> reinforcementSettled = new HashSet<>();
    /** Local (unstreamed) arena hulls already turned into a request, by ship identity. */
    private final Set<ShipAPI> localDeployHandled =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Local arena hulls that were already there before the player could have called reinforcements. */
    private final Set<ShipAPI> localDeployArenaFurniture =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** First combat frame's clock, for the local-deploy grace window. */
    private long firstFrameAtMillis = -1L;
    /** Test seam: a roster injected instead of reading the campaign fleet. */
    private java.util.function.Supplier<List<CoopReinforcement.Candidate>> reinforcementRosterSource;
    /** NetIds whose mid-battle spawn was already logged once. */
    private final Set<Integer> midBattleSpawnsLogged = new LinkedHashSet<>();
    private long nextReinforceScanAtMillis;
    private long nextReinforcePressAtMillis;
    /** Ghost culls this battle: proves in a log that vanished ships are removed, not just hidden. */
    private int removedShipCount;
    private int reportedRemovedShipCount;
    /** Duplicate-hull refusals already reported, so the health tick says each one once. */
    private int reportedDuplicateHulls;
    /** One line per battle when the piloted hull's arena lock is lifted (the 0.4.1 lock report). */
    private boolean unlockLogged;

    /** One line per arena when the capture takes RMB away from vanilla (the shield-key claim). */
    private boolean rmbClaimLogged;

    public CoopLiveCombatClient(CoopLiveCombatSession session,
                                CoopLiveCombatAuthority.Transport transport,
                                String localDisplayName) {
        this.session = Objects.requireNonNull(session, "session");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.localDisplayName = localDisplayName == null || localDisplayName.isBlank()
                ? "Partner" : localDisplayName.trim();
        // The pilot's target is replicated as a net id: the capture reads vanilla's own selection off
        // the flown hull and this map is what turns the hull back into an id.
        this.inputCapture.setTargetNetIdLookup(this::netIdOfPuppet);
        // ... and when vanilla refuses the hull the pilot pointed at (a wreck, a piece, a modded
        // hull that reports itself untargetable) the mod picks the hull itself, out of the same map.
        this.inputCapture.setCursorHullLookup(this::hullUnderCursor);
    }

    /**
     * The hull under a world-space point, for the pilot's own target pick: the nearest live puppet
     * whose cursor box holds the point, or null.
     *
     * <p>This is vanilla's rule without vanilla's veto — {@code CombatState.processInput} takes the
     * ship under the cursor inside its collision radius plus 120 units and then refuses it when
     * {@code isTargetable()} says no. Here the veto is {@link CoopPilotTarget#canTakeAsTarget}: any
     * live hull the arena can name, whatever side it is on — own, enemy, neutral or ally — which is
     * exactly what the 0.5.4 report asked for ("only my own summoned ships" was the bug, not the
     * rule).
     */
    private ShipAPI hullUnderCursor(float worldX, float worldY) {
        ShipAPI best = null;
        float bestDistance = Float.MAX_VALUE;
        for (Map.Entry<Integer, ShipAPI> e : shipsByNetId.entrySet()) {
            ShipAPI ship = e.getValue();
            if (ship == null) {
                continue;
            }
            try {
                Integer netId = e.getKey();
                if (!CoopPilotTarget.canTakeAsTarget(netId != null && netId > 0,
                        ship.isAlive(), ship.isHulk())) {
                    continue;
                }
                Vector2f loc = ship.getLocation();
                if (loc == null) {
                    continue;
                }
                float dx = loc.x - worldX;
                float dy = loc.y - worldY;
                float distance = (float) Math.sqrt(dx * dx + dy * dy);
                if (!CoopPilotTarget.cursorHits(distance, ship.getCollisionRadius())) {
                    continue;
                }
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = ship;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A hull that cannot answer the cursor is not the one under it.
            }
        }
        return best;
    }

    /** The net id of a hull in this arena, or 0 when it is not one of the puppets. */
    private int netIdOfPuppet(ShipAPI ship) {
        if (ship == null) {
            return 0;
        }
        for (Map.Entry<Integer, ShipAPI> e : shipsByNetId.entrySet()) {
            if (e.getValue() == ship) {
                return e.getKey() == null ? 0 : e.getKey();
            }
        }
        return 0;
    }

    /**
     * Told by the pump whether the socket is up. Without it a stalled arena could not tell "the
     * partner paused" (link up, states stop) from "the link died" (nothing will come back).
     */
    public void setLinkAliveCheck(java.util.function.BooleanSupplier check) {
        this.linkAliveCheck = check;
    }

    public void onFrame(CombatEngineAPI engine, float dt, List<InputEventAPI> events, long nowMillis) {
        if (engine == null || session.role() != CoopLiveCombatSession.Role.CLIENT) {
            return;
        }
        try {
            currentEngine = engine;
            if (firstFrameAtMillis < 0L) {
                firstFrameAtMillis = nowMillis;
            }
            if (!arenaInitialized) {
                initPuppetArena(engine);
            }
            // R5: a duel's arena must stay up until the player has read the verdict. Vanilla would end
            // the battle the moment the local ship dies, which is exactly half of every duel's ending;
            // the authority's PVP_RESULT and this arena's own exit path own that decision instead.
            if (session.isPvpBattle() && !pvpDoNotEndApplied) {
                pvpDoNotEndApplied = true;
                try {
                    engine.setDoNotEndCombat(true);
                } catch (RuntimeException | LinkageError ignored) {
                    // An engine that refuses the hold still exits on the streamed verdict.
                }
            }

            // 1. Spawn any newly arrived ships/fighters/modules, and retry the ones the engine refused.
            //    R9.1: the whole batch is drained first and ordered parents-before-modules, so a module
            //    frame can bind to the station the same frame created instead of waiting for the next.
            //    The ledger is told whether this arena has a seat yet: without a seat the session
            //    buffers frames, so a duplicate here is the buffer being applied, not a redelivery.
            spawns.setPreSeat(session.pilotedShipNetId() <= 0);
            List<ShipSpawn> arrived = new ArrayList<>();
            ShipSpawn sp;
            while ((sp = session.pollSpawn()) != null) {
                if (spawns.accept(sp, nowMillis) == CoopSpawnLedger.Decision.CREATE) {
                    arrived.add(sp);
                }
            }
            boolean midBattle = nowMillis - firstFrameAtMillis > 2_000L;
            for (ShipSpawn frame : CoopSpawnPlan.creationOrder(arrived)) {
                createPuppet(engine, frame, nowMillis);
                if (midBattle && shipsByNetId.containsKey(frame.netId())
                        && midBattleSpawnsLogged.add(frame.netId())) {
                    // A hull that entered the battle after the initial deploy (a reinforcement
                    // called by the player on the authority side). One line per hull, with the same
                    // identity the authority's discovery line carries, so a live run can line the
                    // two logs up.
                    CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: mid-battle hull netId="
                            + frame.netId() + " member=" + orUnknownForLog(frame.fleetMemberId())
                            + " hull=" + orUnknownForLog(frame.hullId())
                            + " name=\"" + frame.shipName() + "\" owner=" + frame.owner()
                            + " side=" + teamByNetId.get(frame.netId()));
                }
            }
            flushPendingModules(engine, nowMillis);
            retryRefusedSpawns(engine, nowMillis);
            requestSpawnReplay(nowMillis);
            noteEmptyArena(engine, nowMillis);
            // The seat is decided on the authority's side; if it never arrived, say so once with
            // the seat the session actually holds instead of silently showing an arena the player
            // cannot control.
            noteNoSeatOnce(nowMillis);
            // R12: a player who joined with one hull can ask for the next one of their fleet. The
            // press and a hull this engine deployed on its own both become one request to the
            // authority; neither is ever simulated as "real" on this screen alone.
            tickReinforcement(engine, events, nowMillis);

            // 2. Apply latest authoritative ship states
            ShipStateBatch batch;
            while ((batch = session.pollState()) != null) {
                if (batch.tickSeq() >= lastStateTickSeq || (lastStateTickSeq - batch.tickSeq()) > 5000) {
                    lastStateTickSeq = batch.tickSeq();
                    lastStateBatchAtMillis = nowMillis;
                    applyShipStates(batch, nowMillis);
                }
            }
            noteStreamHealth(engine, nowMillis);

            // 3. Smoothly interpolate ship kinematics every render frame
            advanceInterpolation(dt, nowMillis);

            // 4. Apply delta-compressed armor grid damage
            ArmorDelta delta;
            while ((delta = session.pollArmorDelta()) != null) {
                applyArmorDelta(delta);
            }

            // 5. Spawn/remove projectiles & update guided missiles
            ProjectileSpawnBatch pSpawns;
            while ((pSpawns = session.pollProjSpawns()) != null) {
                applyProjSpawns(engine, pSpawns);
            }
            ProjectileHitBatch pHits;
            while ((pHits = session.pollProjHits()) != null) {
                applyProjHits(engine, pHits);
            }
            MissileStateBatch mBatch;
            while ((mBatch = session.pollMissiles()) != null) {
                if (mBatch.tickSeq() >= lastMissileTickSeq || (lastMissileTickSeq - mBatch.tickSeq()) > 5000) {
                    lastMissileTickSeq = mBatch.tickSeq();
                    applyMissiles(mBatch);
                }
            }
            // 5b. A shot that has reached a shield/hull stops there: the hit packet is one round
            // trip behind, and until it lands the projectile is pure visual with no collision at
            // all, so without this it is drawn flying through the ship before it disappears.
            holdProjectilesAtPredictedImpact(dt, nowMillis);

            // 6. Update synchronized beams
            BeamStateBatch bBatch;
            while ((bBatch = session.pollBeams()) != null) {
                if (bBatch.tickSeq() >= lastBeamTickSeq || (lastBeamTickSeq - bBatch.tickSeq()) > 5000) {
                    lastBeamTickSeq = bBatch.tickSeq();
                    beamRenderer.setBeams(bBatch.beams(), nowMillis);
                }
            }

            // 7. Apply reliable combat events (deaths, EMP arcs, explosions, pilot switch, pause, end)
            CombatEvent ev;
            while ((ev = session.pollClientEvent()) != null) {
                if (applyCombatEvent(engine, ev)) {
                    return; // COMBAT_END triggered exit
                }
            }

            // 8. Ensure camera/HUD stays attached to our piloted ship and suppress local physics fire
            boolean observer = session.isObserverClient();
            ShipAPI piloted = observer ? null : shipsByNetId.get(session.pilotedShipNetId());
            if (observer || piloted == null) {
                // Two ways to end up with no hull to fly, and both need the same camera work: the
                // arena was opened as an observer (AI-ally mode), or it is a pilot arena whose seat
                // has not streamed in yet (a seat-less INIT before the authority's late seat). The
                // 0.4.3 report - "F8 does not switch the camera in AI-ally mode" - was the second
                // case as much as the first: only the observer flag used to reach this branch, so a
                // seat-less arena showed the battle with no camera control and no focus key at all.
                applyObserverCamera(engine, events, observer);
            } else {
                releaseObserverCamera(engine);
                if (engine.getPlayerShip() != piloted) {
                    try {
                        engine.setPlayerShipExternal(piloted);
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                }
                // The hull is a projection, not a deployment: vanilla locks a crew-less FleetMember's
                // controls at instantiation and CombatState then answers every key with "the ship is
                // not ready for battle, controls are locked". Unlocking and blocking only the weapon
                // commands leaves a working cockpit whose shots stay the authority's business.
                keepPilotCockpit(piloted);
                // A seat change is invisible from the cockpit unless it says so: one notice, one log,
                // and the log names whether the engine really took the new hull as the player ship.
                notePilotSeatApplied(engine, piloted);
            }
            suppressLocalAutonomy();
            // Fire-rate diagnosis: the shots this arena's engine produced for the hull the player
            // flies. A streamed shot arrives with zero damage and is skipped, so a non-zero count
            // here means the local hull fired on its own — the double fire a report would see.
            if (piloted != null) {
                try {
                    localFireProbe.sample(engine.getProjectiles(), piloted, true);
                } catch (RuntimeException | LinkageError ignored) {
                    // A projectile list that cannot be read is one missing sample, not a bad frame.
                }
            }

            // 9. Capture live piloting input and send over UDP (~60 Hz). An observer sends none:
            // its fleet is flown by the AI on the authority's side, and its arena is a camera.
            if (!observer) {
                CoopCombatInputCapture.CaptureResult cap = inputCapture.capture(
                        engine, session.battleId(), piloted, session.pilotedShipNetId(), events, nowMillis);
                if (cap.shipSwitchDelta() != 0) {
                    int switchDelta = cap.shipSwitchDelta();
                    transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                            CoopCombatNetCodec.encodeEvent(new CombatEvent(
                                    session.battleId(), CoopCombatNetCodec.EVT_PILOT_SWITCH,
                                    switchDelta, 1, 0f, 0f, 0f, 0f, 0f, "")));
                    CoopLog.info(CoopLiveCombatClient.class, "Coop pilot switch: sent"
                            + " EVT_PILOT_SWITCH delta=" + switchDelta + " for seat netId="
                            + session.pilotedShipNetId() + "; the authority answers with the hull it"
                            + " seats us in");
                }
                if (cap.pauseTogglePressed()) {
                    boolean wantPause = !engine.isPaused();
                    transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                            CoopCombatNetCodec.encodeEvent(new CombatEvent(
                                    session.battleId(), CoopCombatNetCodec.EVT_PAUSE,
                                    wantPause ? 1 : 0, 0, 0f, 0f, 0f, 0f, 0f, localDisplayName)));
                }
                // No piloted ship yet (the arena can start before the partner's fleets stream in)
                // means there is nothing to steer: sending empty 60 Hz packets used to refresh the
                // authority's "partner is alive" clock, which kept CoopRemotePilotShipAI from falling
                // back to the vanilla AI - so nobody controlled the ship at all.
                if (piloted != null && nowMillis >= nextInputAtMillis) {
                    nextInputAtMillis = nowMillis + INPUT_INTERVAL_MILLIS;
                    PilotInput packet = cap.input();
                    if (inputSuppressed) {
                        // No commands, no fire: the panel owns the keys this frame. The target is not
                        // a key - it is the selection the pilot already made - so it rides along
                        // instead of being cleared behind his back.
                        packet = new PilotInput(packet.battleId(), packet.seq() + 1,
                                packet.shipNetId(), 0, packet.mouseX(), packet.mouseY(), 0, 0,
                                packet.targetNetId());
                    }
                    transport.sendUdp(CoopMessages.Type.COMBAT_INPUT,
                            CoopCombatNetCodec.encodeInput(packet), nowMillis);
                }
            }

            // 10. Crisp native status banner at bottom-left of Combat HUD
            renderHudStatus(engine, piloted);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class, "Coop live combat client frame error", ex);
        }
    }

    /**
     * Runs before vanilla's core controls: the engine's combat map calls every plugin's
     * {@code processInputPreCoreControls} ahead of {@code CombatState.controlPlayerShip}.
     *
     * <p>A shielded pilot hull's RMB is the co-op shield key, so vanilla's own local toggle must not
     * also fire on it. One press has to mean one flip, and the flip has to reach the authority —
     * that is the whole 0.4.2 "the shield does not come up" report. Consuming the event here also
     * keeps the click out of {@code CombatState}'s command path entirely, which the frame-order
     * backstop in {@link CoopPilotCockpit#localBlockedCommands()} then only has to mop up.
     */
    public void preCoreInput(List<InputEventAPI> events) {
        try {
            if (session.role() != CoopLiveCombatSession.Role.CLIENT || events == null || events.isEmpty()) {
                return;
            }
            // The switch key is queued first, for every client mode: a pilot forwards the press to
            // the authority, an observer steps its camera with it, and a client that has no seat yet
            // still needs the press to ask for one. Passing a null hull is deliberate - the capture
            // records the key and has no shield to claim.
            int seat = session.pilotedShipNetId();
            ShipAPI piloted = session.isObserverClient() || seat <= 0 ? null : shipsByNetId.get(seat);
            CombatUIAPI ui = currentEngine == null ? null : currentEngine.getCombatUI();
            boolean inCommandUi = ui != null
                    && (ui.isShowingCommandUI() || ui.isShowingDeploymentDialog());
            if (inputCapture.preCoreInput(piloted, events, inCommandUi) && !rmbClaimLogged) {
                rmbClaimLogged = true;
                CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: the shield key belongs to"
                        + " the co-op cockpit - vanilla's local RMB toggle is taken off the piloted"
                        + " hull, so one click is one shield flip on the authority's copy");
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class,
                    "Coop could not claim the shield key of the piloted hull", ex);
        }
    }

    /**
     * R11: true while the sandbox panel owns the keys. The pilot's input stream still ticks with a
     * neutral packet, so the seat is kept and the hull coasts instead of being handed to the AI.
     */
    public void setInputSuppressed(boolean value) {
        inputSuppressed = value;
    }

    public boolean isInputSuppressed() {
        return inputSuppressed;
    }

    public void forceExit(CombatEngineAPI engine) {
        if (engine != null) {
            try {
                engine.setDoNotEndCombat(false);
                engine.endCombat(0f);
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        resetState();
    }

    public void resetState() {
        // Before the engine reference goes away: a replicated global time flow must not outlive the
        // arena it belongs to (a leftover coop_engine_time would slow the client's next battle).
        releaseEngineTimeMult();
        arenaInitialized = false;
        pvpDoNotEndApplied = false;
        inputSuppressed = false;
        noSeatLogged = false;
        firstSpawnLogged = false;
        noSpawnWarned = false;
        unlockLogged = false;
        nextInputAtMillis = 0L;
        lastStateTickSeq = -1;
        lastMissileTickSeq = -1;
        lastBeamTickSeq = -1;
        shipsByNetId.clear();
        interpTargets.clear();
        ownerPlayerIdByNetId.clear();
        teamByNetId.clear();
        spawns.clear();
        spawnFailureLogged.clear();
        pendingModules.clear();
        claimedChildModules.clear();
        moduleAttachLogged = false;
        moduleFallbackLogged.clear();
        fighterWingFallbackLogged.clear();
        replayWarned = false;
        ownerMismatchLogged = false;
        observerFocusNetId = CoopObserverFocus.OVERVIEW;
        prevObserverFocusKeyDown = false;
        prevObserverFocusPrevDown = false;
        lastObserverFocusKey = 0;
        observerCameraLogged = false;
        observerViewportHeld = false;
        observerCameraFocusLogged = Integer.MIN_VALUE;
        observerFocusNoticePending = false;
        observerCameraRefusedWarned = false;
        observerShipBindingLogged = false;
        starterMarkersSwept = 0;
        appliedSeatNetId = -1;
        reinforcementInFlight.clear();
        reinforcementSettled.clear();
        localDeployHandled.clear();
        localDeployArenaFurniture.clear();
        firstFrameAtMillis = -1L;
        midBattleSpawnsLogged.clear();
        nextReinforceScanAtMillis = 0L;
        nextReinforcePressAtMillis = 0L;
        projectilesById.clear();
        projectileHolds.clear();
        deathVisualApplied.clear();
        currentEngine = null;
        removedShipCount = 0;
        reportedRemovedShipCount = 0;
        reportedDuplicateHulls = 0;
        inputCapture.reset();
        rmbClaimLogged = false;
        beamRenderer.clear();
    }

    private void initPuppetArena(CombatEngineAPI engine) {
        arenaInitialized = true;
        arenaStartedAtMillis = System.currentTimeMillis();
        engine.setDoNotEndCombat(true);
        try {
            CombatFleetManagerAPI fm0 = engine.getFleetManager(0);
            CombatFleetManagerAPI fm1 = engine.getFleetManager(1);
            if (fm0 != null) fm0.setSuppressDeploymentMessages(true);
            if (fm1 != null) fm1.setSuppressDeploymentMessages(true);
        } catch (RuntimeException | LinkageError ignored) {
        }
        // Remove the temporary starter dummy ships created only to enter CombatEngineAPI
        List<ShipAPI> initialShips = engine.getShips();
        int removedMarkers = 0;
        if (initialShips != null) {
            for (ShipAPI dummy : List.copyOf(initialShips)) {
                if (dummy != null && !shipsByNetId.containsValue(dummy)) {
                    try {
                        engine.removeEntity(dummy);
                        removedMarkers++;
                    } catch (RuntimeException | LinkageError ignored) {
                        // A marker the engine refuses to remove is cosmetic; the streamed ships still
                        // arrive and the camera follows the piloted one.
                    }
                }
            }
        }
        CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena initialised: removed "
                + removedMarkers + " marker ship(s); awaiting streamed spawns");
        // Say what the mode is before the player concludes it is broken: this arena is a pilot's
        // seat, not a command chair, and vanilla's command points never exist here. An observer is
        // not a broken pilot seat either - it is the mode the authority asked for.
        try {
            String notice;
            if (session.isObserverClient()) {
                notice = coop.ui.CoopUiLang.tr(
                        "Observer: you are watching the battle. Your fleet is fighting under AI command."
                                + " [X] (or [F8]) switches the camera between your ships.",
                        "Наблюдатель: ты смотришь бой. Твоим флотом командует ИИ."
                                + " [X] (или [F8]) переключает камеру между твоими кораблями.");
            } else {
                notice = coop.ui.CoopUiLang.tr(
                        "Live co-op battle: you fly your own ship. There are no command points here -"
                                + " the battle is commanded on the other side."
                                + " [F5] calls in the next ship of your own fleet.",
                        "Живой кооп-бой: вы пилотируете свой корабль. Очков командывания здесь нет —"
                                + " боем командует другая сторона."
                                + " [F5] вызывает следующий корабль вашего флота.");
            }
            coop.ui.CoopHudNotice.show(notice);
            coop.ui.CoopFeed.post(notice, null, coop.ui.CoopFeed.Severity.IMPORTANT);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class, "Coop could not announce the puppet arena", ex);
        }
        engine.addLayeredRenderingPlugin(beamRenderer);
    }

    /**
     * R12: the client half of mid-battle reinforcement.
     *
     * <p>Two ways the player can ask for another hull, both ending in the same request to the
     * authority:
     *
     * <ol>
     *   <li><b>F5</b> - "send my next hull in". One press, one hull: repeated presses walk the
     *       deployable hulls of this player's campaign fleet, skipping any already in the fight or
     *       waiting for a verdict.</li>
     *   <li><b>A hull this engine deployed on its own.</b> The arena has no reserves by design, but
     *       a mod or a future path could still put one of this player's ships into it; such a hull
     *       exists only on this screen, so it is turned into a request instead of being believed.
     *       Detected once a second, never removed from the engine - the same stance the authority
     *       takes on a duplicate.</li>
     * </ol>
     *
     * <p>An observer's fleet is AI-flown and a duel is two hulls by definition, so neither has a
     * reinforcement to ask for.
     */
    private void tickReinforcement(CombatEngineAPI engine, List<InputEventAPI> events,
                                   long nowMillis) {
        if (session.isObserverClient() || session.isPvpBattle() || session.isSandboxBattle()) {
            return;
        }
        // A verdict that never arrived (a dead link, an authority that ended) must not lock the
        // key forever: after the wait the hull may be offered again, and the reliable transport
        // has already had its chance to redeliver the request.
        if (!reinforcementInFlight.isEmpty()) {
            List<String> expired = new ArrayList<>();
            for (Map.Entry<String, InFlight> entry : reinforcementInFlight.entrySet()) {
                if (nowMillis - entry.getValue().atMillis() >= REINFORCE_VERDICT_WAIT_MILLIS) {
                    expired.add(entry.getKey());
                }
            }
            for (String memberId : expired) {
                reinforcementInFlight.remove(memberId);
            }
        }
        boolean pressed = false;
        if (events != null) {
            for (InputEventAPI event : events) {
                if (event == null || event.isConsumed() || !event.isKeyDownEvent()) {
                    continue;
                }
                if (event.getEventValue() == Keyboard.KEY_F5) {
                    pressed = true;
                    break;
                }
            }
        }
        if (pressed && nowMillis >= nextReinforcePressAtMillis) {
            nextReinforcePressAtMillis = nowMillis + REINFORCE_PRESS_COOLDOWN_MILLIS;
            requestReinforcement(null, null, "key-F5", nowMillis);
            return;
        }
        if (nowMillis < nextReinforceScanAtMillis) {
            return;
        }
        nextReinforceScanAtMillis = nowMillis + REINFORCE_SCAN_MILLIS;
        List<CoopReinforcement.Candidate> roster = localFleetRoster();
        if (roster.isEmpty()) {
            return;
        }
        boolean insideGrace = nowMillis - firstFrameAtMillis < REINFORCE_LOCAL_DEPLOY_GRACE_MILLIS;
        for (ShipAPI ship : engine.getShips()) {
            if (ship == null || shipsByNetId.containsValue(ship)
                    || localDeployHandled.contains(ship)
                    || localDeployArenaFurniture.contains(ship)) {
                continue;
            }
            // Only a hull on this pilot's own side, and only a real ship: a hostile or a fighter
            // the arena's engine holds is not something this player can reinforce with.
            if (!isLocalOwnCombatHull(ship)) {
                continue;
            }
            if (insideGrace) {
                localDeployArenaFurniture.add(ship);
                continue;
            }
            String memberId = safeFleetMemberId(ship);
            String hullId = hullIdOf(ship);
            String shipName = safeShipName(ship);
            CoopReinforcement.Candidate local = CoopReinforcement.resolveLocalDeploy(
                    memberId, hullId, roster, CoopAllyDeployFilter.configuredMode(),
                    reinforcementInFlight.keySet());
            localDeployHandled.add(ship);
            if (local == null) {
                CoopLog.info(CoopLiveCombatClient.class,
                        "Coop reinforcement: this arena deployed a local hull that has no deployable"
                                + " hull left in your campaign fleet member=" + orUnknownForLog(memberId)
                                + " hull=" + describeReinforceHull(hullId)
                                + " name=\"" + shipName + "\"; not asking the authority");
                continue;
            }
            if (local.live() || reinforcementInFlight.containsKey(local.memberId())) {
                CoopLog.info(CoopLiveCombatClient.class,
                        "Coop reinforcement: local hull in this arena already matches"
                                + " campaign member=" + local.memberId()
                                + " hull=" + describeReinforceHull(local.hullId())
                                + " (arena member=" + orUnknownForLog(memberId)
                                + " hull=" + describeReinforceHull(hullId)
                                + " name=\"" + shipName + "\"); not asking again");
                continue;
            }
            CoopLog.info(CoopLiveCombatClient.class, "Coop reinforcement: this arena deployed"
                    + " member=" + orUnknownForLog(memberId)
                    + " hull=" + describeReinforceHull(hullId)
                    + " name=\"" + shipName + "\" locally; asking the authority for campaign"
                    + " member=" + local.memberId()
                    + " hull=" + describeReinforceHull(local.hullId()));
            requestReinforcement(local.memberId(), local.hullId(), "local-deploy", nowMillis);
            return;
        }
    }

    /** True for a non-fighter hull standing on this pilot's own side that the stream did not create. */
    private static boolean isLocalOwnCombatHull(ShipAPI ship) {
        try {
            if (ship.isFighter() || ship.isDrone() || ship.isStationModule()) {
                return false;
            }
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
        try {
            return ship.getOwner() == 0;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * Sends one reinforcement request, or logs why there is nothing to send. {@code memberId} null
     * means "the next hull of my fleet" (a key press); a named hull is what a local deployment
     * detected.
     */
    private void requestReinforcement(String memberId, String hullId, String source,
                                      long nowMillis) {
        List<CoopReinforcement.Candidate> roster = localFleetRoster();
        CoopReinforcement.Candidate chosen = memberId == null
                ? CoopReinforcement.next(roster, CoopAllyDeployFilter.configuredMode(),
                        reinforcementInFlight.keySet())
                : CoopReinforcement.resolve(memberId, hullId, roster);
        if (chosen == null) {
            CoopLog.info(CoopLiveCombatClient.class, CoopReinforcement.diagnosticLine(
                    memberId, hullId, session.battleId(),
                    CoopReinforcement.State.REFUSED,
                    CoopReinforcement.Reason.NOTHING_TO_SEND) + " source=" + source);
            return;
        }
        if (chosen.live()) {
            CoopLog.info(CoopLiveCombatClient.class, CoopReinforcement.diagnosticLine(
                    chosen.memberId(), chosen.hullId(), session.battleId(),
                    CoopReinforcement.State.ALREADY_PRESENT,
                    CoopReinforcement.Reason.ALREADY_PRESENT) + " source=" + source);
            return;
        }
        if (reinforcementInFlight.containsKey(chosen.memberId())) {
            CoopLog.info(CoopLiveCombatClient.class, CoopReinforcement.diagnosticLine(
                    chosen.memberId(), chosen.hullId(), session.battleId(),
                    CoopReinforcement.State.ALREADY_PRESENT,
                    CoopReinforcement.Reason.ALREADY_REQUESTED) + " source=" + source);
            return;
        }
        reinforcementInFlight.put(chosen.memberId(), new InFlight(chosen.hullId(), nowMillis));
        transport.sendTcp(CoopMessages.Type.COMBAT_REINFORCE,
                CoopReinforcement.Request.requested(
                        session.battleId(), chosen.memberId(), chosen.hullId()).encode());
        CoopLog.info(CoopLiveCombatClient.class, CoopReinforcement.diagnosticLine(
                chosen.memberId(), chosen.hullId(), session.battleId(),
                CoopReinforcement.State.REQUESTED,
                CoopReinforcement.Reason.NONE) + " source=" + source);
    }

    /** The authority's answer to one of this client's requests; releases the in-flight latch. */
    public void noteReinforcementVerdict(CoopReinforcement.Request verdict) {
        if (verdict == null) {
            return;
        }
        // The authority names the hull by its mirror member id; the request was keyed by this
        // player's campaign fleet id. Match the id when it lands, else the one in-flight request
        // for that hull class (one press, one hull).
        String matchedKey = null;
        if (verdict.memberId() != null && reinforcementInFlight.containsKey(verdict.memberId())) {
            matchedKey = verdict.memberId();
        }
        if (matchedKey == null && verdict.hullId() != null && !verdict.hullId().isBlank()) {
            for (Map.Entry<String, InFlight> entry : new ArrayList<>(reinforcementInFlight.entrySet())) {
                if (verdict.hullId().equals(entry.getValue().hullId())) {
                    matchedKey = entry.getKey();
                    break;
                }
            }
        }
        if (matchedKey != null) {
            reinforcementInFlight.remove(matchedKey);
        }
        if (verdict.state() == CoopReinforcement.State.GRANTED
                || verdict.state() == CoopReinforcement.State.ALREADY_PRESENT) {
            // The hull is in the fight now (or was already): the next press must walk past it.
            reinforcementSettled.add(verdict.memberId());
            if (matchedKey != null) {
                reinforcementSettled.add(matchedKey);
            }
        }
    }

    /**
     * This player's own campaign fleet, as reinforcement candidates. Read from the campaign, not
     * from the arena: the arena holds puppets, and the authority's copy of this fleet is the mirror
     * that a request is resolved against. A read that fails yields an empty roster rather than an
     * exception in a combat frame.
     */
    private List<CoopReinforcement.Candidate> localFleetRoster() {
        List<CoopReinforcement.Candidate> roster = new ArrayList<>();
        if (reinforcementRosterSource != null) {
            List<CoopReinforcement.Candidate> injected = reinforcementRosterSource.get();
            return injected == null ? roster : injected;
        }
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = Global.getSector();
            CampaignFleetAPI fleet = sector == null ? null : sector.getPlayerFleet();
            FleetDataAPI data = fleet == null ? null : fleet.getFleetData();
            List<FleetMemberAPI> members = data == null ? null : data.getMembersListCopy();
            if (members == null) {
                return roster;
            }
            List<CoopReinforcement.LiveHull> liveHulls = new ArrayList<>();
            for (ShipSpawn sp : spawns.liveSpawns()) {
                if (sp == null || sp.owner() != 0) {
                    continue;
                }
                liveHulls.add(new CoopReinforcement.LiveHull(sp.fleetMemberId(), sp.hullId(),
                        sp.shipName()));
            }
            for (FleetMemberAPI member : members) {
                if (member == null) {
                    continue;
                }
                String id = safeMemberId(member);
                if (id.isEmpty()) {
                    continue;
                }
                String hullId = safeMemberHullId(member);
                String shipName = safeMemberShipName(member);
                boolean live = CoopReinforcement.isCampaignHullLive(id, hullId, shipName,
                        liveHulls, reinforcementSettled);
                roster.add(new CoopReinforcement.Candidate(id, hullId,
                        safeFlagship(member), safeMothballed(member), safeCivilian(member),
                        live, safeMemberDead(member)));
            }
        } catch (RuntimeException | LinkageError ex) {
            // A campaign fleet we cannot read is an empty roster, not a failed battle frame.
        }
        return roster;
    }

    /** Test seam: drives the reinforcement decision with a fixed campaign roster. */
    void setReinforcementRosterSourceForTest(
            java.util.function.Supplier<List<CoopReinforcement.Candidate>> source) {
        this.reinforcementRosterSource = source;
    }

    private static String safeMemberId(FleetMemberAPI member) {
        try {
            String id = member == null ? null : member.getId();
            return id == null ? "" : id.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String safeMemberHullId(FleetMemberAPI member) {
        try {
            String id = member == null ? null : member.getHullId();
            return id == null ? "" : id.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static boolean safeFlagship(FleetMemberAPI member) {
        try {
            return member != null && member.isFlagship();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static boolean safeMothballed(FleetMemberAPI member) {
        try {
            return member == null || member.isMothballed();
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    private static boolean safeCivilian(FleetMemberAPI member) {
        try {
            return member != null && member.isCivilian();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static boolean safeMemberDead(FleetMemberAPI member) {
        try {
            return member != null && member.getStatus() != null
                    && member.getStatus().getHullFraction() <= 0f;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** The fleet member an arena hull names: its id first, the member object as the fallback. */
    private static String safeFleetMemberId(ShipAPI ship) {
        try {
            String id = ship.getFleetMemberId();
            if (id != null && !id.isBlank()) {
                return id.trim();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // fall through to the member object
        }
        try {
            FleetMemberAPI member = ship.getFleetMember();
            return safeMemberId(member);
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String describeReinforceHull(String hullId) {
        return hullId == null || hullId.isBlank() ? "<unknown>" : hullId;
    }

    private static String orUnknownForLog(String value) {
        return value == null || value.isBlank() ? "<unknown>" : value.trim();
    }

    private static String safeMemberShipName(FleetMemberAPI member) {
        try {
            String name = member == null ? null : member.getShipName();
            return name == null ? "" : name.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * One warning if the arena has been up for ten seconds with nothing streamed into it. The arena
     * can be an empty box for legitimate reasons (a battle that really has no ships left), but ten
     * seconds of silence right after a join is the shape of a broken stream, and the next log should
     * say so in one line instead of leaving the player staring at an empty map.
     */
    private void noteEmptyArena(CombatEngineAPI engine, long nowMillis) {
        if (noSpawnWarned || firstSpawnLogged || !arenaInitialized) {
            return;
        }
        if (nowMillis - arenaStartedAtMillis < 10_000L) {
            return;
        }
        noSpawnWarned = true;
        CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena has received no streamed ships in "
                + (nowMillis - arenaStartedAtMillis) + " ms; the authoritative side may not be streaming");
    }

    /**
     * One line per arena when no pilot seat ever arrived. A seat of zero in the INIT is the authority
     * saying "I have no hull of yours in my engine"; the arena still opens (so the battle is
     * watchable), and without this line the only symptom is a ship that will not answer the
     * keyboard. The seat printed is the one the session holds now, not the first INIT's: a late
     * seat that never reached a spawnable hull has to read as what it is.
     */
    private void noteNoSeatOnce(long nowMillis) {
        if (noSeatLogged || !arenaInitialized) {
            return;
        }
        // An observer is a seat-less arena by design: there is no seat to miss, so the "observer -
        // no seat" warning would report the expected mode as a fault.
        if (session.isObserverClient()) {
            return;
        }
        // "No seat" means "no ship of ours in this arena", not "the seat id is zero": a seat that
        // names a hull the stream never spawns is just as unflyable, and the log has to say so.
        int seat = session.pilotedShipNetId();
        if (seat > 0 && shipsByNetId.containsKey(seat)) {
            return;
        }
        long age = arenaStartedAtMillis <= 0L || nowMillis < arenaStartedAtMillis
                ? -1L : nowMillis - arenaStartedAtMillis;
        if (age >= 0L && age < NO_SEAT_LOG_AFTER_MILLIS) {
            return;
        }
        noSeatLogged = true;
        CoopLog.info(CoopLiveCombatClient.class, "Coop live combat client: observer - no seat"
                + " (seat=" + seat + " at the time of this line, battle=" + session.battleId()
                + ", age=" + (age < 0L ? "unknown" : age + " ms") + ");"
                + " the authority never assigned a ship of this player's mirror fleet");
    }

    /**
     * Says which half of the stream is missing. A frozen puppet arena and a working one look identical
     * in a log without this, and "sync is broken" is the only bug report it produces.
     */
    private void noteStreamHealth(CombatEngineAPI engine, long nowMillis) {
        if (nowMillis < nextHealthAtMillis) {
            return;
        }
        nextHealthAtMillis = nowMillis + HEALTH_INTERVAL_MILLIS;
        int ships = engine.getShips() == null ? 0 : engine.getShips().size();
        int streamed = shipsByNetId.size();
        noteRemovedShips(streamed);
        noteSpawnLedger();
        noteFireRate(engine);
        reapStalePuppets(engine, nowMillis);
        if (arenaStartedAtMillis > 0 && nowMillis - arenaStartedAtMillis < STATE_STALL_MILLIS * 2) {
            return; // the first states cannot have arrived yet; do not cry wolf on frame one
        }
        long age = lastStateBatchAtMillis == 0 ? -1L : nowMillis - lastStateBatchAtMillis;
        boolean linkDown = linkAliveCheck != null && !linkAliveCheck.getAsBoolean();
        if (linkDown && !abandonedForDeadLink
                && (age < 0 ? nowMillis - arenaStartedAtMillis : age) > DEAD_LINK_ABANDON_MILLIS) {
            abandonedForDeadLink = true;
            CoopLog.warn(CoopLiveCombatClient.class,
                    "Coop puppet arena: link is down and no ship states for "
                            + (age < 0 ? "the whole battle" : age + " ms") + "; leaving the arena");
            coop.ui.CoopHudNotice.show(coop.ui.CoopUiLang.tr(
                    "Co-op connection lost: leaving the live battle.",
                    "Связь с напарником потеряна: выходим из боя."), nowMillis);
            forceExit(engine);
            return;
        }
        if (age < 0 || age > STATE_STALL_MILLIS) {
            if (!stateStallWarned) {
                stateStallWarned = true;
                CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: no ship states for "
                        + (age < 0 ? "the whole battle" : age + " ms")
                        + " (ships=" + ships + ", streamed=" + streamed
                        + ", removed=" + removedShipCount
                        + ", lastTickSeq=" + lastStateTickSeq + ")");
            }
            return;
        }
        if (stateStallWarned) {
            stateStallWarned = false;
            CoopLog.info(CoopLiveCombatClient.class,
                    "Coop puppet arena: ship states flowing again (streamed=" + streamed
                            + ", removed=" + removedShipCount + ")");
        }
    }

    /**
     * Says how many puppets were dropped, once per health tick and only when the counter moved: the
     * point is to see in the log that vanished ships really leave the arena, not to spam an idle battle.
     */
    private void noteRemovedShips(int streamed) {
        int delta = removedShipCount - reportedRemovedShipCount;
        if (delta <= 0) {
            return;
        }
        reportedRemovedShipCount = removedShipCount;
        CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: removed=" + removedShipCount
                + " (+" + delta + " in the last " + (HEALTH_INTERVAL_MILLIS / 1000L) + " s"
                + ", streamed=" + streamed + ")");
    }

    /**
     * The spawn ledger, once per health tick and split by owner: the line that answers "is it my own
     * fleet or the enemy's that is not there", and "are their state samples arriving at all".
     */
    private void noteSpawnLedger() {
        String failures = spawns.failureSummary();
        CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: " + spawns.healthLine()
                + (failures.isEmpty() ? "" : "; still missing: " + failures));
        // The count alone cannot be acted on: name the hull, so the next report says which member of
        // which fleet the authority announced twice instead of only how many times it did.
        if (spawns.duplicateHulls() > reportedDuplicateHulls) {
            reportedDuplicateHulls = spawns.duplicateHulls();
            CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: refused "
                    + reportedDuplicateHulls + " duplicate hull frame(s) in total; last "
                    + spawns.lastDuplicateHull());
        }
    }

    /**
     * The fire-rate line, once per health tick: the shots this hull actually put into this engine,
     * the authority's shots this arena received, and the two clocks that could speed a cooldown up.
     * One grep answers "is the local hull also firing" ({@code shotsLocal}) and "is this arena's
     * clock the authority's" ({@code weaponTimeMult}/{@code engineTimeMult}).
     */
    private void noteFireRate(CombatEngineAPI engine) {
        int seat = session.pilotedShipNetId();
        int shotsLocal = localFireProbe.drain();
        int shotsAuthority = authorityShotsThisWindow;
        authorityShotsThisWindow = 0;
        if (seat <= 0) {
            return;
        }
        float weaponMult = 1f;
        ShipAPI hull = shipsByNetId.get(seat);
        try {
            if (hull != null && hull.getMutableStats() != null && hull.getMutableStats().getTimeMult() != null) {
                weaponMult = hull.getMutableStats().getTimeMult().getModifiedValue();
            }
        } catch (RuntimeException | LinkageError ignored) {
            weaponMult = 1f;
        }
        float engineMult = 1f;
        try {
            if (engine != null && engine.getTimeMult() != null) {
                engineMult = engine.getTimeMult().getModifiedValue();
            }
        } catch (RuntimeException | LinkageError ignored) {
            engineMult = 1f;
        }
        CoopLog.info(CoopLiveCombatClient.class,
                CoopFireRateProbe.line(seat, shotsLocal, shotsAuthority, weaponMult, engineMult));
    }

    /**
     * A puppet that has not had a single state sample for {@link #STALE_PUPPET_MILLIS} while the
     * stream itself is healthy is a ship the authority no longer tracks: its hull left the engine
     * and the {@code EVT_SHIP_REMOVED} that should have taken it out was lost, or the hull was
     * streamed before a re-seat gave the netId up. Left alone it stands in the arena forever, frozen
     * at its last position - which is exactly what "the enemy neither moves nor fights" looks like
     * from the cockpit. Nothing is lost by dropping it: a hull that is still in the authority's
     * engine is in every state tick and can never go quiet for six seconds.
     */
    private void reapStalePuppets(CombatEngineAPI engine, long nowMillis) {
        long streamAge = lastStateBatchAtMillis == 0L ? -1L : nowMillis - lastStateBatchAtMillis;
        if (streamAge < 0L || streamAge > STATE_STALL_MILLIS) {
            return; // a stalled stream silences every hull; that is not a dead enemy
        }
        int reaped = 0;
        for (Map.Entry<Integer, ShipInterpTarget> e : List.copyOf(interpTargets.entrySet())) {
            ShipInterpTarget t = e.getValue();
            if (!isStalePuppet(t.receivedAtMillis, nowMillis, streamAge)) {
                continue;
            }
            removePuppetShip(engine, e.getKey());
            reaped++;
        }
        if (reaped > 0) {
            CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: dropped " + reaped
                    + " puppet(s) the authority stopped streaming instead of leaving them frozen"
                    + " (streamed=" + shipsByNetId.size() + ")");
        }
    }

    /** Pure form of the reap gate, so the rule is testable without an engine. */
    static boolean isStalePuppet(long lastSampleAtMillis, long nowMillis, long streamAgeMillis) {
        if (streamAgeMillis < 0L || streamAgeMillis > STATE_STALL_MILLIS) {
            return false;
        }
        return nowMillis - lastSampleAtMillis >= STALE_PUPPET_MILLIS;
    }

    /**
     * A RETREATED sample means the ship left the battle, so the puppet goes the same way
     * {@code EVT_SHIP_RETREATED} would take it. {@code FLAG_FIGHTER} is deliberately not consulted:
     * fighters are ordinary puppets here and only their own flags may remove them.
     */
    static boolean sampleSaysRemoved(int flags) {
        return (flags & CoopCombatNetCodec.FLAG_RETREATED) != 0;
    }

    /** DEAD or HULK in a state sample: the puppet must die natively even if the event was lost. */
    static boolean sampleSaysDead(int flags) {
        return (flags & (CoopCombatNetCodec.FLAG_DEAD | CoopCombatNetCodec.FLAG_HULK)) != 0;
    }

    /**
     * Builds one streamed hull, and says why when it cannot. The old body returned silently on a
     * null fleet manager, a null member and a null from the engine, which is exactly the shape of
     * "half the enemy fleet never appears and the log says nothing at all". The caller keeps the
     * spawn frame and retries it (see {@link CoopSpawnLedger}).
     *
     * <p>R9.1/R9.2: a frame that declares itself a module is attached to the parent hull the stream
     * already put in the arena instead of standing next to it, and a fighter frame builds exactly one
     * craft instead of a whole wing.
     *
     * @return {@code null} when the puppet exists, otherwise a short machine-readable reason
     */
    private String spawnShipFromNet(CombatEngineAPI engine, ShipSpawn sp, long nowMillis) {
        return spawnShipFromNet(engine, sp, nowMillis, false);
    }

    /**
     * @param moduleMayStandAlone true only for a module whose wait for its parent has run out (or a
     *                            ledger retry, which is the same moment): the hull is then built as
     *                            an ordinary ship and the log says why, rather than staying absent
     */
    private String spawnShipFromNet(CombatEngineAPI engine, ShipSpawn sp, long nowMillis,
                                    boolean moduleMayStandAlone) {
        if (shipsByNetId.containsKey(sp.netId())) {
            return null;
        }
        try {
            // R5: in a PvP arena the authority's side 1 is the guest's own fleet, so the puppet must
            // be built on the local side 0 and the host's hulls on side 1 - otherwise vanilla draws
            // (and collides) both players inverted. Not PvP keeps the streamed side exactly.
            int localSide = session.localEngineSideFor(sp.owner() == 1 ? 1 : 0);
            CombatFleetManagerAPI fm = engine.getFleetManager(localSide);
            if (fm == null) {
                return "fleet-manager-null";
            }
            Vector2f loc = new Vector2f(sp.x(), sp.y());
            ShipAPI spawned;
            if (CoopSpawnPlan.isModule(sp)) {
                ShipAPI parent = shipsByNetId.get(sp.parentNetId());
                if (parent == null && !moduleMayStandAlone) {
                    return "module-parent-missing:" + sp.parentNetId();
                }
                spawned = parent == null ? null : claimEngineChildModule(parent, sp);
                if (spawned != null) {
                    noteModuleAttachedOnce(parent, sp);
                } else {
                    spawned = spawnProjectedHull(engine, fm, sp, loc, localSide);
                    if (spawned == null) {
                        return parent == null
                                ? "module-parent-missing-and-hull-refused"
                                : "module-hull-refused";
                    }
                    if (parent != null) {
                        attachModuleToParent(spawned, parent, sp);
                    } else if (moduleFallbackLogged.add(sp.netId())) {
                        // R9.1's honest fallback: the parent frame never arrived, so the module is a
                        // ship of its own. One line, with the reason, instead of a silent stray hull.
                        CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: module netId="
                                + sp.netId() + " hull=" + sp.hullId() + " waited "
                                + CoopSpawnPlan.MODULE_WAIT_MILLIS + " ms for parent netId="
                                + sp.parentNetId() + " and it never arrived; spawning it as an"
                                + " ordinary hull");
                    }
                }
            } else if (sp.fighter()) {
                spawned = spawnSingleFighterCraft(fm, sp, loc, localSide);
                if (spawned == null) {
                    return "fighter-refused";
                }
            } else {
                spawned = spawnProjectedHull(engine, fm, sp, loc, localSide);
                if (spawned == null) {
                    return "engine-refused";
                }
            }
            configurePuppetShip(spawned, sp);
            // The stream says which side a hull belongs to, but the engine deploys a projected member
            // on the *player's* side unless it is told otherwise: a member made by createFleetMember
            // has owner 0, and spawnFleetMember keeps that owner even when it is asked through the
            // other fleet manager. Left alone, every enemy the client draws is an ally - it renders
            // green instead of red, and the player's own ships treat it as one of theirs. The live
            // log says it plainly: "the engine put streamed hull netId=1 (...) on side 0 while the
            // stream says side 1".
            applyPuppetSide(spawned, localSide);
            shipsByNetId.put(sp.netId(), spawned);
            ownerPlayerIdByNetId.put(sp.netId(), sp.ownerPlayerId());
            teamByNetId.put(sp.netId(), session.localEngineSideFor(sp.owner() == 1 ? 1 : 0));
            spawnFailureLogged.remove(sp.netId());
            noteOwnerMismatchOnce(spawned, sp);
            if (!firstSpawnLogged) {
                firstSpawnLogged = true;
                CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: first streamed ship netId="
                        + sp.netId() + " hull=" + sp.hullId() + " owner=" + sp.owner()
                        + " (" + (System.currentTimeMillis() - arenaStartedAtMillis) + " ms after init)");
            }

            ShipInterpTarget t = new ShipInterpTarget();
            t.x = sp.x();
            t.y = sp.y();
            t.vx = sp.vx();
            t.vy = sp.vy();
            t.facing = sp.facing();
            t.receivedAtMillis = nowMillis;
            interpTargets.put(sp.netId(), t);

            if (sp.netId() == session.pilotedShipNetId()) {
                // The seat is ours: open the cockpit before the engine installs the hull as the
                // player's ship, so CombatState never sees it locked (or it would swap our puppet AI
                // for a real combat AI).
                keepPilotCockpit(spawned);
                engine.setPlayerShipExternal(spawned);
                keepPilotCockpit(spawned);
                inputCapture.resetForShipSwitch(spawned);
            }
            return null;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class,
                    "Could not spawn synced ship netId=" + sp.netId() + " hull=" + sp.hullId()
                            + " owner=" + sp.owner(), ex);
            return "exception:" + ex.getClass().getSimpleName();
        }
    }

    /**
     * Builds an ordinary hull the way this client always has: a projected fleet member first, then the
     * variant id when the engine refuses the member (skins, modded stations, variants whose source is
     * not the one the engine expects).
     */
    private ShipAPI spawnProjectedHull(CombatEngineAPI engine, CombatFleetManagerAPI fm,
                                       ShipSpawn sp, Vector2f loc, int side) {
        FleetMemberAPI member = buildSyncedMember(sp);
        stampSide(member, side);
        if (member != null) {
            ShipAPI spawned = fm.spawnFleetMember(member, loc, sp.facing(), 0f);
            if (spawned != null) {
                return spawned;
            }
            String vId = !sp.variantId().isEmpty() ? sp.variantId() : sp.hullId();
            spawned = vId.isEmpty() ? null : fm.spawnShipOrWing(vId, loc, sp.facing(), 0f);
            if (spawned == null) {
                return null;
            }
            CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: hull netId="
                    + sp.netId() + " owner=" + sp.owner() + " hull=" + sp.hullId()
                    + " was refused as a fleet member; spawned from its variant id \""
                    + vId + "\" instead");
            return spawned;
        }
        String vId = !sp.variantId().isEmpty() ? sp.variantId() : sp.hullId();
        if (vId.isEmpty()) {
            return null;
        }
        ShipAPI spawned = fm.spawnShipOrWing(vId, loc, sp.facing(), 0f);
        if (spawned != null) {
            CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: hull netId="
                    + sp.netId() + " owner=" + sp.owner() + " hull=" + sp.hullId()
                    + " could not be built as a fleet member; spawned from its variant id \""
                    + vId + "\" instead");
        }
        return spawned;
    }

    /**
     * R9.2: one fighter craft, one hull.
     *
     * <p>{@code spawnShipOrWing} treats any id ending in {@code _wing} as a whole wing, and a fighter
     * craft's variant id always does - so the old path built a wing of four craft for every craft the
     * authority streamed. A {@code FleetMember} of type {@code SHIP} carrying the craft's variant goes
     * through the engine's ordinary single-ship deployment instead, which is exactly one craft (a
     * wing is only created for a {@code FIGHTER_WING} member).
     *
     * <p>If the member cannot be built (no engine settings in a test, a variant the client cannot
     * read), the old wing call still puts something in the arena: the wing's leader is the hull the
     * netId then drives, and the line says the wing shape stayed.
     */
    private ShipAPI spawnSingleFighterCraft(CombatFleetManagerAPI fm, ShipSpawn sp, Vector2f loc,
                                            int side) {
        return spawnSingleFighterCraft(fm, sp, loc,
                spawn -> {
                    FleetMemberAPI built = buildSyncedMember(spawn);
                    stampSide(built, side);
                    return built;
                },
                fighterWingFallbackLogged);
    }

    /** Package-private seam: the member builder is injected so the single-craft path is testable. */
    static ShipAPI spawnSingleFighterCraft(CombatFleetManagerAPI fm, ShipSpawn sp, Vector2f loc,
                                           java.util.function.Function<ShipSpawn, FleetMemberAPI> memberBuilder) {
        return spawnSingleFighterCraft(fm, sp, loc, memberBuilder, null);
    }

    private static ShipAPI spawnSingleFighterCraft(CombatFleetManagerAPI fm, ShipSpawn sp,
                                                   Vector2f loc,
                                                   java.util.function.Function<ShipSpawn, FleetMemberAPI> memberBuilder,
                                                   Set<Integer> fallbackLogged) {
        FleetMemberAPI member = memberBuilder == null ? null : memberBuilder.apply(sp);
        if (member != null) {
            try {
                ShipAPI single = fm.spawnFleetMember(member, loc, sp.facing(), 0f);
                if (single != null) {
                    return single;
                }
            } catch (RuntimeException | LinkageError ex) {
                // The member route is the preferred one, not the only one: a hull the engine throws
                // on must still end up in the arena through the wing call below.
                CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: fighter netId="
                        + sp.netId() + " hull=" + sp.hullId()
                        + " threw while being deployed as a single craft; trying its wing", ex);
            }
        }
        String vId = !sp.variantId().isEmpty() ? sp.variantId() : sp.hullId() + "_wing";
        ShipAPI wing = fm.spawnShipOrWing(vId, loc, sp.facing(), 0f);
        if (wing == null) {
            return null;
        }
        if (fallbackLogged == null || fallbackLogged.add(sp.netId())) {
            CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: fighter netId=" + sp.netId()
                    + " hull=" + sp.hullId() + " could not be built as a single craft; spawned its"
                    + " wing instead, so the extra craft in it are drawn but not streamed"
                    + " (variant \"" + vId + "\")");
        }
        return wing;
    }

    /**
     * R9.1: the child module the engine already built when it deployed the parent station.
     *
     * <p>The authority's station hull came from a real variant, and that variant carries the
     * slot-to-module-variant map ({@code ShipVariantAPI.getStationModules()}). The client clones the
     * same variant id, so when {@code spawnFleetMember} deploys the parent the engine's own station
     * deployment builds every child module, hangs it on the station slot and adds it to the parent's
     * child list. Those children then arrive as their own {@code COMBAT_SPAWN} frames; binding the
     * frame to the existing child is what keeps one module from being drawn twice.
     *
     * @return the engine-built child for this frame, or {@code null} when the engine built none
     */
    private ShipAPI claimEngineChildModule(ShipAPI parent, ShipSpawn sp) {
        try {
            List<ShipAPI> children = parent.getChildModulesCopy();
            if (children == null || children.isEmpty()) {
                return null;
            }
            List<CoopSpawnPlan.ChildModule> candidates = new ArrayList<>(children.size());
            for (int i = 0; i < children.size(); i++) {
                ShipAPI child = children.get(i);
                candidates.add(new CoopSpawnPlan.ChildModule(i, hullIdOf(child), variantIdOf(child)));
            }
            Set<Integer> claimed = claimedChildModules.computeIfAbsent(sp.parentNetId(),
                    ignored -> new HashSet<>());
            int index = CoopSpawnPlan.matchChild(candidates, sp, claimed);
            if (index < 0 || index >= children.size()) {
                return null;
            }
            ShipAPI child = children.get(index);
            if (child == null) {
                return null;
            }
            claimed.add(index);
            return child;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** One line per arena: the modules are the engine's, not stray hulls. */
    private void noteModuleAttachedOnce(ShipAPI parent, ShipSpawn sp) {
        if (moduleAttachLogged) {
            return;
        }
        moduleAttachLogged = true;
        CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: module netId=" + sp.netId()
                + " hull=" + sp.hullId() + " bound to the module the engine built for parent netId="
                + sp.parentNetId() + " (" + safeHullIdOf(parent) + "); it is drawn and damaged as"
                + " part of the station");
    }

    /**
     * R9.1 fallback: the engine did not build this module (the parent was spawned from a variant the
     * client could not read, or the frame arrived too late), so the hull is spawned on its own and
     * then hung on the parent with the public module API. The parent's own child list stays empty -
     * that list is package-private - which is what the log line says: the module follows the stream's
     * position but the engine does not move it with the station.
     */
    private void attachModuleToParent(ShipAPI module, ShipAPI parent, ShipSpawn sp) {
        try {
            module.setParentStation(parent);
            WeaponSlotAPI slot = moduleSlotFor(parent, sp);
            if (slot != null) {
                module.setStationSlot(slot);
            }
            CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: module netId=" + sp.netId()
                    + " hull=" + sp.hullId() + " attached to parent netId=" + sp.parentNetId()
                    + (slot == null ? " without a station slot (the parent's variant names no module"
                    + " for this hull)" : " at station slot " + slot.getId())
                    + "; the station's own child list is engine-private, so the module follows the"
                    + " stream's position rather than the slot");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: module netId=" + sp.netId()
                    + " could not be attached to parent netId=" + sp.parentNetId()
                    + "; it stays an ordinary hull", ex);
        }
    }

    /** The parent's module slot whose variant is the module this frame describes, or null. */
    private static WeaponSlotAPI moduleSlotFor(ShipAPI parent, ShipSpawn sp) {
        try {
            if (sp.variantId().isEmpty() || parent.getVariant() == null
                    || parent.getHullSpec() == null) {
                return null;
            }
            java.util.Map<String, String> modules = parent.getVariant().getStationModules();
            if (modules == null || modules.isEmpty()) {
                return null;
            }
            List<WeaponSlotAPI> slots = parent.getHullSpec().getAllWeaponSlotsCopy();
            if (slots == null) {
                return null;
            }
            for (WeaponSlotAPI slot : slots) {
                if (slot != null && slot.isStationModule()
                        && sp.variantId().equals(modules.get(slot.getId()))) {
                    return slot;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // No readable slot: the module still attaches, just without a slot id.
        }
        return null;
    }

    private static String hullIdOf(ShipAPI ship) {
        try {
            return ship.getHullSpec() != null && ship.getHullSpec().getHullId() != null
                    ? ship.getHullSpec().getHullId() : "";
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String safeHullIdOf(ShipAPI ship) {
        String id = hullIdOf(ship);
        return id.isEmpty() ? "unknown hull" : id;
    }

    private static String variantIdOf(ShipAPI ship) {
        try {
            return ship.getVariant() != null && ship.getVariant().getHullVariantId() != null
                    ? ship.getVariant().getHullVariantId() : "";
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * The engine decides which side a spawned hull belongs to from the fleet manager it went into.
     * If the two ever disagree the client is drawing (and colliding) the enemy as its own ship - a
     * different bug from a missing one, and worth naming once per arena instead of guessing.
     */
    private void noteOwnerMismatchOnce(ShipAPI spawned, ShipSpawn sp) {
        if (ownerMismatchLogged) {
            return;
        }
        try {
            int engineOwner = spawned.getOwner();
            // R5: in a PvP arena the expected side is the *local* one (own hull 0, opponent 1), not
            // the authority's numbering. Comparing against the raw stream would warn once on every
            // correctly flipped duel hull.
            int expectedOwner = session.localEngineSideFor(sp.owner() == 1 ? 1 : 0);
            if (engineOwner != expectedOwner) {
                ownerMismatchLogged = true;
                CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: the engine put streamed"
                        + " hull netId=" + sp.netId() + " (" + sp.hullId() + ") on side "
                        + engineOwner + " while the stream says side " + expectedOwner
                        + "; the puppet is drawn on the arena's side, not the authority's");
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A hull that will not answer its owner is not a reason to lose the spawn.
        }
    }

    /** Builds a puppet and books the outcome in the ledger (created, or failed and to be retried). */
    private void createPuppet(CombatEngineAPI engine, ShipSpawn sp, long nowMillis) {
        createPuppet(engine, sp, nowMillis, false);
    }

    /**
     * @param moduleMayStandAlone true only after a module's wait for its parent has run out, or on a
     *                            ledger retry of such a frame: the module is then built as an ordinary
     *                            hull and the log names the parent that never came
     */
    private void createPuppet(CombatEngineAPI engine, ShipSpawn sp, long nowMillis,
                              boolean moduleMayStandAlone) {
        if (!moduleMayStandAlone && CoopSpawnPlan.awaitsParent(sp, shipsByNetId.keySet())) {
            // R9.1: hold the frame instead of building a second copy of the module beside the station.
            // The ledger is told to keep its retry away until the same deadline; flushPendingModules
            // builds it the moment the parent exists, or as an ordinary hull when the wait runs out.
            CoopSpawnPlan.PendingModule pending = CoopSpawnPlan.PendingModule.of(sp, nowMillis);
            pendingModules.putIfAbsent(sp.netId(), pending);
            spawns.defer(sp.netId(), pending.deadlineMillis());
            return;
        }
        String failure = spawnShipFromNet(engine, sp, nowMillis, moduleMayStandAlone);
        if (failure == null) {
            spawns.markCreated(sp.netId(), nowMillis);
            return;
        }
        spawns.markFailed(sp.netId(), failure, nowMillis);
        if (spawnFailureLogged.add(sp.netId())) {
            // One line per hull, not per attempt: the retry counter in the health line carries the
            // rest. A hull that never appears is now named, with its owner and the reason.
            CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: could not create ship netId="
                    + sp.netId() + " owner=" + sp.owner() + " hull=" + sp.hullId()
                    + " member=" + sp.fleetMemberId() + " reason=" + failure
                    + "; keeping the spawn frame and retrying");
        }
    }

    /**
     * R9.1: module frames whose parent has now appeared are created; the ones whose wait ran out are
     * built as ordinary hulls (the fallback logs itself in {@link #spawnShipFromNet}).
     */
    private void flushPendingModules(CombatEngineAPI engine, long nowMillis) {
        if (pendingModules.isEmpty()) {
            return;
        }
        for (CoopSpawnPlan.PendingModule pending : new ArrayList<>(pendingModules.values())) {
            boolean parentKnown = shipsByNetId.containsKey(pending.parentNetId());
            boolean waitedOut = nowMillis >= pending.deadlineMillis();
            CoopSpawnPlan.Route route = CoopSpawnPlan.route(pending.spawn(), parentKnown, waitedOut);
            if (route == CoopSpawnPlan.Route.MODULE_ATTACH) {
                pendingModules.remove(pending.netId());
                createPuppet(engine, pending.spawn(), nowMillis);
            } else if (route == CoopSpawnPlan.Route.MODULE_FALLBACK) {
                pendingModules.remove(pending.netId());
                createPuppet(engine, pending.spawn(), nowMillis, true);
            }
        }
    }

    /**
     * Retries the spawns the engine refused, on the ledger's backoff. Bounded by the number of
     * failed hulls (a handful), and cheap: the retry is one fleet-manager call, not a map walk.
     */
    private void retryRefusedSpawns(CombatEngineAPI engine, long nowMillis) {
        List<ShipSpawn> due = spawns.dueRetries(nowMillis);
        for (ShipSpawn sp : due) {
            // A module only reaches this path after its hold expired (see CoopSpawnLedger.defer), so
            // the retry is allowed the standalone fallback the wait was holding back.
            String failure = spawnShipFromNet(engine, sp, nowMillis, CoopSpawnPlan.isModule(sp));
            if (failure == null) {
                spawns.markCreated(sp.netId(), nowMillis);
                CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: the retry created ship"
                        + " netId=" + sp.netId() + " owner=" + sp.owner() + " hull=" + sp.hullId());
            } else {
                spawns.markFailed(sp.netId(), failure, nowMillis);
            }
        }
    }

    /**
     * Asks the authority to replay its spawn frames when state samples name hulls this client has no
     * spawn for at all. Those are the ships that would otherwise stand missing for the whole battle:
     * a spawn frame is sent once, so nothing else can ever make the client build them. Throttled by
     * the ledger (one request per few seconds, a handful per arena), and the request is an ordinary
     * reliable {@code COMBAT_EVENT} so it needs no new message type on the wire.
     */
    private void requestSpawnReplay(long nowMillis) {
        if (!spawns.replayDue(nowMillis)) {
            return;
        }
        spawns.noteReplayRequested(nowMillis);
        String unknown = spawns.unknownSummary();
        try {
            transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                    CoopCombatNetCodec.encodeEvent(new CombatEvent(
                            session.battleId(), CoopCombatNetCodec.EVT_SPAWN_RESYNC,
                            0, 0, 0f, 0f, 0f, 0f, 0f, unknown)));
            if (!replayWarned) {
                replayWarned = true;
                CoopLog.warn(CoopLiveCombatClient.class, "Coop puppet arena: ship states arrived for"
                        + " hulls this client never got a spawn for (netIds=" + unknown
                        + ", " + spawns.unknownCount() + " hull(s), " + spawns.statesForUnknownShips()
                        + " sample(s)); asked the authority to replay its spawns");
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class,
                    "Coop puppet arena: could not ask for a spawn replay", ex);
        }
    }

    private static FleetMemberAPI buildSyncedMember(ShipSpawn sp) {
        ShipVariantAPI variant = null;
        try {
            if (!sp.variantId().isEmpty() && Global.getSettings().doesVariantExist(sp.variantId())) {
                variant = Global.getSettings().getVariant(sp.variantId()).clone();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        if (variant == null && !sp.hullId().isEmpty()) {
            try {
                ShipHullSpecAPI hull = Global.getSettings().getHullSpec(sp.hullId());
                if (hull != null) {
                    String vid = sp.variantId().isEmpty() ? (sp.hullId() + "_coop_live") : sp.variantId();
                    variant = Global.getSettings().createEmptyVariant(vid, hull);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        if (variant == null) {
            return null;
        }
        variant.setSource(VariantSource.REFIT);
        variant.setNumFluxVents(Math.max(0, sp.fluxVents()));
        variant.setNumFluxCapacitors(Math.max(0, sp.fluxCaps()));

        if (!sp.weapons().isEmpty()) {
            for (String slot : List.copyOf(variant.getFittedWeaponSlots())) {
                variant.clearSlot(slot);
            }
            for (SlotWeapon sw : sp.weapons()) {
                try {
                    variant.addWeapon(sw.slotId(), sw.weaponId());
                } catch (RuntimeException ignored) {
                }
            }
        }
        for (String hm : sp.hullMods()) {
            if (!variant.hasHullMod(hm)) {
                try {
                    variant.addMod(hm);
                } catch (RuntimeException ignored) {
                }
            }
        }
        for (String sm : sp.sMods()) {
            try {
                variant.addPermaMod(sm, true);
            } catch (RuntimeException ignored) {
            }
        }
        if (!sp.wings().isEmpty()) {
            variant.getWings().clear();
            variant.getWings().addAll(sp.wings());
        }

        FleetMemberAPI member = Global.getFactory().createFleetMember(FleetMemberType.SHIP, variant);
        prepareProjectionMember(member, sp.cr());
        if (!sp.shipName().isEmpty()) {
            member.setShipName(sp.shipName());
        }
        return member;
    }

    /**
     * Gives a projected hull the two things vanilla's {@code canBeDeployedForCombat()} checks, so the
     * engine instantiates it as a flyable ship instead of locking it.
     *
     * <p>A member made by {@code createFleetMember} has an empty crew composition, and
     * {@code FleetMember.instantiateForCombat} locks the controls of a member that fails the
     * deployment check ({@code noDeployCrewPercent} is 5%, so crew 0 fails). {@code Ship.controlsLocked}
     * is sticky, and {@code CombatState.giveCommand} answers every key with "the ship is not ready for
     * battle, controls are locked" — the live-battle report. The real crew and CR belong to the
     * authority and arrive with the stream; these values only have to survive instantiation.
     */
    static void prepareProjectionMember(FleetMemberAPI member, float streamedCr) {
        if (member == null) {
            return;
        }
        try {
            member.getCrewComposition().setCrew(Math.max(1f, member.getMinCrew()));
        } catch (RuntimeException | LinkageError ignored) {
            // A member whose crew cannot be set is still unlocked by keepPilotCockpit().
        }
        try {
            member.getRepairTracker().setCR(Math.max(MIN_DEPLOYABLE_CR, Math.min(1f, streamedCr)));
        } catch (RuntimeException | LinkageError ignored) {
            // Same: the streamed CR is written over this right after the ship exists.
        }
    }

    /**
     * Tells the engine which side a projected member belongs to <em>before</em> it is deployed.
     *
     * <p>A member built by {@code createFleetMember} carries {@code owner 0} and {@code isAlly true},
     * and {@code spawnFleetMember} does not overwrite either - it keeps the member's owner even when
     * it is called through the other fleet manager. So every enemy the client created was deployed
     * on the player's side: drawn green instead of red, and ignored by the player's own guns. The
     * live log named it on four sessions: "the engine put streamed hull netId=1 (...) on side 0 while
     * the stream says side 1".
     */
    static void stampSide(FleetMemberAPI member, int side) {
        if (member == null || side < 0) {
            return;
        }
        try {
            member.setOwner(side);
        } catch (RuntimeException | LinkageError ignored) {
            // A member that refuses the owner is corrected again on the spawned hull.
        }
        try {
            member.setAlly(side == 0);
        } catch (RuntimeException | LinkageError ignored) {
            // Same: isAlly is cosmetic plus the deployment pass, and the hull gets it below.
        }
    }

    /**
     * The same side, written on the hull that actually exists. {@code isAlly} is what the renderer
     * and the HUD read for the red/green distinction, and {@code setOwner} re-files the ship on the
     * engine's side so hostile targeting agrees with the colour.
     */
    static void applyPuppetSide(ShipAPI ship, int side) {
        if (ship == null || side < 0) {
            return;
        }
        try {
            if (ship.getOwner() != side) {
                ship.setOwner(side);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class,
                    "Coop puppet arena: could not put netId side " + side + " on the hull", ex);
        }
        try {
            ship.setAlly(side == 0);
        } catch (RuntimeException | LinkageError ignored) {
            // Cosmetic: a hull that refuses the flag is still simulated on the right owner.
        }
    }

    private static void configurePuppetShip(ShipAPI ship, ShipSpawn sp) {
        ship.getLocation().set(sp.x(), sp.y());
        ship.getVelocity().set(sp.vx(), sp.vy());
        ship.setFacing(sp.facing());
        ship.setHitpoints(Math.max(1f, sp.hp()));
        ship.setCRAtDeployment(Math.max(0f, Math.min(1f, sp.cr())));
        ship.setCurrentCR(Math.max(0f, Math.min(1f, sp.cr())));
        ship.setShipAI(DUMMY_SHIP_AI);

        MutableShipStatsAPI stats = ship.getMutableStats();
        if (stats != null) {
            // NOT exactly 0f for the hull: see PUPPET_HULL_DAMAGE_EPSILON. A clean zero makes
            // Ship.isTargetable() false, and then vanilla's target key refuses every hull in the
            // arena - the pilot's own, the enemies' and the neutrals' alike.
            stats.getHullDamageTakenMult().modifyMult(PUPPET_IMMUNITY_ID,
                    PUPPET_HULL_DAMAGE_EPSILON);
            stats.getArmorDamageTakenMult().modifyMult(PUPPET_IMMUNITY_ID, 0f);
            stats.getShieldDamageTakenMult().modifyMult(PUPPET_IMMUNITY_ID, 0f);
            stats.getEmpDamageTakenMult().modifyMult(PUPPET_IMMUNITY_ID, 0f);
        }
    }

    /**
     * Replicates the battle's global time flow (bullet time, a slow-motion hull system, the sandbox's
     * scene speed, fast time advance) on this client's engine.
     *
     * <p>{@code engine.getTimeMult()} is a {@code MutableStat}, and this client's own engine may
     * already carry multipliers of its own (the sandbox scene speed, any local effect), so the value
     * written is a <em>ratio</em>, not the authority's absolute number: our key is removed, the
     * engine's honest local value is read, and {@code authority / local} goes back under
     * {@link #ENGINE_TIME_KEY}. The product then equals the authority's value whether or not the
     * local engine had a modifier of its own - and applying it twice is impossible, because the write
     * always starts by removing it. See {@link CoopTimeFlow}.
     *
     * <p>{@code flow == null} is a peer that does not stream time flow: the modifier is removed and
     * the arena runs at the client's own speed, exactly as before this feature existed.
     */
    private void applyEngineTimeFlow(CombatEngineAPI engine, TimeFlow flow) {
        if (engine == null) {
            return;
        }
        float target = flow == null ? 1f : flow.engineMult();
        try {
            MutableStat stat = engine.getTimeMult();
            if (stat == null) {
                return;
            }
            stat.unmodifyMult(ENGINE_TIME_KEY);
            float local = stat.getModifiedValue();
            float ratio = CoopTimeFlow.ratioFor(target, local);
            if (Float.isNaN(ratio)) {
                return;
            }
            if (ratio != 1f) {
                stat.modifyMult(ENGINE_TIME_KEY, ratio);
            }
            if (Math.abs(ratio - appliedEngineTimeRatio) > 0.001f) {
                appliedEngineTimeRatio = ratio;
                CoopLog.info(CoopLiveCombatClient.class, "Coop battle time flow: the authority"
                        + " runs the battle at x" + target + " (this engine's own value x" + local
                        + "), so this arena is multiplied by " + ratio
                        + (ratio == 1f ? " - no modifier needed" : ""));
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A stat the engine refuses to touch is a cosmetic mismatch, never a failed frame.
        }
    }

    /**
     * Replicates one hull's own time flow ({@code MutableShipStatsAPI.getTimeMult()}): a phased phase
     * cloak (vanilla writes up to 3x there, more with the phase-time bonus), a phase-anchor-like
     * hullmod, a modded slow-motion system.
     *
     * <p>Same ratio rule as {@link #applyEngineTimeFlow}: remove our key, read what the puppet's own
     * script computed (which can legitimately differ from the authority's copy - different effect
     * level, different bonus), and write the ratio that makes the product the authority's number.
     * Without this, a phased hull's own effects, weapon cooldowns and engine flames run on the
     * client's clock while the authority's run on the hull's own, and a phased hull is exactly the
     * case where the two diverge by design.
     */
    private void applyPuppetTimeFlow(ShipAPI ship, float authorityMult) {
        try {
            MutableShipStatsAPI stats = ship.getMutableStats();
            MutableStat stat = stats == null ? null : stats.getTimeMult();
            if (stat == null) {
                return;
            }
            stat.unmodifyMult(PUPPET_TIME_KEY);
            float local = stat.getModifiedValue();
            float ratio = CoopTimeFlow.ratioFor(authorityMult, local);
            if (Float.isNaN(ratio)) {
                return;
            }
            if (ratio != 1f) {
                stat.modifyMult(PUPPET_TIME_KEY, ratio);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A hull that refuses the stat keeps its own clock; its position still comes from the
            // stream, so nothing about the fight depends on this write.
        }
    }

    /**
     * Takes the replicated global time flow back off the engine: on battle exit, on {@code COMBAT_END}
     * and whenever the authority stops sending it. A leftover {@code coop_engine_time} would slow (or
     * speed) whatever the client does next, which is the one way a cosmetic mismatch could outlive
     * the arena.
     */
    private void releaseEngineTimeMult() {
        CombatEngineAPI engine = currentEngine;
        appliedEngineTimeRatio = 1f;
        if (engine == null) {
            return;
        }
        try {
            MutableStat stat = engine.getTimeMult();
            if (stat != null) {
                stat.unmodifyMult(ENGINE_TIME_KEY);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // The engine is going away; nothing to restore.
        }
    }

    private void applyShipStates(ShipStateBatch batch, long nowMillis) {
        // Time flow first: it is one value for the whole frame, and every hull below is presented in
        // the authority's clock. A batch from a peer that does not stream time flow hands over null,
        // which means "remove our modifier and go back to the engine's own value".
        applyEngineTimeFlow(currentEngine, batch.timeFlow());
        TimeFlow flow = batch.timeFlow();
        for (ShipStateSample s : batch.ships()) {
            ShipAPI ship = shipsByNetId.get(s.netId());
            if (ship == null) {
                // The authority streams a sample for every hull it has; a sample for a netId with no
                // puppet means this arena is missing that ship. If its spawn frame arrived but the
                // engine refused it, the ledger retries now; if no frame ever arrived, the ledger
                // asks for a replay. Either way the old code just dropped the sample and left the
                // hull absent - and an enemy that never appears and never moves is the report.
                spawns.noteSampleForUnknown(s.netId());
                continue;
            }
            // Per-hull clock: a phased hull, a phase-anchor hullmod, a modded slow-motion system. The
            // absolute number is the authority's; the modifier written here is the ratio that makes
            // this puppet's own (possibly different) value agree with it.
            applyPuppetTimeFlow(ship, flow == null ? 1f : flow.multFor(s.netId()));
            spawns.noteStateApplied(teamByNetId.getOrDefault(s.netId(), 0));
            int flags = s.flags();
            // Backstop for COMBAT_EVENTs that never arrive: the authority already streams these flags
            // in every sample, so a lost REMOVED/RETREATED packet must not leave a puppet parked in
            // the arena forever. RETREATED is a removal, DEAD/HULK get the native death exactly once.
            if (sampleSaysRemoved(flags)) {
                removePuppetShip(currentEngine, s.netId());
                continue;
            }
            if (sampleSaysDead(flags)) {
                applyPuppetDeathOnce(currentEngine, s.netId(), ship, s.x(), s.y(),
                        Math.max(60f, ship.getCollisionRadius() * 2.2f));
                continue;
            }
            ShipInterpTarget t = interpTargets.computeIfAbsent(s.netId(), k -> new ShipInterpTarget());
            t.x = s.x();
            t.y = s.y();
            t.vx = s.vx();
            t.vy = s.vy();
            t.facing = s.facing();
            t.angVel = s.angVel();
            t.receivedAtMillis = nowMillis;

            // Hull, CR, phase state
            if (ship.isAlive() && s.hp() > 0f) {
                ship.setHitpoints(Math.min(ship.getMaxHitpoints(), Math.max(1f, s.hp())));
            }
            ship.setCurrentCR(s.cr());
            ship.setPhased((flags & CoopCombatNetCodec.FLAG_PHASED) != 0);

            // Shield state
            ShieldAPI shield = ship.getShield();
            if (shield != null && shield.getType() != ShieldAPI.ShieldType.NONE) {
                boolean on = (flags & CoopCombatNetCodec.FLAG_SHIELD_ON) != 0;
                if (CoopPilotCockpit.isPilotHull(session.pilotedShipNetId(), s.netId())) {
                    // The hull the player flies: the click owns the shield for a round trip, and a
                    // state frame that has not heard about it yet must not flip it back. Past that
                    // window the authority wins, so a refused shield is adopted, not demanded.
                    on = inputCapture.onAuthoritativeShield(on, nowMillis, s.netId());
                }
                if (on) {
                    if (shield.isOff()) {
                        shield.toggleOn();
                    }
                    shield.forceFacing(s.shieldFacing());
                    // The arc is what the engine draws from: `(arc + 10) * unfoldFraction`, nothing
                    // at all when that is <= 0. A streamed 0 (the frame before the authority's own
                    // unfold starts, or a click still in flight) must not collapse the puppet, and
                    // a 360-degree shield must stay 360 - see CoopShieldPresentation.
                    shield.setActiveArc(CoopShieldPresentation.arcToApply(
                            s.shieldArc(), shield.getActiveArc(), shield.getArc()));
                } else if (shield.isOn()) {
                    shield.toggleOff();
                }
            }

            // Flux, Overload & Venting
            FluxTrackerAPI flux = ship.getFluxTracker();
            if (flux != null) {
                flux.setCurrFlux(Math.max(0f, s.currFlux()));
                flux.setHardFlux(Math.max(0f, Math.min(s.currFlux(), s.hardFlux())));
                boolean overloaded = (flags & CoopCombatNetCodec.FLAG_OVERLOADED) != 0;
                if (overloaded && !flux.isOverloaded()) {
                    flux.forceOverload(Math.max(0.25f, s.overloadRem()));
                } else if (!overloaded && flux.isOverloaded()) {
                    flux.stopOverload();
                }
                boolean venting = (flags & CoopCombatNetCodec.FLAG_VENTING) != 0;
                if (venting && !flux.isVenting()) {
                    flux.ventFlux();
                } else if (!venting && flux.isVenting()) {
                    flux.stopVenting();
                }
            }

            // Ship System / Phase Cloak visual state & HUD ammo/cooldown
            ShipSystemAPI sys = ship.getSystem() != null ? ship.getSystem() : ship.getPhaseCloak();
            if (sys != null) {
                ShipSystemAPI.SystemState[] states = ShipSystemAPI.SystemState.values();
                if (s.systemStateOrdinal() >= 0 && s.systemStateOrdinal() < states.length) {
                    try {
                        sys.forceState(states[s.systemStateOrdinal()], s.systemEffect());
                    } catch (RuntimeException ignored) {
                    }
                }
                if (sys.getMaxAmmo() > 0) {
                    sys.setAmmo(Math.max(0, Math.min(sys.getMaxAmmo(), s.systemAmmo())));
                }
                sys.setCooldownRemaining(s.systemCooldown());
            }
            // A hull that carries BOTH a system and a phase cloak (afflictor and friends) picks the
            // system above, so its cloak was never driven: setPhased() put the hull on the phase
            // layer, but the cloak itself sat at effect level 0 and drew nothing. Drive it from the
            // phase flag so the phase visual matches the authority's copy.
            ShipSystemAPI phaseCloak = ship.getPhaseCloak();
            if (CoopPhasePresentation.cloakIsSeparateSystem(phaseCloak != null, phaseCloak == sys)) {
                boolean phased = (flags & CoopCombatNetCodec.FLAG_PHASED) != 0;
                try {
                    phaseCloak.forceState(CoopPhasePresentation.stateFor(phased),
                            CoopPhasePresentation.effectFor(phased));
                } catch (RuntimeException ignored) {
                    // A cloak that refuses the write is still on the right layer via setPhased.
                }
            }

            // Turret facing, ammo, disabled state & autofire groups
            if (!ship.isFighter() && s.turretAnglesDeg().length > 0) {
                List<WeaponAPI> weapons = ship.getAllWeapons();
                if (weapons != null) {
                    int n = Math.min(weapons.size(), s.turretAnglesDeg().length);
                    for (int i = 0; i < n; i++) {
                        WeaponAPI w = weapons.get(i);
                        if (w == null) {
                            continue;
                        }
                        w.setCurrAngle(s.turretAnglesDeg()[i]);
                        if (w.usesAmmo() && i < s.weaponAmmo().length && s.weaponAmmo()[i] >= 0) {
                            w.setAmmo(s.weaponAmmo()[i]);
                        }
                        boolean disabled = (s.disabledWeaponMask() & (1 << i)) != 0;
                        if (disabled && !w.isDisabled()) {
                            w.disable();
                        } else if (!disabled && w.isDisabled()) {
                            w.repair();
                        }
                    }
                }
                List<WeaponGroupAPI> groups = ship.getWeaponGroupsCopy();
                // The hull the player flies keeps the pilot's own group state. The authority's mask
                // is a round trip behind every Ctrl+number, so writing it back here reverted the
                // toggle the pilot just made — and the capture, which reads this hull, then sent the
                // reverted mask to the authority: the toggle could never stick. Level state does not
                // need the echo either, because every input packet carries the full mask.
                if (groups != null && !CoopPilotCockpit.isPilotHull(session.pilotedShipNetId(), s.netId())) {
                    for (int i = 0; i < Math.min(7, groups.size()); i++) {
                        WeaponGroupAPI g = groups.get(i);
                        if (g == null) {
                            continue;
                        }
                        boolean autoOn = (s.autofireMask() & (1 << i)) != 0;
                        if (autoOn && !g.isAutofiring()) {
                            g.toggleOn();
                        } else if (!autoOn && g.isAutofiring()) {
                            g.toggleOff();
                        }
                    }
                }
            }
        }
    }

    private void advanceInterpolation(float dt, long nowMillis) {
        float clampedDt = Math.max(0.001f, Math.min(0.05f, dt));
        float blend = Math.min(1f, clampedDt * 18f);
        for (Map.Entry<Integer, ShipInterpTarget> e : interpTargets.entrySet()) {
            ShipAPI ship = shipsByNetId.get(e.getKey());
            if (ship == null) {
                continue;
            }
            ShipInterpTarget t = e.getValue();
            float ageSec = Math.max(0f, Math.min(0.15f, (nowMillis - t.receivedAtMillis) / 1000f));
            float targetX = t.x + t.vx * ageSec;
            float targetY = t.y + t.vy * ageSec;

            Vector2f loc = ship.getLocation();
            float dx = targetX - loc.x;
            float dy = targetY - loc.y;
            if (dx * dx + dy * dy > 400f * 400f) {
                // Hard snap on teleport/phase-skim/spawn jump
                loc.set(targetX, targetY);
            } else {
                loc.set(loc.x + dx * blend, loc.y + dy * blend);
            }
            ship.getVelocity().set(t.vx, t.vy);
            ship.setFacing(lerpAngle(ship.getFacing(), t.facing, blend));
            ship.setAngularVelocity(t.angVel);
        }
    }

    private void applyArmorDelta(ArmorDelta delta) {
        ShipAPI ship = shipsByNetId.get(delta.netId());
        if (ship == null) {
            return;
        }
        ArmorGridAPI armor = ship.getArmorGrid();
        if (armor == null) {
            return;
        }
        float[][] grid = armor.getGrid();
        float maxCell = armor.getMaxArmorInCell();
        if (grid == null || maxCell <= 0f) {
            return;
        }
        int gw = grid.length;
        int gh = gw > 0 ? grid[0].length : 0;
        for (ArmorCell c : delta.cells()) {
            if (c.cx() >= 0 && c.cx() < gw && c.cy() >= 0 && c.cy() < gh) {
                armor.setArmorValue(c.cx(), c.cy(), (c.valueByte() / 255f) * maxCell);
            }
        }
    }

    private void applyProjSpawns(CombatEngineAPI engine, ProjectileSpawnBatch batch) {
        for (ProjectileSpawn ps : batch.spawns()) {
            if (projectilesById.containsKey(ps.projId()) || ps.weaponId().isEmpty()) {
                continue;
            }
            if (ps.sourceShipNetId() == session.pilotedShipNetId() && ps.sourceShipNetId() > 0) {
                // The authority's shots for the seat: the real fire rate, for CoopFireRateProbe.line.
                authorityShotsThisWindow++;
            }
            try {
                ShipAPI src = shipsByNetId.get(ps.sourceShipNetId());
                Vector2f loc = new Vector2f(ps.x(), ps.y());
                Vector2f vel = new Vector2f(ps.vx(), ps.vy());
                CombatEntityAPI ent = engine.spawnProjectile(src, null, ps.weaponId(), loc, ps.facing(), vel);
                if (ent instanceof DamagingProjectileAPI dp) {
                    dp.setOwner(ps.owner());
                    dp.setDamageAmount(0f);
                    dp.setCollisionClass(CollisionClass.NONE);
                    dp.getVelocity().set(ps.vx(), ps.vy());
                    if (dp instanceof MissileAPI missile) {
                        missile.setMissileAI(DUMMY_MISSILE_AI);
                    }
                    projectilesById.put(ps.projId(), dp);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Unknown or modded synthetic projectile id — skip gracefully
            }
        }
    }

    private void applyProjHits(CombatEngineAPI engine, ProjectileHitBatch batch) {
        for (ProjectileHit h : batch.hits()) {
            // The authority has spoken: whatever the shot was stopped on, this is its end. Drop the
            // hold before the entity so a released graze can never resurrect a removed projectile.
            projectileHolds.forget(h.projId());
            DamagingProjectileAPI dp = projectilesById.remove(h.projId());
            if (dp != null) {
                try {
                    engine.removeEntity(dp);
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
            if (h.hit()) {
                Vector2f pos = new Vector2f(h.x(), h.y());
                Color col = h.shieldHit()
                        ? new Color(110, 215, 255, 220)
                        : damageTypeColor(h.damageTypeOrdinal());
                float size = Math.max(12f, Math.min(90f, 14f + h.damage() * 0.08f));
                try {
                    engine.addHitParticle(pos, new Vector2f(0f, 0f), size, 1.0f, 0.22f, col);
                    if (h.damage() >= 350f) {
                        engine.spawnExplosion(pos, new Vector2f(0f, 0f), col, size * 1.4f, 0.35f);
                    }
                    if (h.damage() >= 25f) {
                        ShipAPI target = shipsByNetId.get(h.targetShipNetId());
                        engine.addFloatingDamageText(pos, h.damage(), col, target, null);
                    }
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
        }
    }

    /**
     * Stops a streamed shot on the surface it is about to cross, so the client never draws it
     * flying through a shield or a hull while the authority's hit packet is still in flight.
     *
     * <p>The client's projectiles are visual objects: spawned at the streamed spawn point, moved by
     * the engine, {@code CollisionClass.NONE}, zero damage. The only thing that ever removes one is
     * the {@code ProjectileHit} packet, which is one round trip behind the moment the shot visually
     * arrives — so on every hit the shot kept going through the target and vanished behind it.
     * Predict the crossing against the surfaces the player can see (a raised shield's bubble within
     * its arc, otherwise the hull's collision circle), pin the shot there and zero its velocity.
     *
     * <p>Deliberately reversible: {@link CoopProjectileImpact#HOLD_MILLIS} without a hit packet
     * releases the shot with the velocity it had, so a wrong guess costs a short pause rather than a
     * shot that vanishes in mid-air. Only ships the projectile can actually damage are considered
     * ({@code getOwner() != projectile owner}), because vanilla projectiles pass through their own
     * side and stopping them on a friendly shield would be a new artefact.
     */
    private void holdProjectilesAtPredictedImpact(float dt, long nowMillis) {
        if (projectilesById.isEmpty()) {
            return;
        }
        float step = Math.max(0.001f, Math.min(0.05f, dt));
        // Surfaces depend only on the projectile's owner, so they are gathered once per owner per
        // frame: the engine's accessors hand out copies, and a per-projectile sweep would allocate
        // one Vector2f per ship per shot at 60 Hz.
        Map<Integer, List<CoopProjectileImpact.Blocker>> blockersByOwner = new HashMap<>();
        for (Map.Entry<Integer, DamagingProjectileAPI> e : projectilesById.entrySet()) {
            DamagingProjectileAPI dp = e.getValue();
            if (dp == null) {
                continue;
            }
            int projId = e.getKey();
            CoopProjectileImpact.Held held = projectileHolds.get(projId);
            if (held != null) {
                if (projectileHolds.expired(projId, nowMillis)) {
                    projectileHolds.release(projId);
                    try {
                        dp.getVelocity().set(held.vx(), held.vy());
                    } catch (RuntimeException | LinkageError ignored) {
                        // The engine already took the entity; its packet will remove it.
                    }
                    continue;
                }
                // Keep it pinned: the engine advanced it this frame, and a missile sample would
                // otherwise tear it back off the surface it stopped on.
                try {
                    dp.getLocation().set(held.x(), held.y());
                    dp.getVelocity().set(0f, 0f);
                } catch (RuntimeException | LinkageError ignored) {
                }
                continue;
            }
            try {
                Vector2f loc = dp.getLocation();
                Vector2f vel = dp.getVelocity();
                if (loc == null || vel == null) {
                    continue;
                }
                int owner = dp.getOwner();
                List<CoopProjectileImpact.Blocker> blockers = blockersByOwner.get(owner);
                if (blockers == null) {
                    blockers = blockersForOwner(owner);
                    blockersByOwner.put(owner, blockers);
                }
                float x0 = loc.x;
                float y0 = loc.y;
                float x1 = x0 + vel.x * step;
                float y1 = y0 + vel.y * step;
                CoopProjectileImpact.Impact impact = CoopProjectileImpact.first(x0, y0, x1, y1, blockers);
                if (impact == null) {
                    continue;
                }
                float vx = vel.x;
                float vy = vel.y;
                loc.set(impact.x(), impact.y());
                vel.set(0f, 0f);
                projectileHolds.hold(projId, impact.x(), impact.y(), vx, vy, nowMillis);
            } catch (RuntimeException | LinkageError ignored) {
                // A projectile the engine refuses to move is still removed by its own packet.
            }
        }
    }

    /**
     * Every surface a shot owned by {@code owner} can hit this frame: armed shield bubbles (with
     * their arc window) and hull circles. Own-side hulls are left out: vanilla projectiles pass
     * through their own fleet, so stopping a shot on a friendly shield would be a new artefact.
     */
    private List<CoopProjectileImpact.Blocker> blockersForOwner(int owner) {
        List<CoopProjectileImpact.Blocker> blockers = new ArrayList<>();
        for (ShipAPI ship : shipsByNetId.values()) {
            if (ship == null) {
                continue;
            }
            try {
                // A phased hull is invisible to a projectile: the authority's engine reports no
                // impact there, so the client must not stop the visual on it either.
                if (!CoopProjectileImpact.blocksShots(owner, ship.getOwner(), ship.isAlive(),
                        ship.isHulk(), ship.isPhased())) {
                    continue;
                }
                ShieldAPI shield = ship.getShield();
                if (shield != null && shield.getType() != ShieldAPI.ShieldType.NONE
                        && shield.isOn() && shield.getActiveArc() > 0f) {
                    Vector2f c = shield.getLocation();
                    if (c != null) {
                        blockers.add(new CoopProjectileImpact.Blocker(c.x, c.y,
                                Math.max(1f, shield.getRadius()),
                                shield.getFacing(), shield.getActiveArc()));
                    }
                }
                Vector2f c = ship.getLocation();
                if (c != null) {
                    blockers.add(CoopProjectileImpact.Blocker.circle(c.x, c.y,
                            Math.max(1f, ship.getCollisionRadius())));
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A hull that cannot be read this frame is simply not a blocker this frame.
            }
        }
        return blockers;
    }

    private void applyMissiles(MissileStateBatch batch) {
        for (MissileSample ms : batch.missiles()) {
            DamagingProjectileAPI dp = projectilesById.get(ms.projId());
            if (dp == null) {
                continue;
            }
            if (projectileHolds.isHeld(ms.projId())) {
                // Stopped on a surface it is about to cross: the streamed position is where the
                // authority still had it flying, and writing it here would tear it back off the
                // shield and let it fly through again.
                continue;
            }
            dp.getLocation().set(ms.x(), ms.y());
            dp.getVelocity().set(ms.vx(), ms.vy());
            dp.setFacing(ms.facing());
            if (ms.fizzling() && dp instanceof MissileAPI m && !m.isFizzling()) {
                m.flameOut();
            }
        }
    }

    private boolean applyCombatEvent(CombatEngineAPI engine, CombatEvent ev) {
        switch (ev.kind()) {
            case CoopCombatNetCodec.EVT_SHIP_DEAD, CoopCombatNetCodec.EVT_SHIP_HULK -> {
                ShipAPI ship = shipsByNetId.get(ev.argInt1());
                if (ship != null && ship.isAlive()) {
                    applyPuppetDeathOnce(engine, ev.argInt1(), ship, ev.f1(), ev.f2(),
                            Math.max(60f, ev.f3() * 2.2f));
                }
            }
            case CoopCombatNetCodec.EVT_SHIP_RETREATED, CoopCombatNetCodec.EVT_SHIP_REMOVED ->
                    removePuppetShip(engine, ev.argInt1());
            case CoopCombatNetCodec.EVT_PILOT_SWITCH -> {
                // An observer has no cockpit: a switch addressed here would hand it a ship it must
                // not fly. Unaddressed (every pre-R5 1:1 frame) still means "the partner".
                if (session.isObserverClient()) {
                    break;
                }
                // R5-2 M2: a switch addressed to another pilot is not ours to apply. Unaddressed
                // (every pre-R5 1:1 frame) still means "the partner", as it always did.
                if (!session.targetsLocalPlayer(ev.playerId())) {
                    break;
                }
                int previousSeat = session.pilotedShipNetId();
                session.setPilotedShipNetId(ev.argInt1());
                ShipAPI next = shipsByNetId.get(ev.argInt1());
                boolean sameSeat = appliedSeatNetId > 0 && ev.argInt1() == appliedSeatNetId;
                if (next != null) {
                    try {
                        keepPilotCockpit(next);
                        engine.setPlayerShipExternal(next);
                        keepPilotCockpit(next);
                        inputCapture.resetForShipSwitch(next);
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                }
                // The one line that proves the authority's answer reached the cockpit. A seat whose
                // hull has not streamed in yet is not a failure: the spawn path seats it when it
                // arrives, and the input stream already names the new netId.
                if (sameSeat) {
                    // X did reach the authority, and the ring had no other hull: say so, otherwise a
                    // confirmed "stay in this ship" is indistinguishable from a dead key.
                    CoopLog.info(CoopLiveCombatClient.class, "Coop pilot switch: the authority kept our"
                            + " seat at netId=" + ev.argInt1() + " ("
                            + (next == null ? "hull not streamed" : shipNameOf(ev.argInt1()))
                            + "); no other hull was offered");
                    showCombatNotice(engine, CoopUiLang.tr(
                            "Ship unchanged: " + (next == null ? "#" + ev.argInt1() : shipNameOf(ev.argInt1()))
                                    + " (no other hull to switch to)",
                            "Корабль прежний: " + (next == null ? "#" + ev.argInt1() : shipNameOf(ev.argInt1()))
                                    + " (других своих корпусов нет)"));
                } else {
                    CoopLog.info(CoopLiveCombatClient.class, "Coop pilot switch: the authority moved our"
                            + " seat netId=" + previousSeat + " -> " + ev.argInt1()
                            + (next == null ? " (that hull has not streamed in yet)"
                            : " (" + shipNameOf(ev.argInt1()) + ")"));
                }
            }
            case CoopCombatNetCodec.EVT_PAUSE -> {
                boolean paused = ev.argInt1() != 0;
                session.setRemotePaused(paused, ev.text());
                try {
                    engine.setPaused(paused);
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
            case CoopCombatNetCodec.EVT_PVP_RESULT -> {
                // R5: the duel's verdict, not its end. The arena stays up so the player can read the
                // result; the result overlay ends it when they acknowledge, or after its own timeout.
                CoopPvpResult result = new CoopPvpResult(ev.argInt1(), ev.text(),
                        Math.max(0, ev.argInt2()));
                session.setPvpResult(result);
                CoopLog.info(CoopLiveCombatClient.class, "Coop PvP arena ended: " + result.describe()
                        + " (localTeam=" + session.pvpLocalTeam() + ")");
            }
            case CoopCombatNetCodec.EVT_COMBAT_END -> {
                // A duel that already has a verdict is allowed to finish reading it: the authority's
                // end-of-battle frame and the verdict travel on the same link, and the verdict is the
                // one the player must see. The overlay is the exit path in that case.
                if (session.pvpResult() != null) {
                    return false;
                }
                forceExit(engine);
                return true;
            }
            default -> {
            }
        }
        return false;
    }

    /**
     * Kills a puppet exactly once. Called both from {@code EVT_SHIP_DEAD}/{@code EVT_SHIP_HULK} and
     * from the DEAD/HULK state flags, so a lost event and a duplicated sample both end in one native
     * hulk instead of a wreck that keeps exploding at stream rate.
     */
    private void applyPuppetDeathOnce(CombatEngineAPI engine, int netId, ShipAPI ship,
                                      float x, float y, float radius) {
        CombatEngineAPI target = engine != null ? engine : currentEngine;
        // A dead hull is never re-created: a replayed spawn frame for it arrives after the fact.
        spawns.markGone(netId);
        if (ship == null || target == null || !ship.isAlive() || !deathVisualApplied.add(netId)) {
            return;
        }
        Vector2f pos = new Vector2f(x, y);
        try {
            target.spawnExplosion(pos, ship.getVelocity(), new Color(255, 165, 80, 240), radius, 0.9f);
            // Lift immunity briefly and deal lethal damage so Starsector creates the native hulk.
            // All four channels have to come off: configurePuppetShip zeroes hull, armour, shield AND
            // emp taken mults, so a raised shield used to swallow the lethal hit with a 0x multiplier
            // and the puppet never died.
            MutableShipStatsAPI st = ship.getMutableStats();
            if (st != null) {
                st.getHullDamageTakenMult().unmodify(PUPPET_IMMUNITY_ID);
                st.getArmorDamageTakenMult().unmodify(PUPPET_IMMUNITY_ID);
                st.getShieldDamageTakenMult().unmodify(PUPPET_IMMUNITY_ID);
                st.getEmpDamageTakenMult().unmodify(PUPPET_IMMUNITY_ID);
            }
            target.applyDamage(ship, pos, ship.getMaxHitpoints() * 10f,
                    DamageType.HIGH_EXPLOSIVE, 0f, true, false, null, false);
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    /**
     * Drops a puppet for good: map entry, interpolation target, death latch and the engine entity.
     * Shared by EVT_SHIP_REMOVED/RETREATED and the state-flag backstop so both paths count alike.
     */
    private void removePuppetShip(CombatEngineAPI engine, int netId) {
        ShipAPI ship = shipsByNetId.remove(netId);
        interpTargets.remove(netId);
        deathVisualApplied.remove(netId);
        // Gone for good: a replayed spawn frame must not put this hull back in the arena.
        spawns.markGone(netId);
        if (ship == null) {
            return;
        }
        removedShipCount++;
        CombatEngineAPI target = engine != null ? engine : currentEngine;
        if (target == null) {
            return;
        }
        try {
            target.removeEntity(ship);
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    private void suppressLocalAutonomy() {
        for (ShipAPI ship : shipsByNetId.values()) {
            if (ship == null) {
                continue;
            }
            try {
                if (!CoopPilotCockpit.needsHoldFireCommand(
                        ship.isAlive(), ship.isHulk(), ship.isHoldFire())) {
                    continue;
                }
                // Prevent client's local weapons from firing duplicate un-synced local shots.
                // HOLD_FIRE is a toggle in Ship.advance, so this is issued only when the flag is
                // down: issuing it every frame flipped the flag every frame and let autofire
                // through on half of them.
                ship.giveCommand(ShipCommand.HOLD_FIRE, null, 0);
            } catch (RuntimeException | LinkageError ignored) {
                // A hull the engine refuses to question is one frame of a puppet's autonomy, not a
                // reason to stop suppressing the rest of the arena.
            }
        }
    }

    /**
     * Makes the hull the player actually flies answer the keyboard. Two things have to be undone
     * here, and only on that hull:
     *
     * <ul>
     *   <li><b>The lock.</b> The puppet was instantiated from a bare {@code FleetMember} with no
     *       crew, so {@code canBeDeployedForCombat()} was false and the engine set
     *       {@code controlsLocked}. Vanilla's {@code CombatState.giveCommand} answers every key with
     *       "the ship is not ready for battle, controls are locked" and drops the command, which is
     *       exactly the report from the live battle. The flag never clears itself (it is sticky),
     *       and no CR threshold would unlock it (this install's {@code noDeployCRPercent} is 0).</li>
     *   <li><b>The guns.</b> With the controls unlocked, vanilla would also let this hull spawn its
     *       own copies of every shot - on top of the ones the authority streams - so the two weapon
     *       commands are blocked every frame. {@code blockedCommands} is cleared by
     *       {@code Ship.advance} each frame, hence "every frame".</li>
     * </ul>
     *
     * Turn, thrust, strafe, vent, shield, systems and the F8 switch keep working: the input that
     * matters is streamed to the authority, and this only stops the local hull from duplicating it.
     */
    private void keepPilotCockpit(ShipAPI ship) {
        try {
            if (ship.controlsLocked()) {
                ship.setControlsLocked(false);
                if (!unlockLogged) {
                    unlockLogged = true;
                    CoopLog.info(CoopLiveCombatClient.class,
                            "Coop puppet arena: unlocked controls of the piloted hull"
                                    + " (vanilla locks a crew-less fleet member as 'not ready for battle')");
                }
            }
            for (ShipCommand blocked : CoopPilotCockpit.localBlockedCommands()) {
                ship.blockCommandForOneFrame(blocked);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatClient.class,
                    "Coop could not open the cockpit of the piloted hull", ex);
        }
    }

    private void renderHudStatus(CombatEngineAPI engine, ShipAPI piloted) {
        try {
            if (session.isObserverClient()) {
                engine.maintainStatusForPlayerShip(HUD_STATUS_KEY, null,
                        CoopUiLang.tr("Co-op Live Combat", "Кооперативный бой"),
                        observerStatusLine(), false);
                return;
            }
            // A pilot with no hull yet is not an observer - saying so was the other half of the
            // "I am watching my own battle" confusion. The status line states the mode, the ship,
            // and (plainly) that command points do not exist on this side of a co-op battle.
            String shipLabel = piloted != null && piloted.getName() != null && !piloted.getName().isBlank()
                    ? piloted.getName() : "";
            String pauseSuffix = "";
            if (engine.isPaused() && !session.pausedByName().isEmpty()) {
                pauseSuffix = CoopUiLang.tr(" (Paused by " + session.pausedByName() + ")",
                        " (Пауза: " + session.pausedByName() + ")");
            }
            engine.maintainStatusForPlayerShip(HUD_STATUS_KEY, null,
                    CoopUiLang.tr("Co-op Live Combat", "Кооперативный бой"),
                    CoopPilotCockpit.pilotStatusLine(shipLabel, pauseSuffix), false);
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    /**
     * Observer camera: vanilla follows {@code getPlayerShip()}, which is a seatless shuttle pod here,
     * so the viewport is put under external control. With no hull focused the centre is the middle of
     * the live ships; with one it is that hull, followed frame by frame, so the observer watches the
     * fight from the side of a ship it owns without steering it.
     *
     * <p>This runs for a seat-less arena as well as for an {@code observer=true} one: without a hull
     * to fly there is no vanilla camera to inherit, and leaving the viewport alone was exactly the
     * "the camera does nothing in AI-ally mode" report.
     *
     * <p>Every write is a rect through {@link CoopObserverCamera}, and every switch reads the viewport
     * back and logs both numbers: a camera that "doesn't move" is then either a viewport that refused
     * the write (logged as NOT accepted, with the values it kept) or a focus that never changed.
     */
    private void applyObserverCamera(CombatEngineAPI engine, List<InputEventAPI> events,
                                     boolean observerMode) {
        // Focus first, so the HUD line and the camera agree even on a frame whose viewport refuses
        // external control.
        updateObserverFocus(events, observerMode);
        try {
            ViewportAPI vp = engine.getViewport();
            if (vp == null) {
                return;
            }
            vp.setExternalControl(true);
            observerViewportHeld = true;
            vp.setEverythingNearViewport(true);
            noteObserverShipBinding(engine);
            sweepStarterMarkers(engine);
            boolean overview = observerFocusNetId == CoopObserverFocus.OVERVIEW;
            Vector2f centre = CoopObserverFocus.focusPoint(focusedLocation(), shipsByNetId.values(),
                    engine.getMapWidth() * 0.5f, engine.getMapHeight() * 0.5f);
            CoopObserverCamera.Applied applied =
                    CoopObserverCamera.apply(vp, centre, CoopObserverCamera.viewMultFor(overview));

            boolean focusMoved = observerCameraFocusLogged != observerFocusNetId;
            boolean pressed = observerFocusNoticePending;
            observerFocusNoticePending = false;
            if (pressed || focusMoved) {
                observerCameraFocusLogged = observerFocusNetId;
                String what = "Coop observer camera: " + describeObserverFocus(observerFocusNetId)
                        + " " + observerPlaceInCycle() + " -> " + CoopObserverCamera.describe(applied);
                if (applied != null && !applied.accepted() && !observerCameraRefusedWarned) {
                    observerCameraRefusedWarned = true;
                    CoopLog.warn(CoopLiveCombatClient.class, what + " - the viewport did not take"
                            + " the requested centre/zoom; the camera will keep re-asking every frame");
                } else {
                    CoopLog.info(CoopLiveCombatClient.class, what);
                }
                if (pressed) {
                    showCombatNotice(engine, observerCameraNotice());
                }
            }
            if (!observerCameraLogged) {
                observerCameraLogged = true;
                CoopLog.info(CoopLiveCombatClient.class, "Coop observer camera: the viewport is"
                        + " driven by the co-op client (" + (observerMode ? "observer arena"
                        : "no seat yet: a pilot waiting for its hull")
                        + "), " + liveOwnNetIds().length + " own hull(s) to follow,"
                        + " [X]/[F8]/[] steps the focus forward, [[] back)");
            }
        } catch (RuntimeException | LinkageError ignored) {
            // A viewport that refuses external control only costs the observer the follow camera.
        }
    }

    /**
     * Names the hull vanilla would follow if external control ever lapsed. In the AI-ally arena that
     * used to be the temporary dummy fleet's flagship (the marker ship added only to open a
     * {@code CombatEngineAPI}), which read as "I am stuck to the host commander's ship". The launcher
     * now marks that hull as an ally so vanilla leaves the shuttle-pod player ship in place, and this
     * line is how the next log proves which of the two happened.
     */
    private void noteObserverShipBinding(CombatEngineAPI engine) {
        if (observerShipBindingLogged) {
            return;
        }
        observerShipBindingLogged = true;
        try {
            ShipAPI ship = engine.getPlayerShip();
            if (ship == null) {
                CoopLog.info(CoopLiveCombatClient.class,
                        "Coop observer camera: vanilla player ship is <none>");
                return;
            }
            String name;
            try {
                name = ship.getName() == null ? "" : ship.getName();
            } catch (RuntimeException | LinkageError ex) {
                name = "";
            }
            boolean streamed = shipsByNetId.containsValue(ship);
            boolean shuttle;
            try {
                shuttle = ship.isShuttlePod();
            } catch (RuntimeException | LinkageError ex) {
                shuttle = false;
            }
            CoopLog.info(CoopLiveCombatClient.class, "Coop observer camera: vanilla player ship is "
                    + (shuttle ? "a seatless shuttle pod" : "hull \"" + name + "\"")
                    + (shuttle ? "" : " owner=" + safeOwnerOf(ship))
                    + (streamed ? " (a streamed co-op hull)" : " (not a streamed co-op hull)")
                    + "; the observer camera does not follow it");
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    private static int safeOwnerOf(ShipAPI ship) {
        try {
            return ship.getOwner();
        } catch (RuntimeException | LinkageError ex) {
            return -1;
        }
    }

    /**
     * Removes the temporary hulls the arena was opened with. {@code initPuppetArena} sweeps on its
     * first frame, but vanilla deploys the dummy fleets' marker ships a moment later — the shipped log
     * said "removed 0 marker ship(s)" while the marker was still there, became the engine's player
     * ship and skewed the wide shot's centre of mass. This sweep runs until the arena is a few seconds
     * old and only ever removes a non-fighter the stream does not own, so a puppet (or a fighter a
     * puppet launched) is never touched.
     */
    private void sweepStarterMarkers(CombatEngineAPI engine) {
        if (shipsByNetId.isEmpty()
                || System.currentTimeMillis() - arenaStartedAtMillis > STARTER_MARKER_SWEEP_MILLIS) {
            return;
        }
        int removed = 0;
        for (ShipAPI ship : List.copyOf(engine.getShips())) {
            if (ship == null || shipsByNetId.containsValue(ship)) {
                continue;
            }
            try {
                if (!ship.isAlive() || ship.isHulk()
                        || ship.isFighter() || ship.isDrone() || ship.isStationModule()) {
                    continue;
                }
            } catch (RuntimeException | LinkageError ex) {
                continue;
            }
            try {
                engine.removeEntity(ship);
                removed++;
            } catch (RuntimeException | LinkageError ignored) {
                // A marker the engine refuses to remove is cosmetic; the sweep retries next frame.
            }
        }
        if (removed > 0) {
            starterMarkersSwept += removed;
            CoopLog.info(CoopLiveCombatClient.class, "Coop puppet arena: removed " + removed
                    + " local starter/marker hull(s) the stream does not own (total "
                    + starterMarkersSwept + "); the observer camera and HUD see only streamed ships");
        }
    }

    /** A combat HUD line the observer cannot miss on a key press; the status line is small. */
    private void showCombatNotice(CombatEngineAPI engine, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        try {
            CombatUIAPI ui = engine.getCombatUI();
            if (ui != null) {
                ui.addMessage(0, new Color(255, 210, 120), text);
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    /** Short line for the combat message log: the selected hull and its place in the cycle. */
    private String observerCameraNotice() {
        if (observerFocusNetId == CoopObserverFocus.OVERVIEW) {
            return CoopUiLang.tr("Observer: wide shot", "Наблюдатель: общий план");
        }
        String name = shipNameOf(observerFocusNetId);
        if (name.isEmpty()) {
            name = "#" + observerFocusNetId;
        }
        return CoopUiLang.tr("Observer: camera on " + name + " " + observerPlaceInCycle(),
                "Наблюдатель: камера на «" + name + "» " + observerPlaceInCycle());
    }

    /** " (2/7)" for the focused hull, empty when it is not in the cycle any more. */
    private String observerPlaceInCycle() {
        if (observerFocusNetId == CoopObserverFocus.OVERVIEW) {
            return "";
        }
        int[] liveOwn = liveOwnNetIds();
        int at = CoopObserverFocus.indexOf(observerFocusNetId, liveOwn);
        return at < 0 ? "" : "(" + (at + 1) + "/" + liveOwn.length + ")";
    }

    /**
     * Hands the viewport back to vanilla when a pilot seat finally arrives: the observer camera put
     * it under external control, and leaving it there would keep the engine from following the hull
     * the player now flies (the "camera is glued to one place" report). One write, not one per
     * frame: vanilla takes it from here.
     */
    private void releaseObserverCamera(CombatEngineAPI engine) {
        if (!observerViewportHeld) {
            return;
        }
        observerViewportHeld = false;
        try {
            ViewportAPI vp = engine.getViewport();
            if (vp != null) {
                vp.setExternalControl(false);
            }
            CoopLog.info(CoopLiveCombatClient.class, "Coop observer camera: handed the viewport back to"
                    + " vanilla (a pilot seat exists: netId=" + session.pilotedShipNetId() + ")");
        } catch (RuntimeException | LinkageError ignored) {
            // A viewport that refuses to be handed back only costs the first frames of the cockpit.
        }
    }

    /**
     * Reports a seat change once: a HUD line the pilot cannot miss, plus the log line that proves the
     * engine took the hull. The old cockpit gave no feedback at all, so a switch that landed on a
     * hull of the same class, or one the engine quietly refused, read exactly like a dead key.
     */
    private void notePilotSeatApplied(CombatEngineAPI engine, ShipAPI piloted) {
        int netId = session.pilotedShipNetId();
        if (netId == appliedSeatNetId) {
            return;
        }
        int previous = appliedSeatNetId;
        appliedSeatNetId = netId;
        String name = shipNameOf(netId);
        if (name.isEmpty()) {
            try {
                name = piloted.getName() == null ? "" : piloted.getName().trim();
            } catch (RuntimeException | LinkageError ignored) {
                name = "";
            }
        }
        if (name.isEmpty()) {
            name = "#" + netId;
        }
        boolean engineTook;
        ShipAPI engineShip;
        try {
            engineShip = engine.getPlayerShip();
            engineTook = engineShip == piloted;
        } catch (RuntimeException | LinkageError ex) {
            engineShip = null;
            engineTook = false;
        }
        // Hand the viewport back with the new hull already in the middle: the release only drops
        // external control, and the first vanilla frame would otherwise re-centre a frame later. The
        // multiplier is vanilla's own (1.0), so a player zoom set afterwards is not fought.
        String camera = "";
        if (engineTook) {
            try {
                Vector2f at = piloted.getLocation();
                CoopObserverCamera.Applied applied = CoopObserverCamera.apply(
                        engine.getViewport(), at, 1f);
                camera = " | camera: " + CoopObserverCamera.describeCentreAndZoom(applied);
            } catch (RuntimeException | LinkageError ignored) {
                camera = " | camera: could not be re-centred";
            }
        }
        CoopLog.info(CoopLiveCombatClient.class, "Coop pilot ship: seat netId="
                + (previous < 0 ? "none" : String.valueOf(previous)) + " -> " + netId
                + " (\"" + name + "\"), setPlayerShipExternal " + (engineTook
                ? "took: the camera and HUD now follow this hull"
                : "did NOT take (engine player ship is "
                + (engineShip == null ? "<none>"
                : "\"" + safeShipName(engineShip) + "\"") + ")") + camera);
        showCombatNotice(engine, CoopUiLang.tr(
                "Ship: " + name + " | you have control",
                "Корабль: " + name + " | управление у тебя"));
    }

    private static String safeShipName(ShipAPI ship) {
        try {
            return ship.getName() == null ? "" : ship.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * The observer's focus state, kept in one place:
     * <ul>
     *   <li>{@code X} (the same default key the pilot switches ships with, plus the {@code F8} /
     *       {@code ]} aliases and {@code [} backwards) steps to the next own hull, and one step past
     *       the last hull is the overview again;</li>
     *   <li>a focused hull that died or left the arena hands the camera to the next own hull, or to
     *       the overview when none is left: the observer never sits on a wreck.</li>
     * </ul>
     * Nothing here is networked — an observer's fleet is flown by the authority's AI.
     */
    private void updateObserverFocus(List<InputEventAPI> events, boolean consumeFocusKeys) {
        int[] liveOwn = liveOwnNetIds();

        int before = observerFocusNetId;
        if (before != CoopObserverFocus.OVERVIEW && CoopObserverFocus.indexOf(before, liveOwn) < 0) {
            observerFocusNetId = CoopObserverFocus.focusAfterLoss(before, liveOwn);
            observerFocusNoticePending = true;
            CoopLog.info(CoopLiveCombatClient.class, "Coop observer focus: hull netId=" + before
                    + " is gone, camera moved to " + describeObserverFocus(observerFocusNetId)
                    + " (" + liveOwn.length + " own hull(s) left)");
        }

        // A seat-less *pilot* keeps the switch key for the authority: the press has to ask for a
        // seat, and the camera is only there so the battle is watchable meanwhile.
        int step = consumeFocusKeys ? observerSwitchStep(events) : 0;
        if (step != 0) {
            int key = lastObserverFocusKey;
            observerFocusNetId = CoopObserverFocus.stepFocusNetId(observerFocusNetId, liveOwn, step);
            // Shown and logged by the camera frame even when the cycle has one hull (netId unchanged),
            // otherwise a press on a single-ship fleet would still read as "the key does nothing".
            observerFocusNoticePending = true;
            CoopLog.info(CoopLiveCombatClient.class, "Coop observer focus: ["
                    + CoopShipSwitchKey.nameOf(key) + "] -> " + describeObserverFocus(observerFocusNetId)
                    + " (" + liveOwn.length + " own hull(s) alive)");
        }
    }

    /**
     * One step per press, taken from three sources in order: the pre-core queue (the pass that sees
     * the frame's real key events before Starsector's own controls consume them), this frame's event
     * list, and the polling edge. The polling latches advance on every call even when a better source
     * already answered, so one physical press never steps the camera twice.
     */
    private int observerSwitchStep(List<InputEventAPI> events) {
        int fromQueue = inputCapture.takeSwitchKeyPress();
        int queueKey = inputCapture.lastSwitchKey();

        int fromEvents = 0;
        int eventKey = 0;
        if (events != null) {
            for (InputEventAPI ev : events) {
                if (ev == null) {
                    continue;
                }
                try {
                    if (ev.isConsumed() || !ev.isKeyDownEvent()) {
                        continue;
                    }
                    int key = ev.getEventValue();
                    int delta = CoopObserverFocus.deltaForKey(key);
                    if (delta != 0) {
                        fromEvents = delta;
                        eventKey = key;
                        break;
                    }
                } catch (RuntimeException | LinkageError ignored) {
                    // An event we cannot read is not a press.
                }
            }
        }

        // Polled backstop for a press Starsector consumed before our plugin saw the event.
        int polledKey = 0;
        int polled = 0;
        boolean nextDown = observerKeyDown(Keyboard.KEY_X)
                || observerKeyDown(Keyboard.KEY_F8)
                || observerKeyDown(Keyboard.KEY_RBRACKET);
        if (nextDown && !prevObserverFocusKeyDown) {
            polled = CoopShipSwitchKey.NEXT;
            polledKey = observerKeyDown(Keyboard.KEY_X) ? Keyboard.KEY_X
                    : (observerKeyDown(Keyboard.KEY_F8) ? Keyboard.KEY_F8 : Keyboard.KEY_RBRACKET);
        }
        prevObserverFocusKeyDown = nextDown;

        boolean previousDown = observerKeyDown(Keyboard.KEY_LBRACKET);
        if (previousDown && !prevObserverFocusPrevDown && polled == 0) {
            polled = CoopShipSwitchKey.PREVIOUS;
            polledKey = Keyboard.KEY_LBRACKET;
        }
        prevObserverFocusPrevDown = previousDown;

        if (fromQueue != 0) {
            lastObserverFocusKey = queueKey;
            return fromQueue;
        }
        if (fromEvents != 0) {
            lastObserverFocusKey = eventKey;
            return fromEvents;
        }
        lastObserverFocusKey = polledKey;
        return polled;
    }

    private static boolean observerKeyDown(int key) {
        try {
            return Keyboard.isCreated() && Keyboard.isKeyDown(key);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** The observer camera's current focus: a netId, or {@link CoopObserverFocus#OVERVIEW}. */
    int observerFocusNetId() {
        return observerFocusNetId;
    }

    /** Own hulls still in the arena, ascending: the order the focus cycle walks. */
    private int[] liveOwnNetIds() {
        int[] own = CoopObserverFocus.ownNetIds(
                session.localPlayerId(), ownerPlayerIdByNetId, teamByNetId);
        return CoopObserverFocus.liveOrder(own, netId -> isLivePuppet(shipsByNetId.get(netId)));
    }

    /** The focused hull's current location, or null when the focus is the overview or the hull is gone. */
    private Vector2f focusedLocation() {
        if (observerFocusNetId == CoopObserverFocus.OVERVIEW) {
            return null;
        }
        ShipAPI ship = shipsByNetId.get(observerFocusNetId);
        if (!isLivePuppet(ship)) {
            return null;
        }
        try {
            return new Vector2f(ship.getLocation());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static boolean isLivePuppet(ShipAPI ship) {
        if (ship == null) {
            return false;
        }
        try {
            return ship.isAlive() && !ship.isHulk() && ship.getLocation() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * The observer's HUD line: the wide shot, or the hull the camera is on and its place in the
     * cycle ("2/3"), so a key press always shows what it did.
     */
    private String observerStatusLine() {
        if (observerFocusNetId == CoopObserverFocus.OVERVIEW) {
            int live = liveOwnNetIds().length;
            return CoopUiLang.tr(
                    "Observer: wide shot (" + live + " own ship(s)) | [X] Next own ship",
                    "Наблюдатель: общий план (" + live + " своих) | [X] Следующий свой корабль");
        }
        String name = shipNameOf(observerFocusNetId);
        if (name.isEmpty()) {
            name = "#" + observerFocusNetId;
        }
        int[] liveOwn = liveOwnNetIds();
        int at = CoopObserverFocus.indexOf(observerFocusNetId, liveOwn);
        String place = at < 0 ? "" : " (" + (at + 1) + "/" + liveOwn.length + ")";
        return CoopUiLang.tr(
                "Observer: camera on " + name + place + " | [X] Next own ship",
                "Наблюдатель: камера на «" + name + "»" + place + " | [X] Следующий свой корабль");
    }

    private String shipNameOf(int netId) {
        ShipAPI ship = shipsByNetId.get(netId);
        if (ship == null) {
            return "";
        }
        try {
            String name = ship.getName();
            return name == null ? "" : name.trim();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private String describeObserverFocus(int netId) {
        if (netId == CoopObserverFocus.OVERVIEW) {
            return "overview";
        }
        String name = shipNameOf(netId);
        return "netId=" + netId + (name.isEmpty() ? "" : " \"" + name + "\"");
    }

    /**
     * Middle of the live puppet ships, falling back to the map centre when nothing has streamed in
     * yet. The rule itself lives in {@link CoopObserverFocus} so the observer camera stays testable
     * without an engine; this stays as the client's own seam.
     */
    static Vector2f centerOf(Collection<ShipAPI> ships, float fallbackX, float fallbackY) {
        return CoopObserverFocus.centerOf(ships, fallbackX, fallbackY);
    }

    private static float lerpAngle(float from, float to, float t) {
        float diff = ((to - from + 540f) % 360f) - 180f;
        return ((from + diff * t) % 360f + 360f) % 360f;
    }

    private static Color damageTypeColor(int ord) {
        DamageType[] vals = DamageType.values();
        if (ord < 0 || ord >= vals.length) {
            return new Color(255, 195, 110, 220);
        }
        return switch (vals[ord]) {
            case KINETIC -> new Color(210, 235, 255, 220);
            case HIGH_EXPLOSIVE -> new Color(255, 155, 70, 230);
            case ENERGY -> new Color(150, 210, 255, 230);
            case FRAGMENTATION -> new Color(255, 210, 120, 210);
            default -> new Color(255, 220, 160, 220);
        };
    }
}

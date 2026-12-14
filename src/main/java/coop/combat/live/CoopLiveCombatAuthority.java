package coop.combat.live;

import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.BattleObjectiveAPI;
import com.fs.starfarer.api.combat.BeamAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.FluxTrackerAPI;
import com.fs.starfarer.api.combat.MissileAPI;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.CoopAuthoritySpawnGate;
import coop.combat.CoopBattleBridge;
import coop.combat.live.CoopCombatNetCodec.ArmorCell;
import coop.combat.live.CoopCombatNetCodec.ArmorDelta;
import coop.combat.live.CoopCombatNetCodec.BeamSample;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.MissileSample;
import coop.combat.live.CoopCombatNetCodec.ObjectiveInit;
import coop.combat.live.CoopCombatNetCodec.ProjectileHit;
import coop.combat.live.CoopCombatNetCodec.ProjectileHitBatch;
import coop.combat.live.CoopCombatNetCodec.ProjectileSpawn;
import coop.combat.live.CoopCombatNetCodec.ProjectileSpawnBatch;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.combat.live.CoopCombatNetCodec.ShipStateBatch;
import coop.combat.live.CoopCombatNetCodec.ShipStateSample;
import coop.combat.live.CoopCombatNetCodec.ShipTime;
import coop.combat.live.CoopCombatNetCodec.SlotWeapon;
import coop.combat.live.CoopCombatNetCodec.TimeFlow;
import coop.pvp.CoopPvpMatch;
import coop.pvp.CoopPvpResult;
import coop.pvp.CoopPvpSetup;
import coop.pvp.CoopPvpSides;
import coop.net.CoopMessages;
import coop.util.CoopLog;
import org.lwjgl.util.vector.Vector2f;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Authority-side real-time combat streamer. Runs inside the engaging player's native
 * {@link CombatEngineAPI}, attaches one {@link CoopRemotePilotShipAI} per joining client to that
 * client's own ship, and streams full live world state (ships, fighters, shields, delta-compressed
 * armor grid, flux, ship systems, turrets, ballistic/energy projectiles, guided missiles, beams,
 * explosions, objectives, and pause state) to every puppet combat client.
 *
 * <p>R5-2 M2: the world stream (states, armor, projectiles, missiles, beams) is shared and stays on
 * the unaddressed wire; only what belongs to one pilot - the {@code COMBAT_INIT} seat and every
 * {@code EVT_PILOT_SWITCH} - is addressed. A battle with one client therefore produces exactly the
 * pre-R5 frames, and a battle with two seats each client from its own hulls.
 */
public final class CoopLiveCombatAuthority {

    private static final long STATE_INTERVAL_MILLIS = 38L;     // ~26 Hz ship/shield/flux/turret UDP
    private static final long ARMOR_INTERVAL_MILLIS = 110L;    // ~9 Hz sparse armor deltas TCP
    private static final long MISSILE_INTERVAL_MILLIS = 55L;   // ~18 Hz guided missile UDP
    private static final long BEAM_INTERVAL_MILLIS = 50L;      // ~20 Hz beam rays UDP
    /** ~1.3 Hz set-difference of tracked netIds against {@code engine.getShips()}. */
    private static final long REMOVAL_SWEEP_INTERVAL_MILLIS = 750L;
    /** How often the authority says what its stream carries, split by owner. */
    private static final long STREAM_LOG_INTERVAL_MILLIS = 5_000L;
    /** Cadence of the authority's spawn audit line (see {@link CoopAuthoritySpawnGate#auditLine()}). */
    private static final long SPAWN_AUDIT_INTERVAL_MILLIS = 5_000L;
    /** How long a spawn-replay request marks new hulls as "{@code source=resync}". */
    private static final long RESYNC_SOURCE_WINDOW_MILLIS = 2_000L;

    /**
     * Transport seam decoupled from {@code CoopNetPump} for clean unit testing.
     *
     * <p>The two-argument forms are the 1:1 wire exactly as it always was ("to the partner"). The
     * addressed overloads (R5-2 M1) let a caller name the peer; their default bodies delegate to the
     * broadcast form, so every existing transport - including every test fake - keeps working
     * unchanged, and the pump is the only place that turns an id into a real unicast.
     */
    public interface Transport {
        void sendTcp(CoopMessages.Type type, String body);

        void sendUdp(CoopMessages.Type type, String body, long nowMillis);

        /** Sends {@code body} to {@code peerId} only. Defaults to the 1:1 broadcast form. */
        default void sendTcp(String peerId, CoopMessages.Type type, String body) {
            sendTcp(type, body);
        }

        /** Sends {@code body} to {@code peerId} only. Defaults to the 1:1 broadcast form. */
        default void sendUdp(String peerId, CoopMessages.Type type, String body, long nowMillis) {
            sendUdp(type, body, nowMillis);
        }
    }

    private static final class TrackedProj {
        final int projId;
        final boolean missile;
        float lastX;
        float lastY;
        float damage;
        int damageTypeOrdinal;
        boolean shieldHit;
        int targetShipNetId;
        boolean seenThisFrame;

        TrackedProj(int projId, boolean missile, float x, float y, float damage, int dmgType) {
            this.projId = projId;
            this.missile = missile;
            this.lastX = x;
            this.lastY = y;
            this.damage = damage;
            this.damageTypeOrdinal = dmgType;
        }
    }

    private final CoopLiveCombatSession session;
    private final Transport transport;
    private final LongSupplier clockMillis;
    private final String authorityName;

    private boolean initialized;
    private int nextShipNetId = 1;
    private int nextProjId = 1;
    private int stateTickSeq;
    private int missileTickSeq;
    private int beamTickSeq;

    private long nextStateAtMillis;
    private long nextArmorAtMillis;
    private long nextMissileAtMillis;
    private long nextBeamAtMillis;
    private long nextRemovalSweepAtMillis;
    private long nextStreamLogAtMillis;
    private boolean lastSentBeamsNonEmpty;
    private boolean lastPausedState;
    private boolean applyingRemotePause;

    private final IdentityHashMap<ShipAPI, Integer> shipToNetId = new IdentityHashMap<>();
    private final Map<Integer, ShipAPI> netIdToShip = new HashMap<>();
    /**
     * Every {@code COMBAT_SPAWN} this battle has already sent, by netId. A spawn goes out exactly
     * once, so a client that only got its seat after the arena had been streaming never sees those
     * hulls unless they are replayed to it (see {@link #resendKnownSpawns(String, String)}).
     */
    private final Map<Integer, ShipSpawn> spawnByNetId = new LinkedHashMap<>();
    private final Map<Integer, Boolean> shipAliveLatch = new HashMap<>();
    private final Map<Integer, byte[][]> armorCache = new HashMap<>();
    /**
     * R5-2 M2: hulls per client, keyed by the player the spawn was stamped with. The pre-R5 code had
     * one set because there was one partner; "whose ship is this" is now answered per player.
     */
    private final Map<String, Set<Integer>> ownedShipNetIdsByPlayer = new LinkedHashMap<>();
    /**
     * R11: sandbox hulls the host spawned for the guest. The sandbox has no mirror fleet to match
     * member ids against, so the arena registers "this member id belongs to that player" here and
     * discovery stamps the hull with the same ownership an ordinary mirror hull gets. The map is
     * per battle and cleared with the rest of the authority state.
     */
    private final Map<String, String> sandboxOwnerByMemberId = new LinkedHashMap<>();
    /** One live pilot seat per client. A 1:1 battle has exactly one, the partner's. */
    private final Map<String, PilotSeat> seatsByPlayer = new LinkedHashMap<>();
    /**
     * Shots per hull net id, counted where the authority already walks every projectile (a new
     * {@code TrackedProj} is a new shot), so the fire-rate line costs no extra scan. See
     * {@link CoopFireRateProbe}.
     */
    private final Map<Integer, Integer> shotsByNetId = new HashMap<>();
    private static final long FIRE_RATE_LOG_INTERVAL_MILLIS = 5_000L;
    private long nextFireRateLogAtMillis;

    /**
     * R5 PvP: the duel's end-condition state machine, one per arena. Created on the first pvp frame
     * and cleared with the rest of the per-battle state, so a re-armed arena starts a fresh clock.
     */
    private CoopPvpMatch pvpMatch;
    /** R5: the training arena's battle-end hold has been applied to its engine. */
    private boolean pvpDoNotEndApplied;
    /** Last netId each client sat in, so a re-seat after a death is reported exactly once. */
    private final Map<String, Integer> lastSeatNetIdByPlayer = new HashMap<>();
    /** Clients that already received their {@code COMBAT_INIT} for this battle. */
    private final Set<String> clientsWithInit = new LinkedHashSet<>();
    /**
     * R8.9: clients that came back after a link drop with no seat left (their hull died while the
     * socket was down) and were reopened as observers. Kept so a seat that appears later upgrades
     * them into the fight instead of leaving them watching it, and so a client that asked for an
     * arena is never sent a second one.
     */
    private final Set<String> rejoinedAsObserver = new LinkedHashSet<>();

    /** The first frame's arena geometry and objectives, replayed to a client that joins later. */
    private float initMapWidth = 14_000f;
    private float initMapHeight = 14_000f;
    private List<ObjectiveInit> initObjectives = List.of();
    private final IdentityHashMap<DamagingProjectileAPI, TrackedProj> trackedProjs = new IdentityHashMap<>();
    private final Map<String, Integer> objectiveOwnerCache = new HashMap<>();
    /**
     * The authority's spawn gate: the "one hull, one ship, one netId" rule, checked before a newly
     * seen ship is given a netId and therefore before it can ever reach the wire. Fed by the engine
     * itself, so it holds no matter which path spawned the hull, which owner key that path used, or
     * how many deploy latches were reset in between. R13: the gate keeps one table per battle, and
     * every call here names this authority's battle id, so a battle running in another system on the
     * same machine neither sees these hulls nor loses its own. Released with the netId table it
     * describes, in {@link #resetState()}.
     */
    private final CoopAuthoritySpawnGate spawnGate = CoopAuthoritySpawnGate.instance();
    /** Next "Coop authority spawn audit" line; 5 s, so a report reads as a timeline. */
    private long nextSpawnAuditAtMillis;
    /** One diagnostic line per battle: what the mirror roster looked like against what the engine has. */
    private boolean discoveryDiagnosticsLogged;
    /** True once the initial deploy's hulls have been discovered; later admissions are mid-battle. */
    private boolean discoverySettled;
    /** And one more the moment the first remote-owned hull is actually matched. */
    private boolean firstOwnedShipLogged;
    /** Wall clock of the authority's first combat frame, for the "nobody matched" warning. */
    private long battleStartedAtMillis;
    private boolean noOwnedShipsWarned;
    /** Clients whose COMBAT_INIT is being held back for want of a seat; logged once each. */
    private final Set<String> lateInitWaitingLogged = new LinkedHashSet<>();

    /** One client's seat: the hull it flies and the AI that turns its input into ship commands. */
    private static final class PilotSeat {
        final String playerId;
        final ShipAPI ship;
        final int netId;
        final CoopRemotePilotShipAI ai;

        PilotSeat(String playerId, ShipAPI ship, int netId, CoopRemotePilotShipAI ai) {
            this.playerId = playerId;
            this.ship = ship;
            this.netId = netId;
            this.ai = ai;
        }
    }

    /** The engine of the frame in progress; only used to recognise the locally piloted ship. */
    private transient CombatEngineAPI currentEngine;

    public CoopLiveCombatAuthority(CoopLiveCombatSession session, Transport transport,
                                   LongSupplier clockMillis, String authorityName) {
        this.session = Objects.requireNonNull(session, "session");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.authorityName = authorityName == null || authorityName.isBlank() ? "Host" : authorityName.trim();
    }

    public void onFrame(CombatEngineAPI engine, Set<String> partnerFleetMemberIds, long nowMillis) {
        onFrame(engine, memberIdsByPlayer(partnerFleetMemberIds), nowMillis);
    }

    /**
     * R5-2 M1/M2: the same frame, but with every remote player's fleet members. Ownership of a
     * spawned ship is decided per member id, so each client gets its own {@code ownerPlayerId} and,
     * from there, its own pilot seat ({@link #sendCombatInits}, {@link #maintainRemotePilotShips}).
     */
    public void onFrame(CombatEngineAPI engine, Map<String, Set<String>> memberIdsByPlayer, long nowMillis) {
        if (engine == null || session.role() != CoopLiveCombatSession.Role.AUTHORITY) {
            return;
        }
        currentEngine = engine;
        String battleId = session.battleId();
        try {
            if (!initialized) {
                // The gate describes this authority's netId table. A freshly started battle (a new
                // authority object, or one whose state was reset) starts it from nothing; a
                // mid-battle latch reset must never clear it, which is why it is not tied to
                // CoopBattleBridge's deploy guard. R13: named by battle, so a reset here cannot
                // reach a battle running in another system on the same machine.
                spawnGate.reset(battleId);
                spawnGate.beginBattle(battleId);
            }
            // R5: a duel's battle stays open until its verdict has been read and acknowledged. The
            // moment the host's own hull dies vanilla would end the combat on the defeat screen -
            // before the authority's PVP_RESULT could show what actually happened.
            if (session.isPvpBattle() && !pvpDoNotEndApplied) {
                pvpDoNotEndApplied = true;
                try {
                    engine.setDoNotEndCombat(true);
                } catch (RuntimeException | LinkageError ignored) {
                    // A hold the engine refuses does not change the streamed verdict.
                }
            }
            // 1. Discover any new ships/fighters/modules & assign netIds
            List<ShipAPI> allShips = engine.getShips();
            List<ShipSpawn> newSpawns = discoverNewShips(battleId, allShips, memberIdsByPlayer,
                    nowMillis);

            // 2. First frame: send COMBAT_INIT before COMBAT_SPAWN
            if (!initialized) {
                initialized = true;
                battleStartedAtMillis = nowMillis;
                lastPausedState = engine.isPaused();
                pickInitialPilotShips(nowMillis);
                List<ObjectiveInit> objs = captureObjectives(engine);
                sendCombatInits(engine, battleId, objs);
            }

            // 2b. A roster that was empty or unmatched on the first frame is exactly the drop-in
            // failure: the guest is streamed an arena with no hull of its own. Say so once, at the
            // point where a human reading the log needs it (five seconds in), not on every frame.
            maybeWarnNoOwnedShips(battleId, memberIdsByPlayer, nowMillis);

            // 2c. R5: a PvP arena ends when a side has no ships left, or when its clock runs out.
            // Decided before the streams so the verdict can never be one frame behind a wipe.
            tickPvpMatch(engine, battleId, nowMillis);

            // 3. Emit newly spawned ships reliably over TCP
            for (ShipSpawn sp : newSpawns) {
                transport.sendTcp(CoopMessages.Type.COMBAT_SPAWN, CoopCombatNetCodec.encodeSpawn(sp));
            }

            // 3a. The one line that answers "did the authority announce a hull twice": every path
            // that puts a ship in this engine is counted by source, and every refused second copy is
            // counted too. 5 s, so a report can be read as a timeline instead of one final total.
            if (nowMillis >= nextSpawnAuditAtMillis) {
                nextSpawnAuditAtMillis = nowMillis + SPAWN_AUDIT_INTERVAL_MILLIS;
                CoopLog.info(CoopLiveCombatAuthority.class, spawnGate.auditLine(battleId));
            }

            // 3b. Drop ships that left the engine without an alive->dead transition (fighter docked,
            // hulk pulled, station removed). Throttled: this is a map walk, not a per-frame job.
            sweepVanishedShips(battleId, allShips, nowMillis);

            // 4. Handle inbound events from the clients (pilot switch, pause)
            processInboundEvents(engine, battleId, nowMillis);

            // 5. Re-attach remote AI if a client's piloted ship died or input resumed after timeout
            maintainRemotePilotShips(battleId, nowMillis);

            // 6. Pause synchronization (local Space press -> partner)
            boolean pausedNow = engine.isPaused();
            if (pausedNow != lastPausedState) {
                lastPausedState = pausedNow;
                if (!applyingRemotePause) {
                    transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                            CoopCombatNetCodec.encodeEvent(new CombatEvent(
                                    battleId, CoopCombatNetCodec.EVT_PAUSE,
                                    pausedNow ? 1 : 0, 0, 0f, 0f, 0f, 0f, 0f, authorityName)));
                }
            }
            applyingRemotePause = false;

            // 7. Detect deaths / hulks / removals and objective owner flips
            detectShipLifecycleEvents(engine, battleId, allShips);
            detectObjectiveFlips(engine, battleId);

            // 8. Track projectile & missile spawns and hits (every frame so zero shots are missed)
            trackProjectilesAndMissiles(engine, battleId);

            // 9. Throttled high-frequency UDP streams
            if (nowMillis >= nextStateAtMillis) {
                nextStateAtMillis = nowMillis + STATE_INTERVAL_MILLIS;
                streamShipStates(engine, battleId, allShips, nowMillis);
            }
            if (nowMillis >= nextArmorAtMillis) {
                nextArmorAtMillis = nowMillis + ARMOR_INTERVAL_MILLIS;
                streamArmorDeltas(battleId, allShips);
            }
            if (nowMillis >= nextMissileAtMillis) {
                nextMissileAtMillis = nowMillis + MISSILE_INTERVAL_MILLIS;
                streamMissileStates(engine, battleId, nowMillis);
            }
            if (nowMillis >= nextBeamAtMillis) {
                nextBeamAtMillis = nowMillis + BEAM_INTERVAL_MILLIS;
                streamBeams(engine, battleId, nowMillis);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatAuthority.class, "Coop live combat authority frame error", ex);
        }
    }

    /**
     * R5: one PvP frame. Counts the live hulls on each side, feeds the match, and when it ends sends
     * the guest one {@code EVT_PVP_RESULT} and records the same verdict locally.
     *
     * <p>Counting rules: a fighter is not a side (a wing outliving its carrier is not a fleet), a
     * station module is a part of one hull, and a hulk is a wreck. What is left is the ships a player
     * can still fight with, which is the only thing "ran out of ships" can honestly mean.
     *
     * <p>Sending the verdict is exactly once: the session's result is the latch, and a second frame
     * would only repeat a decision both sides already have.
     */
    private void tickPvpMatch(CombatEngineAPI engine, String battleId, long nowMillis) {
        CoopPvpSetup setup = session.pvpSetup();
        if (setup == null || session.pvpResult() != null) {
            return;
        }
        if (pvpMatch == null) {
            pvpMatch = CoopPvpMatch.forSetup(setup);
        }
        int hostAlive = countAliveTeam(engine, setup.hostTeam(), setup);
        int guestAlive = countAliveTeam(engine, setup.guestTeam(), setup);
        CoopPvpMatch.Outcome outcome = pvpMatch.observe(hostAlive, guestAlive, nowMillis);
        if (outcome == CoopPvpMatch.Outcome.ONGOING) {
            return;
        }
        CoopPvpResult result = CoopPvpResult.of(pvpMatch, setup, nowMillis);
        session.setPvpResult(result);
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop PvP arena ended: " + result.describe()
                + " battle=" + battleId + " hostAlive=" + hostAlive + " guestAlive=" + guestAlive
                + " seats=" + CoopPvpSides.describe(session.pvpSeats()));
        CombatEvent event = new CombatEvent(battleId, CoopCombatNetCodec.EVT_PVP_RESULT,
                result.winnerTeam(), (int) Math.min(Integer.MAX_VALUE, result.elapsedSeconds()),
                0f, 0f, 0f, 0f, 0f, result.reason());
        String body = CoopCombatNetCodec.encodeEvent(event);
        try {
            for (String client : session.clients()) {
                transport.sendTcp(client, CoopMessages.Type.COMBAT_EVENT, body);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatAuthority.class,
                    "Coop PvP: could not send the result to the guest", ex);
        }
    }

    /** Live, fightable hulls one team has in this engine; see {@link #tickPvpMatch}. */
    private int countAliveTeam(CombatEngineAPI engine, int team, CoopPvpSetup setup) {
        if (engine == null || setup == null || team == CoopPvpSetup.TEAM_UNKNOWN) {
            return 0;
        }
        int count = 0;
        for (ShipAPI ship : engine.getShips()) {
            if (ship == null || safeIsFighter(ship) || safeIsModule(ship)) {
                continue;
            }
            if (setup.teamOfOwner(safeOwner(ship)) != team) {
                continue;
            }
            try {
                if (ship.isAlive() && !ship.isHulk()) {
                    count++;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A hull that cannot answer is not counted as a fighting ship.
            }
        }
        return count;
    }

    /** A station module is part of its parent hull, never a hull of its own in a ship count. */
    private static boolean safeIsModule(ShipAPI ship) {
        try {
            return ship.isStationModule();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    public void finishBattle() {
        String battleId = session.battleId();
        if (initialized && !battleId.isEmpty()) {
            try {
                transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                        CoopCombatNetCodec.encodeEvent(new CombatEvent(
                                battleId, CoopCombatNetCodec.EVT_COMBAT_END,
                                0, 0, 0f, 0f, 0f, 0f, 0f, "")));
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        resetState();
    }

    public void resetState() {
        initialized = false;
        nextShipNetId = 1;
        nextProjId = 1;
        stateTickSeq = 0;
        missileTickSeq = 0;
        beamTickSeq = 0;
        nextStateAtMillis = 0L;
        nextArmorAtMillis = 0L;
        nextMissileAtMillis = 0L;
        nextBeamAtMillis = 0L;
        nextRemovalSweepAtMillis = 0L;
        nextStreamLogAtMillis = 0L;
        lastSentBeamsNonEmpty = false;
        shipToNetId.clear();
        netIdToShip.clear();
        spawnByNetId.clear();
        shipAliveLatch.clear();
        armorCache.clear();
        // The spawn gate describes exactly this netId table, so it is cleared with it - and only
        // with it. A new battle starts with no hulls; a mid-battle latch reset must not resurrect a
        // fleet the engine still holds. R13: this battle's table is closed (released from the gate's
        // map) rather than wiped, so a second battle running in another system keeps its own.
        spawnGate.close(session.battleId());
        nextSpawnAuditAtMillis = 0L;
        ownedShipNetIdsByPlayer.clear();
        sandboxOwnerByMemberId.clear();
        seatsByPlayer.clear();
        lastSeatNetIdByPlayer.clear();
        clientsWithInit.clear();
        rejoinedAsObserver.clear();
        discoveryDiagnosticsLogged = false;
        discoverySettled = false;
        firstOwnedShipLogged = false;
        battleStartedAtMillis = 0L;
        noOwnedShipsWarned = false;
        lateInitWaitingLogged.clear();
        initObjectives = List.of();
        initMapWidth = 14_000f;
        initMapHeight = 14_000f;
        trackedProjs.clear();
        objectiveOwnerCache.clear();
        pvpMatch = null;
        pvpDoNotEndApplied = false;
    }

    /**
     * Lifts the 1:1 argument into the N-owner shape without changing its meaning: one non-empty set
     * becomes exactly one entry keyed by the partner, and an empty set becomes no owners at all -
     * which is what {@code partnerFleetMemberIds == null || isEmpty} already did.
     */
    private Map<String, Set<String>> memberIdsByPlayer(Set<String> partnerFleetMemberIds) {
        if (partnerFleetMemberIds == null || partnerFleetMemberIds.isEmpty()) {
            return Map.of();
        }
        return Map.of(session.partnerPlayerId(), partnerFleetMemberIds);
    }

    /** Package-private so ownership can be pinned without an engine; see the multi-client test. */
    List<ShipSpawn> discoverNewShips(String battleId, List<ShipAPI> allShips,
                                     Map<String, Set<String>> memberIdsByPlayer) {
        return discoverNewShips(battleId, allShips, memberIdsByPlayer, clockMillis.getAsLong());
    }

    /**
     * Discovery: every hull in the engine gets its netId here, so this is the one place where "the
     * authority is about to announce a ship" is true. The spawn gate is consulted first.
     *
     * <p>A hull whose fleet member already has a live ship in this engine is <b>not</b> given a
     * netId: it is not streamed, it gets no state samples, and the client therefore never builds a
     * second puppet for the same member. The engine-side copy stays where it is (removing a hull
     * from the simulation mid-frame is not something the mod should do), but it is invisible to the
     * partner and the refusal is one INFO line -
     * {@code Coop spawn refused duplicate member=… hull=… owner=… source=… netId=…}.
     */
    List<ShipSpawn> discoverNewShips(String battleId, List<ShipAPI> allShips,
                                     Map<String, Set<String>> memberIdsByPlayer, long nowMillis) {
        if (allShips == null || allShips.isEmpty()) {
            return List.of();
        }
        // The first discovery pass is the initial deploy. Any hull admitted after that entered the
        // battle mid-fight (a vanilla reinforcement, a modded spawn): advertised with its own line
        // so a live log shows the announcement and the client's "mid-battle hull" line matches it.
        boolean midBattlePass = discoverySettled;
        discoverySettled = true;
        // The gate describes exactly one battle: a different battle id starts it from nothing, and
        // an id that is already open keeps its own table (R13: two battles may be live at once).
        spawnGate.beginBattle(battleId);
        List<ShipSpawn> spawns = new ArrayList<>();
        int mirrorMembers = 0;
        if (memberIdsByPlayer != null) {
            for (Set<String> ids : memberIdsByPlayer.values()) {
                if (ids != null) {
                    mirrorMembers += ids.size();
                }
            }
        }
        int matchedThisFrame = 0;
        int owner0NonFighter = 0;
        String firstSample = "none";
        String firstOwnedSample = "";
        for (ShipAPI ship : allShips) {
            if (ship == null || shipToNetId.containsKey(ship)) {
                continue;
            }
            // The member id is the one thing that links an engine hull back to a player's mirror
            // fleet. getFleetMemberId() is the direct answer; on a hull the engine never bound (and
            // on every test proxy) it is null, and without the fallback the ship silently matched
            // nobody, which is how a deployed mirror could still produce pilots={}.
            String memberId = shipMemberId(ship);
            boolean fighter = safeIsFighter(ship);
            boolean stationModule = safeIsModule(ship);
            int owner = safeOwner(ship);
            // The gate runs before the netId is handed out: a second ship of a fleet member this
            // battle already streams is refused here, so it never reaches the wire at all.
            boolean sandboxSpawn = !fighter && owner == 0 && !memberId.isEmpty()
                    && session.sandboxSetup() != null
                    && sandboxOwnerByMemberId.containsKey(memberId);
            CoopAuthoritySpawnGate.Source spawnSource = sandboxSpawn
                    ? CoopAuthoritySpawnGate.Source.SANDBOX
                    : spawnGate.sourceFor(battleId, memberId, nowMillis);
            CoopAuthoritySpawnGate.Admission admission = spawnGate.admit(
                    battleId, memberId, owner, safeHullId(ship), nextShipNetId, spawnSource, fighter,
                    stationModule);
            if (!admission.admitted()) {
                if (admission.firstReport()) {
                    CoopLog.info(CoopLiveCombatAuthority.class, admission.refusalLine()
                            + " reason=discovery-member-live");
                }
                continue;
            }
            int netId = nextShipNetId++;
            shipToNetId.put(ship, netId);
            netIdToShip.put(netId, ship);
            shipAliveLatch.put(netId, ship.isAlive() && !ship.isHulk());
            // A hull a guest asked for mid-battle: the one place its netId is known, so the line the
            // report greps carries both the identity and the stream id. One per applied hull.
            if (admission.source() == CoopAuthoritySpawnGate.Source.REINFORCE) {
                CoopLog.info(CoopLiveCombatAuthority.class, "Coop reinforcement applied member="
                        + (memberId.isEmpty() ? "<unknown>" : memberId)
                        + " hull=" + (safeHullId(ship).isEmpty() ? "<unknown>" : safeHullId(ship))
                        + " netId=" + netId + " source=reinforce");
            }
            if (midBattlePass) {
                CoopLog.info(CoopLiveCombatAuthority.class,
                        "Coop live combat: mid-battle hull announced member="
                                + (memberId.isEmpty() ? "<unknown>" : memberId)
                                + " hull=" + (safeHullId(ship).isEmpty() ? "<unknown>" : safeHullId(ship))
                                + " name=\"" + safeShipName(ship) + "\" owner=" + owner
                                + " netId=" + netId
                                + " source=" + admission.source().logName());
            }
            if (!fighter && owner == 0) {
                owner0NonFighter++;
                if ("none".equals(firstSample)) {
                    firstSample = "memberId=" + (memberId.isEmpty() ? "<none>" : memberId)
                            + " hull=" + safeHullId(ship) + " name=" + safeShipName(ship)
                            + " netId=" + netId;
                }
            }
            // Only a mirror ship of some remote player counts. `ship.isAlly()` is true for the fight
            // owner's own fleet as well, so using it as an OR made every friendly ship "the
            // partner's" and the pilot pick landed on the owner's flagship. With more than one
            // remote player the member id decides whose ship this is; the first owner that lists it
            // wins, and the owners' iteration order is the caller's (registration order in the pump).
            boolean remoteOwned = false;
            String ownerPlayerId = "";
            if (!fighter && owner == 0 && memberIdsByPlayer != null && !memberId.isEmpty()) {
                for (Map.Entry<String, Set<String>> entry : memberIdsByPlayer.entrySet()) {
                    Set<String> memberIds = entry.getValue();
                    if (memberIds != null && !memberIds.isEmpty() && memberIds.contains(memberId)) {
                        remoteOwned = true;
                        ownerPlayerId = entry.getKey() == null ? "" : entry.getKey();
                        break;
                    }
                }
            }
            // R5 PvP: the guest's team is one of the engine's two sides, and every non-fighter hull
            // on it is the guest's to fly. Stamping those frames with the guest's id is what registers
            // them as its hulls (so the input gate accepts its packets and only its packets) and what
            // lets the guest's arena build them as its own ship. The host's own hulls stay ownerless,
            // exactly like every other hull of the fighting side.
            if (!remoteOwned && !fighter) {
                CoopPvpSetup pvp = session.pvpSetup();
                if (pvp != null && pvp.teamOfOwner(owner) == pvp.guestTeam()
                        && !pvp.guestPlayerId().isEmpty()) {
                    remoteOwned = true;
                    ownerPlayerId = pvp.guestPlayerId();
                }
            }
            // R11: a sandbox hull the host spawned FOR the guest. The sandbox has no mirror fleet,
            // so the arena registers the member id before the spawn and this is what makes the hull
            // the guest's - owned for seating and input, exactly like a mirror hull.
            if (!remoteOwned && !fighter && owner == 0 && !memberId.isEmpty()
                    && session.sandboxSetup() != null) {
                String sandboxPlayer = sandboxOwnerByMemberId.get(memberId);
                if (sandboxPlayer != null && !sandboxPlayer.isEmpty()) {
                    remoteOwned = true;
                    ownerPlayerId = sandboxPlayer;
                }
            }
            if (remoteOwned) {
                matchedThisFrame++;
                if (firstOwnedSample.isEmpty()) {
                    firstOwnedSample = "owner=" + (ownerPlayerId.isEmpty() ? "<1:1>" : ownerPlayerId)
                            + " memberId=" + memberId + " netId=" + netId;
                }
                // R5-2 M2: the spawn carries its owner, so the authority records the hull under that
                // player and the session can refuse input aimed at somebody else's ship.
                ownedShipNetIdsByPlayer
                        .computeIfAbsent(ownerPlayerId, ignored -> new LinkedHashSet<>())
                        .add(netId);
                session.addOwnedShipNetId(ownerPlayerId, netId);
            }

            int parentNetId = 0;
            boolean isModule = ship.isStationModule() && ship.getParentStation() != null;
            if (isModule) {
                Integer pId = shipToNetId.get(ship.getParentStation());
                parentNetId = pId == null ? 0 : pId;
            }

            ShipVariantAPI variant = ship.getVariant();
            String hullId = ship.getHullSpec() != null && ship.getHullSpec().getHullId() != null
                    ? ship.getHullSpec().getHullId() : "";
            String variantId = variant != null && variant.getHullVariantId() != null
                    ? variant.getHullVariantId() : "";
            String shipName = ship.getName() != null ? ship.getName() : "";

            int vents = variant == null ? 0 : variant.getNumFluxVents();
            int caps = variant == null ? 0 : variant.getNumFluxCapacitors();
            List<SlotWeapon> weapons = new ArrayList<>();
            List<String> hullMods = new ArrayList<>();
            List<String> sMods = new ArrayList<>();
            List<String> wings = new ArrayList<>();
            if (variant != null) {
                if (variant.getFittedWeaponSlots() != null) {
                    for (String slotId : variant.getFittedWeaponSlots()) {
                        String wid = variant.getWeaponId(slotId);
                        if (slotId != null && wid != null && !wid.isBlank()) {
                            weapons.add(new SlotWeapon(slotId, wid));
                        }
                    }
                }
                if (variant.getHullMods() != null) {
                    hullMods.addAll(variant.getHullMods());
                }
                if (variant.getSMods() != null) {
                    sMods.addAll(variant.getSMods());
                }
                if (variant.getFittedWings() != null) {
                    for (String w : variant.getFittedWings()) {
                        if (w != null && !w.isBlank()) {
                            wings.add(w);
                        }
                    }
                }
            }

            Vector2f loc = ship.getLocation();
            Vector2f vel = ship.getVelocity();
            ShipSpawn spawn = new ShipSpawn(
                    battleId, netId, ship.getOwner(), ownerPlayerId, memberId,
                    hullId, variantId, shipName, vents, caps,
                    weapons, hullMods, sMods, wings,
                    loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                    ship.getFacing(),
                    vel != null ? vel.x : 0f, vel != null ? vel.y : 0f,
                    ship.getHitpoints(), ship.getMaxHitpoints(),
                    ship.getCurrentCR(),
                    ship.isFighter(), isModule, parentNetId);
            spawns.add(spawn);
            // Kept for the late-seat replay: the frame above is the only time this hull is announced
            // to the wire, and a client seated later must still receive it.
            spawnByNetId.put(netId, spawn);
        }
        if (!discoveryDiagnosticsLogged) {
            discoveryDiagnosticsLogged = true;
            // One line per battle, and the one that answers "why is pilots={}": it says how many
            // member ids the mirror rosters claim, how many hulls in this engine matched one, and
            // what the side-0 hulls actually look like. matched=0 means the mirror was never
            // deployed into this sim (or deployed without member ids), not that ownership failed.
            CoopLog.info(CoopLiveCombatAuthority.class,
                    "Coop live combat discovery: battle=" + battleId
                            + " mirror members=" + mirrorMembers
                            + " matched=" + matchedThisFrame
                            + " owner0NonFighter=" + owner0NonFighter
                            + " firstSample=" + firstSample
                            + " owners=" + (memberIdsByPlayer == null ? "{}" : memberIdsByPlayer.keySet()));
        }
        if (!firstOwnedShipLogged && !firstOwnedSample.isEmpty()) {
            firstOwnedShipLogged = true;
            CoopLog.info(CoopLiveCombatAuthority.class,
                    "Coop live combat discovery: first remote-owned hull matched (" + firstOwnedSample
                            + "); a pilot seat is now possible");
        }
        return spawns;
    }

    /**
     * The member id of an engine hull, with the member itself as the fallback. Mirrors
     * {@code CoopBattleBridge.memberIdOf}: deployment asks "is this hull already here?" by the same
     * id that ownership asks "whose hull is this?".
     */
    private static String shipMemberId(ShipAPI ship) {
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

    private static boolean safeIsFighter(ShipAPI ship) {
        try {
            return ship.isFighter();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static int safeOwner(ShipAPI ship) {
        try {
            return ship.getOwner();
        } catch (RuntimeException | LinkageError ex) {
            return -1;
        }
    }

    private static String safeHullId(ShipAPI ship) {
        try {
            return ship.getHullSpec() != null && ship.getHullSpec().getHullId() != null
                    ? ship.getHullSpec().getHullId() : "";
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String safeShipName(ShipAPI ship) {
        try {
            return ship.getName() == null ? "" : ship.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    /**
     * Five seconds into a battle, a client with a non-empty mirror roster and no hull of its own in
     * this engine is the drop-in failure: the fleet joined the campaign battle, nobody deployed it
     * into the sim, and the streamed arena will have nothing for that player to fly. Warned once per
     * battle — the state does not recover by itself, so repeating it is noise.
     */
    private void maybeWarnNoOwnedShips(String battleId, Map<String, Set<String>> memberIdsByPlayer,
                                       long nowMillis) {
        if (noOwnedShipsWarned || battleStartedAtMillis <= 0L
                || memberIdsByPlayer == null || memberIdsByPlayer.isEmpty()) {
            return;
        }
        if (nowMillis - battleStartedAtMillis < 5_000L) {
            return;
        }
        StringBuilder silent = new StringBuilder();
        for (Map.Entry<String, Set<String>> entry : memberIdsByPlayer.entrySet()) {
            Set<String> ids = entry.getValue();
            if (ids == null || ids.isEmpty()) {
                continue;
            }
            Set<Integer> owned = ownedShipNetIdsByPlayer.get(entry.getKey());
            if (owned == null || owned.isEmpty()) {
                if (silent.length() > 0) {
                    silent.append(", ");
                }
                silent.append(entry.getKey() == null || entry.getKey().isEmpty()
                        ? "<1:1>" : entry.getKey());
                silent.append(" (").append(ids.size()).append(" mirror member(s))");
            }
        }
        if (silent.length() == 0) {
            return;
        }
        noOwnedShipsWarned = true;
        CoopLog.warn(CoopLiveCombatAuthority.class,
                "Coop live combat: " + (nowMillis - battleStartedAtMillis) + " ms into battle "
                        + battleId + " no hull was matched for " + silent
                        + " — the mirror fleet is not in this engine, so it will stay an observer."
                        + " pilots=" + session.pilots() + " owned=" + ownedShipNetIdsByPlayer
                        + " (drop-in deployment is CoopNetPump.ensurePartnerMirrorsSpawned)");
    }

    /**
     * R5-2 M2: one {@code COMBAT_INIT} per client, each naming that client and its own initial
     * pilot ship. With a single client the frame is exactly the pre-R5 one - same body, same
     * unaddressed send - because an addressed init is only needed once there is somebody to
     * confuse it with.
     */
    private void sendCombatInits(CombatEngineAPI engine, String battleId, List<ObjectiveInit> objs) {
        Set<String> clients = session.clients();
        String partner = session.partnerPlayerId();
        initMapWidth = engine.getMapWidth();
        initMapHeight = engine.getMapHeight();
        initObjectives = objs == null ? List.of() : List.copyOf(objs);
        if (clients.size() <= 1 && (clients.isEmpty() || clients.contains(partner))) {
            String only = partner.isEmpty() && !clients.isEmpty()
                    ? clients.iterator().next() : partner;
            boolean observer = !only.isEmpty() && session.isObserverPlayer(only);
            int seatNetId = observer ? 0 : seatNetIdOf(only);
            // Only a usable seat (or a deliberate observer) counts as "initialised". A first-frame
            // INIT with seat 0 is still sent — that is the pre-R5 1:1 frame, unchanged — but it must
            // not retire the client: when its hull is deployed a second later (the drop-in path),
            // sendLateInits has to be able to hand it the real seat.
            if (!only.isEmpty() && (seatNetId > 0 || observer)) {
                clientsWithInit.add(only);
            }
            CombatInit init = new CombatInit(
                    battleId,
                    initMapWidth,
                    initMapHeight,
                    authorityName,
                    partner,
                    seatNetId,
                    initObjectives,
                    observer, session.pvpSetup(), session.sandboxSetup());
            transport.sendTcp(CoopMessages.Type.COMBAT_INIT, CoopCombatNetCodec.encodeInit(init));
            noteCombatCellInit(only.isEmpty() ? partner : only, seatNetId > 0 && !observer);
            CoopLog.info(CoopLiveCombatAuthority.class,
                    "Coop live combat: COMBAT_INIT battle=" + battleId
                            + " seatNetId=" + seatNetId
                            + " recipient=" + (only.isEmpty() ? "<broadcast>" : only)
                            + (observer ? " (observer: no seat will be assigned)"
                            : seatNetId > 0 ? "" : " (no seat yet; another INIT follows once a hull"
                            + " of that client exists)"));
            return;
        }
        for (String client : clients) {
            boolean observer = session.isObserverPlayer(client);
            int seatNetId = observer ? 0 : seatNetIdOf(client);
            if (seatNetId > 0 || observer) {
                clientsWithInit.add(client);
            }
            CombatInit init = new CombatInit(
                    battleId,
                    initMapWidth,
                    initMapHeight,
                    authorityName,
                    client,
                    seatNetId,
                    initObjectives,
                    observer, session.pvpSetup(), session.sandboxSetup());
            transport.sendTcp(client, CoopMessages.Type.COMBAT_INIT, CoopCombatNetCodec.encodeInit(init));
            noteCombatCellInit(client, seatNetId > 0 && !observer);
            CoopLog.info(CoopLiveCombatAuthority.class,
                    "Coop live combat: COMBAT_INIT battle=" + battleId
                            + " seatNetId=" + seatNetId + " recipient=" + client
                            + (observer ? " (observer: no seat will be assigned)"
                            : seatNetId > 0 ? "" : " (no seat yet; will be re-sent)"));
        }
    }

    /**
     * A client that joined after the first frame (the mid-battle reinforcement path) needs its own
     * {@code COMBAT_INIT} to open an arena at all; a client already in one ignores the repeat. The
     * frame is addressed once there is more than one pilot, so nobody else's init is disturbed.
     *
     * <p><b>A client without a seat is not initialised.</b> Sending an INIT with seat 0 and marking
     * the client as done is what turned a mirror whose hulls had not arrived yet into a permanent
     * observer: the frame went out once, the client's arena opened empty, and no later frame ever
     * produced a seat INIT again. Held clients are retried on every frame until a seat exists.
     */
    private void sendLateInits(String battleId) {
        Set<String> clients = session.clients();
        if (clients.isEmpty()) {
            return;
        }
        List<String> late = null;
        for (String client : clients) {
            if (!clientsWithInit.contains(client)) {
                if (late == null) {
                    late = new ArrayList<>();
                }
                late.add(client);
            }
        }
        if (late == null) {
            return;
        }
        for (String client : late) {
            boolean observer = session.isObserverPlayer(client);
            int seatNetId = observer ? 0 : seatNetIdOf(client);
            // An observer joined to watch: it needs its arena now, seat or not. A would-be pilot
            // still waits for a real hull, because a seat-less INIT must not open a broken cockpit.
            if (!observer && seatNetId <= 0) {
                // P9: no hull of this client's exists here, so the init cannot be built from live
                // state. If the battle's cell cache still holds the init this client had before it
                // dropped, open its arena now; the seat upgrade follows when a hull appears, exactly
                // as it would for a held client. One head start per battle and player, so this
                // retry loop cannot flood the wire.
                CoopBattleBridge bridge = CoopBattleBridge.active();
                if (bridge != null && bridge.answerLateInitFromCache(battleId, client,
                        clockMillis.getAsLong())) {
                    lateInitWaitingLogged.remove(client);
                    resendKnownSpawns(client, battleId);
                    continue;
                }
                if (lateInitWaitingLogged.add(client)) {
                    CoopLog.info(CoopLiveCombatAuthority.class,
                            "Coop live combat: holding COMBAT_INIT for pilot " + client
                                    + " until it has a seat (no hull of its own discovered yet)"
                                    + " battle=" + battleId);
                }
                continue;
            }
            lateInitWaitingLogged.remove(client);
            clientsWithInit.add(client);
            CombatInit init = new CombatInit(
                    battleId,
                    initMapWidth,
                    initMapHeight,
                    authorityName,
                    client,
                    seatNetId,
                    initObjectives,
                    observer, session.pvpSetup(), session.sandboxSetup());
            if (isSoleClient(client)) {
                transport.sendTcp(CoopMessages.Type.COMBAT_INIT, CoopCombatNetCodec.encodeInit(init));
            } else {
                transport.sendTcp(client, CoopMessages.Type.COMBAT_INIT,
                        CoopCombatNetCodec.encodeInit(init));
            }
            noteCombatCellInit(client, seatNetId > 0 && !observer);
            CoopLog.info(CoopLiveCombatAuthority.class,
                    "Coop live combat: sent a late COMBAT_INIT to "
                            + (observer ? "observer " : "pilot ") + client
                            + " (seat netId=" + seatNetId + (observer ? ", observer" : "") + ") battle=" + battleId);
            // This client had no arena while the battle's hulls were announced, and a COMBAT_SPAWN is
            // never repeated: replay them now, or it flies a battle missing every ship that spawned
            // before its seat existed. Right after the INIT on the same reliable channel, so the
            // client has the arena before the ships arrive.
            resendKnownSpawns(client, battleId);
        }
    }

    /**
     * R8.9: a client's socket came back while this battle is still being fought. Hand it the arena
     * again: same battle id, the seat it had (or an observer camera when that hull is gone), and
     * every spawn this battle has already announced.
     *
     * <p><b>Why the authority has to act at all.</b> A dropped client tore its own puppet arena down
     * (that is the dead-link rule), so on return it has no role and nothing to attach to. The battle,
     * however, never stopped: this authority still holds the engine, the seats and the spawn ledger.
     * A rebuilt arena is therefore always a fresh {@code COMBAT_INIT}, and the reliable channel is the
     * one place that INIT can be reconstructed from - nothing on the client survives a drop.
     *
     * <p><b>Pilot or observer is decided here, from what the engine still has.</b> The seat map is
     * kept current by {@link #maintainRemotePilotShips}, so a client with a live hull gets that hull
     * back and a client whose hull died gets the camera. A camera now is not a verdict for the rest of
     * the battle: a hull that spawns later is upgraded into a real seat by
     * {@link #upgradeRejoinedObservers}.
     *
     * @return true when an INIT was queued for this client (i.e. this battle still exists here)
     */
    public boolean resendInitForReconnectedClient(String playerId) {
        String id = playerId == null ? "" : playerId.trim();
        if (session.battleId().isEmpty() || id.isEmpty()) {
            return false;
        }
        if (!initialized) {
            // P9: this authority object never opened the arena (a pump rebuilt around a battle that
            // is still running in the engine). The battle's cell cache still knows its identity, so
            // the reconnect is answered from it; the first authority frame re-discovers the hulls
            // and streams them, exactly as it does for any other late seat.
            CoopBattleBridge bridge = CoopBattleBridge.active();
            if (bridge != null && bridge.answerLateInitFromCache(session.battleId(), id,
                    clockMillis.getAsLong())) {
                resendKnownSpawns(id, session.battleId(), "after its reconnect");
                return true;
            }
            return false;
        }
        Set<String> clients = session.clients();
        if (!clients.isEmpty() && !clients.contains(id)) {
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: reconnect INIT refused for "
                    + id + " - not a client of battle " + session.battleId() + " (" + clients + ")");
            return false;
        }
        boolean observerRoster = session.isObserverPlayer(id);
        int seat = observerRoster ? 0 : seatNetIdOf(id);
        boolean asObserver = observerRoster || seat <= 0;
        if (observerRoster) {
            rejoinedAsObserver.remove(id);
        } else if (asObserver) {
            rejoinedAsObserver.add(id);
        } else {
            rejoinedAsObserver.remove(id);
        }
        clientsWithInit.add(id);
        sendInitFrame(id, asObserver ? 0 : seat, asObserver);
        // The arena is rebuilt empty apart from its markers; every hull that was already streamed has
        // to be announced again or the returning client watches an empty map.
        resendKnownSpawns(id, session.battleId(), "after its reconnect");
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: re-sent COMBAT_INIT to "
                + id + " after a reconnect battle=" + session.battleId()
                + (asObserver ? " (no seat of its own left: observer arena)"
                : " (seat netId=" + seat + ")"));
        return true;
    }

    /**
     * R8.9: a client that reopened as an observer because its hull was gone gets the seat the moment
     * one appears. Runs behind the seat assignment in {@link #maintainRemotePilotShips}, so it sees
     * the same frame's seating; the client treats the INIT as a seat upgrade and keeps its arena.
     */
    private void upgradeRejoinedObservers() {
        if (rejoinedAsObserver.isEmpty()) {
            return;
        }
        for (String client : new ArrayList<>(rejoinedAsObserver)) {
            int seat = seatNetIdOf(client);
            if (seat <= 0) {
                continue;
            }
            rejoinedAsObserver.remove(client);
            clientsWithInit.add(client);
            sendInitFrame(client, seat, false);
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: a hull appeared for "
                    + client + " after its reconnect - sending the seat upgrade netId=" + seat
                    + " battle=" + session.battleId());
        }
    }

    /** One addressed-or-sole {@code COMBAT_INIT} for a client, from the battle's cached geometry. */
    private void sendInitFrame(String client, int seatNetId, boolean observer) {
        CombatInit init = new CombatInit(session.battleId(), initMapWidth, initMapHeight,
                authorityName, client, seatNetId, initObjectives, observer, session.pvpSetup(), session.sandboxSetup());
        String body = CoopCombatNetCodec.encodeInit(init);
        if (isSoleClient(client)) {
            transport.sendTcp(CoopMessages.Type.COMBAT_INIT, body);
        } else {
            transport.sendTcp(client, CoopMessages.Type.COMBAT_INIT, body);
        }
        noteCombatCellInit(client, seatNetId > 0 && !observer);
    }

    /**
     * P9: tells the battle bridge which {@code COMBAT_INIT} this authority just sent, so the
     * battle's cell state is cached and a late init can be answered from it. Additive by design:
     * the wire frame is unchanged and a session without a bridge (a unit test, a pump still
     * building) simply records nothing.
     */
    private void noteCombatCellInit(String client, boolean seat) {
        CoopBattleBridge bridge = CoopBattleBridge.active();
        if (bridge == null) {
            return;
        }
        try {
            bridge.noteCombatInitSent(session.battleId(), client, seat, clockMillis.getAsLong());
        } catch (RuntimeException | LinkageError ignored) {
            // A cache write may never take a running battle down.
        }
    }

    /**
     * Replays every {@code COMBAT_SPAWN} this battle has already sent. A spawn frame is sent exactly
     * once, so a client that was only seated after the arena had started streaming never sees those
     * hulls - that is how 13 of 35 ships, the pilot's own among them, stayed missing from a battle
     * that looked alive on the authority's side. Idempotent on the client, which drops a netId it
     * already knows before touching the engine (see {@code CoopLiveCombatClient.spawnShipFromNet}).
     */
    private void resendKnownSpawns(String client, String battleId) {
        resendKnownSpawns(client, battleId, "after its COMBAT_INIT");
    }

    /**
     * Replays every spawn of this battle to one client, saying why. Shared by the late-seat path and
     * by the client-requested resync ({@link CoopCombatNetCodec#EVT_SPAWN_RESYNC}): both need every
     * frame re-sent, and the log line is what tells the two apart in a report.
     */
    private void resendKnownSpawns(String client, String battleId, String reason) {
        int sent = 0;
        for (ShipSpawn sp : new ArrayList<>(spawnByNetId.values())) {
            if (!battleId.equals(sp.battleId())) {
                continue;
            }
            String body = CoopCombatNetCodec.encodeSpawn(sp);
            if (isSoleClient(client)) {
                transport.sendTcp(CoopMessages.Type.COMBAT_SPAWN, body);
            } else {
                transport.sendTcp(client, CoopMessages.Type.COMBAT_SPAWN, body);
            }
            sent++;
        }
        CoopLog.info(CoopLiveCombatAuthority.class,
                "Coop live combat: re-sent " + sent + " COMBAT_SPAWN to " + client
                        + " " + reason + " battle=" + battleId);
    }

    /**
     * A client says the state stream names hulls it has no spawn frame for: its arena is missing
     * ships ("the enemy never appears" from the client's side of a battle). Spawn frames go out
     * exactly once, so the only repair is the same replay a late-seated client gets. Refused for a
     * sender that is not a client of this battle, and cheap either way: the replay is idempotent on
     * the receiving client, which drops netIds it already has.
     */
    private void handleSpawnResync(String battleId, CombatEvent ev) {
        String playerId = ev.playerId() == null || ev.playerId().isBlank()
                ? session.partnerPlayerId() : ev.playerId().trim();
        Set<String> clients = session.clients();
        if (!clients.isEmpty() && !clients.contains(playerId)) {
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: spawn resync refused for "
                    + (playerId.isEmpty() ? "an unnamed sender" : playerId)
                    + " - not a client of this battle (" + clients + ")");
            return;
        }
        String unknown = ev.text() == null ? "" : ev.text().trim();
        // Any hull that appears on the next few frames is a re-deploy this request set off (a mirror
        // the replay could not satisfy), so the audit attributes it to the resync instead of guessing
        // "session". A pure replay creates no new netIds and therefore counts nothing.
        spawnGate.noteResyncWindow(battleId, clockMillis.getAsLong(), RESYNC_SOURCE_WINDOW_MILLIS);
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: " + (playerId.isEmpty()
                ? "a client" : playerId) + " asked for a spawn replay (unknown netIds="
                + (unknown.isEmpty() ? "none named" : unknown) + "); every hull of this battle"
                + " is being re-announced");
        resendKnownSpawns(playerId, battleId, "on a spawn-sync request");
    }

    private int seatNetIdOf(String playerId) {
        if (session.isObserverPlayer(playerId)) {
            return 0;
        }
        PilotSeat seat = seatsByPlayer.get(playerId);
        return seat == null ? 0 : seat.netId;
    }

    /**
     * Seats every client that does not have a live ship yet. With one client this is the old
     * single pick (its biggest alive non-fighter hull); with several, each client is seated from
     * its OWN hulls, so nobody is ever handed somebody else's ship.
     */
    private void pickInitialPilotShips(long nowMillis) {
        for (String playerId : session.clients()) {
            // An observer's fleet fights under the vanilla AI: seating it would put a remote AI on
            // one of the observer's own hulls and answer a key the observer is not pressing.
            if (session.isObserverPlayer(playerId)) {
                continue;
            }
            PilotSeat seat = seatsByPlayer.get(playerId);
            if (seat != null && seat.ship.isAlive() && !seat.ship.isHulk()) {
                continue;
            }
            pickInitialPilotShip(playerId, nowMillis);
        }
    }

    private void pickInitialPilotShip(String playerId, long nowMillis) {
        ShipAPI best = null;
        int bestNetId = 0;
        float bestHp = -1f;
        Set<Integer> owned = ownedShipNetIdsByPlayer.get(playerId);
        if (owned != null) {
            for (int netId : owned) {
                ShipAPI s = netIdToShip.get(netId);
                if (s != null && s.isAlive() && !s.isHulk() && !s.isFighter()) {
                    if (s.getMaxHitpoints() > bestHp) {
                        bestHp = s.getMaxHitpoints();
                        best = s;
                        bestNetId = netId;
                    }
                }
            }
        }
        if (best != null) {
            attachRemotePilot(playerId, best, bestNetId);
        }
    }

    private ShipAPI localPlayerShip() {
        return currentEngine == null ? null : currentEngine.getPlayerShip();
    }

    private void attachRemotePilot(String playerId, ShipAPI ship, int netId) {
        String id = playerId == null ? "" : playerId.trim();
        // Observers have no seat by definition; this is the backstop for any path that tries.
        if (session.isObserverPlayer(id)) {
            return;
        }
        // A ship the local pilot is sitting in is never a client's to fly. Without this the
        // "remote ship" heuristic could hand the fight owner's own flagship to CoopRemotePilotShipAI
        // and the owner lost control of it mid-battle.
        if (ship != null && ship == localPlayerShip()) {
            CoopLog.warn(CoopLiveCombatAuthority.class,
                    "Coop live combat: refusing to hand the local piloted ship netId=" + netId
                            + " to " + (id.isEmpty() ? "a client" : id));
            return;
        }
        PilotSeat previous = seatsByPlayer.get(id);
        if (previous != null && previous.ship != ship && previous.ship.isAlive()) {
            try {
                previous.ship.resetDefaultAI();
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        CoopRemotePilotShipAI ai = new CoopRemotePilotShipAI(ship, netId, id, session, clockMillis);
        // The pilot's target arrives as a net id: this is the map that turns it back into a hull.
        ai.setShipLookup(this::shipOfNetId);
        seatsByPlayer.put(id, new PilotSeat(id, ship, netId, ai));
        lastSeatNetIdByPlayer.put(id, netId);
        if (!id.isEmpty()) {
            session.setPilotShip(id, netId);
        }
        // The single 1:1 seat follows the partner only, so a second client's seat cannot rewrite
        // what the pre-R5 accessors (and the pump's status line) report.
        if (id.isEmpty() || id.equals(session.partnerPlayerId())) {
            session.setPilotedShipNetId(netId);
        }
        try {
            ship.setShipAI(ai);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopLiveCombatAuthority.class, "Could not attach CoopRemotePilotShipAI", ex);
        }
    }

    /**
     * Drops a seat because its client is gone from the roster. The hull goes back to the vanilla
     * AI - a pilot that left must not leave a ship drifting under a dead input stream - and every
     * other client's seat is untouched.
     */
    private void releaseSeat(String playerId, boolean handBackToAi) {
        PilotSeat seat = seatsByPlayer.remove(playerId);
        lastSeatNetIdByPlayer.remove(playerId);
        session.clearPilotShip(playerId);
        if (playerId.equals(session.partnerPlayerId())) {
            session.setPilotedShipNetId(0);
        }
        if (seat == null) {
            return;
        }
        if (handBackToAi && seat.ship != null) {
            try {
                if (seat.ship.isAlive()) {
                    seat.ship.resetDefaultAI();
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: released pilot seat of "
                + (playerId.isEmpty() ? "an unnamed client" : playerId) + " (ship netId="
                + seat.netId + ")");
    }

    /**
     * R11: registers a member id the sandbox spawned for {@code playerId}. Discovery calls this map
     * the same way it calls the mirror roster: the hull becomes the player's, which is what lets the
     * seat and the input gate treat it as theirs.
     */
    public void registerSandboxOwner(String memberId, String playerId) {
        String member = memberId == null ? "" : memberId.trim();
        String player = playerId == null ? "" : playerId.trim();
        if (member.isEmpty() || player.isEmpty()) {
            return;
        }
        sandboxOwnerByMemberId.put(member, player);
    }

    /** Forgets every sandbox owner: the arena ended, or the battle was reset. */
    public void clearSandboxOwners() {
        sandboxOwnerByMemberId.clear();
    }

    /** The live-stream net id of one engine hull, or 0 when the stream has not discovered it. */
    public int netIdOf(ShipAPI ship) {
        if (ship == null) {
            return 0;
        }
        Integer netId = shipToNetId.get(ship);
        return netId == null ? 0 : netId;
    }

    /** The engine hull a net id names, or null. */
    public ShipAPI shipOfNetId(int netId) {
        return netId <= 0 ? null : netIdToShip.get(netId);
    }

    /** The player seated in a hull, or empty. Used by the sandbox to keep its roster honest. */
    public String seatedPlayerOfNetId(int netId) {
        for (PilotSeat seat : seatsByPlayer.values()) {
            if (seat.netId == netId) {
                return seat.playerId == null ? "" : seat.playerId;
            }
        }
        return "";
    }

    /**
     * R11: puts one client on an arbitrary friendly sandbox hull, bypassing the "own hulls first"
     * ring the X key walks. The sandbox's whole point is that any hull on the player side is flyable;
     * the ring exists for campaign fleets, where a pilot's own ships are the only ones it owns.
     *
     * @return true when the seat is now that client's
     */
    public boolean seatSandboxPilot(String playerId, int netId) {
        String player = playerId == null ? "" : playerId.trim();
        if (player.isEmpty() || session.isObserverPlayer(player)) {
            return false;
        }
        ShipAPI ship = netIdToShip.get(netId);
        if (ship == null || !isFlying(ship) || safeOwner(ship) != 0 || ship == localPlayerShip()) {
            return false;
        }
        PilotSeat existing = seatsByPlayer.get(player);
        if (existing != null && existing.netId == netId) {
            return true;
        }
        for (PilotSeat seat : seatsByPlayer.values()) {
            if (seat.ship == ship && !player.equals(seat.playerId)) {
                return false; // somebody else is already flying this hull
            }
        }
        attachRemotePilot(player, ship, netId);
        sendPilotSwitch(session.battleId(), player, netId, safeShipName(ship));
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop sandbox: seated " + player
                + " on netId=" + netId + " (" + safeShipName(ship) + ")");
        return true;
    }

    /** R11: releases a client's sandbox seat and hands the hull back to its own AI. */
    public void releaseSandboxSeat(String playerId) {
        String player = playerId == null ? "" : playerId.trim();
        if (player.isEmpty()) {
            return;
        }
        PilotSeat seat = seatsByPlayer.remove(player);
        lastSeatNetIdByPlayer.remove(player);
        session.clearPilotShip(player);
        if (player.equals(session.partnerPlayerId())) {
            session.setPilotedShipNetId(0);
        }
        if (seat != null && seat.ship != null && seat.ship.isAlive()) {
            try {
                seat.ship.resetDefaultAI();
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        sendPilotSwitch(session.battleId(), player, 0, "");
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop sandbox: released the seat of " + player);
    }

    /** A client removed from the roster loses its seat; the rest of the battle keeps flying. */
    private void releaseSeatsForDepartedClients(Set<String> clients) {
        if (seatsByPlayer.isEmpty()) {
            return;
        }
        List<String> departed = null;
        for (String playerId : seatsByPlayer.keySet()) {
            if (!clients.contains(playerId)) {
                if (departed == null) {
                    departed = new ArrayList<>();
                }
                departed.add(playerId);
            }
        }
        if (departed == null) {
            return;
        }
        for (String playerId : departed) {
            releaseSeat(playerId, true);
            // A pilot that comes back starts a fresh arena and needs a fresh INIT.
            clientsWithInit.remove(playerId);
        }
    }

    private void maintainRemotePilotShips(String battleId, long nowMillis) {
        Set<String> clients = session.clients();
        releaseSeatsForDepartedClients(clients);
        for (String playerId : clients) {
            // Observers are never seated and never sent a pilot switch: their camera follows the
            // fighting side's stream, and their hulls stay on the ally task manager.
            if (session.isObserverPlayer(playerId)) {
                continue;
            }
            PilotSeat seat = seatsByPlayer.get(playerId);
            // Re-attach if this client's input resumed after an earlier timeout fallback.
            if (seat != null && seat.ship.isAlive() && !seat.ship.isHulk()) {
                long lastInputAt = session.latestPilotInputAtMillis(playerId);
                boolean inputFresh = lastInputAt > 0L
                        && nowMillis - lastInputAt < CoopRemotePilotShipAI.INPUT_TIMEOUT_MILLIS;
                // The AI hand-off after an input timeout replaces this ship's AI outright, and an AI
                // object that was removed cannot reattach itself: once vanilla flew the hull it kept
                // flying it, shields and all, while the pilot was still sending input ("the bot takes
                // the controls as if the two of us fly it", 2026-11-29). Reattaching by identity
                // rather than by the fallback flag covers every way the AI can be swapped out.
                boolean ours = seat.ai != null && seat.ship.getShipAI() == seat.ai;
                if (seat.ai != null && !ours && inputFresh) {
                    attachRemotePilot(playerId, seat.ship, seat.netId);
                } else if (seat.ai != null && seat.ai.isFallbackTriggered() && inputFresh) {
                    attachRemotePilot(playerId, seat.ship, seat.netId);
                }
                continue;
            }
            // This client's piloted ship died or hasn't spawned yet — auto-assign its next hull.
            Integer previousNetId = seat != null ? Integer.valueOf(seat.netId)
                    : lastSeatNetIdByPlayer.get(playerId);
            pickInitialPilotShip(playerId, nowMillis);
            PilotSeat next = seatsByPlayer.get(playerId);
            int nextNetId = next == null ? 0 : next.netId;
            if (nextNetId > 0 && (previousNetId == null || nextNetId != previousNetId)) {
                sendPilotSwitch(battleId, playerId, nextNetId, "");
            }
        }
        // A pilot that joined after the arena opened still needs its own init to fly at all.
        sendLateInits(battleId);
        // R8.9: and a pilot that came back to a battle it already had an arena for needs its seat
        // back the moment one of its hulls exists again; the client keeps the arena it rebuilt.
        upgradeRejoinedObservers();
    }

    /**
     * {@code EVT_PILOT_SWITCH} for one client. A 1:1 battle keeps the exact pre-R5 frame (no player
     * field, unaddressed send); once two clients share the battle the frame names its addressee and
     * is unicast, so the other pilot's HUD never jumps to a ship that is not theirs.
     */
    private void sendPilotSwitch(String battleId, String playerId, int netId, String shipName) {
        String name = shipName == null ? "" : shipName;
        if (isSoleClient(playerId)) {
            transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                    CoopCombatNetCodec.encodeEvent(new CombatEvent(
                            battleId, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                            netId, 0, 0f, 0f, 0f, 0f, 0f, name)));
        } else {
            transport.sendTcp(playerId, CoopMessages.Type.COMBAT_EVENT,
                    CoopCombatNetCodec.encodeEvent(new CombatEvent(
                            battleId, CoopCombatNetCodec.EVT_PILOT_SWITCH,
                            netId, 0, 0f, 0f, 0f, 0f, 0f, name, playerId)));
        }
    }

    /** True when {@code playerId} is the only client, i.e. the unaddressed pre-R5 frame is its own. */
    private boolean isSoleClient(String playerId) {
        Set<String> clients = session.clients();
        if (clients.size() > 1) {
            return false;
        }
        if (clients.isEmpty()) {
            return true;
        }
        return playerId != null && clients.contains(playerId.trim());
    }

    private void processInboundEvents(CombatEngineAPI engine, String battleId, long nowMillis) {
        CombatEvent ev;
        while ((ev = session.pollAuthorityEvent()) != null) {
            switch (ev.kind()) {
                case CoopCombatNetCodec.EVT_PILOT_SWITCH ->
                        handlePilotSwitch(battleId, ev.playerId(), ev.argInt1(), ev.argInt2());
                case CoopCombatNetCodec.EVT_SPAWN_RESYNC -> handleSpawnResync(battleId, ev);
                case CoopCombatNetCodec.EVT_PAUSE -> {
                    boolean wantPause = ev.argInt1() != 0;
                    applyingRemotePause = true;
                    session.setRemotePaused(wantPause, ev.text());
                    try {
                        engine.setPaused(wantPause);
                        lastPausedState = engine.isPaused();
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                }
                default -> {
                }
            }
        }
    }

    /**
     * Moves ONE client's seat to the next alive hull it owns. {@code requestedBy} is the client that
     * pressed the switch key; blank keeps the pre-R5 meaning of "the partner". A ship that belongs
     * to another client is never a candidate.
     *
     * <p>Three things used to make this a silent no-op, and all three are addressed here:
     * <ul>
     *   <li><b>No owned hull was ever matched</b> (the mirror fleet deployed without member ids, so
     *       {@code ownedShipNetIdsByPlayer} stayed empty). The request now falls back to the allied
     *       hulls of the same side — never the host's own ship and never a hull another client
     *       flies — so "take another allied ship" works even then.</li>
     *   <li><b>One own hull.</b> A cycle of one is the same ship, so the ring is widened with the
     *       allied hulls instead of doing nothing.</li>
     *   <li><b>Every refusal was silent.</b> Each outcome now says which hull was asked for, which
     *       hull was given, and why nothing moved.</li>
     * </ul>
     */
    private void handlePilotSwitch(String battleId, String requestedBy, int deltaOrTarget, int mode) {
        String playerId = requestedBy == null || requestedBy.isBlank()
                ? session.partnerPlayerId() : requestedBy.trim();
        // An observer has no cockpit to switch away from; a stray request is not a seat change.
        if (session.isObserverPlayer(playerId)) {
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch refused for"
                    + " observer " + playerId + " - an observer's fleet is flown by the AI");
            return;
        }
        Set<String> clients = session.clients();
        if (!clients.isEmpty() && !clients.contains(playerId)) {
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch refused for "
                    + (playerId.isEmpty() ? "an unnamed sender" : playerId)
                    + " - not a client of this battle (" + clients + ")");
            return;
        }

        List<Integer> own = aliveOwnHulls(playerId);
        List<Integer> ring = new ArrayList<>(own);
        boolean allied = false;
        if (ring.size() < 2) {
            for (int netId : alliedHulls(playerId)) {
                if (!ring.contains(netId)) {
                    ring.add(netId);
                    allied = true;
                }
            }
            Collections.sort(ring);
        }
        if (ring.isEmpty()) {
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch requested by "
                    + playerLabel(playerId) + " but there is no hull to move to (own=" + own
                    + ", no allied hull on this side either)");
            return;
        }

        int currentNetId = seatNetIdOf(playerId);
        int idx = ring.indexOf(currentNetId);
        // mode 1 = the client pressed a switch key (value is a delta); mode 0 = absolute netId.
        // Guessing from the value collided with netId 1, which is handed out first in every battle.
        boolean delta = mode == 1;
        int nextIdx;
        if (delta && (deltaOrTarget == 1 || deltaOrTarget == -1)) {
            nextIdx = idx < 0
                    ? (deltaOrTarget > 0 ? 0 : ring.size() - 1)
                    : Math.floorMod(idx + deltaOrTarget, ring.size());
        } else if (!delta && ring.contains(deltaOrTarget)) {
            nextIdx = ring.indexOf(deltaOrTarget);
        } else {
            nextIdx = 0;
        }
        int nextNetId = ring.get(nextIdx);
        if (nextNetId == currentNetId && currentNetId > 0) {
            // A ring of one (or a request that lands back on the current hull): say so instead of
            // re-announcing the same seat, which used to look like a switch that did nothing.
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch for "
                    + playerLabel(playerId) + " found no other hull to move to (the only candidate"
                    + " is netId=" + currentNetId + ", own=" + own.size()
                    + ", ring=" + ring.size() + ")");
            return;
        }
        ShipAPI nextShip = netIdToShip.get(nextNetId);
        if (nextShip == null) {
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch for "
                    + playerLabel(playerId) + " picked netId=" + nextNetId
                    + " but that hull is no longer in the engine");
            return;
        }
        attachRemotePilot(playerId, nextShip, nextNetId);
        if (seatNetIdOf(playerId) != nextNetId) {
            // attachRemotePilot refuses the host's own hull and an observer; say so instead of
            // letting the client wait for a switch that will never come.
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch for "
                    + playerLabel(playerId) + " to netId=" + nextNetId + " (" + safeShipName(nextShip)
                    + ") was refused - the authority did not hand that hull over"
                    + " (the host is flying it, or the client is an observer)");
            return;
        }
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: pilot switch " + playerLabel(playerId)
                + " netId=" + currentNetId + " -> " + nextNetId + " (" + safeShipName(nextShip) + ")"
                + (allied ? " from the allied hulls of this side" : "")
                + " of " + ring.size() + " candidate hull(s)"
                + (delta ? " on delta=" + deltaOrTarget : " on absolute netId=" + deltaOrTarget));
        sendPilotSwitch(battleId, playerId, nextNetId, nextShip.getName());
    }

    /** {@code playerId} for a log line, without printing an empty string as nothing. */
    private static String playerLabel(String playerId) {
        return playerId == null || playerId.isEmpty() ? "an unnamed client" : playerId;
    }

    /** The hulls one client owns that are still fighting, ascending so the cycle is deterministic. */
    private List<Integer> aliveOwnHulls(String playerId) {
        Set<Integer> candidates = new LinkedHashSet<>();
        Set<Integer> mine = ownedShipNetIdsByPlayer.get(playerId);
        if (mine != null) {
            candidates.addAll(mine);
        }
        // The session keeps the same set from the discovery path; unioning both means a hull recorded
        // by either side is never invisible to a switch.
        candidates.addAll(session.ownedShipNetIds(playerId));
        List<Integer> alive = new ArrayList<>();
        for (int netId : candidates) {
            ShipAPI ship = netIdToShip.get(netId);
            if (isFlying(ship)) {
                alive.add(netId);
            }
        }
        Collections.sort(alive);
        return alive;
    }

    /**
     * The allied hulls a client may take when its own fleet cannot give it a second ship: same side
     * as the mirror fleets (team 0), never a fighter, never a hull another client is seated in, and
     * never the hull the host itself is flying.
     */
    private List<Integer> alliedHulls(String playerId) {
        Set<Integer> taken = new LinkedHashSet<>();
        for (PilotSeat seat : seatsByPlayer.values()) {
            if (seat.playerId != null && !seat.playerId.equals(playerId)) {
                taken.add(seat.netId);
            }
        }
        // Another client's fleet is not "allied hulls": a mirror hull of the other pilot is still
        // that pilot's ship, seated or not, and handing it over would take a fleet from its owner.
        for (Map.Entry<String, Set<Integer>> entry : ownedShipNetIdsByPlayer.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().equals(playerId) && entry.getValue() != null) {
                taken.addAll(entry.getValue());
            }
        }
        ShipAPI localShip = localPlayerShip();
        Integer localNetId = localShip == null ? null : shipToNetId.get(localShip);
        List<Integer> out = new ArrayList<>();
        for (Map.Entry<Integer, ShipAPI> entry : new ArrayList<>(netIdToShip.entrySet())) {
            int netId = entry.getKey() == null ? 0 : entry.getKey();
            ShipAPI ship = entry.getValue();
            if (netId <= 0 || !isFlying(ship) || safeOwner(ship) != 0 || safeIsFighter(ship)) {
                continue;
            }
            if (taken.contains(netId)) {
                continue;
            }
            if (localNetId != null && localNetId == netId) {
                continue;
            }
            out.add(netId);
        }
        Collections.sort(out);
        return out;
    }

    /** Alive, not a wreck, not a fighter: a hull somebody can actually fly. */
    private static boolean isFlying(ShipAPI ship) {
        if (ship == null) {
            return false;
        }
        try {
            return ship.isAlive() && !ship.isHulk() && !ship.isFighter();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private void detectShipLifecycleEvents(CombatEngineAPI engine, String battleId, List<ShipAPI> allShips) {
        if (allShips == null) {
            return;
        }
        for (ShipAPI ship : allShips) {
            Integer netId = shipToNetId.get(ship);
            if (netId == null) {
                continue;
            }
            boolean wasAlive = Boolean.TRUE.equals(shipAliveLatch.get(netId));
            boolean nowAlive = ship.isAlive() && !ship.isHulk();
            if (wasAlive && !nowAlive) {
                shipAliveLatch.put(netId, false);
                Vector2f loc = ship.getLocation();
                String kind = ship.isRetreating()
                        ? CoopCombatNetCodec.EVT_SHIP_RETREATED
                        : (ship.isHulk() ? CoopCombatNetCodec.EVT_SHIP_HULK : CoopCombatNetCodec.EVT_SHIP_DEAD);
                transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                        CoopCombatNetCodec.encodeEvent(new CombatEvent(
                                battleId, kind, netId, ship.isFighter() ? 1 : 0,
                                loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                                ship.getCollisionRadius(), 0f, 0f, ship.getName())));
            }
        }
    }

    /**
     * Set difference between the netIds we still stream and the netIds the engine reported this frame.
     * Engine-free and package-private on purpose: this is the piece of the ghost-ship fix that can be
     * pinned by a unit test.
     *
     * <p>{@code detectShipLifecycleEvents} only walks {@code engine.getShips()}, so a ship that leaves
     * the engine without an alive-to-dead transition (fighter docked into its carrier, wreck pulled,
     * station/structure removed) never produces an event and its netId used to stay in every map for
     * the rest of the battle - a puppet that never goes away. Present hulks are still listed by
     * {@code getShips()}, so a wreck is only reported as vanished once the engine really took it away.
     */
    static List<Integer> netIdsMissingFrom(Set<Integer> trackedNetIds, Collection<Integer> presentNetIds) {
        if (trackedNetIds == null || trackedNetIds.isEmpty() || presentNetIds == null) {
            return List.of();
        }
        Collection<Integer> present = presentNetIds instanceof Set<?>
                ? presentNetIds : new HashSet<>(presentNetIds);
        List<Integer> missing = new ArrayList<>();
        for (Integer netId : trackedNetIds) {
            if (netId != null && !present.contains(netId)) {
                missing.add(netId);
            }
        }
        return missing;
    }

    /**
     * Reports and forgets every tracked ship the engine no longer lists. Runs at
     * {@link #REMOVAL_SWEEP_INTERVAL_MILLIS}, after new spawns were assigned netIds and before
     * {@link #maintainRemotePilotShips}, so a vanished client hull is re-seated in the same frame.
     */
    private void sweepVanishedShips(String battleId, List<ShipAPI> presentShips, long nowMillis) {
        if (!initialized || netIdToShip.isEmpty() || nowMillis < nextRemovalSweepAtMillis) {
            return;
        }
        nextRemovalSweepAtMillis = nowMillis + REMOVAL_SWEEP_INTERVAL_MILLIS;
        // An engine that reports no ships at all is a battle teardown, not a simultaneous death of
        // every ship: sweeping there would wipe the puppet arena and re-spawn it under fresh netIds
        // on the next frame that has ships again.
        if (presentShips == null || presentShips.isEmpty()) {
            return;
        }

        Set<Integer> presentNetIds = new HashSet<>(presentShips.size());
        for (ShipAPI ship : presentShips) {
            Integer netId = ship == null ? null : shipToNetId.get(ship);
            if (netId != null) {
                presentNetIds.add(netId);
            }
        }

        List<Integer> vanished = netIdsMissingFrom(netIdToShip.keySet(), presentNetIds);
        if (vanished.isEmpty()) {
            return;
        }
        for (int netId : vanished) {
            ShipAPI gone = netIdToShip.get(netId);
            try {
                Vector2f loc = gone == null ? null : gone.getLocation();
                transport.sendTcp(CoopMessages.Type.COMBAT_EVENT,
                        CoopCombatNetCodec.encodeEvent(new CombatEvent(
                                battleId, CoopCombatNetCodec.EVT_SHIP_REMOVED,
                                netId, gone != null && gone.isFighter() ? 1 : 0,
                                loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                                gone == null ? 0f : gone.getCollisionRadius(), 0f, 0f,
                                gone == null || gone.getName() == null ? "" : gone.getName())));
            } catch (RuntimeException | LinkageError ex) {
                // A disposed hull that will not even be read must not block the rest of the sweep
                // from being forgotten - one stuck puppet is a bug, forty are a broken arena.
                CoopLog.warn(CoopLiveCombatAuthority.class,
                        "Coop live combat: could not report removal of netId=" + netId, ex);
            }
            forgetShip(netId);
            // A vanished hull takes its client's seat with it; maintainRemotePilotShips (this same
            // frame) then hands that client the next live ship it owns, the way a death already does.
            for (PilotSeat seat : new ArrayList<>(seatsByPlayer.values())) {
                if (seat.netId == netId) {
                    releaseSeat(seat.playerId, false);
                }
            }
        }
        CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat: dropped " + vanished.size()
                + " vanished ship(s) from the stream (still tracked=" + netIdToShip.size() + ")");
    }

    /** Drops every authority-side map entry for a netId whose ship is gone from the engine. */
    private void forgetShip(int netId) {
        ShipAPI gone = netIdToShip.remove(netId);
        if (gone != null) {
            shipToNetId.remove(gone);
        }
        spawnByNetId.remove(netId);
        shipAliveLatch.remove(netId);
        armorCache.remove(netId);
        // The hull is out of this battle: its fleet member may be announced again if it is really
        // re-deployed (a reinforcement), and the gate must not keep refusing it. Named by battle,
        // because a netId only identifies a hull inside the battle that minted it (R13).
        spawnGate.noteRemoved(session.battleId(), netId);
        for (Set<Integer> owned : ownedShipNetIdsByPlayer.values()) {
            owned.remove(netId);
        }
        session.removeOwnedShipNetId(netId);
    }

    private void detectObjectiveFlips(CombatEngineAPI engine, String battleId) {
        List<BattleObjectiveAPI> objs = engine.getObjectives();
        if (objs == null) {
            return;
        }
        for (int i = 0; i < objs.size(); i++) {
            BattleObjectiveAPI o = objs.get(i);
            if (o == null) {
                continue;
            }
            String key = "obj-" + i;
            Integer prev = objectiveOwnerCache.get(key);
            int cur = o.getOwner();
            if (prev == null || prev != cur) {
                // Owner flips reach the client inside BATTLE_STATUS objectives; the dedicated event
                // had no handler on the other side, so it was pure wire traffic.
                objectiveOwnerCache.put(key, cur);
            }
        }
    }

    private void trackProjectilesAndMissiles(CombatEngineAPI engine, String battleId) {
        for (TrackedProj tp : trackedProjs.values()) {
            tp.seenThisFrame = false;
        }
        List<ProjectileSpawn> newSpawns = null;
        List<DamagingProjectileAPI> projs = engine.getProjectiles();
        if (projs != null) {
            for (DamagingProjectileAPI p : projs) {
                if (p == null) {
                    continue;
                }
                TrackedProj tp = trackedProjs.get(p);
                if (tp == null) {
                    int pid = nextProjId++;
                    boolean isMissile = p instanceof MissileAPI;
                    Vector2f loc = p.getLocation();
                    Vector2f vel = p.getVelocity();
                    int srcNetId = p.getSource() == null ? 0 : shipToNetId.getOrDefault(p.getSource(), 0);
                    if (srcNetId > 0) {
                        // A new projectile is a shot: the same walk that streams spawns counts them.
                        shotsByNetId.merge(srcNetId, 1, Integer::sum);
                    }
                    String weaponId = p.getWeapon() != null && p.getWeapon().getId() != null
                            ? p.getWeapon().getId()
                            : (p.getProjectileSpecId() != null ? p.getProjectileSpecId() : "");
                    int dmgOrd = p.getDamageType() == null ? 0 : p.getDamageType().ordinal();
                    tp = new TrackedProj(pid, isMissile,
                            loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                            p.getDamageAmount(), dmgOrd);
                    tp.seenThisFrame = true;
                    trackedProjs.put(p, tp);
                    if (!weaponId.isEmpty()) {
                        if (newSpawns == null) {
                            newSpawns = new ArrayList<>();
                        }
                        newSpawns.add(new ProjectileSpawn(
                                pid, srcNetId, p.getOwner(), weaponId, isMissile,
                                loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                                vel != null ? vel.x : 0f, vel != null ? vel.y : 0f,
                                p.getFacing()));
                    }
                } else {
                    tp.seenThisFrame = true;
                    Vector2f loc = p.getLocation();
                    if (loc != null) {
                        tp.lastX = loc.x;
                        tp.lastY = loc.y;
                    }
                    if (p.didDamage()) {
                        tp.damage = p.getDamageAmount();
                        CombatEntityAPI target = p.getDamageTarget();
                        if (target instanceof ShipAPI ts) {
                            tp.targetShipNetId = shipToNetId.getOrDefault(ts, 0);
                            ShieldAPI sh = ts.getShield();
                            tp.shieldHit = sh != null && sh.isOn() && loc != null && sh.isWithinArc(loc);
                        }
                    }
                }
            }
        }

        List<ProjectileHit> hits = null;
        Iterator<Map.Entry<DamagingProjectileAPI, TrackedProj>> it = trackedProjs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<DamagingProjectileAPI, TrackedProj> entry = it.next();
            DamagingProjectileAPI proj = entry.getKey();
            TrackedProj tp = entry.getValue();
            if (!tp.seenThisFrame || proj.isExpired() || proj.wasRemoved()) {
                boolean didHit = proj.didDamage();
                if (hits == null) {
                    hits = new ArrayList<>();
                }
                hits.add(new ProjectileHit(tp.projId, didHit, tp.lastX, tp.lastY,
                        didHit ? tp.damage : 0f, tp.damageTypeOrdinal, tp.shieldHit, tp.targetShipNetId));
                it.remove();
            }
        }

        if (newSpawns != null && !newSpawns.isEmpty()) {
            transport.sendTcp(CoopMessages.Type.COMBAT_PROJ_SPAWN,
                    CoopCombatNetCodec.encodeProjSpawns(new ProjectileSpawnBatch(battleId, newSpawns)));
        }
        if (hits != null && !hits.isEmpty()) {
            transport.sendTcp(CoopMessages.Type.COMBAT_PROJ_HIT,
                    CoopCombatNetCodec.encodeProjHits(new ProjectileHitBatch(battleId, hits)));
        }
        noteFireRate(engine, clockMillis.getAsLong());
    }

    /**
     * The authority's half of the fire-rate line: the real shots each seated hull fired since the last
     * tick, next to the two clocks that could make a client's cooldowns run faster than vanilla's.
     * {@code shotsLocal=-1} says "this side has no local copy to answer for" - the client's own
     * {@code shotsLocal} is the number that must stay 0.
     */
    private void noteFireRate(CombatEngineAPI engine, long nowMillis) {
        if (nowMillis < nextFireRateLogAtMillis) {
            return;
        }
        nextFireRateLogAtMillis = nowMillis + FIRE_RATE_LOG_INTERVAL_MILLIS;
        Set<Integer> hulls = new LinkedHashSet<>();
        for (PilotSeat seat : seatsByPlayer.values()) {
            if (seat.netId > 0) {
                hulls.add(seat.netId);
            }
        }
        hulls.addAll(shotsByNetId.keySet());
        if (hulls.isEmpty()) {
            return;
        }
        float engineMult = safeEngineTimeMult(engine);
        for (int netId : hulls) {
            int shots = shotsByNetId.getOrDefault(netId, 0);
            CoopLog.info(CoopLiveCombatAuthority.class,
                    CoopFireRateProbe.line(netId, -1, shots, safeShipTimeMult(netIdToShip.get(netId)),
                            engineMult));
        }
        shotsByNetId.clear();
    }

    private void streamShipStates(CombatEngineAPI engine, String battleId, List<ShipAPI> allShips,
                                 long nowMillis) {
        if (allShips == null || allShips.isEmpty()) {
            return;
        }
        stateTickSeq++;
        List<ShipStateSample> samples = new ArrayList<>(allShips.size());
        // Time flow travels with the same frame: the engine-wide multiplier once, and one entry per
        // hull whose own clock is not 1.0 (a phase-anchor-like hullmod, a slow-motion system). The
        // authority's engine is the only source of truth for both - see CoopTimeFlow for why the
        // client applies a ratio rather than this absolute number.
        List<ShipTime> shipTimes = new ArrayList<>();
        float engineMult = safeEngineTimeMult(engine);
        Map<Integer, Integer> engineByOwner = new LinkedHashMap<>();
        Map<Integer, Integer> samplesByOwner = new LinkedHashMap<>();
        int withNetId = 0;
        for (ShipAPI ship : allShips) {
            Integer netId = shipToNetId.get(ship);
            if (netId == null) {
                continue;
            }
            withNetId++;
            countOwner(engineByOwner, safeOwner(ship));
            // Skip fighters on odd ticks to keep UDP bandwidth lean during carrier swarms
            if (ship.isFighter() && (stateTickSeq & 1) == 1) {
                continue;
            }
            countOwner(samplesByOwner, safeOwner(ship));
            float shipTimeMult = safeShipTimeMult(ship);
            if (CoopTimeFlow.worthSending(shipTimeMult)) {
                shipTimes.add(new ShipTime(netId, shipTimeMult));
            }
            Vector2f loc = ship.getLocation();
            Vector2f vel = ship.getVelocity();
            FluxTrackerAPI flux = ship.getFluxTracker();
            ShieldAPI shield = ship.getShield();
            ShipSystemAPI sys = ship.getSystem() != null ? ship.getSystem() : ship.getPhaseCloak();

            int flags = 0;
            if (shield != null && shield.isOn()) flags |= CoopCombatNetCodec.FLAG_SHIELD_ON;
            if (flux != null && flux.isOverloaded()) flags |= CoopCombatNetCodec.FLAG_OVERLOADED;
            if (flux != null && flux.isVenting()) flags |= CoopCombatNetCodec.FLAG_VENTING;
            if (ship.isPhased()) flags |= CoopCombatNetCodec.FLAG_PHASED;
            if (ship.isHulk()) flags |= CoopCombatNetCodec.FLAG_HULK;
            if (ship.isFighter()) flags |= CoopCombatNetCodec.FLAG_FIGHTER;
            if (!ship.isAlive()) flags |= CoopCombatNetCodec.FLAG_DEAD;
            if (ship.isRetreating()) flags |= CoopCombatNetCodec.FLAG_RETREATED;

            int[] turretAngles = new int[0];
            int[] weaponAmmo = new int[0];
            int disabledMask = 0;
            int autoMask = 0;
            if (!ship.isFighter() && ship.isAlive()) {
                List<WeaponAPI> weapons = ship.getAllWeapons();
                if (weapons != null && !weapons.isEmpty()) {
                    int n = Math.min(32, weapons.size());
                    turretAngles = new int[n];
                    weaponAmmo = new int[n];
                    for (int i = 0; i < n; i++) {
                        WeaponAPI w = weapons.get(i);
                        turretAngles[i] = w == null ? 0 : Math.round(w.getCurrAngle());
                        weaponAmmo[i] = (w != null && w.usesAmmo()) ? w.getAmmo() : -1;
                        if (w != null && w.isDisabled()) {
                            disabledMask |= (1 << i);
                        }
                    }
                }
                List<WeaponGroupAPI> groups = ship.getWeaponGroupsCopy();
                if (groups != null) {
                    for (int i = 0; i < Math.min(7, groups.size()); i++) {
                        WeaponGroupAPI g = groups.get(i);
                        if (g != null && g.isAutofiring()) {
                            autoMask |= (1 << i);
                        }
                    }
                }
            }

            int sysStateOrd = sys != null && sys.getState() != null ? sys.getState().ordinal() : 0;
            float sysEff = sys != null ? sys.getEffectLevel() : 0f;
            int sysAmmo = sys != null ? sys.getAmmo() : 0;
            float sysCd = sys != null ? sys.getCooldownRemaining() : 0f;

            samples.add(new ShipStateSample(
                    netId,
                    loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                    vel != null ? vel.x : 0f, vel != null ? vel.y : 0f,
                    ship.getFacing(), ship.getAngularVelocity(),
                    ship.getHitpoints(), ship.getMaxHitpoints(),
                    ship.getCurrentCR(),
                    flux != null ? flux.getCurrFlux() : 0f,
                    flux != null ? flux.getHardFlux() : 0f,
                    flux != null ? flux.getOverloadTimeRemaining() : 0f,
                    flags,
                    shield != null ? shield.getFacing() : ship.getFacing(),
                    shield != null ? shield.getActiveArc() : 0f,
                    sysStateOrd, sysEff, sysAmmo, sysCd,
                    turretAngles, weaponAmmo, disabledMask, autoMask));
        }

        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                battleId, stateTickSeq, samples, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                new TimeFlow(engineMult, shipTimes));
        for (String chunk : chunks) {
            transport.sendUdp(CoopMessages.Type.COMBAT_STATE, chunk, nowMillis);
        }
        if (nowMillis >= nextStreamLogAtMillis) {
            nextStreamLogAtMillis = nowMillis + STREAM_LOG_INTERVAL_MILLIS;
            // The line that answers "are the enemy's hulls even in the stream": what the engine has,
            // what carries a netId, and how many samples each side actually goes out in.
            CoopLog.info(CoopLiveCombatAuthority.class, "Coop live combat stream: engineShips="
                    + allShips.size() + " withNetId=" + withNetId
                    + " byOwner=" + ownerLine(engineByOwner)
                    + " samples=" + samples.size() + " samplesByOwner=" + ownerLine(samplesByOwner)
                    + " chunks=" + chunks.size() + " tick=" + stateTickSeq
                    + " engineTime=" + engineMult + " hullTime=" + shipTimes.size());
        }
    }

    private static void countOwner(Map<Integer, Integer> counts, int owner) {
        counts.merge(owner, 1, Integer::sum);
    }

    /**
     * The battle's own time flow, straight from the authority's engine - the one place that knows
     * whether a bullet-time effect, the sandbox's scene speed or fast time advance is in force.
     * A stat that cannot be read is "no modifier", never a failed frame.
     */
    private static float safeEngineTimeMult(CombatEngineAPI engine) {
        if (engine == null) {
            return 1f;
        }
        try {
            MutableStat stat = engine.getTimeMult();
            return stat == null ? 1f : CoopTimeFlow.sanitise(stat.getModifiedValue());
        } catch (RuntimeException | LinkageError ex) {
            return 1f;
        }
    }

    /**
     * One hull's own clock: {@code MutableShipStatsAPI.getTimeMult()} after every hullmod and system
     * the authority's engine has applied. Vanilla's phase cloak is the ordinary source
     * ({@code PhaseCloakStats.apply} writes up to 3x on a phased hull, more with the phase-time
     * bonus); a modded slow-motion system lands in the same stat. Only the authority can answer this
     * - the client's puppet has its own copy of that script and would compute its own, different,
     * number.
     */
    private static float safeShipTimeMult(ShipAPI ship) {
        if (ship == null) {
            return 1f;
        }
        try {
            MutableShipStatsAPI stats = ship.getMutableStats();
            MutableStat stat = stats == null ? null : stats.getTimeMult();
            return stat == null ? 1f : CoopTimeFlow.sanitise(stat.getModifiedValue());
        } catch (RuntimeException | LinkageError ex) {
            return 1f;
        }
    }

    /** {@code {0=own:12,1=enemy:9}} for the stream line. */
    private static String ownerLine(Map<Integer, Integer> counts) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(e.getKey()).append('=')
                    .append(e.getKey() == 0 ? "own" : (e.getKey() == 1 ? "enemy" : "owner"))
                    .append(':').append(e.getValue());
        }
        return sb.append('}').toString();
    }

    private void streamArmorDeltas(String battleId, List<ShipAPI> allShips) {
        if (allShips == null) {
            return;
        }
        for (ShipAPI ship : allShips) {
            if (ship == null || ship.isFighter() || !ship.isAlive()) {
                continue;
            }
            Integer netId = shipToNetId.get(ship);
            if (netId == null) {
                continue;
            }
            ArmorGridAPI armor = ship.getArmorGrid();
            if (armor == null) {
                continue;
            }
            float[][] grid = armor.getGrid();
            float maxCell = armor.getMaxArmorInCell();
            if (grid == null || grid.length == 0 || maxCell <= 0f) {
                continue;
            }
            int gw = grid.length;
            int gh = grid[0].length;
            byte[][] prev = armorCache.get(netId);
            boolean first = (prev == null || prev.length != gw || prev[0].length != gh);
            if (first) {
                prev = new byte[gw][gh];
                for (int x = 0; x < gw; x++) {
                    for (int y = 0; y < gh; y++) {
                        prev[x][y] = (byte) 255;
                    }
                }
                armorCache.put(netId, prev);
            }
            List<ArmorCell> dirty = null;
            for (int x = 0; x < gw; x++) {
                float[] col = grid[x];
                for (int y = 0; y < gh; y++) {
                    int q = Math.max(0, Math.min(255, Math.round((col[y] / maxCell) * 255f)));
                    int oldQ = prev[x][y] & 0xFF;
                    if (Math.abs(q - oldQ) >= 2 || (q == 0 && oldQ != 0)) {
                        prev[x][y] = (byte) q;
                        if (dirty == null) {
                            dirty = new ArrayList<>();
                        }
                        dirty.add(new ArmorCell(x, y, q));
                    }
                }
            }
            if (dirty != null && !dirty.isEmpty()) {
                transport.sendTcp(CoopMessages.Type.COMBAT_ARMOR_DELTA,
                        CoopCombatNetCodec.encodeArmorDelta(new ArmorDelta(battleId, netId, gw, gh, dirty)));
            }
        }
    }

    private void streamMissileStates(CombatEngineAPI engine, String battleId, long nowMillis) {
        List<MissileAPI> missiles = engine.getMissiles();
        if (missiles == null || missiles.isEmpty()) {
            return;
        }
        missileTickSeq++;
        List<MissileSample> list = new ArrayList<>(missiles.size());
        for (MissileAPI m : missiles) {
            TrackedProj tp = trackedProjs.get(m);
            if (tp == null) {
                continue;
            }
            Vector2f loc = m.getLocation();
            Vector2f vel = m.getVelocity();
            list.add(new MissileSample(
                    tp.projId,
                    loc != null ? loc.x : 0f, loc != null ? loc.y : 0f,
                    vel != null ? vel.x : 0f, vel != null ? vel.y : 0f,
                    m.getFacing(), m.isFizzling()));
        }
        if (list.isEmpty()) {
            return;
        }
        List<String> chunks = CoopCombatNetCodec.encodeMissileStateChunks(
                battleId, missileTickSeq, list, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT);
        for (String chunk : chunks) {
            transport.sendUdp(CoopMessages.Type.COMBAT_MISSILE_STATE, chunk, nowMillis);
        }
    }

    private void streamBeams(CombatEngineAPI engine, String battleId, long nowMillis) {
        List<BeamAPI> beams = engine.getBeams();
        if (beams == null || beams.isEmpty()) {
            if (lastSentBeamsNonEmpty) {
                lastSentBeamsNonEmpty = false;
                beamTickSeq++;
                for (String chunk : CoopCombatNetCodec.encodeBeamChunks(
                        battleId, beamTickSeq, List.of(), CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT)) {
                    transport.sendUdp(CoopMessages.Type.COMBAT_BEAMS, chunk, nowMillis);
                }
            }
            return;
        }
        lastSentBeamsNonEmpty = true;
        beamTickSeq++;
        List<BeamSample> list = new ArrayList<>(beams.size());
        for (BeamAPI b : beams) {
            if (b == null || b.getFrom() == null || b.getTo() == null) {
                continue;
            }
            Color core = b.getCoreColor() != null ? b.getCoreColor() : Color.WHITE;
            Color fringe = b.getFringeColor() != null ? b.getFringeColor() : Color.CYAN;
            list.add(new BeamSample(
                    b.getFrom().x, b.getFrom().y,
                    b.getTo().x, b.getTo().y,
                    Math.max(2f, b.getWidth()),
                    core.getRGB(), fringe.getRGB(),
                    b.didDamageThisFrame() || b.getDamageTarget() != null));
        }
        for (String chunk : CoopCombatNetCodec.encodeBeamChunks(
                battleId, beamTickSeq, list, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT)) {
            transport.sendUdp(CoopMessages.Type.COMBAT_BEAMS, chunk, nowMillis);
        }
    }

    private List<ObjectiveInit> captureObjectives(CombatEngineAPI engine) {
        List<ObjectiveInit> out = new ArrayList<>();
        List<BattleObjectiveAPI> objs = engine.getObjectives();
        if (objs == null) {
            return out;
        }
        for (int i = 0; i < objs.size(); i++) {
            BattleObjectiveAPI o = objs.get(i);
            if (o == null || o.getLocation() == null) {
                continue;
            }
            String key = "obj-" + i;
            objectiveOwnerCache.put(key, o.getOwner());
            out.add(new ObjectiveInit(key, o.getType(), o.getLocation().x, o.getLocation().y, o.getOwner()));
        }
        return out;
    }
}

package coop.sandbox;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.ShieldAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import coop.combat.live.CoopLiveCombatAuthority;
import coop.combat.live.CoopLiveCombatSession;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;
import org.lwjgl.util.vector.Vector2f;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R11: the host's sandbox, engine side.
 *
 * <p>This is the one class that turns a sandbox command into engine work: it builds a fit into a
 * fresh variant, spawns a hull on the right side, re-creates a hull for a refit or a team flip, parks
 * a hull on the idle AI, and seats a player on it. The roster, the counters and the event log live in
 * {@link CoopSandboxArena}; this class keeps only the {@code ShipAPI} handles and the fits those
 * handles were built from.
 *
 * <p><b>Why a refit re-creates the hull.</b> The engine applies hullmods when a ship is instantiated,
 * not when a live variant is edited. A refit therefore spawns a new member from a fresh variant at the
 * old hull's position, facing and velocity, then removes the old one - and the live-combat stream
 * reports the removal and the new spawn through the transport both players already have. That is the
 * requirement, and it is also why the arena identity is separate from the net id.
 *
 * <p><b>Everything is guarded.</b> This runs inside the combat frame; a refused engine call is logged
 * and the arena continues, because one bad hull must not take the sandbox (or the pilot's battle)
 * down.
 */
public final class CoopSandboxAuthority {

    /** What the controller needs from the pump: one state send and one feed line. */
    public interface Transport {
        /** Sends one {@code CoopSandboxState.encode()} body to the guest, if there is one. */
        void sendState(String body);

        /** Posts one line to the local feed. */
        void postFeed(String line, boolean important);
    }

    private final CoopSandboxCatalog catalog;
    private final CoopLiveCombatSession session;
    private final CoopLiveCombatAuthority live;
    private final Transport transport;

    private CoopSandboxSetup setup;
    private CoopSandboxArena arena;
    private final Map<Long, ShipAPI> shipsById = new LinkedHashMap<>();
    private final Map<Long, CoopSandboxFit> fitsById = new LinkedHashMap<>();
    /** The saved fit a hull was spawned from, kept so the dialog can offer "reset to saved". */
    private final Map<Long, CoopSandboxFit> savedOriginById = new LinkedHashMap<>();
    private final Map<Long, String> memberIdById = new LinkedHashMap<>();
    private final Map<Long, CoopSandboxIdleAI> idleAiById = new LinkedHashMap<>();
    private final Map<Long, String> pendingReseat = new LinkedHashMap<>();
    private final List<ShipAPI> pendingRemove = new ArrayList<>();
    private final List<CoopSandboxOp> pendingOps = new ArrayList<>();
    /** R11.2 scene: commands queue here and are applied on the combat frame, with the R11 queue. */
    private final List<CoopSandboxSceneOp> pendingSceneOps = new ArrayList<>();
    /** R11.2 scene: the session counters every panel row and the report quote. */
    private final CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
    private CoopSandboxControls.SpawnPoint spawnPoint = CoopSandboxControls.SpawnPoint.OWN_SHIP;
    private float timeMult = CoopSandboxControls.TIME_FULL;
    private boolean paused;
    private boolean verbose;
    private long lastVerboseAtMillis;
    /** R11.2: the diagnostics run at ~10 Hz, not every frame: the watchers build small strings. */
    private int diagnosticsFrame;

    /** The stat keys the sandbox owns; unmodified on release, so nothing else is overwritten. */
    private static final String SPEED_KEY = "coop_sandbox_speed";
    private static final String INVULN_KEY = "coop_sandbox_invuln";

    private String hostMemberId = "";
    private String targetMemberId = "";
    private String hostVariantId = "";
    private boolean initialReconciled;
    private long initialSinceMillis;
    private boolean guestStarterSpawned;
    private long revision;
    private long lastStateSentAtMillis;
    private boolean stateDirty;
    private long lastFedSeq;
    private long memberSeq;
    private String status = "idle";
    private long nowMillis;

    public CoopSandboxAuthority(CoopSandboxCatalog catalog, CoopLiveCombatSession session,
                                CoopLiveCombatAuthority live, Transport transport) {
        this.catalog = catalog == null ? new CoopSandboxCatalog() : catalog;
        this.session = session;
        this.live = live;
        this.transport = transport;
    }

    /** Arms a fresh arena. Called before the synthetic battle starts. */
    public void arm(CoopSandboxSetup setup, String hostMemberId, String targetMemberId,
                    String hostVariantId) {
        reset();
        if (setup == null || !setup.isValid()) {
            return;
        }
        this.setup = setup;
        this.arena = new CoopSandboxArena(setup.arenaId(), setup.hostPlayerId(),
                setup.guestPlayerId());
        this.hostMemberId = trim(hostMemberId);
        this.targetMemberId = trim(targetMemberId);
        this.hostVariantId = trim(hostVariantId);
        this.status = "arming";
        this.initialSinceMillis = 0L;
        this.stateDirty = true;
        this.spawnPoint = CoopSandboxControls.SpawnPoint.OWN_SHIP;
        this.timeMult = CoopSandboxControls.TIME_FULL;
        this.paused = false;
        this.diagnostics.resetCounters();
        this.lastVerboseAtMillis = 0L;
    }

    /** Forgets the arena and every engine handle. */
    public void reset() {
        setup = null;
        arena = null;
        shipsById.clear();
        fitsById.clear();
        savedOriginById.clear();
        memberIdById.clear();
        idleAiById.clear();
        pendingReseat.clear();
        pendingOps.clear();
        pendingSceneOps.clear();
        pendingRemove.clear();
        hostMemberId = "";
        targetMemberId = "";
        hostVariantId = "";
        initialReconciled = false;
        initialSinceMillis = 0L;
        guestStarterSpawned = false;
        revision = 0L;
        lastStateSentAtMillis = 0L;
        stateDirty = false;
        lastFedSeq = 0L;
        status = "idle";
        spawnPoint = CoopSandboxControls.SpawnPoint.OWN_SHIP;
        timeMult = CoopSandboxControls.TIME_FULL;
        paused = false;
        lastVerboseAtMillis = 0L;
        diagnostics.resetCounters();
        if (verbose) {
            // A verbose session must not outlive the arena that asked for it.
            setVerbose(false);
        }
        diagnostics.setVerbose(false);
    }

    public boolean isArmed() {
        return setup != null && arena != null;
    }

    public CoopSandboxSetup setup() {
        return setup;
    }

    public CoopSandboxArena arena() {
        return arena;
    }

    public String status() {
        return status;
    }

    public List<CoopSandboxShip> ships() {
        return arena == null ? List.of() : arena.ships();
    }

    /** The fit a hull was spawned or last refitted with, or empty when it is unknown. */
    public CoopSandboxFit fitOf(long arenaId) {
        CoopSandboxFit fit = fitsById.get(arenaId);
        return fit == null ? CoopSandboxFit.empty() : fit;
    }

    /** The live engine hull for one arena ship, or null. */
    public ShipAPI liveShip(long arenaId) {
        return shipsById.get(arenaId);
    }

    /** The saved fit a hull was spawned from, or empty when it was not spawned from one. */
    public CoopSandboxFit savedFitOf(long arenaId) {
        CoopSandboxFit fit = savedOriginById.get(arenaId);
        return fit == null ? CoopSandboxFit.empty() : fit;
    }

    /**
     * Saves a fit into the sandbox's own variant list, unless it is over OP: a fit that cannot be
     * applied must not become a saved choice either. The draft is passed in so "save this fit"
     * stores what the player is looking at, not only the last applied fit. Returns the saved entry,
     * or null when the hull is unknown or the fit is over budget.
     */
    public CoopSandboxSavedFits.Saved saveFit(long arenaId, CoopSandboxFit fit, String name,
                                              String authorPlayerId) {
        CoopSandboxShip entry = arena == null ? null : arena.findById(arenaId);
        CoopSandboxFit value = fit == null ? fitsById.get(arenaId) : fit;
        if (entry == null || value == null) {
            return null;
        }
        if (catalog.budget(entry.hullId(), value).over()) {
            transport.postFeed(CoopUiLang.tr(
                    "Sandbox: the fit is over OP and was not saved.",
                    "Песочница: фит превышает OP и не сохранён."), true);
            return null;
        }
        CoopSandboxSavedFits.Saved saved = catalog.saveFit(entry.hullId(), name, value);
        if (saved != null) {
            transport.postFeed(CoopUiLang.tr(
                    "Sandbox: saved the fit of " + entry.name() + " as \"" + saved.name() + "\".",
                    "Песочница: фит «" + entry.name() + "» сохранён как «" + saved.name() + "»."),
                    false);
        }
        return saved;
    }

    /** Queues a command. The next tick applies it, so a network op never mutates mid-render. */
    public void queue(CoopSandboxOp op) {
        if (op != null && op.isValid()) {
            pendingOps.add(op);
            if (pendingOps.size() > 64) {
                pendingOps.remove(0);
            }
        }
    }

    // ---- R11.2 scene: state -----------------------------------------------------------------------

    /** Queues one scene command; applied on the next combat frame, like a roster command. */
    public void queueScene(CoopSandboxSceneOp op) {
        if (op != null && op.isValid()) {
            pendingSceneOps.add(op);
            if (pendingSceneOps.size() > 64) {
                pendingSceneOps.remove(0);
            }
        }
    }

    /** The session counters, for the panel and the report. Never null. */
    public CoopSandboxDiagnostics diagnostics() {
        return diagnostics;
    }

    public CoopSandboxControls.SpawnPoint spawnPoint() {
        return spawnPoint;
    }

    public float timeMult() {
        return timeMult;
    }

    public boolean isPaused() {
        return paused;
    }

    public boolean isVerbose() {
        return verbose;
    }

    /** The scene half of the snapshot. */
    public CoopSandboxState.Flags flags() {
        return new CoopSandboxState.Flags(paused, timeMult, spawnPoint.id(), verbose);
    }

    /**
     * R11.2: turns the session's detailed log on or off. Both switches are session scoped and are
     * reported in the snapshot, so the other player can see why the log is chatty.
     */
    public void setVerbose(boolean on) {
        if (verbose == on) {
            return;
        }
        verbose = on;
        diagnostics.setVerbose(on);
        CoopLog.info(CoopSandboxAuthority.class, on ? diagnostics.verboseBanner()
                : "Coop sandbox: verbose live-combat log OFF");
        if (on && transport != null) {
            transport.postFeed(CoopUiLang.tr("Sandbox: detailed log on for this session",
                    "Песочница: подробный лог включён на эту сессию"), false);
        }
        stateDirty = true;
    }

    // ---- per-frame ------------------------------------------------------------------------------

    /** One authority frame: reconcile, apply queued commands, keep seats honest, publish state. */
    public void tick(CombatEngineAPI engine, long nowMillis) {
        if (!isArmed() || engine == null) {
            return;
        }
        this.nowMillis = nowMillis;
        try {
            if (!initialReconciled) {
                reconcileInitial(engine, nowMillis);
            }
            if (initialReconciled && !guestStarterSpawned) {
                spawnGuestStarter(engine);
            }
            int applied = 0;
            while (!pendingOps.isEmpty() && applied < 8) {
                CoopSandboxOp op = pendingOps.remove(0);
                apply(engine, op);
                applied++;
            }
            int sceneApplied = 0;
            while (!pendingSceneOps.isEmpty() && sceneApplied < 8) {
                CoopSandboxSceneOp op = pendingSceneOps.remove(0);
                applyScene(engine, op);
                sceneApplied++;
            }
            bindNetIds();
            syncSeats(engine);
            keepIdleAi();
            keepFrozen();
            keepInvulnerable();
            keepPaused(engine);
            if (diagnosticsFrame++ % 6 == 0) {
                sampleDiagnostics(engine);
            }
            dropPendingRemovals(engine);
            flushFeed();
            if (verbose) {
                logVerboseFrame();
            }
            if (stateDirty || nowMillis - lastStateSentAtMillis >= 1_000L) {
                publishState();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxAuthority.class, "Coop sandbox authority frame failed", ex);
        }
    }

    /** Keeps the engine handle and the fit of a hull that already existed when the arena armed. */
    private void shipAdded(CoopSandboxShip entry, ShipAPI ship, CoopSandboxFit fit) {
        if (entry == null || ship == null) {
            return;
        }
        shipsById.put(entry.id(), ship);
        fitsById.put(entry.id(), fit == null ? CoopSandboxFit.empty() : fit);
        String memberId = "";
        try {
            memberId = ship.getFleetMemberId();
            if (memberId == null || memberId.isBlank()) {
                FleetMemberAPI member = ship.getFleetMember();
                memberId = member == null ? "" : member.getId();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        if (memberId != null && !memberId.isBlank()) {
            memberIdById.put(entry.id(), memberId.trim());
        }
    }

    private void reconcileInitial(CombatEngineAPI engine, long nowMillis) {
        if (initialSinceMillis == 0L) {
            initialSinceMillis = nowMillis;
        }
        boolean any = arena.size() > 0;
        boolean hostFound = hostMemberId.isEmpty();
        if (!hostMemberId.isEmpty()) {
            ShipAPI host = findShip(engine, hostMemberId);
            if (host != null) {
                hostFound = true;
                if (arena.size() == 0) {
                    CoopSandboxShip entry = arena.add(hullIdOf(host), variantIdOf(host),
                            nameOf(host), CoopSandboxShip.TEAM_PLAYER, true,
                            setup.hostPlayerId(), nowMillis);
                    shipAdded(entry, host, catalog.fitOf(host.getVariant()));
                    arena.seat(entry.id(), setup.hostPlayerId(), nowMillis);
                    any = true;
                }
            }
        }
        if (!targetMemberId.isEmpty()) {
            ShipAPI target = findShip(engine, targetMemberId);
            if (target != null && arena.ships().size() <= (hostMemberId.isEmpty() ? 0 : 1)) {
                CoopSandboxShip entry = arena.add(hullIdOf(target), variantIdOf(target),
                        nameOf(target), CoopSandboxShip.TEAM_ENEMY, false,
                        setup.hostPlayerId(), nowMillis);
                shipAdded(entry, target, catalog.fitOf(target.getVariant()));
                applyIdleAi(entry.id(), target);
                any = true;
            }
        }
        boolean timedOut = nowMillis - initialSinceMillis > 8_000L;
        if (hostFound || timedOut) {
            initialReconciled = true;
            status = "ready";
            stateDirty = true;
            if (timedOut && !any) {
                transport.postFeed(CoopUiLang.tr(
                        "Sandbox: the initial hulls did not appear in the engine; the arena is still live.",
                        "Песочница: стартовые корпуса не появились в движке; арена всё равно работает."),
                        true);
            }
        }
    }

    /** One starter hull for the guest, near the host, owned by the guest. */
    private void spawnGuestStarter(CombatEngineAPI engine) {
        guestStarterSpawned = true;
        if (setup.guestPlayerId().isEmpty()) {
            return;
        }
        ShipAPI host = null;
        for (CoopSandboxShip entry : arena.ships()) {
            if (entry.authorPlayerId().equals(setup.hostPlayerId())
                    && entry.team() == CoopSandboxShip.TEAM_PLAYER) {
                host = shipsById.get(entry.id());
                if (host != null) {
                    break;
                }
            }
        }
        float x = 0f;
        float y = 0f;
        if (host != null) {
            Vector2f loc = host.getLocation();
            x = loc == null ? 0f : loc.x + 420f;
            y = loc == null ? 0f : loc.y;
        }
        String hullId = "wolf";
        String variantId = "";
        CoopSandboxFit fit = CoopSandboxFit.empty();
        for (CoopSandboxShip entry : arena.ships()) {
            if (entry.team() == CoopSandboxShip.TEAM_PLAYER
                    && entry.authorPlayerId().equals(setup.hostPlayerId())) {
                hullId = entry.hullId().isEmpty() ? hullId : entry.hullId();
                variantId = entry.variantId();
                fit = fitOf(entry.id());
                break;
            }
        }
        if (hullId.isEmpty()) {
            hullId = "wolf";
        }
        CoopSandboxShip entry = spawnInternal(engine, hullId, variantId, "Guest shuttle",
                x, y, 180f, CoopSandboxShip.TEAM_PLAYER, setup.guestPlayerId(),
                setup.guestPlayerId(), fit);
        if (entry == null) {
            CoopLog.warn(CoopSandboxAuthority.class,
                    "Coop sandbox: the guest's starter hull could not be spawned");
        }
    }

    private void bindNetIds() {
        for (CoopSandboxShip entry : arena.ships()) {
            if (entry.isLive()) {
                continue;
            }
            ShipAPI ship = shipsById.get(entry.id());
            if (ship == null) {
                continue;
            }
            int netId = live == null ? 0 : live.netIdOf(ship);
            if (netId > 0) {
                arena.bindNetId(entry.id(), netId);
                stateDirty = true;
                String reseat = pendingReseat.remove(entry.id());
                if (reseat != null && !reseat.isEmpty() && live != null) {
                    if (live.seatSandboxPilot(reseat, netId)) {
                        arena.syncSeat(entry.id(), reseat);
                    }
                }
            }
        }
    }

    private void syncSeats(CombatEngineAPI engine) {
        ShipAPI localShip = null;
        try {
            localShip = engine == null ? null : engine.getPlayerShip();
        } catch (RuntimeException | LinkageError ignored) {
        }
        for (CoopSandboxShip entry : arena.ships()) {
            if (!entry.isLive() || live == null) {
                continue;
            }
            String actual = live.seatedPlayerOfNetId(entry.netId());
            if (actual.isEmpty() && localShip != null && shipsById.get(entry.id()) == localShip
                    && setup.isHost(entry.seatPlayerId())) {
                // The host is not a "remote pilot seat": its cockpit is the engine's player ship.
                // Keep the roster's claim when the hull is the one the host is actually flying.
                actual = entry.seatPlayerId();
            }
            arena.syncSeat(entry.id(), actual);
        }
    }

    /** Re-asserts the idle AI of every "AI off" hull the engine may have replaced. */
    private void keepIdleAi() {
        for (CoopSandboxShip entry : arena.ships()) {
            if (entry.aiEnabled() || entry.isSeated()) {
                continue;
            }
            ShipAPI ship = shipsById.get(entry.id());
            if (ship == null || !ship.isAlive()) {
                continue;
            }
            CoopSandboxIdleAI idle = idleAiById.get(entry.id());
            if (idle == null || ship.getShipAI() != idle) {
                applyIdleAi(entry.id(), ship);
            }
        }
    }

    /**
     * R11.2: re-asserts a frozen hull's stillness every frame. The idle AI stops the bridge crew;
     * physics, a collision and a stray engine impulse still move the hull, so the velocity is zeroed
     * here as well - a target that drifts away from its spawn is not a frozen target.
     */
    private void keepFrozen() {
        for (CoopSandboxShip entry : arena.ships()) {
            if (!entry.frozen() || entry.isSeated()) {
                continue;
            }
            ShipAPI ship = shipsById.get(entry.id());
            if (ship == null || !ship.isAlive()) {
                continue;
            }
            try {
                if (ship.getVelocity() != null) {
                    ship.getVelocity().set(0f, 0f);
                }
                ship.setAngularVelocity(0f);
                CoopSandboxIdleAI idle = idleAiById.get(entry.id());
                if (idle == null || ship.getShipAI() != idle) {
                    applyIdleAi(entry.id(), ship);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // A hull that refuses to stop is reported by the counters, not by a dead frame.
            }
        }
    }

    /**
     * R11.2: keeps damage immunity applied. The stat mod lives on the hull's live stats, and a
     * re-created hull (a refit, a team flip, a preset respawn) starts without it, so this is a
     * re-assert, not a one-shot write - and the release path removes exactly the sandbox's own key.
     */
    private void keepInvulnerable() {
        for (CoopSandboxShip entry : arena.ships()) {
            ShipAPI ship = shipsById.get(entry.id());
            if (ship == null) {
                continue;
            }
            try {
                MutableStat taken = ship.getMutableStats().getHullDamageTakenMult();
                if (taken == null) {
                    continue;
                }
                boolean has = taken.getMultStatMod(INVULN_KEY) != null;
                if (entry.invulnerable() && !has) {
                    taken.modifyMult(INVULN_KEY, 0f);
                } else if (!entry.invulnerable() && has) {
                    taken.unmodifyMult(INVULN_KEY);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
    }

    /**
     * R11.2: the arena pause. Only written when the desire and the engine disagree, so a vanilla
     * pause (ESC) is not fought every frame and a sandbox pause is restored if something clears it.
     */
    private void keepPaused(CombatEngineAPI engine) {
        if (engine == null) {
            return;
        }
        try {
            if (engine.isPaused() == paused) {
                return;
            }
            engine.setPaused(paused);
        } catch (RuntimeException | LinkageError ex) {
            if (paused) {
                paused = false;
            }
            CoopLog.info(CoopSandboxAuthority.class,
                    "Coop sandbox: the engine refused the arena pause; the arena keeps running");
        }
    }

    /**
     * R11.2: one frame of counters. The hit and group watchers need the live hulls, the projectile
     * count needs the engine, and both are cheap: one map lookup per hull per frame.
     */
    private void sampleDiagnostics(CombatEngineAPI engine) {
        try {
            List<?> projectiles = engine == null ? null : engine.getProjectiles();
            diagnostics.noteProjectiles(projectiles == null ? 0 : projectiles.size());
        } catch (RuntimeException | LinkageError ignored) {
        }
        for (CoopSandboxShip entry : arena.ships()) {
            if (entry.netId() <= 0) {
                continue;
            }
            ShipAPI ship = shipsById.get(entry.id());
            if (ship == null) {
                continue;
            }
            try {
                diagnostics.noteHitpoints(entry.netId(), ship.getHitpoints());
                String signature = groupSignature(ship);
                if (!signature.isEmpty()) {
                    diagnostics.noteGroups(entry.netId(), signature);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
    }

    /** {@code 5|7|ws1,ws2,...}: the autofire mask, the weapon count and the fitted weapon ids. */
    private static String groupSignature(ShipAPI ship) {
        StringBuilder sb = new StringBuilder(48);
        int auto = 0;
        int index = 0;
        List<WeaponGroupAPI> groups = ship.getWeaponGroupsCopy();
        if (groups != null) {
            for (WeaponGroupAPI group : groups) {
                if (group != null && group.isAutofiring() && index < 7) {
                    auto |= 1 << index;
                }
                index++;
            }
        }
        sb.append(auto).append('|');
        List<WeaponAPI> weapons = ship.getAllWeapons();
        sb.append(weapons == null ? 0 : weapons.size()).append('|');
        if (weapons != null) {
            for (WeaponAPI weapon : weapons) {
                if (weapon != null && weapon.getSpec() != null) {
                    sb.append(weapon.getSpec().getWeaponId()).append(',');
                }
            }
        }
        return sb.toString();
    }

    /** R11.2: one detailed line a second while the session's verbose log is on. */
    private void logVerboseFrame() {
        if (nowMillis - lastVerboseAtMillis < 1_000L) {
            return;
        }
        lastVerboseAtMillis = nowMillis;
        try {
            Map<Integer, String> states = new LinkedHashMap<>();
            for (CoopSandboxShip entry : arena.ships()) {
                if (entry.netId() > 0) {
                    states.put(entry.netId(), statusOf(entry.id()).describe());
                }
            }
            CoopLog.info(CoopSandboxAuthority.class,
                    diagnostics.verboseLine(status, arena.ships(), states));
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    /** The live numbers of one arena hull, as the panel and the snapshot read them. */
    private CoopSandboxState.HullStatus statusOf(long arenaId) {
        CoopSandboxShip entry = arena == null ? null : arena.findById(arenaId);
        ShipAPI ship = shipsById.get(arenaId);
        if (entry == null || ship == null) {
            return CoopSandboxState.HullStatus.MISSING;
        }
        try {
            boolean alive = ship.isAlive();
            float maxHp = ship.getMaxHitpoints();
            float maxFlux = ship.getMaxFlux();
            float hp = maxHp <= 0f ? 0f : ship.getHitpoints() / maxHp;
            float flux = maxFlux <= 0f ? 0f : ship.getCurrFlux() / maxFlux;
            float cr = Math.max(0f, Math.min(1f, ship.getCurrentCR()));
            return new CoopSandboxState.HullStatus(hp, flux, cr, entry.frozen(),
                    entry.invulnerable(), alive);
        } catch (RuntimeException | LinkageError ex) {
            return CoopSandboxState.HullStatus.MISSING;
        }
    }

    private void flushFeed() {
        for (CoopSandboxArena.Event event : arena.eventsSince(lastFedSeq)) {
            lastFedSeq = event.seq();
            boolean important = event.kind() == CoopSandboxArena.EventKind.SPAWN
                    || event.kind() == CoopSandboxArena.EventKind.FIT
                    || event.kind() == CoopSandboxArena.EventKind.REMOVE
                    || event.kind() == CoopSandboxArena.EventKind.CLEAR
                    || event.kind() == CoopSandboxArena.EventKind.PRESET
                    || event.kind() == CoopSandboxArena.EventKind.SCENE;
            transport.postFeed(CoopUiLang.tr("Sandbox: " + event.line(),
                    "Песочница: " + event.line()), important);
        }
    }

    private void publishState() {
        if (!isArmed() || transport == null) {
            return;
        }
        revision++;
        stateDirty = false;
        lastStateSentAtMillis = nowMillis;
        CoopSandboxState snapshot = snapshot();
        diagnostics.noteSnapshot(snapshot.ships().size());
        transport.sendState(snapshot.encode());
    }

    /** A snapshot for the host's own panel. */
    public CoopSandboxState snapshot() {
        if (!isArmed()) {
            return new CoopSandboxState("", 0L, "idle", List.of(), List.of(), 0L, flags(),
                    diagnostics.counters());
        }
        return CoopSandboxState.of(arena, status, revision, true, this::statusOf, flags(),
                diagnostics.counters());
    }

    // ---- commands -------------------------------------------------------------------------------

    /** Spawns one hull and returns its arena entry, or null when the engine refused it. */
    public CoopSandboxShip spawn(String hullId, String variantId, String name, float x, float y,
                                 float facing, int team, String authorPlayerId,
                                 CoopSandboxFit fit) {
        if (!isArmed()) {
            return null;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        if (engine == null) {
            return null;
        }
        return spawnInternal(engine, hullId, variantId, name, x, y, facing, team, authorPlayerId,
                guestOwner(authorPlayerId), fit);
    }

    private String guestOwner(String authorPlayerId) {
        if (setup == null) {
            return "";
        }
        String author = trim(authorPlayerId);
        return setup.isGuest(author) ? author : "";
    }

    private CoopSandboxShip spawnInternal(CombatEngineAPI engine, String hullId, String variantId,
                                          String name, float x, float y, float facing, int team,
                                          String authorPlayerId, String ownerPlayerId,
                                          CoopSandboxFit fit) {
        try {
            CoopSandboxFit value = fit == null ? CoopSandboxFit.empty() : fit;
            if (value.isEmpty() && !CoopSandboxCatalog.isEmptyChoice(variantId)) {
                // A named variant means "as it ships" - or a saved sandbox fit, when its id is one.
                // The picker's empty-hull choice has its own id, so this cannot swallow it.
                value = catalog.fitForChoice(hullId, variantId);
            }
            ShipVariantAPI variant = catalog.buildVariant(hullId, variantId, value);
            if (variant == null) {
                transport.postFeed(CoopUiLang.tr(
                        "Sandbox: the hull " + hullId + " could not be built.",
                        "Песочница: корпус " + hullId + " не удалось собрать."), true);
                return null;
            }
            FleetMemberAPI member = Global.getFactory().createFleetMember(FleetMemberType.SHIP,
                    variant);
            if (member == null) {
                return null;
            }
            String memberId = "sbx_" + (++memberSeq);
            member.setId(memberId);
            member.setShipName(name == null || name.isBlank()
                    ? defaultName(hullId, team) : name.trim());
            CombatFleetManagerAPI manager = managerFor(engine, team);
            if (manager == null) {
                return null;
            }
            ShipAPI ship = manager.spawnFleetMember(member, new Vector2f(x, y), facing, 0f);
            if (ship == null) {
                CoopLog.warn(CoopSandboxAuthority.class, "Coop sandbox: the engine refused hull "
                        + hullId + " on side " + team);
                return null;
            }
            ship.setOwner(engineOwnerFor(team, manager));
            ship.setCurrentCR(0.7f);
            ship.setCRAtDeployment(0.7f);
            if (!ownerPlayerId.isEmpty() && live != null) {
                live.registerSandboxOwner(memberId, ownerPlayerId);
            }
            // R11.3 (live test: "корабли сразу улетают"): a spawned hull must stay where it was put
            // unless the player turns AI on. The arena row carries aiEnabled=false, which parks the
            // ship on the idle AI a few lines below; the velocity is zeroed here so nothing coasts off
            // before that lands.
            CoopSandboxShip entry = arena.add(hullId, variant.getHullVariantId(),
                    ship.getName(), team, authorPlayerId, nowMillis);
            try {
                ship.getVelocity().set(0f, 0f);
                ship.setAngularVelocity(0f);
            } catch (RuntimeException | LinkageError ignored) {
                // A ship mid-deploy can refuse the write; the idle AI still holds it.
            }
            shipsById.put(entry.id(), ship);
            memberIdById.put(entry.id(), memberId);
            fitsById.put(entry.id(), value);
            if (catalog.isSavedChoice(variantId)) {
                savedOriginById.put(entry.id(), value);
            }
            diagnostics.noteSpawn();
            if (!entry.aiEnabled()) {
                applyIdleAi(entry.id(), ship);
            }
            stateDirty = true;
            return entry;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxAuthority.class, "Coop sandbox: could not spawn " + hullId, ex);
            return null;
        }
    }

    /**
     * Re-creates a hull with a new fit at the same place, facing, velocity and team. The arena id is
     * kept; the net id moves, which is exactly what the stream needs to announce.
     */
    public boolean refit(long arenaId, CoopSandboxFit fit, String authorPlayerId) {
        if (!isArmed() || fit == null) {
            return false;
        }
        ShipAPI old = shipsById.get(arenaId);
        CoopSandboxShip entry = arena.findById(arenaId);
        CombatEngineAPI engine = Global.getCombatEngine();
        if (old == null || entry == null || engine == null) {
            return false;
        }
        try {
            String guestSeat = live == null ? "" : live.seatedPlayerOfNetId(entry.netId());
            boolean localSeat = old == engine.getPlayerShip();
            int owner = old.getOwner();
            Vector2f loc = old.getLocation() == null ? new Vector2f() : old.getLocation();
            Vector2f vel = old.getVelocity() == null ? new Vector2f() : old.getVelocity();
            float facing = old.getFacing();
            float hpFraction = old.getMaxHitpoints() <= 0f ? 1f
                    : Math.max(0.01f, old.getHitpoints() / old.getMaxHitpoints());
            float oldCr = Math.max(0.05f, Math.min(1f, old.getCurrentCR()));
            String name = nameOf(old);
            String hullId = hullIdOf(old);
            List<String> refusedMods = new ArrayList<>();
            CoopSandboxFit applied = catalog.sanitizeHullMods(old, fit, refusedMods);
            if (!refusedMods.isEmpty()) {
                transport.postFeed(CoopUiLang.tr(
                        "Sandbox: the hull refuses hullmod(s) " + String.join(", ", refusedMods)
                                + "; the rest of the fit was applied.",
                        "Песочница: корпус не принимает модификаци(и) " + String.join(", ", refusedMods)
                                + "; остальной фит применён."), true);
            }
            ShipVariantAPI variant = catalog.buildVariant(hullId, "", applied);
            if (variant == null) {
                return false;
            }
            FleetMemberAPI member = Global.getFactory().createFleetMember(FleetMemberType.SHIP,
                    variant);
            if (member == null) {
                return false;
            }
            String memberId = "sbx_" + (++memberSeq);
            member.setId(memberId);
            member.setShipName(name);
            CombatFleetManagerAPI manager = engine.getFleetManager(owner);
            if (manager == null) {
                return false;
            }
            ShipAPI fresh = manager.spawnFleetMember(member, new Vector2f(loc.x, loc.y), facing, 0f);
            if (fresh == null) {
                return false;
            }
            fresh.setOwner(owner);
            fresh.getVelocity().set(vel.x, vel.y);
            fresh.setFacing(facing);
            fresh.setHitpoints(Math.max(1f, fresh.getMaxHitpoints() * hpFraction));
            fresh.setCurrentCR(oldCr);
            fresh.setCRAtDeployment(oldCr);
            if (!guestSeat.isEmpty() && live != null) {
                live.registerSandboxOwner(memberId, guestSeat);
            }
            if (localSeat) {
                engine.setPlayerShipExternal(fresh);
            }
            if (engine.getPlayerShip() == old) {
                // The engine has not switched yet: removing the hull it is still flying would pull
                // the cockpit out from under the pilot. Take it down on the first frame it is free.
                pendingRemove.add(old);
            } else {
                removeShip(engine, old);
            }
            shipsById.put(arenaId, fresh);
            memberIdById.put(arenaId, memberId);
            fitsById.put(arenaId, applied);
            idleAiById.remove(arenaId);
            if (!entry.aiEnabled() && !localSeat && guestSeat.isEmpty()) {
                applyIdleAi(arenaId, fresh);
            }
            if (!guestSeat.isEmpty()) {
                pendingReseat.put(arenaId, guestSeat);
            }
            CoopSandboxShip updated = arena.noteRefit(arenaId, variant.getHullVariantId(),
                    authorPlayerId, applied.summary(), nowMillis);
            diagnostics.noteFit();
            stateDirty = true;
            return updated != null;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxAuthority.class,
                    "Coop sandbox: refit of " + arenaId + " failed", ex);
            return false;
        }
    }

    /** Removes one hull by arena id; a seated hull is refused by the arena. */
    public boolean remove(long arenaId, String authorPlayerId) {
        CoopSandboxShip removed = arena.remove(arenaId, authorPlayerId, nowMillis);
        if (removed == null) {
            return false;
        }
        CombatEngineAPI engine = Global.getCombatEngine();
        ShipAPI ship = shipsById.remove(arenaId);
        if (engine != null && ship != null) {
            removeShip(engine, ship);
        }
        memberIdById.remove(arenaId);
        fitsById.remove(arenaId);
        savedOriginById.remove(arenaId);
        idleAiById.remove(arenaId);
        pendingReseat.remove(arenaId);
        diagnostics.noteRemoval();
        diagnostics.forgetHull(removed.netId());
        stateDirty = true;
        return true;
    }

    /**
     * Removes the newest unseated hull a player may remove: the host's is any hull, a guest's only
     * its own (R11.2: a guest may do everything except delete somebody else's hull).
     */
    public boolean removeLast(String authorPlayerId) {
        boolean host = setup != null && setup.isHost(authorPlayerId);
        CoopSandboxShip removed = host ? arena.removeLast(authorPlayerId, nowMillis)
                : arena.removeLastOwnedBy(authorPlayerId, nowMillis);
        if (removed == null) {
            return false;
        }
        forgetRemoved(removed.id());
        diagnostics.noteRemoval();
        diagnostics.forgetHull(removed.netId());
        return true;
    }

    /** Removes every unseated hull. */
    public int removeAll(String authorPlayerId) {
        List<CoopSandboxShip> removed = arena.removeAll(authorPlayerId, nowMillis);
        for (CoopSandboxShip ship : removed) {
            forgetRemoved(ship.id());
            diagnostics.forgetHull(ship.netId());
        }
        if (!removed.isEmpty()) {
            diagnostics.noteRemoval();
        }
        return removed.size();
    }

    private void forgetRemoved(long arenaId) {
        CombatEngineAPI engine = Global.getCombatEngine();
        ShipAPI ship = shipsById.remove(arenaId);
        if (engine != null && ship != null) {
            removeShip(engine, ship);
        }
        memberIdById.remove(arenaId);
        fitsById.remove(arenaId);
        savedOriginById.remove(arenaId);
        idleAiById.remove(arenaId);
        pendingReseat.remove(arenaId);
        stateDirty = true;
    }

    /** Flips a hull to the other side by re-creating it on that side's fleet manager. */
    public boolean setTeam(long arenaId, int team, String authorPlayerId) {
        CoopSandboxShip entry = arena.findById(arenaId);
        if (entry == null || !isArmed()) {
            return false;
        }
        CoopSandboxShip updated = arena.setTeam(arenaId, team, authorPlayerId, nowMillis);
        if (updated == null || updated.team() == entry.team()) {
            return updated != null;
        }
        reopen(arenaId, updated, authorPlayerId);
        diagnostics.noteTeamFlip();
        return true;
    }

    /** Turns a hull's own AI on or off. A seated hull is refused by the arena. */
    public boolean setAi(long arenaId, boolean enabled, String authorPlayerId) {
        CoopSandboxShip updated = arena.setAi(arenaId, enabled, authorPlayerId, nowMillis);
        if (updated == null) {
            return false;
        }
        ShipAPI ship = shipsById.get(arenaId);
        if (ship != null) {
            if (enabled) {
                idleAiById.remove(arenaId);
                try {
                    ship.resetDefaultAI();
                } catch (RuntimeException | LinkageError ignored) {
                }
            } else {
                applyIdleAi(arenaId, ship);
            }
        }
        diagnostics.noteAiToggle();
        stateDirty = true;
        return true;
    }

    /** Seats one player on one friendly hull. The host seats locally, the guest through the stream. */
    public boolean seat(String playerId, long arenaId) {
        if (!isArmed() || playerId == null) {
            return false;
        }
        CoopSandboxShip entry = arena.findById(arenaId);
        if (entry == null || entry.team() != CoopSandboxShip.TEAM_PLAYER) {
            return false;
        }
        if (entry.isSeated() && !entry.seatPlayerId().equals(playerId.trim())) {
            return false;
        }
        ShipAPI ship = shipsById.get(arenaId);
        if (ship == null) {
            return false;
        }
        CoopSandboxShip previousSeat = arena.seatOf(playerId);
        boolean moved = previousSeat != null && previousSeat.id() != arenaId;
        if (setup.isHost(playerId)) {
            try {
                Global.getCombatEngine().setPlayerShipExternal(ship);
            } catch (RuntimeException | LinkageError ex) {
                return false;
            }
            idleAiById.remove(arenaId);
            arena.seat(arenaId, playerId, nowMillis);
            diagnostics.noteSeat(moved);
            stateDirty = true;
            return true;
        }
        if (live == null || !entry.isLive()) {
            return false;
        }
        if (!live.seatSandboxPilot(playerId.trim(), entry.netId())) {
            return false;
        }
        arena.seat(arenaId, playerId, nowMillis);
        diagnostics.noteSeat(moved);
        stateDirty = true;
        return true;
    }

    /** Releases a guest's seat. The host's own cockpit is not a seat that can be left empty. */
    public boolean releaseSeat(String playerId) {
        if (!isArmed() || playerId == null || setup.isHost(playerId)) {
            return false;
        }
        if (live != null) {
            live.releaseSandboxSeat(playerId.trim());
        }
        arena.releaseSeat(playerId.trim(), nowMillis);
        stateDirty = true;
        return true;
    }

    /** Applies one queued op. Package-private so the pump test can drive it without a tick. */
    public void apply(CombatEngineAPI engine, CoopSandboxOp op) {
        if (op == null || !op.isValid()) {
            return;
        }
        String author = op.authorPlayerId();
        switch (op.kind()) {
            case SPAWN -> {
                if (engine == null) {
                    return;
                }
                spawnInternal(engine, op.hullId(), op.variantId(), op.name(), op.x(), op.y(),
                        op.facing(), op.team(), author, guestOwner(author), op.fit());
            }
            case REMOVE -> {
                CoopSandboxShip entry = op.netId() <= 0 ? null : arena.findByNetId(op.netId());
                if (entry != null) {
                    boolean host = setup != null && setup.isHost(author);
                    if (!CoopSandboxControls.mayRemoveHull(author, entry.authorPlayerId(),
                            entry.isSeated(), host)) {
                        transport.postFeed(CoopUiLang.tr(
                                "Sandbox: a guest cannot remove another player's hull.",
                                "Песочница: гость не может удалить чужой корпус."), true);
                        return;
                    }
                    remove(entry.id(), author);
                } else if (op.netId() == 0) {
                    removeLast(author);
                }
            }
            case CLEAR -> removeAll(author);
            case REFIT -> {
                CoopSandboxShip entry = arena.findByNetId(op.netId());
                if (entry != null) {
                    refit(entry.id(), op.fit(), author);
                }
            }
            case AI -> {
                CoopSandboxShip entry = arena.findByNetId(op.netId());
                if (entry != null) {
                    setAi(entry.id(), op.aiEnabled(), author);
                }
            }
            case TEAM -> {
                CoopSandboxShip entry = arena.findByNetId(op.netId());
                if (entry != null) {
                    setTeam(entry.id(), op.team(), author);
                }
            }
            case SEAT -> {
                if (op.netId() == 0) {
                    releaseSeat(author);
                } else {
                    CoopSandboxShip entry = arena.findByNetId(op.netId());
                    if (entry != null) {
                        seat(author, entry.id());
                    }
                }
            }
            case STATE -> publishState();
        }
    }

    // ---- R11.2 scene: commands ------------------------------------------------------------------

    /**
     * Applies one queued scene command. Every branch is guarded: a sandbox a player is flying in must
     * survive a command the engine refuses, and a refused command says so in the log rather than
     * silently doing nothing.
     */
    public void applyScene(CombatEngineAPI engine, CoopSandboxSceneOp op) {
        if (op == null || !op.isValid() || !isArmed()) {
            return;
        }
        String author = op.authorPlayerId();
        CoopSandboxShip entry = op.netId() > 0 ? arena.findByNetId(op.netId()) : null;
        switch (op.kind()) {
            case TELEPORT -> {
                if (entry == null) {
                    return;
                }
                if (teleport(entry, op.a(), op.b())) {
                    diagnostics.noteTeleport();
                    arena.noteScene(author, "teleported " + entry.describe() + " to "
                            + Math.round(op.a()) + ", " + Math.round(op.b()), nowMillis);
                    stateDirty = true;
                }
            }
            case ROTATE -> {
                if (entry == null) {
                    return;
                }
                if (rotate(entry, (int) op.a())) {
                    arena.noteScene(author, "turned " + entry.describe() + " by "
                            + Math.round(op.a() * 90f) + " deg", nowMillis);
                    stateDirty = true;
                }
            }
            case CLONE -> {
                if (entry == null) {
                    return;
                }
                CoopSandboxShip clone = cloneHull(engine, entry, op.a(), op.b(), author);
                if (clone != null) {
                    diagnostics.noteClone();
                    arena.noteScene(author, "cloned " + entry.describe() + " as "
                            + clone.describe(), nowMillis);
                    stateDirty = true;
                }
            }
            case KILL -> {
                if (entry == null) {
                    return;
                }
                if (kill(entry)) {
                    diagnostics.noteKill();
                    arena.noteScene(author, "killed " + entry.describe(), nowMillis);
                    stateDirty = true;
                }
            }
            case HP -> {
                if (entry != null && setHitpoints(entry, op.a())) {
                    arena.noteScene(author, "set " + entry.describe() + " hull to "
                            + CoopSandboxControls.percent(op.a()), nowMillis);
                    stateDirty = true;
                }
            }
            case FLUX -> {
                if (entry != null && setFlux(entry, op.a())) {
                    arena.noteScene(author, "set " + entry.describe() + " flux to "
                            + CoopSandboxControls.percent(op.a()), nowMillis);
                    stateDirty = true;
                }
            }
            case CR -> {
                if (entry != null && setCr(entry, op.a())) {
                    arena.noteScene(author, "set " + entry.describe() + " CR to "
                            + CoopSandboxControls.percent(op.a()), nowMillis);
                    stateDirty = true;
                }
            }
            case INVULN -> {
                if (entry == null) {
                    return;
                }
                CoopSandboxShip updated = arena.setInvulnerable(entry.id(), op.flag(), author,
                        nowMillis);
                if (updated != null) {
                    diagnostics.noteInvuln();
                    stateDirty = true;
                }
            }
            case FREEZE -> {
                if (entry == null) {
                    return;
                }
                CoopSandboxShip updated = arena.setFrozen(entry.id(), op.flag(), author, nowMillis);
                if (updated != null) {
                    applyFrozenState(updated);
                    diagnostics.noteFreeze();
                    stateDirty = true;
                } else if (op.flag()) {
                    transport.postFeed(CoopUiLang.tr(
                            "Sandbox: a flown hull cannot be frozen - its pilot holds it.",
                            "Песочница: летящий корпус нельзя заморозить - им управляет пилот."), true);
                }
            }
            case TEAM -> {
                if (entry == null) {
                    return;
                }
                setTeam(entry.id(), op.team(), author);
            }
            case TIME -> {
                applyTimeMult(engine, op.a());
                diagnostics.noteTimeChange();
                arena.noteScene(author, "set the arena to "
                        + CoopSandboxControls.timeLabel(timeMult) + " speed", nowMillis);
                stateDirty = true;
            }
            case PAUSE -> {
                paused = op.flag();
                keepPaused(engine);
                diagnostics.notePause();
                arena.noteScene(author, paused ? "paused the arena" : "resumed the arena",
                        nowMillis);
                stateDirty = true;
            }
            case SPAWN_POINT -> {
                spawnPoint = CoopSandboxControls.SpawnPoint.byOrdinal(op.team());
                arena.noteScene(author, "set the spawn point to " + spawnPoint.label(), nowMillis);
                stateDirty = true;
            }
            case CLEAR_ALL -> {
                int removed = removeAll(author);
                if (removed == 0) {
                    transport.postFeed(CoopUiLang.tr(
                            "Sandbox: every hull is flown - nothing to clear.",
                            "Песочница: все корпуса под пилотом - чистить нечего."), true);
                }
                stateDirty = true;
            }
            case RESET -> {
                resetArena(engine, op.a(), op.b(), author);
                stateDirty = true;
            }
            case WAVE -> {
                int placed = spawnBlueprint(engine, CoopSandboxPresets.waveById(op.text()),
                        op.a(), op.b(), author);
                if (placed > 0) {
                    diagnostics.noteWaves(1);
                    arena.notePreset(author, "spawned the wave \"" + op.text() + "\" ("
                            + placed + (placed == 1 ? " hull)" : " hulls)"), nowMillis);
                    stateDirty = true;
                }
            }
            case PRESET -> {
                int placed = spawnBlueprint(engine, CoopSandboxPresets.presetById(op.text()),
                        op.a(), op.b(), author);
                if (placed > 0) {
                    diagnostics.notePresets(1);
                    arena.notePreset(author, "placed the \"" + op.text() + "\" preset ("
                            + placed + (placed == 1 ? " hull)" : " hulls)"), nowMillis);
                    stateDirty = true;
                }
            }
        }
    }

    /** Moves a hull to a point and stops it there. A re-created hull keeps the move's point. */
    private boolean teleport(CoopSandboxShip entry, float x, float y) {
        ShipAPI ship = shipsById.get(entry.id());
        if (ship == null || !Float.isFinite(x) || !Float.isFinite(y)) {
            return false;
        }
        try {
            Vector2f loc = ship.getLocation();
            if (loc != null) {
                loc.set(x, y);
            }
            if (ship.getVelocity() != null) {
                ship.getVelocity().set(0f, 0f);
            }
            ship.setAngularVelocity(0f);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxAuthority.class,
                    "Coop sandbox: the engine refused the teleport of " + entry.id());
            return false;
        }
    }

    /** Turns a hull by whole quarter turns, keeping the facing in [0, 360). */
    private boolean rotate(CoopSandboxShip entry, int quarterTurns) {
        ShipAPI ship = shipsById.get(entry.id());
        if (ship == null) {
            return false;
        }
        try {
            ship.setFacing(CoopSandboxControls.facingAfterTurns(ship.getFacing(), quarterTurns));
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Spawns a copy of a hull next to it, with the same fit, side, AI flag and name suffix. */
    private CoopSandboxShip cloneHull(CombatEngineAPI engine, CoopSandboxShip source, float dx,
                                      float dy, String author) {
        if (engine == null) {
            return null;
        }
        ShipAPI ship = shipsById.get(source.id());
        if (ship == null) {
            return null;
        }
        try {
            Vector2f loc = ship.getLocation();
            float x = (loc == null ? 0f : loc.x) + dx;
            float y = (loc == null ? 0f : loc.y) + dy;
            String name = source.name().isEmpty() ? source.hullId() : source.name() + " (copy)";
            CoopSandboxShip clone = spawnInternal(engine, source.hullId(), source.variantId(), name,
                    x, y, ship.getFacing(), source.team(), author,
                    guestOwner(author), fitOf(source.id()));
            if (clone == null) {
                return null;
            }
            if (!source.aiEnabled()) {
                arena.setAi(clone.id(), false, author, nowMillis);
                CoopSandboxShip refreshed = arena.findById(clone.id());
                if (refreshed != null) {
                    applyFrozenStateIfNeeded(refreshed);
                }
            }
            if (source.invulnerable()) {
                arena.setInvulnerable(clone.id(), true, author, nowMillis);
            }
            return clone;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxAuthority.class,
                    "Coop sandbox: could not clone " + source.id(), ex);
            return null;
        }
    }

    /**
     * Blows a hull up through the damage model at full HP: the engine builds the explosion, the
     * wreck and the kill accounting, which a bare {@code removeEntity} would not.
     */
    private boolean kill(CoopSandboxShip entry) {
        ShipAPI ship = shipsById.get(entry.id());
        CombatEngineAPI engine = Global.getCombatEngine();
        if (ship == null || engine == null) {
            return false;
        }
        try {
            Vector2f loc = ship.getLocation() == null ? new Vector2f() : ship.getLocation();
            float damage = Math.max(1f, ship.getMaxHitpoints()) * 2f;
            engine.applyDamage(ship, loc, damage, DamageType.HIGH_EXPLOSIVE, 0f, true, false,
                    null);
            try {
                engine.spawnExplosion(loc, new Vector2f(), new Color(255, 190, 120),
                        ship.getCollisionRadius() * 0.5f, 1.6f);
            } catch (RuntimeException | LinkageError ignored) {
                // The damage already killed it; the extra flash is cosmetic.
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxAuthority.class,
                    "Coop sandbox: the engine refused the kill of " + entry.id());
            return false;
        }
    }

    private boolean setHitpoints(CoopSandboxShip entry, float fraction) {
        ShipAPI ship = shipsById.get(entry.id());
        if (ship == null) {
            return false;
        }
        try {
            float max = ship.getMaxHitpoints();
            if (max <= 0f) {
                return false;
            }
            float value = Math.max(1f, max * CoopSandboxControls.clamp01(fraction));
            ship.setHitpoints(value);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean setFlux(CoopSandboxShip entry, float fraction) {
        ShipAPI ship = shipsById.get(entry.id());
        if (ship == null || ship.getFluxTracker() == null) {
            return false;
        }
        try {
            float max = ship.getMaxFlux();
            if (max <= 0f) {
                return false;
            }
            ship.getFluxTracker().setCurrFlux(max * CoopSandboxControls.clamp01(fraction));
            ship.getFluxTracker().setHardFlux(0f);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean setCr(CoopSandboxShip entry, float fraction) {
        ShipAPI ship = shipsById.get(entry.id());
        if (ship == null) {
            return false;
        }
        try {
            float value = CoopSandboxControls.clamp01(fraction);
            ship.setCurrentCR(value);
            ship.setCRAtDeployment(value);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Applies the freeze/release side effects the arena record already decided. */
    private void applyFrozenState(CoopSandboxShip entry) {
        ShipAPI ship = shipsById.get(entry.id());
        if (ship == null) {
            return;
        }
        if (entry.frozen()) {
            if (ship.getVelocity() != null) {
                ship.getVelocity().set(0f, 0f);
            }
            try {
                ship.setAngularVelocity(0f);
            } catch (RuntimeException | LinkageError ignored) {
            }
            applyIdleAi(entry.id(), ship);
        } else if (entry.aiEnabled()) {
            idleAiById.remove(entry.id());
            try {
                ship.resetDefaultAI();
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
    }

    private void applyFrozenStateIfNeeded(CoopSandboxShip entry) {
        if (entry != null && entry.frozen()) {
            applyFrozenState(entry);
        }
    }

    /** Sets the arena's time multiplier through the engine's own time stat. */
    private void applyTimeMult(CombatEngineAPI engine, float mult) {
        timeMult = CoopSandboxControls.sanitiseTimeMult(mult);
        if (engine == null) {
            return;
        }
        try {
            MutableStat stat = engine.getTimeMult();
            if (stat == null) {
                return;
            }
            if (timeMult == CoopSandboxControls.TIME_FULL) {
                stat.unmodify(SPEED_KEY);
            } else {
                stat.modifyMult(SPEED_KEY, timeMult);
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxAuthority.class,
                    "Coop sandbox: the engine refused the time multiplier");
        }
    }

    /** Clears the arena and spawns the base pair again: one ally frigate, one enemy frigate. */
    private void resetArena(CombatEngineAPI engine, float x, float y, String author) {
        removeAll(author);
        if (engine == null) {
            return;
        }
        String allyVariant = firstStockVariantId("wolf");
        String enemyVariant = firstStockVariantId("lasher");
        spawnInternal(engine, "wolf", allyVariant, "Arena Wolf", x - 120f, y, 90f,
                CoopSandboxShip.TEAM_PLAYER, author, guestOwner(author),
                catalog.stockFit("wolf", allyVariant));
        spawnInternal(engine, "lasher", enemyVariant, "Arena Lasher", x + 120f, y + 900f, 270f,
                CoopSandboxShip.TEAM_ENEMY, author, "",
                catalog.stockFit("lasher", enemyVariant));
        diagnostics.noteWaves(1);
        arena.notePreset(author, "reset the arena (base pair)", nowMillis);
    }

    /** Spawns every hull of a preset or a wave around an anchor; returns how many the engine took. */
    private int spawnBlueprint(CombatEngineAPI engine, CoopSandboxPresets.Blueprint blueprint,
                               float anchorX, float anchorY, String author) {
        if (engine == null || blueprint == null) {
            return 0;
        }
        int placed = 0;
        for (CoopSandboxPresets.Part part : blueprint.parts()) {
            CoopSandboxShip entry = spawnPresetPart(engine, part, anchorX, anchorY, author);
            if (entry != null) {
                placed++;
            }
        }
        return placed;
    }

    private CoopSandboxShip spawnPresetPart(CombatEngineAPI engine, CoopSandboxPresets.Part part,
                                            float anchorX, float anchorY, String author) {
        String variantId = part.variantHint().isEmpty() ? firstStockVariantId(part.hullId())
                : part.variantHint();
        CoopSandboxFit fit = variantId.isEmpty() ? CoopSandboxFit.empty()
                : catalog.stockFit(part.hullId(), variantId);
        String owner = part.team() == CoopSandboxShip.TEAM_PLAYER ? guestOwner(author) : "";
        CoopSandboxShip entry = spawnInternal(engine, part.hullId(), variantId, part.name(),
                anchorX + part.dx(), anchorY + part.dy(), part.facing(), part.team(), author,
                owner, fit);
        if (entry == null) {
            return null;
        }
        ShipAPI ship = shipsById.get(entry.id());
        if (ship != null) {
            applyShield(ship, part);
            if (part.phased()) {
                try {
                    ship.setPhased(true);
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
        }
        if (!part.aiEnabled()) {
            arena.setAi(entry.id(), false, author, nowMillis);
        }
        if (part.frozen()) {
            CoopSandboxShip frozen = arena.setFrozen(entry.id(), true, author, nowMillis);
            applyFrozenStateIfNeeded(frozen);
        }
        CoopSandboxShip stored = arena.findById(entry.id());
        return stored == null ? entry : stored;
    }

    /** Forces the shield shape a preset asks for: a sector, a full 360 turn, or none. */
    private static void applyShield(ShipAPI ship, CoopSandboxPresets.Part part) {
        if (ship == null || part == null
                || part.shield() == CoopSandboxPresets.ShieldShape.AS_FITTED) {
            return;
        }
        try {
            ShieldAPI shield = ship.getShield();
            if (shield == null) {
                return;
            }
            switch (part.shield()) {
                case NONE -> {
                    shield.setType(ShieldAPI.ShieldType.NONE);
                    shield.toggleOff();
                }
                case FRONT_SECTOR -> {
                    shield.setType(ShieldAPI.ShieldType.FRONT);
                    shield.setArc(part.shieldArc() > 0f ? part.shieldArc() : 120f);
                    shield.toggleOn();
                }
                case OMNI_FULL -> {
                    shield.setType(ShieldAPI.ShieldType.OMNI);
                    shield.setArc(360f);
                    shield.toggleOn();
                }
                default -> {
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxAuthority.class,
                    "Coop sandbox: the engine refused the preset's shield shape");
        }
    }

    /**
     * The first stock variant of a hull, as the catalogue lists it. A preset names only a hull, so
     * the authority resolves what the player's own install offers - a modded hull spawns with
     * whatever variants it has, and a hull with none spawns bare rather than not at all.
     */
    private String firstStockVariantId(String hullId) {
        try {
            for (CoopSandboxVariants.Choice choice : catalog.variants(hullId)) {
                if (choice != null && !CoopSandboxCatalog.isEmptyChoice(choice.variantId())) {
                    return choice.variantId();
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return "";
    }

    /**
     * The fleet manager for a side. The combat engine has two; a neutral hull is spawned on the
     * second one and parked, because "neutral" is a sandbox concept the arena reports, not a third
     * fleet the engine has. The fallback keeps a team-2 command working instead of throwing.
     */
    private CombatFleetManagerAPI managerFor(CombatEngineAPI engine, int team) {
        if (engine == null) {
            return null;
        }
        try {
            CombatFleetManagerAPI manager = engine.getFleetManager(team);
            if (manager != null) {
                return manager;
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        try {
            return engine.getFleetManager(team == CoopSandboxShip.TEAM_PLAYER
                    ? CoopSandboxShip.TEAM_PLAYER : CoopSandboxShip.TEAM_ENEMY);
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    /** The owner id a spawned hull takes: its own side, or the manager's for a neutral hull. */
    private static int engineOwnerFor(int team, CombatFleetManagerAPI manager) {
        if (team == CoopSandboxShip.TEAM_PLAYER || team == CoopSandboxShip.TEAM_ENEMY) {
            return team;
        }
        try {
            return manager == null ? CoopSandboxShip.TEAM_ENEMY : manager.getOwner();
        } catch (RuntimeException | LinkageError ex) {
            return CoopSandboxShip.TEAM_ENEMY;
        }
    }

    // ---- engine helpers -------------------------------------------------------------------------

    /** Re-creates a hull on the other side with the same fit, place and velocity. */
    private void reopen(long arenaId, CoopSandboxShip entry, String authorPlayerId) {
        CombatEngineAPI engine = Global.getCombatEngine();
        ShipAPI old = shipsById.get(arenaId);
        if (engine == null || old == null) {
            return;
        }
        try {
            Vector2f loc = old.getLocation() == null ? new Vector2f() : old.getLocation();
            Vector2f vel = old.getVelocity() == null ? new Vector2f() : old.getVelocity();
            float facing = old.getFacing();
            float hpFraction = old.getMaxHitpoints() <= 0f ? 1f
                    : Math.max(0.01f, old.getHitpoints() / old.getMaxHitpoints());
            float oldCr = Math.max(0.05f, Math.min(1f, old.getCurrentCR()));
            String name = nameOf(old);
            CoopSandboxFit fit = fitOf(arenaId);
            ShipVariantAPI variant = catalog.buildVariant(entry.hullId(), "", fit);
            if (variant == null) {
                return;
            }
            FleetMemberAPI member = Global.getFactory().createFleetMember(FleetMemberType.SHIP,
                    variant);
            if (member == null) {
                return;
            }
            String memberId = "sbx_" + (++memberSeq);
            member.setId(memberId);
            member.setShipName(name);
            CombatFleetManagerAPI manager = managerFor(engine, entry.team());
            if (manager == null) {
                return;
            }
            ShipAPI fresh = manager.spawnFleetMember(member, new Vector2f(loc.x, loc.y), facing, 0f);
            if (fresh == null) {
                return;
            }
            fresh.setOwner(engineOwnerFor(entry.team(), manager));
            fresh.getVelocity().set(vel.x, vel.y);
            fresh.setHitpoints(Math.max(1f, fresh.getMaxHitpoints() * hpFraction));
            fresh.setCurrentCR(oldCr);
            fresh.setCRAtDeployment(oldCr);
            removeShip(engine, old);
            shipsById.put(arenaId, fresh);
            memberIdById.put(arenaId, memberId);
            idleAiById.remove(arenaId);
            if (!entry.aiEnabled()) {
                applyIdleAi(arenaId, fresh);
            }
            stateDirty = true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSandboxAuthority.class,
                    "Coop sandbox: team flip of " + arenaId + " failed", ex);
        }
    }

    private void applyIdleAi(long arenaId, ShipAPI ship) {
        if (ship == null) {
            return;
        }
        try {
            CoopSandboxIdleAI idle = new CoopSandboxIdleAI(ship);
            idleAiById.put(arenaId, idle);
            ship.setShipAI(idle);
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.info(CoopSandboxAuthority.class,
                    "Coop sandbox: could not park " + arenaId + " on the idle AI");
        }
    }

    /** Removes hulls whose replacement had to wait for the cockpit to move off them. */
    private void dropPendingRemovals(CombatEngineAPI engine) {
        if (pendingRemove.isEmpty()) {
            return;
        }
        ShipAPI current = null;
        try {
            current = engine == null ? null : engine.getPlayerShip();
        } catch (RuntimeException | LinkageError ignored) {
        }
        for (int i = pendingRemove.size() - 1; i >= 0; i--) {
            ShipAPI ship = pendingRemove.get(i);
            if (ship == null || ship == current) {
                continue;
            }
            pendingRemove.remove(i);
            removeShip(engine, ship);
        }
    }

    private void removeShip(CombatEngineAPI engine, ShipAPI ship) {
        if (engine == null || ship == null) {
            return;
        }
        int owner = ship.getOwner();
        try {
            CombatFleetManagerAPI manager = engine.getFleetManager(owner);
            if (manager != null) {
                manager.removeDeployed(ship, false);
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        try {
            engine.removeEntity(ship);
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    private ShipAPI findShip(CombatEngineAPI engine, String memberId) {
        if (engine == null || memberId == null || memberId.isBlank()) {
            return null;
        }
        try {
            for (ShipAPI ship : engine.getShips()) {
                if (ship == null) {
                    continue;
                }
                String id = ship.getFleetMemberId();
                if (id == null || id.isBlank()) {
                    FleetMemberAPI member = ship.getFleetMember();
                    id = member == null ? null : member.getId();
                }
                if (memberId.equals(id)) {
                    return ship;
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        return null;
    }

    private static String hullIdOf(ShipAPI ship) {
        try {
            return ship != null && ship.getHullSpec() != null && ship.getHullSpec().getHullId() != null
                    ? ship.getHullSpec().getHullId() : "";
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String variantIdOf(ShipAPI ship) {
        try {
            return ship != null && ship.getVariant() != null
                    && ship.getVariant().getHullVariantId() != null
                    ? ship.getVariant().getHullVariantId() : "";
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private static String nameOf(ShipAPI ship) {
        try {
            return ship == null || ship.getName() == null ? "" : ship.getName();
        } catch (RuntimeException | LinkageError ex) {
            return "";
        }
    }

    private String defaultName(String hullId, int team) {
        String hull = hullId == null || hullId.isBlank() ? "Hull" : hullId;
        if (!hull.isEmpty()) {
            hull = Character.toUpperCase(hull.charAt(0)) + hull.substring(1);
        }
        int count = arena == null ? 1 : arena.size() + 1;
        return hull + " #" + count + (team == CoopSandboxShip.TEAM_ENEMY ? " (enemy)" : "");
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}

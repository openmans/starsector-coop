package coop.sandbox;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import coop.combat.live.CoopLiveCombatAuthority;
import coop.combat.live.CoopLiveCombatSession;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;
import org.lwjgl.util.vector.Vector2f;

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
            bindNetIds();
            syncSeats(engine);
            keepIdleAi();
            dropPendingRemovals(engine);
            flushFeed();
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

    private void flushFeed() {
        for (CoopSandboxArena.Event event : arena.eventsSince(lastFedSeq)) {
            lastFedSeq = event.seq();
            boolean important = event.kind() == CoopSandboxArena.EventKind.SPAWN
                    || event.kind() == CoopSandboxArena.EventKind.FIT
                    || event.kind() == CoopSandboxArena.EventKind.REMOVE
                    || event.kind() == CoopSandboxArena.EventKind.CLEAR;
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
        transport.sendState(CoopSandboxState.of(arena, status, revision, true).encode());
    }

    /** A snapshot for the host's own panel. */
    public CoopSandboxState snapshot() {
        if (!isArmed()) {
            return new CoopSandboxState("", 0L, "idle", List.of(), List.of(), 0L);
        }
        return CoopSandboxState.of(arena, status, revision, true);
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
            CombatFleetManagerAPI manager = engine.getFleetManager(team);
            if (manager == null) {
                return null;
            }
            ShipAPI ship = manager.spawnFleetMember(member, new Vector2f(x, y), facing, 0f);
            if (ship == null) {
                CoopLog.warn(CoopSandboxAuthority.class, "Coop sandbox: the engine refused hull "
                        + hullId + " on side " + team);
                return null;
            }
            ship.setOwner(team);
            ship.setCurrentCR(0.7f);
            ship.setCRAtDeployment(0.7f);
            if (!ownerPlayerId.isEmpty() && live != null) {
                live.registerSandboxOwner(memberId, ownerPlayerId);
            }
            CoopSandboxShip entry = arena.add(hullId, variant.getHullVariantId(),
                    ship.getName(), team, true, authorPlayerId, nowMillis);
            shipsById.put(entry.id(), ship);
            memberIdById.put(entry.id(), memberId);
            fitsById.put(entry.id(), value);
            if (catalog.isSavedChoice(variantId)) {
                savedOriginById.put(entry.id(), value);
            }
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
        stateDirty = true;
        return true;
    }

    /** Removes the newest unseated hull. */
    public boolean removeLast(String authorPlayerId) {
        CoopSandboxShip removed = arena.removeLast(authorPlayerId, nowMillis);
        if (removed == null) {
            return false;
        }
        forgetRemoved(removed.id());
        return true;
    }

    /** Removes every unseated hull. */
    public int removeAll(String authorPlayerId) {
        List<CoopSandboxShip> removed = arena.removeAll(authorPlayerId, nowMillis);
        for (CoopSandboxShip ship : removed) {
            forgetRemoved(ship.id());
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
        if (setup.isHost(playerId)) {
            try {
                Global.getCombatEngine().setPlayerShipExternal(ship);
            } catch (RuntimeException | LinkageError ex) {
                return false;
            }
            idleAiById.remove(arenaId);
            arena.seat(arenaId, playerId, nowMillis);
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
            CombatFleetManagerAPI manager = engine.getFleetManager(entry.team());
            if (manager == null) {
                return;
            }
            ShipAPI fresh = manager.spawnFleetMember(member, new Vector2f(loc.x, loc.y), facing, 0f);
            if (fresh == null) {
                return;
            }
            fresh.setOwner(entry.team());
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

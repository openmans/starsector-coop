package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.ShipSpawn;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * R9.1/R9.2: the pure half of the client's spawn pass.
 *
 * <p>Two shapes of {@code COMBAT_SPAWN} frame need a decision the old client never made:
 *
 * <ul>
 *   <li><b>A station module</b> ({@code module=1, parentNetId>0}) is not a ship of its own. The
 *       authority streams it because the engine has a {@code Ship} for it, but on the client it must
 *       hang off the parent hull (the engine builds it when the parent is deployed from its real
 *       variant, and {@code ShipAPI.setParentStation} exists for the case where it did not), never
 *       stand next to the station as a separate hull. A module frame can also arrive before its
 *       parent's frame, because the authority walks the engine's ship list in engine order.</li>
 *   <li><b>A fighter craft</b> ({@code fighter=1}) is one hull. Spawning it through
 *       {@code spawnShipOrWing} with a {@code _wing} variant builds a whole wing for every craft the
 *       authority sends, so a four-craft wing became sixteen hulls on the guest.</li>
 * </ul>
 *
 * <p>This class holds only the decisions: which frames are modules, the order frames may be created
 * in (parents first), which engine-built child a module frame belongs to, and how long a module whose
 * parent has not arrived may wait before it is built as an ordinary hull. No engine, no clock, no
 * state - see {@code CoopSpawnPlanTest}.
 */
public final class CoopSpawnPlan {

    private CoopSpawnPlan() {
    }

    /**
     * How long a module frame whose parent has not arrived is held before it is built as an ordinary
     * hull. Long enough to cover the same tick's spawn batch (the parent is created first inside one
     * frame), short enough that a genuinely lost parent costs seconds, not the battle - and the
     * fallback still puts the module in the arena, which is what the old path did for every module.
     */
    public static final long MODULE_WAIT_MILLIS = 3_000L;

    /** One child module the engine built for a station, as the client can see it. */
    public record ChildModule(int index, String hullId, String variantId) {

        public ChildModule {
            index = Math.max(0, index);
            hullId = hullId == null ? "" : hullId.trim();
            variantId = variantId == null ? "" : variantId.trim();
        }
    }

    /** What the client should do with one frame. */
    public enum Route {
        /** A module whose parent this client already has: attach it, never build a standalone hull. */
        MODULE_ATTACH,
        /** A module whose parent frame has not arrived yet: hold it without spending an engine call. */
        MODULE_WAIT,
        /** A module that waited out {@link #MODULE_WAIT_MILLIS}: build it as an ordinary hull. */
        MODULE_FALLBACK,
        /** A single fighter craft. */
        FIGHTER,
        /** An ordinary ship. */
        SHIP
    }

    /** True for a frame that declares itself a module of another streamed hull. */
    public static boolean isModule(ShipSpawn spawn) {
        return spawn != null && spawn.module() && spawn.parentNetId() > 0;
    }

    /** True for a module frame whose parent this client has not created. */
    public static boolean awaitsParent(ShipSpawn spawn, Set<Integer> knownNetIds) {
        return isModule(spawn) && (knownNetIds == null || !knownNetIds.contains(spawn.parentNetId()));
    }

    /**
     * The order frames may be created in: every non-module frame first, then every module frame, each
     * group keeping the order the authority sent it. A module frame is therefore never created in the
     * same batch before its parent even when the authority's ship list happens to name the child
     * first, which is what makes the attach path work inside one frame instead of one frame late.
     */
    public static List<ShipSpawn> creationOrder(List<ShipSpawn> frames) {
        if (frames == null || frames.isEmpty()) {
            return List.of();
        }
        List<ShipSpawn> ships = new ArrayList<>(frames.size());
        List<ShipSpawn> modules = new ArrayList<>();
        for (ShipSpawn spawn : frames) {
            if (spawn == null) {
                continue;
            }
            if (isModule(spawn)) {
                modules.add(spawn);
            } else {
                ships.add(spawn);
            }
        }
        ships.addAll(modules);
        return ships;
    }

    /**
     * The action for one frame.
     *
     * @param spawn      the frame
     * @param parentKnown whether this client already has the parent hull in its arena
     * @param waitedOut  whether the frame already waited {@link #MODULE_WAIT_MILLIS} for that parent
     */
    public static Route route(ShipSpawn spawn, boolean parentKnown, boolean waitedOut) {
        if (spawn == null) {
            return Route.SHIP;
        }
        if (isModule(spawn)) {
            if (parentKnown) {
                return Route.MODULE_ATTACH;
            }
            return waitedOut ? Route.MODULE_FALLBACK : Route.MODULE_WAIT;
        }
        return spawn.fighter() ? Route.FIGHTER : Route.SHIP;
    }

    /**
     * The child module a streamed module frame belongs to, or {@code -1}.
     *
     * <p>Matching is by variant id first and hull id second, because a station can carry two modules
     * of the same hull on different slots (an armour segment on both flanks) while the variant ids
     * stay distinct. Claimed children are skipped: two streamed frames must never bind to one child,
     * or one of them would silently vanish from the stream's point of view.
     */
    public static int matchChild(List<ChildModule> children, ShipSpawn module, Set<Integer> claimed) {
        if (children == null || children.isEmpty() || module == null) {
            return -1;
        }
        String wantVariant = module.variantId();
        String wantHull = module.hullId();
        int byVariant = -1;
        int byHull = -1;
        for (ChildModule child : children) {
            if (child == null || (claimed != null && claimed.contains(child.index()))) {
                continue;
            }
            if (byVariant < 0 && !wantVariant.isEmpty() && wantVariant.equals(child.variantId())) {
                byVariant = child.index();
            }
            if (byHull < 0 && !wantHull.isEmpty() && wantHull.equals(child.hullId())) {
                byHull = child.index();
            }
        }
        return byVariant >= 0 ? byVariant : byHull;
    }

    /**
     * The netIds a pending-module map has to keep holding: frames whose parent is still unknown and
     * whose wait has not run out. Used to prune the client's map without re-reading the engine.
     */
    public static List<Integer> expiredWaiters(List<PendingModule> pending, long nowMillis) {
        if (pending == null || pending.isEmpty()) {
            return List.of();
        }
        List<Integer> expired = new ArrayList<>();
        for (PendingModule module : pending) {
            if (module != null && nowMillis >= module.deadlineMillis()) {
                expired.add(module.netId());
            }
        }
        return expired;
    }

    /** NetIds of the frames still inside their wait window. */
    public static Set<Integer> waitingNetIds(List<PendingModule> pending, long nowMillis) {
        Set<Integer> waiting = new LinkedHashSet<>();
        if (pending == null) {
            return waiting;
        }
        for (PendingModule module : pending) {
            if (module != null && nowMillis < module.deadlineMillis()) {
                waiting.add(module.netId());
            }
        }
        return waiting;
    }

    /** One frame held for a parent that has not arrived yet. */
    public record PendingModule(int netId, int parentNetId, long deadlineMillis, ShipSpawn spawn) {

        public PendingModule {
            netId = Math.max(0, netId);
            parentNetId = Math.max(0, parentNetId);
        }

        public static PendingModule of(ShipSpawn spawn, long nowMillis) {
            return new PendingModule(spawn.netId(), spawn.parentNetId(),
                    nowMillis + MODULE_WAIT_MILLIS, spawn);
        }
    }
}

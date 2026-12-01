package coop.combat.live;

import com.fs.starfarer.api.combat.ShipAPI;
import org.lwjgl.util.vector.Vector2f;

import java.util.Collection;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.IntPredicate;

/**
 * The decisions behind the observer camera, kept free of {@code CombatEngineAPI} so they can be
 * tested without a game: which of the observer's own hulls the camera follows next, and where in
 * the world it points.
 *
 * <p>Focus is a ship netId. NetIds are always positive, so {@link #OVERVIEW} ({@code 0}) is a safe
 * "no hull selected: watch the whole arena" sentinel, and the cycle is
 * {@code overview -> first own hull -> ... -> last own hull -> overview}.
 */
final class CoopObserverFocus {

    /** No hull selected: the camera falls back to the middle of the live arena. */
    static final int OVERVIEW = 0;

    private CoopObserverFocus() {
    }

    /**
     * Hulls this client may call its own, ascending. The authority stamps every mirror-fleet spawn
     * with {@link CoopCombatNetCodec.ShipSpawn#ownerPlayerId()}, so a client that finds its own id
     * there follows exactly its fleet. When no spawn carries it (a 1:1 authority leaves the field
     * empty), the fallback is team 0, which is where every mirror fleet joins the host's battle.
     */
    static int[] ownNetIds(String localPlayerId, Map<Integer, String> ownerByNetId,
                           Map<Integer, Integer> teamByNetId) {
        TreeSet<Integer> mine = new TreeSet<>();
        String me = localPlayerId == null ? "" : localPlayerId.trim();
        if (!me.isEmpty() && ownerByNetId != null) {
            for (Map.Entry<Integer, String> e : ownerByNetId.entrySet()) {
                if (e.getKey() != null && e.getKey() > OVERVIEW && me.equals(e.getValue())) {
                    mine.add(e.getKey());
                }
            }
        }
        if (mine.isEmpty() && teamByNetId != null) {
            for (Map.Entry<Integer, Integer> e : teamByNetId.entrySet()) {
                if (e.getKey() != null && e.getKey() > OVERVIEW
                        && e.getValue() != null && e.getValue() == 0) {
                    mine.add(e.getKey());
                }
            }
        }
        return toArray(mine);
    }

    /**
     * The same list cut down to the hulls still in the arena, which is the list the cycle walks.
     * Ascending order is what makes "next" mean the same thing on every frame and every machine.
     */
    static int[] liveOrder(int[] ownNetIds, IntPredicate alive) {
        if (ownNetIds == null) {
            return new int[0];
        }
        TreeSet<Integer> live = new TreeSet<>();
        for (int netId : ownNetIds) {
            if (netId <= OVERVIEW) {
                continue;
            }
            boolean living;
            try {
                living = alive != null && alive.test(netId);
            } catch (RuntimeException | LinkageError ex) {
                living = false;
            }
            if (living) {
                live.add(netId);
            }
        }
        return toArray(live);
    }

    /** Position of {@code netId} in {@code order}; -1 when it is absent (dead, gone, or overview). */
    static int indexOf(int netId, int[] order) {
        if (order == null) {
            return -1;
        }
        for (int i = 0; i < order.length; i++) {
            if (order[i] == netId) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Next hull after {@code currentNetId} in {@code order}: the first netId strictly greater than
     * it, so a hull that died since the last frame is skipped rather than landed on. Past the last
     * hull the answer is {@link #OVERVIEW}: the cycle ends in the wide shot instead of wrapping
     * silently. From the overview the first live hull is picked, which is the same rule with
     * {@code currentNetId == 0}.
     */
    static int nextFocusNetId(int currentNetId, int[] order) {
        if (order == null || order.length == 0) {
            return OVERVIEW;
        }
        for (int netId : order) {
            if (netId > currentNetId) {
                return netId;
            }
        }
        return OVERVIEW;
    }

    /**
     * Where the focus lands when the focused hull died or vanished: the next live own hull in the
     * same order, else the overview. The same rule as a key press, because "next" is the only
     * direction the cycle has.
     */
    static int focusAfterLoss(int lostNetId, int[] order) {
        return nextFocusNetId(lostNetId, order);
    }

    /**
     * Camera centre: the focused hull's own position when there is one, else the middle of the
     * live ships, else the map centre. Splitting this out is what makes "the camera follows the
     * selected hull" checkable without a viewport.
     */
    static Vector2f focusPoint(Vector2f focusedLocation, Collection<ShipAPI> ships,
                               float fallbackX, float fallbackY) {
        if (focusedLocation != null) {
            return new Vector2f(focusedLocation);
        }
        return centerOf(ships, fallbackX, fallbackY);
    }

    /**
     * Middle of the live ships, falling back to the given point when nothing is alive. Dead hulls
     * and hulks are left out so the wide shot never drifts onto a wreck field.
     */
    static Vector2f centerOf(Collection<ShipAPI> ships, float fallbackX, float fallbackY) {
        if (ships == null) {
            return new Vector2f(fallbackX, fallbackY);
        }
        float sumX = 0f;
        float sumY = 0f;
        int count = 0;
        for (ShipAPI ship : ships) {
            if (ship == null) {
                continue;
            }
            try {
                if (!ship.isAlive() || ship.isHulk() || ship.getLocation() == null) {
                    continue;
                }
                sumX += ship.getLocation().x;
                sumY += ship.getLocation().y;
                count++;
            } catch (RuntimeException | LinkageError ignored) {
                // A proxy or a ship mid-removal is not a reason to lose the camera.
            }
        }
        return count == 0 ? new Vector2f(fallbackX, fallbackY)
                : new Vector2f(sumX / count, sumY / count);
    }

    private static int[] toArray(TreeSet<Integer> ordered) {
        int[] result = new int[ordered.size()];
        int i = 0;
        for (Integer netId : ordered) {
            result[i++] = netId;
        }
        return result;
    }
}

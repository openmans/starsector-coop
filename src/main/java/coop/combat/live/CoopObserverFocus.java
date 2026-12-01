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
     *
     * <p>A third tier exists because the first two can both come up empty in a real arena: an
     * observer whose mirror hulls were never matched carries no owner tag, and a battle can stream
     * only the other side's ships (a wrecking yard, a fight the ally arrived late to). With nothing
     * of its own and nothing on team 0 the camera would be stuck on the wide shot forever, so the
     * last resort is every hull in the arena: the observer asked to look around, and the wide shot
     * is already "everything". The tiers are exclusive — a non-empty own fleet is never widened.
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
        if (mine.isEmpty()) {
            addAllNetIds(mine, ownerByNetId);
            addAllNetIds(mine, teamByNetId);
        }
        return toArray(mine);
    }

    /** Every known hull, whoever owns it: the observer's last-resort fleet. */
    private static void addAllNetIds(TreeSet<Integer> into, Map<Integer, ?> byNetId) {
        if (byNetId == null) {
            return;
        }
        for (Integer netId : byNetId.keySet()) {
            if (netId != null && netId > OVERVIEW) {
                into.add(netId);
            }
        }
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
     * One press of a switch key: {@code +1} walks forward exactly like {@link #nextFocusNetId},
     * {@code -1} walks back, so the observer can undo an overshoot instead of going all the way
     * round. Backwards from the overview lands on the last hull (the widest shot steps into the
     * fleet), and backwards from the first hull returns to the overview.
     */
    static int stepFocusNetId(int currentNetId, int[] order, int delta) {
        if (order == null || order.length == 0) {
            return OVERVIEW;
        }
        if (delta >= 0) {
            return nextFocusNetId(currentNetId, order);
        }
        int at = indexOf(currentNetId, order);
        if (at < 0) {
            return order[order.length - 1];
        }
        return at == 0 ? OVERVIEW : order[at - 1];
    }

    /**
     * The step one press of {@code key} means for the camera. The mapping is shared with the pilot's
     * ship switch ({@link CoopShipSwitchKey}) on purpose: the same three keys do the same thing in
     * both modes, and a player who learned one has learned the other.
     */
    static int deltaForKey(int key) {
        return CoopShipSwitchKey.deltaForKey(key);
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

package coop.combat.live;

import com.fs.starfarer.api.combat.ShipAPI;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The observer camera's rules, checked without a game: which own hull the focus walks to next, what
 * happens when the focused hull dies, whose hulls count as "mine", and where the camera points.
 *
 * <p>Cycle contract: {@code overview (0) -> first own hull -> ... -> last own hull -> overview}.
 */
class CoopObserverFocusTest {

    private static final int[] THREE = {3, 5, 9};

    // ---- the F8 cycle ---------------------------------------------------------------------------

    @Test
    void theCycleWalksTheOwnHullsInOrderAndEndsInTheOverview() {
        assertEquals(3, CoopObserverFocus.nextFocusNetId(CoopObserverFocus.OVERVIEW, THREE),
                "from the wide shot the first own hull is picked");
        assertEquals(5, CoopObserverFocus.nextFocusNetId(3, THREE));
        assertEquals(9, CoopObserverFocus.nextFocusNetId(5, THREE));
        assertEquals(CoopObserverFocus.OVERVIEW, CoopObserverFocus.nextFocusNetId(9, THREE),
                "one press past the last hull returns to the overview, not to the first hull");
        assertEquals(3, CoopObserverFocus.nextFocusNetId(CoopObserverFocus.OVERVIEW, THREE),
                "and the next press starts the cycle again");
    }

    @Test
    void aFrameWithoutOwnHullsStaysInTheOverview() {
        assertEquals(CoopObserverFocus.OVERVIEW,
                CoopObserverFocus.nextFocusNetId(CoopObserverFocus.OVERVIEW, new int[0]));
        assertEquals(CoopObserverFocus.OVERVIEW,
                CoopObserverFocus.nextFocusNetId(7, new int[0]),
                "a focus whose hull is gone cannot be advanced to anything");
        assertEquals(CoopObserverFocus.OVERVIEW,
                CoopObserverFocus.nextFocusNetId(1, null));
    }

    @Test
    void aStaleFocusJumpsForwardInsteadOfBackwards() {
        // netId 4 died between frames: the next press must land on 5, never wrap onto 3 and replay
        // a hull the observer has already passed.
        assertEquals(5, CoopObserverFocus.nextFocusNetId(4, THREE));
        assertEquals(3, CoopObserverFocus.nextFocusNetId(2, THREE));
    }

    // ---- focus loss -----------------------------------------------------------------------------

    @Test
    void aDeadHullHandsTheCameraToTheNextLivingOne() {
        // 5 died; 3 and 9 are still flying.
        assertEquals(9, CoopObserverFocus.focusAfterLoss(5, new int[]{3, 9}));
        assertEquals(5, CoopObserverFocus.focusAfterLoss(3, new int[]{5, 9}));
    }

    @Test
    void aDeadLastHullReturnsTheOverviewRatherThanWrapping() {
        assertEquals(CoopObserverFocus.OVERVIEW, CoopObserverFocus.focusAfterLoss(9, new int[]{3, 5}));
        assertEquals(CoopObserverFocus.OVERVIEW, CoopObserverFocus.focusAfterLoss(4, new int[0]),
                "the last own hull died: the observer goes back to the wide shot");
    }

    // ---- whose hulls ----------------------------------------------------------------------------

    @Test
    void theFocusFollowsOnlyTheHullsStampedWithThisPlayer() {
        Map<Integer, String> owners = new LinkedHashMap<>();
        owners.put(2, "guest-1");
        owners.put(4, "guest-2");
        owners.put(7, "guest-1");

        assertArrayEquals(new int[]{2, 7},
                CoopObserverFocus.ownNetIds("guest-1", owners, Map.of(2, 0, 4, 0, 7, 0)),
                "another player's hull on the same side is not ours to follow");
    }

    @Test
    void anUntaggedArenaFallsBackToTheObserversSide() {
        Map<Integer, String> owners = new LinkedHashMap<>();
        owners.put(2, "");
        owners.put(4, "");
        owners.put(6, "");

        assertArrayEquals(new int[]{2, 4},
                CoopObserverFocus.ownNetIds("guest-1", owners, Map.of(2, 0, 4, 0, 6, 1)),
                "with no ownerPlayerId on the wire the observer's own side (team 0) is the fleet");
        assertArrayEquals(new int[]{2, 4},
                CoopObserverFocus.ownNetIds("", owners, Map.of(2, 0, 4, 0, 6, 1)),
                "an unnamed client has no tag to match and uses the same fallback");
        assertArrayEquals(new int[0],
                CoopObserverFocus.ownNetIds("guest-1", Map.of(), Map.of()),
                "an empty arena offers nothing to follow");
    }

    // ---- live filtering -------------------------------------------------------------------------

    @Test
    void onlyLivingHullsEnterTheCycle() {
        int[] live = CoopObserverFocus.liveOrder(new int[]{2, 4, 6, 8}, netId -> netId != 4 && netId != 8);
        assertArrayEquals(new int[]{2, 6}, live);

        // A predicate that throws on a hull mid-removal drops that hull instead of failing the frame.
        int[] survived = CoopObserverFocus.liveOrder(new int[]{2, 4}, netId -> {
            if (netId == 4) {
                throw new IllegalStateException("proxy");
            }
            return true;
        });
        assertArrayEquals(new int[]{2}, survived);

        assertArrayEquals(new int[0], CoopObserverFocus.liveOrder(null, netId -> true));
        assertArrayEquals(new int[0], CoopObserverFocus.liveOrder(new int[]{0, -3}, netId -> true),
                "the overview sentinel and junk ids are never hulls");
    }

    @Test
    void indexOfReportsMissingHulls() {
        assertEquals(0, CoopObserverFocus.indexOf(3, THREE));
        assertEquals(2, CoopObserverFocus.indexOf(9, THREE));
        assertEquals(-1, CoopObserverFocus.indexOf(4, THREE));
        assertEquals(-1, CoopObserverFocus.indexOf(CoopObserverFocus.OVERVIEW, THREE));
        assertEquals(-1, CoopObserverFocus.indexOf(3, null));
    }

    // ---- camera point ---------------------------------------------------------------------------

    @Test
    void theCameraSitsOnTheFocusedHull() {
        Vector2f focused = new Vector2f(1_200f, 800f);
        Vector2f point = CoopObserverFocus.focusPoint(focused,
                List.of(shipAt(9_000f, 9_000f)), 5f, 5f);
        assertEquals(1_200f, point.x, 0.01f);
        assertEquals(800f, point.y, 0.01f);

        // A copy, not the live location object: the viewport must not alias the ship's own vector.
        focused.set(0f, 0f);
        assertEquals(1_200f, point.x, 0.01f);
    }

    @Test
    void withoutAFocusedHullTheCameraFallsBackToTheMiddleOfTheArena() {
        Vector2f centre = CoopObserverFocus.focusPoint(null,
                List.of(shipAt(1_000f, 2_000f), shipAt(3_000f, 4_000f)), 9f, 9f);
        assertEquals(2_000f, centre.x, 0.01f);
        assertEquals(3_000f, centre.y, 0.01f);

        Vector2f mapCentre = CoopObserverFocus.focusPoint(null, List.of(), 9_000f, 8_000f);
        assertEquals(9_000f, mapCentre.x, 0.01f);
        assertEquals(8_000f, mapCentre.y, 0.01f);

        // Dead hulls do not drag the wide shot onto the wreck field.
        Vector2f aliveOnly = CoopObserverFocus.focusPoint(null,
                List.of(shipAt(500f, 500f), deadShipAt(9_000f, 9_000f)), 0f, 0f);
        assertEquals(500f, aliveOnly.x, 0.01f);
        assertEquals(500f, aliveOnly.y, 0.01f);
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static ShipAPI shipAt(float x, float y) {
        return shipProxy(x, y, true);
    }

    private static ShipAPI deadShipAt(float x, float y) {
        return shipProxy(x, y, false);
    }

    private static ShipAPI shipProxy(float x, float y, boolean alive) {
        return (ShipAPI) Proxy.newProxyInstance(
                CoopObserverFocusTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isAlive" -> alive;
                    case "isHulk" -> !alive;
                    case "getLocation" -> new Vector2f(x, y);
                    case "toString" -> "ship:" + x + "," + y + ":" + alive;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}

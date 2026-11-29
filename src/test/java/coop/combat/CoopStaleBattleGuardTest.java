package coop.combat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A battle that exists but has no player side is the shape that crashes vanilla's
 * {@code CampaignState.startBattle}: it assigns {@code playerFleetForBattle} from
 * {@code battle.getPlayerCombined()} (null) and dereferences it on the next instruction. These are the
 * two places that keep the player out of that shape.
 */
class CoopStaleBattleGuardTest {

    @Test
    void aFleetWithNoBattleNeedsNothing() {
        assertTrue(CoopBattleBridge.joinPlayerToStagedBattle(fleet("mirror", null), fleet("p", null)));
    }

    @Test
    void aBattleThePlayerIsAlreadyInNeedsNothing() {
        List<String> calls = new ArrayList<>();
        BattleAPI battle = battle(true, true, calls);
        assertTrue(CoopBattleBridge.joinPlayerToStagedBattle(fleet("mirror", battle), fleet("p", null)));
        assertTrue(calls.isEmpty(), "an involved player must not be joined twice: " + calls);
    }

    @Test
    void thePlayerIsJoinedToABattleThatDidNotHaveThem() {
        List<String> calls = new ArrayList<>();
        BattleAPI battle = battle(false, true, calls);
        CampaignFleetAPI player = fleet("p", null);
        assertTrue(CoopBattleBridge.joinPlayerToStagedBattle(fleet("mirror", battle), player));
        assertTrue(calls.contains("join"), "the player must be joined before any dialog: " + calls);
    }

    @Test
    void aRefusedJoinIsReportedSoTheDialogIsNotOpened() {
        List<String> calls = new ArrayList<>();
        BattleAPI battle = battle(false, false, calls);
        assertFalse(CoopBattleBridge.joinPlayerToStagedBattle(fleet("mirror", battle), fleet("p", null)));
        assertTrue(calls.contains("join"), "the join must still be attempted: " + calls);
    }

    private static BattleAPI battle(boolean involved, boolean joinSucceeds, List<String> calls) {
        return (BattleAPI) Proxy.newProxyInstance(
                CoopStaleBattleGuardTest.class.getClassLoader(),
                new Class<?>[] {BattleAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isPlayerInvolved" -> involved;
                    case "join" -> {
                        calls.add("join");
                        yield joinSucceeds;
                    }
                    case "toString" -> "battle";
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static CampaignFleetAPI fleet(String name, BattleAPI battle) {
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CoopStaleBattleGuardTest.class.getClassLoader(),
                new Class<?>[] {CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBattle" -> battle;
                    case "getName" -> name;
                    case "toString" -> name;
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == long.class) {
            return 0L;
        }
        return 0;
    }
}

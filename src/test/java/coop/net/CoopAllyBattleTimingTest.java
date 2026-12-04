package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import coop.combat.CoopAllyBattleJoin;
import coop.combat.CoopAllyBattleOutcome;
import coop.combat.CoopBattleBridge;
import coop.fleet.CoopFleetMirror;
import coop.session.CoopSessionState;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9.3: the ally battle's join and result leave on the frame the event happens, not on the next
 * campaign tick.
 *
 * <p>The defect was timing, not data: both messages were produced by a poll that only the campaign
 * pump ran, and that pump stops for the whole battle it is supposed to describe - an
 * {@code EveryFrameScript} does not advance in the {@code COMBAT} state. So a fight that started and
 * ended between two campaign frames reported its join after its own result, on the far side of the
 * battle. These tests drive the <em>combat</em> frame and assert the order the owner sees.
 */
class CoopAllyBattleTimingTest {

    @BeforeEach
    void clearHud() {
        coop.ui.CoopHudNotice.clear();
    }

    @AfterEach
    void clearGlobals() {
        Global.setSector(null);
        coop.ui.CoopHudNotice.clear();
        coop.ui.CoopSessionIntelFeed.uninstall();
    }

    @Test
    void aJoinLeavesOnTheCombatFrameWithoutACampaignTick() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNetPump pump = new CoopNetPump(service, activeHost(), () -> 1000L);
        StubMirror mirror = new StubMirror();
        mirror.joins.add(new CoopAllyBattleJoin("guest-player", "Hegemony Patrol"));
        pump.installFleetMirrorForTest(mirror);

        // The combat plugin's frame is the only tick that runs inside a battle. No pump.advance().
        pump.battleBridgeForTest().onCombatFrame(engine(), 1000L);

        assertEquals(1, mirror.polls, "the mirror was polled from the combat frame");
        CoopMessages.Message sent = onlyOfType(service, CoopMessages.Type.ALLY_BATTLE_JOIN);
        assertEquals("guest-player", CoopMessages.parseAllyBattleJoin(sent).ownerPlayerId());
        assertTrue(ofType(service, CoopMessages.Type.BATTLE_END).isEmpty(),
                "the battle is still running: no end may have been sent");
    }

    @Test
    void theJoinArrivesBeforeTheResultAndBothBeforeBattleEnd() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNetPump pump = new CoopNetPump(service, activeHost(), () -> 1000L);
        StubMirror mirror = new StubMirror();
        mirror.joins.add(new CoopAllyBattleJoin("guest-player", "Hegemony Patrol"));
        mirror.outcomes.add(new CoopAllyBattleOutcome("guest-player", List.of("member-1"),
                List.of(new CoopAllyBattleOutcome.Survivor("member-2", 0.5f, 0.6f))));
        pump.installFleetMirrorForTest(mirror);
        CoopBattleBridge bridge = pump.battleBridgeForTest();

        bridge.onCombatFrame(engine(), 1000L);   // the join edge
        bridge.onCombatFrame(engine(), 1200L);   // the battle lets go; the result is read in-frame

        int joinAt = indexOf(service, CoopMessages.Type.ALLY_BATTLE_JOIN);
        int resultAt = indexOf(service, CoopMessages.Type.ALLY_BATTLE_RESULT);
        assertTrue(joinAt >= 0 && resultAt >= 0, "both halves went out: " + service.sent);
        assertTrue(joinAt < resultAt, "join before result: " + types(service));

        // Only now does the campaign resume, and only now may the battle end.
        pump.advance(0f);
        int endAt = indexOf(service, CoopMessages.Type.BATTLE_END);
        assertTrue(endAt > resultAt,
                "the result must leave before the battle-end frame, got " + types(service));
    }

    @Test
    void aSimulatorFrameIsNotABattleAndReportsNothing() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNetPump pump = new CoopNetPump(service, activeHost(), () -> 1000L);
        StubMirror mirror = new StubMirror();
        mirror.joins.add(new CoopAllyBattleJoin("guest-player", "Hegemony Patrol"));
        pump.installFleetMirrorForTest(mirror);

        pump.battleBridgeForTest().onCombatFrame(simulatorEngine(), 1000L);

        assertEquals(0, mirror.polls, "the refit sim / mission sim is not a campaign battle");
        assertTrue(ofType(service, CoopMessages.Type.ALLY_BATTLE_JOIN).isEmpty());
    }

    @Test
    void theCampaignTickDoesNotResendAnEventTheCombatFrameAlreadySent() {
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        CoopNetPump pump = new CoopNetPump(service, activeHost(), () -> 1000L);
        StubMirror mirror = new StubMirror();
        mirror.joins.add(new CoopAllyBattleJoin("guest-player", "Hegemony Patrol"));
        pump.installFleetMirrorForTest(mirror);

        pump.battleBridgeForTest().onCombatFrame(engine(), 1000L);
        pump.advance(0f);

        assertEquals(1, ofType(service, CoopMessages.Type.ALLY_BATTLE_JOIN).size(),
                "one event, one message: " + types(service));
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static CoopSessionState activeHost() {
        CoopSessionState session = TestSessions.activeHostSession();
        session.releaseLobby();
        return session;
    }

    private static CombatEngineAPI engine() {
        return combatEngine(false);
    }

    private static CombatEngineAPI simulatorEngine() {
        return combatEngine(true);
    }

    /**
     * A campaign combat engine with no ships. Permissive on purpose: the bridge walks a wide slice of
     * the engine on its first frame, and this test is about which tick sent the message, not about
     * the battle-status capture (covered by {@code CoopBattleBridgeTest}).
     */
    private static CombatEngineAPI combatEngine(boolean simulation) {
        List<Object> ships = new ArrayList<>();
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CombatEngineAPI.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isInCampaign" -> !simulation;
                    case "isInCampaignSim", "isSimulation" -> simulation;
                    case "getShips" -> ships;
                    case "getContext" -> null;
                    case "getPlayerShip" -> null;
                    case "getFleetManager" -> null;
                    case "getTotalElapsedTime" -> 12.5f;
                    case "isPaused" -> false;
                    case "getMapWidth" -> 14_000f;
                    case "getMapHeight" -> 14_000f;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "combatEngineProxy";
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static int indexOf(RecordingNetService service, CoopMessages.Type type) {
        for (int i = 0; i < service.sent.size(); i++) {
            if (service.sent.get(i).type() == type) {
                return i;
            }
        }
        return -1;
    }

    private static List<CoopMessages.Type> types(RecordingNetService service) {
        return service.sent.stream().map(CoopMessages.Message::type).toList();
    }

    private static List<CoopMessages.Message> ofType(RecordingNetService service,
                                                     CoopMessages.Type type) {
        List<CoopMessages.Message> matching = new ArrayList<>();
        for (CoopMessages.Message message : service.sent) {
            if (message.type() == type) {
                matching.add(message);
            }
        }
        return matching;
    }

    private static CoopMessages.Message onlyOfType(RecordingNetService service,
                                                   CoopMessages.Type type) {
        List<CoopMessages.Message> matching = ofType(service, type);
        assertEquals(1, matching.size(), "expected exactly one " + type + " in " + types(service));
        return matching.get(0);
    }

    /** The mirror half, stubbed: it hands over what a test queued, once each. */
    private static final class StubMirror extends CoopFleetMirror {
        private final Queue<CoopAllyBattleJoin> joins = new ArrayDeque<>();
        private final Queue<CoopAllyBattleOutcome> outcomes = new ArrayDeque<>();
        private int polls;

        @Override
        public CoopAllyBattleJoin takeAllyBattleJoin() {
            polls++;
            return joins.poll();
        }

        @Override
        public CoopAllyBattleOutcome takeAllyBattleOutcome() {
            return outcomes.poll();
        }
    }
}

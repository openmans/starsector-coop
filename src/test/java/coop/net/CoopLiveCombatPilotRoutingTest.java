package coop.net;

import com.fs.starfarer.api.Global;
import coop.combat.live.CoopCombatNetCodec;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.combat.live.CoopLiveCombatSession;
import coop.session.CoopSessionState;
import coop.testing.RecordingNetService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * R5-2 M2 at the pump seam: the wire sender a live-combat frame arrived under must survive into the
 * session, and a {@code COMBAT_INIT} naming a different pilot must not be taken.
 *
 * <p>Both are routing decisions, so they are driven through the pump's real handlers against a
 * recording service rather than re-implemented here: without the sender a two-pilot battle would
 * file every input under "the partner", and a broadcast init would hand a guest somebody else's
 * seat.
 */
class CoopLiveCombatPilotRoutingTest {

    private static final String BATTLE = "battle-pump-2p";

    @BeforeEach
    void stubSettings() {
        Global.setSettings(coop.testing.ApiProxies.whiteSettings());
    }

    @AfterEach
    void clearStatics() {
        coop.ui.CoopSessionIntelFeed.uninstall();
        Global.setSector(null);
    }

    @Test
    void combatInputIsFiledUnderThePilotThatSentIt() throws Exception {
        CoopNetPump pump = pumpFor(new RecordingNetService(CoopConnectionRole.HOST));
        CoopLiveCombatSession session = liveCombatSessionOf(pump);
        session.armAuthorityForClient("pilot-a", "Alice");
        session.armAuthorityForClient("pilot-b", "Bob");
        session.beginAuthorityBattle(BATTLE);
        session.addOwnedShipNetId("pilot-a", 1);
        session.addOwnedShipNetId("pilot-b", 2);

        datagram(pump, "pilot-b", new PilotInput(BATTLE, 11, 2, CoopCombatNetCodec.CMD_ACCEL, 100f, 50f, 0, 0));

        assertNotNull(session.latestPilotInput("pilot-b"),
                "the pump must hand COMBAT_INPUT on with message.senderId()");
        assertEquals(11, session.latestPilotInput("pilot-b").seq());
        assertNull(session.latestPilotInput("pilot-a"), "and not as the partner's packet");

        // The same seam refuses a packet that names the other pilot's hull.
        datagram(pump, "pilot-b", new PilotInput(BATTLE, 12, 1, CoopCombatNetCodec.CMD_ACCEL, 0f, 0f, 0, 0));
        assertEquals(11, session.latestPilotInput("pilot-b").seq(),
                "input naming another pilot's ship must be dropped at the authority");
    }

    @Test
    void combatInitAddressedToAnotherPilotIsIgnored() throws Exception {
        CoopNetPump pump = pumpFor(new RecordingNetService(CoopConnectionRole.HOST));
        CoopLiveCombatSession session = liveCombatSessionOf(pump);

        init(pump, new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "pilot-b", 2, List.of()));
        assertEquals(CoopLiveCombatSession.Role.NONE, session.role(),
                "an INIT that names another pilot must not put this side into a battle");
        assertNull(session.activeClientInit());

        init(pump, new CombatInit(BATTLE, 18_000f, 16_000f, "Host", "host-player", 3, List.of()));
        assertEquals(CoopLiveCombatSession.Role.CLIENT, session.role());
        assertEquals("host-player", session.localPlayerId());
        assertEquals(3, session.pilotedShipNetId());
    }

    // ---- plumbing -------------------------------------------------------------------------------

    /** A pump in a live gameplay session whose local player id is {@code host-player}. */
    private static CoopNetPump pumpFor(RecordingNetService service) {
        CoopSessionState state = new CoopSessionState(() -> "id") {
            @Override
            public synchronized String sessionId() {
                return "session-pilot-test";
            }

            @Override
            public synchronized String localPlayerId() {
                return "host-player";
            }

            @Override
            public synchronized boolean handshakeValidated() {
                return true;
            }

            @Override
            public synchronized Long seedLong() {
                return 42L;
            }
        };
        return new CoopNetPump(service, state, () -> 5_000L);
    }

    private static CoopLiveCombatSession liveCombatSessionOf(CoopNetPump pump) throws Exception {
        Field field = CoopNetPump.class.getDeclaredField("liveCombatSession");
        field.setAccessible(true);
        return (CoopLiveCombatSession) field.get(pump);
    }

    private static void datagram(CoopNetPump pump, String senderId, PilotInput input) throws Exception {
        invoke(pump, "handleLiveCombatDatagram",
                new Class<?>[]{CoopMessages.Type.class, String.class, String.class},
                CoopMessages.Type.COMBAT_INPUT, senderId, CoopCombatNetCodec.encodeInput(input));
    }

    private static void init(CoopNetPump pump, CombatInit init) throws Exception {
        CoopMessages.Message message = CoopMessages.combatInit(
                "session-pilot-test", 1L, 5_000L, CoopCombatNetCodec.encodeInit(init));
        invoke(pump, "handleLiveCombatMessage",
                new Class<?>[]{CoopMessages.Message.class}, message);
    }

    private static void invoke(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method m = CoopNetPump.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        try {
            m.invoke(target, args);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw ex;
        }
    }
}

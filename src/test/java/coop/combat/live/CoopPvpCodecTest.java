package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.ObjectiveInit;
import coop.pvp.CoopPvpSetup;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5: the wire contract of a PvP arena.
 *
 * <p>The compatibility claim is the important one: a battle that is not a duel must produce exactly
 * the bytes it produced before PvP existed, and a frame from a build without PvP must decode to "no
 * duel" rather than a broken one.
 */
class CoopPvpCodecTest {

    private static final CoopPvpSetup SETUP = new CoopPvpSetup("arena-1", "host", "guest-1",
            "hound_Standard", "wolf_Standard", CoopPvpSetup.TEAM_A, CoopPvpSetup.TEAM_B, 120L);

    @Test
    void anOrdinaryInitIsByteForByteThePrePvpFrame() {
        CombatInit init = new CombatInit("battle-1", 18_000f, 16_000f, "Host", "guest-1", 4,
                List.of(), false);
        String body = CoopCombatNetCodec.encodeInit(init);
        assertEquals("CI|battle-1|18000|16000|Host|guest-1|4", body,
                "a non-duel INIT must not grow a field");
        CombatInit decoded = CoopCombatNetCodec.decodeInit(body);
        assertNotNull(decoded);
        assertFalse(decoded.isPvp());
        assertNull(decoded.pvp());
    }

    @Test
    void aPvpInitCarriesTheTwoSidesAndTheTimeLimit() {
        CombatInit init = new CombatInit("battle-pvp", 18_000f, 16_000f, "Host", "guest-1", 2,
                List.of(new ObjectiveInit("obj-1", "nav", 10f, 20f, 100)), false, SETUP);
        CombatInit decoded = CoopCombatNetCodec.decodeInit(CoopCombatNetCodec.encodeInit(init));
        assertNotNull(decoded);
        assertTrue(decoded.isPvp());
        assertEquals("battle-pvp", decoded.battleId());
        assertEquals("guest-1", decoded.partnerPlayerId());
        assertEquals(2, decoded.initialPilotNetId());
        assertEquals(SETUP, decoded.pvp());
        assertEquals(1, decoded.objectives().size(), "objectives survive the extra group");
        assertEquals("obj-1", decoded.objectives().get(0).id());
    }

    @Test
    void aPvpObserverInitKeepsBothFlags() {
        CombatInit init = new CombatInit("battle-pvp", 18_000f, 16_000f, "Host", "guest-1", 0,
                List.of(), true, SETUP);
        CombatInit decoded = CoopCombatNetCodec.decodeInit(CoopCombatNetCodec.encodeInit(init));
        assertNotNull(decoded);
        assertTrue(decoded.observer());
        assertTrue(decoded.isPvp());
        assertEquals(SETUP, decoded.pvp());
    }

    @Test
    void aPrePvpFrameStillDecodes() {
        CombatInit decoded = CoopCombatNetCodec.decodeInit(
                "CI|battle-old|18000.0|16000.0|Host|guest-1|3|1");
        assertNotNull(decoded);
        assertTrue(decoded.observer());
        assertFalse(decoded.isPvp());
        assertNull(decoded.pvp());
    }

    @Test
    void aMalformedPvpGroupIsIgnoredRatherThanHalfRead() {
        CombatInit decoded = CoopCombatNetCodec.decodeInit(
                "CI|battle-x|18000.0|16000.0|Host|guest-1|3|0|PVP|arena|host|guest");
        assertNotNull(decoded);
        assertFalse(decoded.isPvp(), "a truncated group is not a duel");
    }

    @Test
    void theVerdictTravelsInAnOrdinaryEvent() {
        CombatEvent event = new CombatEvent("battle-pvp", CoopCombatNetCodec.EVT_PVP_RESULT,
                CoopPvpResultWinner.GUEST, 42, 0f, 0f, 0f, 0f, 0f, "last_ship");
        CombatEvent decoded = CoopCombatNetCodec.decodeEvent(CoopCombatNetCodec.encodeEvent(event));
        assertNotNull(decoded);
        assertEquals(CoopCombatNetCodec.EVT_PVP_RESULT, decoded.kind());
        assertEquals(CoopPvpResultWinner.GUEST, decoded.argInt1());
        assertEquals(42, decoded.argInt2());
        assertEquals("last_ship", decoded.text());
    }

    /** Small local constants: the codec test should not have to build a whole setup to read two ints. */
    private static final class CoopPvpResultWinner {
        static final int GUEST = 1;
    }
}

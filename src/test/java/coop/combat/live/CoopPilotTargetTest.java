package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.PilotInput;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pilot's target: the rules that decide what travels, and the wire that carries it.
 *
 * <p>The click-vs-shield half of the rule lives in vanilla, not here (see {@link CoopPilotTarget}:
 * {@code SHIP_SHIELDS} toggles unconditionally and {@code SHIP_TARGET_SHIP} is a second, separate
 * action), so what is pinned below is everything the mod itself decides: which net id is a legal
 * target, when it is worth a packet/log line, and what an older peer's frame looks like.
 */
class CoopPilotTargetTest {

    private static final String BATTLE = "battle-1";

    @Test
    void aShipCannotTargetItselfAndNothingHasNoId() {
        assertEquals(0, CoopPilotTarget.normalise(0, 7), "no target is 0");
        assertEquals(0, CoopPilotTarget.normalise(-3, 7), "a corrupt negative id is no target");
        assertEquals(0, CoopPilotTarget.normalise(7, 7), "vanilla clears a target on the player's own hull");
        assertEquals(5, CoopPilotTarget.normalise(5, 7));
    }

    @Test
    void onlyAChangeIsWorthAPacketFieldOrALogLine() {
        assertFalse(CoopPilotTarget.isChange(0, 0));
        assertFalse(CoopPilotTarget.isChange(3, 3));
        assertTrue(CoopPilotTarget.isChange(0, 3), "a first selection is a change");
        assertTrue(CoopPilotTarget.isChange(3, 0), "clearing is a change");
        assertTrue(CoopPilotTarget.isChange(3, 4), "switching targets is a change");
    }

    @Test
    void theAuthoritySetsClearsOrLeavesTheTargetAlone() {
        assertEquals(CoopPilotTarget.Apply.SET,
                CoopPilotTarget.decide(5, true, false), "a resolvable target the hull does not hold");
        assertEquals(CoopPilotTarget.Apply.KEEP,
                CoopPilotTarget.decide(5, true, true), "already on it: nothing to write");
        assertEquals(CoopPilotTarget.Apply.KEEP,
                CoopPilotTarget.decide(0, false, true), "no target asked for, none held");
        assertEquals(CoopPilotTarget.Apply.CLEAR,
                CoopPilotTarget.decide(0, false, false), "the pilot cleared a target the hull still holds");
        assertEquals(CoopPilotTarget.Apply.CLEAR,
                CoopPilotTarget.decide(9, false, false),
                "a target that resolves to nothing usable (dead, a wreck): clear it");
        assertEquals(CoopPilotTarget.Apply.KEEP,
                CoopPilotTarget.decide(9, false, true), "nothing to clear when the hull has no target");
    }

    @Test
    void theTwoLogLinesAreTheGrepsTheNextReportStartsWith() {
        assertEquals("Coop pilot target: netId=1 -> target=5 hull=apogee from=click",
                CoopPilotTarget.clientLogLine(1, 5, "apogee"));
        assertEquals("Coop pilot target: netId=1 -> target=none hull=apogee from=click",
                CoopPilotTarget.clientLogLine(1, 0, "apogee"));
        assertEquals("Coop pilot target: netId=1 -> target=5 hull=? from=click",
                CoopPilotTarget.clientLogLine(1, 5, null));
        assertEquals("Coop pilot target applied netId=1 target=5",
                CoopPilotTarget.authorityLogLine(1, 5));
        assertEquals("Coop pilot target applied netId=1 target=none",
                CoopPilotTarget.authorityLogLine(1, 0));
    }

    @Test
    void thePacketCarriesTheTarget() {
        PilotInput in = new PilotInput(BATTLE, 3, 7, CoopCombatNetCodec.CMD_FIRE, 100f, 200f, 2, 0b101, 5);
        PilotInput out = CoopCombatNetCodec.decodeInput(CoopCombatNetCodec.encodeInput(in));

        assertNotNull(out);
        assertEquals(3, out.seq());
        assertEquals(7, out.shipNetId());
        assertEquals(CoopCombatNetCodec.CMD_FIRE, out.commandMask());
        assertEquals(100f, out.mouseX());
        assertEquals(200f, out.mouseY());
        assertEquals(2, out.selectedGroup());
        assertEquals(0b101, out.autofireMask());
        assertEquals(5, out.targetNetId());
    }

    @Test
    void anOldPeerSFrameIsStillReadAsNoTarget() {
        // Exactly the 0.5.2 body: 24 bytes, no target field. A new decoder must read it as "this peer
        // does not choose targets" rather than mistaking the padding for an id.
        ByteBuffer buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(11);
        buf.putInt(7);
        buf.putInt(CoopCombatNetCodec.CMD_ACCEL);
        buf.putFloat(10f);
        buf.putFloat(20f);
        buf.put((byte) 1);
        buf.putShort((short) 0b11);
        buf.put((byte) 0);
        String body = "battle-1|" + Base64.getEncoder().encodeToString(buf.array());

        PilotInput out = CoopCombatNetCodec.decodeInput(body);

        assertNotNull(out);
        assertEquals(11, out.seq(), "the old fields still decode");
        assertEquals(CoopCombatNetCodec.CMD_ACCEL, out.commandMask());
        assertEquals(1, out.selectedGroup());
        assertEquals(0b11, out.autofireMask());
        assertEquals(0, out.targetNetId(), "an older peer means: the target is not being chosen");
    }

    @Test
    void aNewFrameKeepsTheOldPrefixSoAnOldDecoderStillWorks() {
        PilotInput in = new PilotInput(BATTLE, 1, 7, CoopCombatNetCodec.CMD_FIRE, 1f, 2f, 0, 0, 4);
        String body = CoopCombatNetCodec.encodeInput(in);
        byte[] raw = Base64.getDecoder().decode(body.substring(body.indexOf('|') + 1));

        assertTrue(raw.length > 24, "the target is appended, not squeezed in");
        ByteBuffer old = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(1, old.getInt(), "an old decoder sees the same sequence number");
        assertEquals(7, old.getInt());
        assertEquals(CoopCombatNetCodec.CMD_FIRE, old.getInt());
        assertEquals(1f, old.getFloat());
        assertEquals(2f, old.getFloat());
        assertEquals(0, old.get() & 0xFF);
        assertEquals(0, old.getShort() & 0xFFFF);
        assertEquals(4, old.getInt(24), "and the target sits where the new one looks for it");
    }

    @Test
    void aPacketNamingThePilotSHullAsTargetMeansNoTarget() {
        PilotInput in = new PilotInput(BATTLE, 1, 7, 0, 0f, 0f, 0, 0, 7);
        assertEquals(0, in.targetNetId(), "the record itself refuses a self-target");
    }
}

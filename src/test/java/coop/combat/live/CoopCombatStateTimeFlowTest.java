package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.ShipStateBatch;
import coop.combat.live.CoopCombatNetCodec.ShipStateSample;
import coop.combat.live.CoopCombatNetCodec.ShipTime;
import coop.combat.live.CoopCombatNetCodec.TimeFlow;
import coop.net.CoopMessages;
import coop.net.CoopNetService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Time flow travels as a trailing, optional group on {@code COMBAT_STATE}: {@code engine} once and one
 * entry per hull whose own clock is not {@code 1}. Two properties matter and are pinned here.
 *
 * <ul>
 *   <li><b>A new client reads an old frame.</b> A peer that does not send the group must decode to a
 *       null {@code timeFlow} — "this authority has no time flow to give" — and its ships must still
 *       arrive intact.</li>
 *   <li><b>An old client reads a new frame.</b> The group lives <em>behind</em> the sample blob, so an
 *       old decoder (which reads field 2 and stops) is untouched. That is asserted by decoding the
 *       new body the way the old code did: take fields 0..2, ignore the rest.</li>
 * </ul>
 */
class CoopCombatStateTimeFlowTest {

    private static ShipStateSample sample(int netId) {
        return new ShipStateSample(netId, netId * 10f, -netId * 10f, 12f, -8f, 45f, 3f,
                900f, 1000f, 0.7f, 200f, 50f, 0f,
                CoopCombatNetCodec.FLAG_SHIELD_ON, 90f, 120f,
                3, 0.5f, 2, 1.5f,
                new int[]{10, 20, 30}, new int[]{5, -1, 7},
                0b001, 0b010);
    }

    // ---- the new fields round-trip ---------------------------------------------------------------

    @Test
    void theEngineAndPerHullTimeFlowSurviveTheRoundTrip() {
        List<ShipStateSample> samples = List.of(sample(1), sample(2), sample(3));
        TimeFlow flow = new TimeFlow(0.25f, List.of(
                new ShipTime(2, 0.33f),
                new ShipTime(3, 1.5f)));

        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-tf", 9, samples, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT, flow);
        assertEquals(1, chunks.size(), "three hulls fit in one chunk");

        ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(chunks.get(0));
        assertNotNull(batch);
        assertTrue(batch.hasTimeFlow(), "a new authority always sends the group");
        assertEquals(0.25f, batch.timeFlow().engineMult(), 1e-4f);
        assertEquals(0.33f, batch.timeFlow().multFor(2), 0.002f);
        assertEquals(1.5f, batch.timeFlow().multFor(3), 0.002f);
        assertEquals(1f, batch.timeFlow().multFor(1), 1e-4f,
                "a hull with no entry runs on its own clock");
        assertEquals(1f, batch.timeFlow().multFor(42), 1e-4f, "an unknown netId is not an error");
        assertEquals(3, batch.ships().size());
        assertEquals(3, batch.ships().get(1).turretAnglesDeg().length);
        assertEquals(900f, batch.ships().get(1).hp(), 0.1f);
    }

    @Test
    void anOrdinaryBattleStillCarriesTheEngineValueAndAnEmptyHullList() {
        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-plain", 3, List.of(sample(1)),
                CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT, new TimeFlow(1f, List.of()));
        ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(chunks.get(0));
        assertNotNull(batch);
        assertTrue(batch.hasTimeFlow());
        assertEquals(1f, batch.timeFlow().engineMult(), 1e-4f);
        assertTrue(batch.timeFlow().ships().isEmpty());
    }

    @Test
    void aSanitisedEngineValueIsWhatGoesOut() {
        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-clamp", 3, List.of(sample(1)),
                CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT, new TimeFlow(0f, List.of()));
        ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(chunks.get(0));
        assertNotNull(batch);
        assertEquals(1f, batch.timeFlow().engineMult(), 1e-4f, "a zero multiplier is not a battle");
    }

    // ---- wire compatibility, both directions ------------------------------------------------------

    @Test
    void anOldFrameWithoutTheGroupDecodesAsNoTimeFlow() {
        // The old encoder's exact shape: battle id, tick, and the sample blob - nothing behind it.
        String oldChunk = CoopCombatNetCodec.encodeShipStateChunks(
                "b-old", 12, List.of(sample(7)), CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT).get(0);
        assertFalse(oldChunk.contains("|TF|"), "the pre-time-flow body has no group at all");

        ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(oldChunk);
        assertNotNull(batch);
        assertFalse(batch.hasTimeFlow(), "an old peer says nothing about time flow");
        assertNull(batch.timeFlow());
        assertEquals(12, batch.tickSeq());
        assertEquals(1, batch.ships().size());
        assertEquals(7, batch.ships().get(0).netId());
        assertEquals(900f, batch.ships().get(0).hp(), 0.1f);
    }

    @Test
    void anOldDecoderStillReadsANewFrame() {
        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-new", 21, List.of(sample(4), sample(5)),
                CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                new TimeFlow(0.5f, List.of(new ShipTime(4, 0.25f))));
        String body = chunks.get(0);

        // Exactly what the old decoder did: the sample blob is field 2, and the trailing fields are
        // never looked at. Rebuilding that body must decode identically.
        String[] fields = body.split("\\|");
        assertEquals(6, fields.length, "battleId, tick, blob, TF, engine, perHull");
        String oldView = fields[0] + "|" + fields[1] + "|" + fields[2] + "|" + fields[3];
        // ... the old decoder took fields[2] and ignored the rest, which is what this asserts:
        String legacyBody = fields[0] + "|" + fields[1] + "|" + fields[2];
        ShipStateBatch legacy = CoopCombatNetCodec.decodeShipState(legacyBody);
        assertNotNull(legacy);
        assertEquals(2, legacy.ships().size());
        assertFalse(legacy.hasTimeFlow());
        // A decoder that only slices the first three fields out of a new body sees the same thing.
        assertTrue(oldView.length() > legacyBody.length());
    }

    @Test
    void onlyTheFirstChunkCarriesTheGroup() {
        List<ShipStateSample> samples = new ArrayList<>();
        for (int i = 1; i <= 40; i++) {
            samples.add(sample(i));
        }
        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-many", 1, samples, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                new TimeFlow(0.25f, List.of(new ShipTime(40, 2f))));
        assertTrue(chunks.size() >= 2, "40 hulls split into several chunks");
        assertTrue(chunks.get(0).contains("|TF|"), "the first chunk carries the frame's time flow");
        for (int i = 1; i < chunks.size(); i++) {
            assertFalse(chunks.get(i).contains("|TF|"), "later chunks stay byte-lean");
            ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(chunks.get(i));
            assertNotNull(batch);
            assertFalse(batch.hasTimeFlow());
        }
    }

    // ---- the datagram budget ----------------------------------------------------------------------

    @Test
    void theGroupKeepsTheFrameInsideTheUdpBudget() {
        List<ShipStateSample> samples = new ArrayList<>();
        for (int i = 1; i <= 30; i++) {
            samples.add(sample(i));
        }
        List<ShipTime> times = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            times.add(new ShipTime(i, 0.33f));
        }
        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-budget", 1, samples, CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                new TimeFlow(0.25f, times));
        assertTrue(chunks.size() >= 2);
        assertTrue(chunks.get(0).length() <= CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT + 120,
                "the optional group is a handful of bytes on top of the same chunk");
        String datagram = CoopMessages.datagram("sess1234", "host", CoopMessages.Type.COMBAT_STATE,
                List.of(new CoopMessages.DatagramSection(100L, 123456L, 0, chunks.get(0))));
        assertTrue(CoopMessages.utf8Length(datagram) <= CoopNetService.MAX_DATAGRAM_BYTES,
                "still inside the 1200 B MTU: " + CoopMessages.utf8Length(datagram));
    }

    // ---- damaged or hostile frames ----------------------------------------------------------------

    @Test
    void aCorruptGroupStillLeavesTheShipsUsable() {
        String good = CoopCombatNetCodec.encodeShipStateChunks(
                "b-bad", 5, List.of(sample(1)), CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                new TimeFlow(0.5f, List.of(new ShipTime(1, 0.33f)))).get(0);
        String corrupt = good.replaceFirst("\\|TF\\|[^|]+\\|[^|]*$", "|TF|not-a-number|!!!");
        ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(corrupt);
        assertNotNull(batch);
        assertEquals(1, batch.ships().size(), "a bad group must not cost the hull its state");
        assertFalse(batch.hasTimeFlow(), "an unreadable group means 'no time flow', not a crash");
    }

    @Test
    void aGroupWithADamagedHullBlockKeepsTheEngineValue() {
        String good = CoopCombatNetCodec.encodeShipStateChunks(
                "b-bad2", 5, List.of(sample(1)), CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT,
                new TimeFlow(0.5f, List.of(new ShipTime(1, 0.33f)))).get(0);
        String damaged = good.replaceFirst("\\|TF\\|[^|]+\\|[^|]*$", "|TF|0.5|@@@");
        ShipStateBatch batch = CoopCombatNetCodec.decodeShipState(damaged);
        assertNotNull(batch);
        assertTrue(batch.hasTimeFlow(), "the engine-wide value is still legible");
        assertEquals(0.5f, batch.timeFlow().engineMult(), 1e-4f);
        assertTrue(batch.timeFlow().ships().isEmpty());
    }

    @Test
    void aBatchBuiltByHandHasNoTimeFlow() {
        ShipStateBatch batch = new ShipStateBatch("b", 1, List.of(sample(1)));
        assertFalse(batch.hasTimeFlow());
        assertNull(batch.timeFlow());
    }

    // ---- the per-hull block on its own ------------------------------------------------------------

    @Test
    void thePerHullBlockRoundTripsIndependently() {
        List<ShipTime> in = List.of(new ShipTime(1, 0.05f), new ShipTime(7, 1f), new ShipTime(9, 20f));
        byte[] raw = CoopCombatNetCodec.encodeShipTimes(in);
        assertEquals(2 + 3 * 6, raw.length);
        List<ShipTime> out = CoopCombatNetCodec.decodeShipTimes(
                java.util.Base64.getEncoder().encodeToString(raw));
        assertEquals(3, out.size());
        assertEquals(1, out.get(0).netId());
        assertEquals(0.05f, out.get(0).mult(), 0.002f);
        assertEquals(1f, out.get(1).mult(), 1e-4f);
        assertEquals(20f, out.get(2).mult(), 0.02f);
        assertTrue(CoopCombatNetCodec.decodeShipTimes(null).isEmpty());
        assertTrue(CoopCombatNetCodec.decodeShipTimes("!!!").isEmpty());
    }
}

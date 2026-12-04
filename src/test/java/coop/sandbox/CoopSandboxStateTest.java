package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the roster snapshot the guest's panel reads. */
class CoopSandboxStateTest {

    private static CoopSandboxArena arena() {
        CoopSandboxArena arena = new CoopSandboxArena("arena-1", "host", "guest");
        CoopSandboxShip first = arena.add("wolf", "wolf_Standard", "Wolf #1", 0, true, "host",
                1_000L);
        arena.bindNetId(first.id(), 11);
        CoopSandboxShip second = arena.add("hound", "hound_Standard", "Hound | Bait", 1, false,
                "guest", 2_000L);
        arena.bindNetId(second.id(), 12);
        arena.seat(first.id(), "host", 3_000L);
        return arena;
    }

    @Test
    void theSnapshotCarriesTheRosterFlagsAndTheEventTail() {
        CoopSandboxState state = CoopSandboxState.of(arena(), "ready", 4L, true);
        assertEquals("arena-1", state.arenaId());
        assertEquals(4L, state.revision());
        assertEquals(2, state.ships().size());
        CoopSandboxState.Entry first = state.byNetId(11);
        assertNotNull(first);
        assertEquals("host", first.seatPlayerId());
        assertTrue(first.alive());
        CoopSandboxState.Entry second = state.byNetId(12);
        assertNotNull(second);
        assertTrue(second.team() == 1);
        assertFalse(second.aiEnabled());
        assertFalse(state.events().isEmpty());
        assertTrue(state.events().get(0).line().contains("spawned"));
    }

    @Test
    void theSnapshotRoundTripsThroughItsLineFormat() {
        CoopSandboxState state = CoopSandboxState.of(arena(), "ready", 4L, true);
        CoopSandboxState decoded = CoopSandboxState.decode(state.encode());
        assertNotNull(decoded);
        assertEquals(state.arenaId(), decoded.arenaId());
        assertEquals(state.revision(), decoded.revision());
        assertEquals(state.ships().size(), decoded.ships().size());
        assertEquals(state.events().size(), decoded.events().size());
        assertEquals("Hound | Bait", decoded.byNetId(12).name());
    }

    @Test
    void aNameWithAPipeOrNewlineCannotSplitARecord() {
        CoopSandboxArena arena = new CoopSandboxArena("a", "host", "guest");
        CoopSandboxShip ship = arena.add("wolf", "", "Wolf|One\nTwo", 0, true, "host", 1L);
        arena.bindNetId(ship.id(), 1);
        CoopSandboxState decoded = CoopSandboxState.decode(
                CoopSandboxState.of(arena, "", 1L, true).encode());
        assertNotNull(decoded);
        assertEquals("Wolf|One\nTwo", decoded.byNetId(1).name());
    }

    @Test
    void aLaterRevisionSupersedesAndAMissingHeaderIsRefused() {
        CoopSandboxState older = new CoopSandboxState("a", 1L, "", List.of(), List.of(), 0L);
        CoopSandboxState newer = new CoopSandboxState("a", 2L, "", List.of(), List.of(), 0L);
        assertTrue(newer.revision() > older.revision());
        assertNull(CoopSandboxState.decode("S|1|wolf||Wolf|0|1||1"));
        assertNull(CoopSandboxState.decode(null));
    }

    @Test
    void anEmptyArenaProducesAnEmptySnapshot() {
        CoopSandboxState state = CoopSandboxState.of(new CoopSandboxArena("a", "h", "g"), "", 0L,
                false);
        assertTrue(state.isEmpty());
        assertTrue(state.events().isEmpty());
        assertEquals(0L, state.lastEventSeq());
    }

    // ---- R11.2: the scene, the live hull numbers and the counters -------------------------------

    @Test
    void theSceneAndTheHullNumbersTravelWithTheSnapshot() {
        CoopSandboxArena arena = arena();
        arena.setInvulnerable(arena.ships().get(0).id(), true, "host", 4_000L);
        CoopSandboxState.Flags flags = new CoopSandboxState.Flags(true,
                CoopSandboxControls.TIME_HALF, CoopSandboxControls.SpawnPoint.LINE.id(), true);
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.noteSpawn();
        diagnostics.noteHitpoints(11, 100f);
        diagnostics.noteHitpoints(11, 40f);
        CoopSandboxState state = CoopSandboxState.of(arena, "ready", 9L, true,
                id -> new CoopSandboxState.HullStatus(0.4f, 0.25f, 0.8f, true, true, true),
                flags, diagnostics.counters());
        CoopSandboxState.Entry entry = state.byNetId(11);
        assertNotNull(entry);
        assertEquals(0.4f, entry.hpFraction());
        assertEquals(0.25f, entry.fluxFraction());
        assertEquals(0.8f, entry.crFraction());
        assertTrue(entry.frozen(), "the engine's status wins for the flag");
        assertTrue(entry.invulnerable());
        assertTrue(state.flags().paused());
        assertEquals(CoopSandboxControls.SpawnPoint.LINE, state.flags().spawnPointMode());
        assertEquals(1, state.counters().spawns());
        assertEquals(1, state.counters().hits());
    }

    @Test
    void theWholeR112SnapshotRoundTripsIncludingFlagsAndCounters() {
        CoopSandboxArena arena = arena();
        arena.setFrozen(arena.ships().get(1).id(), true, "guest", 5_000L);
        CoopSandboxState.Flags flags = new CoopSandboxState.Flags(false,
                CoopSandboxControls.TIME_QUARTER, CoopSandboxControls.SpawnPoint.CURSOR.id(), true);
        CoopSandboxDiagnostics diagnostics = new CoopSandboxDiagnostics();
        diagnostics.noteSpawn();
        diagnostics.notePresets(1);
        CoopSandboxState state = CoopSandboxState.of(arena, "ready", 12L, true, null, flags,
                diagnostics.counters());
        CoopSandboxState decoded = CoopSandboxState.decode(state.encode());
        assertNotNull(decoded);
        assertEquals(state.flags(), decoded.flags());
        assertEquals(state.counters(), decoded.counters());
        assertEquals(state.ships().size(), decoded.ships().size());
        assertTrue(decoded.byNetId(12).frozen());
        assertEquals(CoopSandboxControls.TIME_QUARTER, decoded.flags().timeMult());
        assertEquals(1, decoded.counters().presets());
    }

    @Test
    void anOldRowWithoutTheR112FieldsStillDecodes() {
        // The exact R11 shape: 9 fields on the S line, no flags on the header, no D line.
        String body = "SBXS1|arena-1|3|7|ready"
                + "\nS|11|wolf|wolf_Standard|Wolf #1|0|1|host|1"
                + "\nE|1|host: spawned Wolf #1";
        CoopSandboxState decoded = CoopSandboxState.decode(body);
        assertNotNull(decoded);
        assertEquals(1, decoded.ships().size());
        assertEquals(1f, decoded.byNetId(11).hpFraction());
        assertEquals(1f, decoded.byNetId(11).crFraction());
        assertFalse(decoded.byNetId(11).frozen());
        assertEquals(CoopSandboxState.Flags.NONE, decoded.flags());
        assertEquals(CoopSandboxDiagnostics.Counters.NONE, decoded.counters());
    }

    @Test
    void aHullWithNoEngineHandleReportsNotAliveRatherThanFullHull() {
        CoopSandboxArena arena = arena();
        CoopSandboxState state = CoopSandboxState.of(arena, "ready", 1L, true,
                id -> CoopSandboxState.HullStatus.MISSING, CoopSandboxState.Flags.NONE,
                CoopSandboxDiagnostics.Counters.NONE);
        assertNotNull(state.byNetId(11));
        assertFalse(state.byNetId(11).alive());
        assertEquals(0f, state.byNetId(11).hpFraction());
    }
}

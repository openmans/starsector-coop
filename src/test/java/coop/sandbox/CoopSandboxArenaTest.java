package coop.sandbox;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the arena roster, its protection of seated hulls and its counters. */
class CoopSandboxArenaTest {

    private static CoopSandboxArena arena() {
        return new CoopSandboxArena("arena-1", "host", "guest");
    }

    private static CoopSandboxShip add(CoopSandboxArena arena, String name, int team) {
        return arena.add("wolf", "wolf_Standard", name, team, true, "host", 1_000L);
    }

    /**
     * R11.3, live test: "корабли сразу улетают". A spawned hull is a target on a range: the default
     * must be no AI, so it stands where it was put until the player turns AI on.
     */
    @Test
    void aSpawnedHullStandsStillByDefault() {
        CoopSandboxArena arena = new CoopSandboxArena("arena-1", "host", "guest");
        CoopSandboxShip ship = arena.add("wolf", "wolf_Assault", "Target", CoopSandboxShip.TEAM_PLAYER,
                "player-a", 1000L);

        assertFalse(ship.aiEnabled(), "a fresh spawn must not patrol off the range");
        assertEquals(1, arena.stats().spawns());

        ship = arena.add("wolf", "wolf_Assault", "Awake", CoopSandboxShip.TEAM_PLAYER,
                true, "player-a", 2000L);
        assertTrue(ship.aiEnabled(), "the explicit form still allows an AI-driven hull");
    }

    @Test
    void addingAHullAssignsAnArenaIdAndCountsTheSpawn() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        assertEquals(1, ship.id());
        assertEquals(0, ship.netId());
        assertEquals(1, arena.stats().spawns());
        assertEquals(1, arena.stats().spawnsBy("host"));
        assertEquals(1, arena.size());
    }

    @Test
    void theStreamBindsItsNetIdToTheArenaIdentity() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        assertTrue(arena.bindNetId(ship.id(), 77));
        assertEquals(77, arena.findById(ship.id()).netId());
        assertEquals(ship.id(), arena.findByNetId(77).id());
        assertFalse(arena.bindNetId(999, 78));
        assertNull(arena.findByNetId(0));
    }

    @Test
    void aSeatedHullCannotBeRemovedOneByOne() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        arena.seat(ship.id(), "host", 2_000L);
        assertNull(arena.remove(ship.id(), "host", 3_000L));
        assertEquals(1, arena.size());
        assertEquals("host", arena.seatOf("host").seatPlayerId());
    }

    @Test
    void removeLastSkipsTheHullAwayFromTheSeat() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip first = add(arena, "Wolf #1", 0);
        CoopSandboxShip second = add(arena, "Wolf #2", 0);
        arena.seat(first.id(), "host", 2_000L);
        CoopSandboxShip removed = arena.removeLast("host", 3_000L);
        assertNotNull(removed);
        assertEquals(second.id(), removed.id());
        assertEquals(List.of(first.id()),
                arena.ships().stream().map(CoopSandboxShip::id).toList());
    }

    @Test
    void removeAllClearsTheUnseatedAndSaysHowManyWereLeft() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip flown = add(arena, "Wolf #1", 0);
        add(arena, "Wolf #2", 0);
        add(arena, "Hound", 1);
        arena.seat(flown.id(), "host", 2_000L);
        List<CoopSandboxShip> removed = arena.removeAll("guest", 3_000L);
        assertEquals(2, removed.size());
        assertEquals(1, arena.size());
        assertEquals(1, arena.seatedCount());
        assertFalse(arena.removeAll("guest", 4_000L).iterator().hasNext());
    }

    @Test
    void seatingAPlayerMovesTheSeatRatherThanAddingASecond() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip first = add(arena, "Wolf #1", 0);
        CoopSandboxShip second = add(arena, "Wolf #2", 0);
        arena.seat(first.id(), "guest", 2_000L);
        arena.seat(second.id(), "guest", 3_000L);
        assertEquals("", arena.findById(first.id()).seatPlayerId());
        assertEquals("guest", arena.findById(second.id()).seatPlayerId());
        assertEquals(second.id(), arena.seatOf("guest").id());
        assertEquals(2, arena.stats().seats());
    }

    @Test
    void releasingASeatLeavesTheHullUnflown() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        arena.seat(ship.id(), "guest", 2_000L);
        assertNotNull(arena.releaseSeat("guest", 3_000L));
        assertNull(arena.seatOf("guest"));
        assertNull(arena.releaseSeat("nobody", 4_000L));
    }

    @Test
    void theTeamFlipRefusesASeatedHullAndCountsOnesThatHappened() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        assertTrue(arena.setTeam(ship.id(), 1, "host", 2_000L).isEnemy());
        assertEquals(1, arena.stats().teamFlips());
        arena.seat(ship.id(), "host", 3_000L);
        assertNull(arena.setTeam(ship.id(), 0, "host", 4_000L));
        assertTrue(arena.findById(ship.id()).isEnemy());
    }

    @Test
    void theAiToggleRefusesASeatedHullAndIsIdempotent() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        assertNotNull(arena.setAi(ship.id(), false, "host", 2_000L));
        assertEquals(1, arena.stats().aiToggles());
        assertNotNull(arena.setAi(ship.id(), false, "host", 3_000L));
        assertEquals(1, arena.stats().aiToggles());
        arena.seat(ship.id(), "host", 4_000L);
        assertNull(arena.setAi(ship.id(), true, "host", 5_000L));
    }

    @Test
    void aRefitKeepsTheArenaIdAndNameButClearsTheNetId() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        arena.bindNetId(ship.id(), 12);
        CoopSandboxShip refit = arena.noteRefit(ship.id(), "wolf_Custom", "guest",
                "1 weapon", 2_000L);
        assertNotNull(refit);
        assertEquals(ship.id(), refit.id());
        assertEquals(0, refit.netId());
        assertEquals("wolf_Custom", refit.variantId());
        assertEquals("Wolf #1", refit.name());
        assertEquals(1, arena.stats().fits());
    }

    @Test
    void theEventLogIsOrderedAndCappedAtTheNewestLines() {
        CoopSandboxArena arena = arena();
        add(arena, "Wolf #1", 0);
        long seq = arena.lastEventSeq();
        assertTrue(seq > 0);
        add(arena, "Wolf #2", 0);
        List<CoopSandboxArena.Event> since = arena.eventsSince(seq);
        assertEquals(1, since.size());
        assertTrue(since.get(0).line().contains("Wolf #2"));
        for (int i = 0; i < CoopSandboxArena.MAX_EVENTS + 20; i++) {
            add(arena, "Filler " + i, 0);
        }
        assertEquals(CoopSandboxArena.MAX_EVENTS, arena.events().size());
    }

    @Test
    void clearForgetsEverything() {
        CoopSandboxArena arena = arena();
        add(arena, "Wolf #1", 0);
        arena.clear();
        assertTrue(arena.isEmpty());
        assertEquals(0, arena.stats().spawns());
        assertEquals(0L, arena.lastEventSeq());
        assertEquals(1, arena.add("wolf", "", "Wolf #1", 0, true, "host", 1L).id());
    }

    @Test
    void theSetupNamesTwoDifferentPilots() {
        assertTrue(arena().hasTwoPilots());
        assertFalse(new CoopSandboxArena("a", "host", "host").hasTwoPilots());
        assertFalse(new CoopSandboxArena("a", "", "guest").hasTwoPilots());
    }

    // ---- R11.2: freeze, invulnerability, the neutral side and scene lines -----------------------

    @Test
    void freezingAHullIsRefusedWhileItIsFlownAndRecordedOtherwise() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        CoopSandboxShip frozen = arena.setFrozen(ship.id(), true, "host", 2_000L);
        assertNotNull(frozen);
        assertTrue(frozen.frozen());
        assertTrue(arena.setFrozen(ship.id(), true, "host", 2_100L).frozen(), "idempotent");
        arena.seat(ship.id(), "guest", 2_200L);
        assertNull(arena.setFrozen(ship.id(), true, "host", 2_300L),
                "a flown hull cannot be frozen");
        CoopSandboxShip released = arena.setFrozen(ship.id(), false, "host", 2_400L);
        assertNotNull(released);
        assertFalse(released.frozen());
    }

    @Test
    void invulnerabilityAppliesEvenToAFlownHullAndSurvivesARefit() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        arena.seat(ship.id(), "host", 2_000L);
        CoopSandboxShip made = arena.setInvulnerable(ship.id(), true, "host", 2_100L);
        assertNotNull(made);
        assertTrue(made.invulnerable());
        CoopSandboxShip refit = arena.noteRefit(ship.id(), "wolf_Alt", "host", "vents 10", 2_200L);
        assertNotNull(refit);
        assertTrue(refit.invulnerable(), "the hull, not the fit, keeps the property");
    }

    @Test
    void theNeutralSideIsAThirdTeamTheRosterKeeps() {
        CoopSandboxArena arena = arena();
        CoopSandboxShip ship = add(arena, "Wolf #1", 0);
        CoopSandboxShip neutral = arena.setTeam(ship.id(), CoopSandboxShip.TEAM_NEUTRAL,
                "host", 2_000L);
        assertNotNull(neutral);
        assertEquals(CoopSandboxShip.TEAM_NEUTRAL, neutral.team());
        assertTrue(neutral.isNeutral());
        assertTrue(neutral.describe().contains("neutral"));
        CoopSandboxShip flipped = arena.setTeam(neutral.id(), CoopSandboxShip.TEAM_ENEMY,
                "host", 2_100L);
        assertNotNull(flipped);
        assertEquals(CoopSandboxShip.TEAM_ENEMY, flipped.team());
    }

    @Test
    void sceneAndPresetLinesReachTheFeedTail() {
        CoopSandboxArena arena = arena();
        add(arena, "Wolf #1", 0);
        arena.noteScene("guest", "paused the arena", 2_000L);
        arena.notePreset("guest", "placed the \"shield\" preset (3 hulls)", 2_100L);
        List<CoopSandboxArena.Event> events = arena.recentEvents(2);
        assertEquals(2, events.size());
        assertEquals(CoopSandboxArena.EventKind.SCENE, events.get(0).kind());
        assertEquals(CoopSandboxArena.EventKind.PRESET, events.get(1).kind());
        assertTrue(events.get(0).line().contains("paused"));
    }
}

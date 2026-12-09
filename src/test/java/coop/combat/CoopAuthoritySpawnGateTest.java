package coop.combat;

import coop.combat.CoopAuthoritySpawnGate.Admission;
import coop.combat.CoopAuthoritySpawnGate.Source;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The authority-side "one hull, one ship, one netId" gate, without an engine.
 *
 * <p>Each test pins one way the 0.5.2 deploy latch could be walked around: a hull deployed under a
 * second owner key, the latch reset while the engine still held the fleet, the owner stamp of a hull
 * changing once its client armed, and a fighter or station module that legitimately shares its
 * parent's member id. The gate has to refuse the first three and admit the fourth - from the same
 * record, on every path.
 */
class CoopAuthoritySpawnGateTest {

    private CoopAuthoritySpawnGate gate;

    @BeforeEach
    void setUp() {
        gate = new CoopAuthoritySpawnGate();
    }

    @Test
    void oneFleetMemberGetsExactlyOneNetId() {
        Admission first = gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        assertTrue(first.admitted());
        assertEquals(CoopAuthoritySpawnGate.Reason.NONE, first.reason());

        Admission second = gate.admit("m-1", 0, "hammerhead", 2, Source.DEPLOY, false, false);
        assertFalse(second.admitted(), "a second netId for one fleet member is the phantom fleet");
        assertEquals(CoopAuthoritySpawnGate.Reason.DUPLICATE_MEMBER, second.reason());
        assertEquals(1, second.liveNetId(), "the twin already streamed under netId 1");
        assertEquals(1, gate.admittedCount());
        assertEquals(1, gate.refusedCount());
        assertEquals(1, gate.uniqueMemberCount());
    }

    @Test
    void aSecondHullOfTheSameClassIsANewShip() {
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        Admission other = gate.admit("m-2", 0, "hammerhead", 2, Source.DEPLOY, false, false);
        assertTrue(other.admitted(), "two Hammerheads are two hulls, not a duplicate");
        assertEquals(2, gate.uniqueMemberCount());
        assertEquals(2, gate.liveCount(), "both hulls are live under their own member id");
    }

    @Test
    void aSecondOwnerKeyCannotAnnounceTheSameHull() {
        // The deploy paths disagree about the owner key: the retry falls back to the anonymous "",
        // the invitation passes the real player id. The gate keys by member id, so it does not care.
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        Admission viaOtherKey = gate.refusalFor("m-1", 0, "hammerhead", Source.HOTDEPLOY);
        assertNotNull(viaOtherKey, "the hull is in the fight whoever is asking");
        assertFalse(viaOtherKey.admitted());
        assertEquals(Source.HOTDEPLOY, viaOtherKey.source());
        assertEquals(1, viaOtherKey.liveNetId());
    }

    @Test
    void anOwnerStampChangeIsStillTheSameHull() {
        // Before a client arms, its hulls are stamped with no owner at all; afterwards with its id.
        // A key that included the owner would let the second pass spawn the hull again.
        gate.admit("m-1", 0, "hammerhead", 1, Source.SESSION, false, false);
        Admission afterArming = gate.admit("m-1", 0, "hammerhead", 2, Source.SESSION, false, false);
        assertFalse(afterArming.admitted());
    }

    @Test
    void fightersModulesAndUnnamedHullsAreExempt() {
        assertTrue(gate.admit("mem-carrier", 0, "condor", 1, Source.SESSION, false, false).admitted());
        assertTrue(gate.admit("mem-carrier", 0, "talon_wing", 2, Source.SESSION, true, false).admitted(),
                "a fighter wing shares its carrier's member id");
        assertTrue(gate.admit("mem-carrier", 0, "condor_module", 3, Source.SESSION, false, true).admitted(),
                "a station module shares its parent's member id");
        assertTrue(gate.admit("", 0, "hound", 4, Source.SESSION, false, false).admitted());
        assertTrue(gate.admit("", 0, "hound", 5, Source.SESSION, false, false).admitted(),
                "a hull the engine never bound to a member cannot be deduped");
        assertEquals(1, gate.uniqueMemberCount(), "only the non-exempt hull is keyed");
        assertEquals(0, gate.refusedCount());
    }

    @Test
    void aHullThatLeftTheEngineMayComeBack() {
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.noteRemoved(1);
        assertFalse(gate.isLive("m-1"));
        assertTrue(gate.admit("m-1", 0, "hammerhead", 2, Source.HOTDEPLOY, false, false).admitted(),
                "a reinforcement of a hull that is really gone is not a duplicate");
    }

    @Test
    void removingOneNetIdDoesNotForgetTheMemberInAnother() {
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.noteRemoved(99);
        assertTrue(gate.isLive("m-1"), "an unrelated removal must not clear the member");
        assertEquals(1, gate.liveNetId("m-1"));
    }

    @Test
    void theSpawnSourceIsAttributedToThePathThatProducedTheHull() {
        gate.expect("m-1", Source.DEPLOY);
        Admission deploy = gate.admit("m-1", 0, "hammerhead", 1, Source.SESSION, false, false);
        assertEquals(Source.DEPLOY, deploy.source(),
                "the hint wins over the caller's default: the deploy path named it");
        assertEquals(Source.SESSION,
                gate.sourceFor("m-1", 0L), "a hint is one-shot");

        assertEquals(Source.SESSION, gate.sourceFor("m-9", 500L),
                "outside a replay window a new hull is a plain session spawn");
        gate.noteResyncWindow(1_000L, 2_000L);
        assertEquals(Source.RESYNC, gate.sourceFor("m-9", 1_500L),
                "inside a replay window anything new is attributed to the resync");
        assertEquals(Source.RESYNC, gate.sourceFor("m-9", 2_500L));
        assertEquals(Source.SESSION, gate.sourceFor("m-9", 3_500L),
                "the window is bounded: after it, a hull is a plain session spawn");
    }

    @Test
    void theAuditLineNamesEveryPathAndTheRefusals() {
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.admit("m-2", 0, "mule", 2, Source.HOTDEPLOY, false, false);
        gate.admit("m-3", 0, "hound", 3, Source.SANDBOX, false, false);
        gate.admit("m-4", 0, "hound", 4, Source.RESYNC, false, false);
        gate.refusalFor("m-2", 0, "mule", Source.DEPLOY);

        String line = gate.auditLine();
        assertTrue(line.startsWith("Coop authority spawn audit: spawned=4"), line);
        assertTrue(line.contains("uniqueMembers=4"), line);
        assertTrue(line.contains("live=4"), line);
        assertTrue(line.contains("bySource={deploy=1 hotdeploy=1 session=0 resync=1 reinforce=0 sandbox=1}"), line);
        assertTrue(line.contains("refused=1"), line);
        assertTrue(line.contains("refusedBySource={deploy=1 hotdeploy=0 session=0 resync=0 reinforce=0 sandbox=0}"),
                line);
    }

    @Test
    void aRefusalIsReportedOncePerHullAndPath() {
        gate.admit("m-1", 0, "hammerhead", 7, Source.DEPLOY, false, false);

        Admission first = gate.admit("m-1", 0, "hammerhead", 8, Source.DEPLOY, false, false);
        assertTrue(first.firstReport(), "the first refusal is the one worth a log line");
        assertEquals("Coop spawn refused duplicate member=m-1 hull=hammerhead owner=1:1"
                + " source=deploy netId=7", first.refusalLine());

        Admission again = gate.admit("m-1", 0, "hammerhead", 9, Source.DEPLOY, false, false);
        assertFalse(again.firstReport(), "the retry loop must not repeat the line every second");

        Admission otherPath = gate.admit("m-1", 0, "hammerhead", 10, Source.HOTDEPLOY, false, false);
        assertTrue(otherPath.firstReport(),
                "a different path is a different story: it is what the audit's source split is for");
    }

    @Test
    void anOwnerStampedHullIsNamedByItsOwnerInTheRefusal() {
        gate.admit("m-1", 1, "hammerhead", 7, Source.DEPLOY, false, false);
        Admission refusal = gate.refusalFor("m-1", 1, "hammerhead", Source.DEPLOY);
        assertNotNull(refusal);
        assertTrue(refusal.refusalLine().contains("owner=1"), refusal.refusalLine());
    }

    @Test
    void noRefusalIsInventedForAHullTheBattleDoesNotHave() {
        assertNull(gate.refusalFor("m-1", 0, "hammerhead", Source.DEPLOY));
        assertNull(gate.refusalFor("", 0, "hammerhead", Source.DEPLOY),
                "an unnamed hull is never a duplicate");
        assertEquals(0, gate.refusedCount());
    }

    @Test
    void resetStartsTheNextBattleClean() {
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.expect("m-2", Source.DEPLOY);
        gate.noteResyncWindow(1_000L, 5_000L);
        gate.refusalFor("m-1", 0, "hammerhead", Source.DEPLOY);

        gate.reset();

        assertEquals(0, gate.admittedCount());
        assertEquals(0, gate.refusedCount());
        assertEquals(0, gate.liveCount());
        assertEquals(0, gate.uniqueMemberCount());
        assertEquals(Source.SESSION, gate.sourceFor("m-2", 1_500L),
                "a hint and the resync window die with the battle");
        assertTrue(gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false).admitted(),
                "the same hull in the next battle is a new ship");
        assertTrue(gate.refusalFor("m-2", 0, "mule", Source.DEPLOY) == null,
                "and the old fleet is not remembered against it");
    }

    // ---- R13: two battles on one machine --------------------------------------------------------

    @Test
    void twoBattlesKeepTheirOwnHullsAndCounters() {
        gate.beginBattle("arena");
        Admission arena = gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);

        gate.beginBattle("sim");
        Admission sim = gate.admit("m-1", 0, "hammerhead", 1, Source.SESSION, false, false);

        assertTrue(arena.admitted());
        assertTrue(sim.admitted(),
                "netId 1 of another battle is a different hull: a netId is unique only inside a battle");
        assertEquals(1, gate.admittedCount("arena"));
        assertEquals(1, gate.admittedCount("sim"));
        assertEquals(1, gate.liveCount("arena"));
        assertEquals(1, gate.liveCount("sim"));
        assertEquals(0, gate.refusedCount("arena"));
        assertEquals(0, gate.refusedCount("sim"));
        assertEquals(2, gate.battleCount(), "two live battles, two tables");
    }

    @Test
    void aRefusalInOneBattleIsInvisibleToTheOther() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        assertFalse(gate.admit("m-1", 0, "hammerhead", 2, Source.DEPLOY, false, false).admitted());
        assertEquals(1, gate.refusedCount("arena"));

        gate.beginBattle("sim");
        assertNull(gate.refusalFor("m-1", 0, "hammerhead", Source.HOTDEPLOY),
                "the arena's hull is not in this battle, so nothing is refused here");
        assertFalse(gate.isLive("m-1"));
        assertEquals(0, gate.refusedCount("sim"));
        assertEquals(1, gate.refusedCount("arena"), "the other battle's refusal count is untouched");
    }

    @Test
    void resetOfOneBattleLeavesTheOtherAlone() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.beginBattle("sim");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);

        gate.reset("arena");

        assertEquals(0, gate.admittedCount("arena"));
        assertEquals(0, gate.liveCount("arena"));
        assertEquals(0, gate.uniqueMemberCount("arena"));
        assertFalse(gate.isLive("arena", "m-1"));
        assertEquals(1, gate.admittedCount("sim"), "the battle that is still running keeps its counters");
        assertEquals(1, gate.liveCount("sim"));
        assertTrue(gate.isLive("sim", "m-1"));
    }

    @Test
    void theUnnamedResetClearsTheCurrentBattleOnly() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.beginBattle("sim");
        gate.admit("m-2", 0, "mule", 1, Source.DEPLOY, false, false);

        gate.reset();

        assertEquals(0, gate.liveCount("sim"), "the current battle is the one that restarts");
        assertFalse(gate.isLive("sim", "m-2"));
        assertEquals(1, gate.liveCount("arena"));
        assertTrue(gate.isLive("arena", "m-1"));
    }

    @Test
    void aHullSpawnedAgainInAnotherBattleIsNotADuplicate() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);

        gate.beginBattle("sim");
        Admission again = gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);

        assertTrue(again.admitted(), "the same fleet member may fight in two battles at once");
        assertEquals(CoopAuthoritySpawnGate.Reason.NONE, again.reason());
        assertEquals(0, gate.refusedCount("sim"));
        assertEquals(1, gate.uniqueMemberCount("sim"));
    }

    @Test
    void aNetIdIsUniqueOnlyInsideItsBattle() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.beginBattle("sim");
        gate.admit("m-2", 0, "mule", 1, Source.DEPLOY, false, false);

        gate.noteRemoved(1);  // the current battle is "sim"

        assertFalse(gate.isLive("sim", "m-2"), "the sim's netId 1 is the sim's hull");
        assertTrue(gate.isLive("arena", "m-1"), "the arena's netId 1 is a different ship and stays live");
    }

    @Test
    void theAuditLineIsPerBattle() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.refusalFor("m-1", 0, "hammerhead", Source.DEPLOY);
        gate.beginBattle("sim");
        gate.admit("m-9", 0, "hound", 1, Source.SESSION, false, false);

        String arena = gate.auditLine("arena");
        assertTrue(arena.contains("spawned=1"), arena);
        assertTrue(arena.contains("refused=1"), arena);
        assertTrue(arena.endsWith("battle=arena"), arena);

        String sim = gate.auditLine("sim");
        assertTrue(sim.contains("spawned=1"), sim);
        assertTrue(sim.contains("refused=0"), sim);
        assertTrue(sim.endsWith("battle=sim"), sim);

        assertTrue(gate.auditLine().endsWith("battle=sim"),
                "the unnamed form speaks about the current battle");
    }

    @Test
    void closingABattleReleasesItsRecord() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);
        gate.beginBattle("sim");
        gate.admit("m-2", 0, "mule", 2, Source.DEPLOY, false, false);

        gate.close("arena");

        assertEquals(1, gate.battleCount(), "a closed battle keeps no table: the map cannot grow forever");
        assertEquals(0, gate.liveCount("arena"));
        assertEquals(0, gate.admittedCount("arena"));
        assertEquals(1, gate.liveCount("sim"), "closing one battle does not touch the other");

        gate.beginBattle("arena");
        assertEquals(0, gate.liveCount("arena"), "re-opening the id is a new battle");
        assertTrue(gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false).admitted(),
                "and the old hull is announced from scratch");
        assertEquals(1, gate.admittedCount("arena"));
    }

    @Test
    void closingTheCurrentBattleLeavesNoCurrentBattle() {
        gate.beginBattle("arena");
        gate.admit("m-1", 0, "hammerhead", 1, Source.DEPLOY, false, false);

        gate.close("arena");

        assertEquals("", gate.currentBattleId());
        assertEquals(0, gate.battleCount());
        assertFalse(gate.isLive("m-1"));
        assertEquals(0, gate.refusedCount());
        assertTrue(gate.auditLine().endsWith("battle=<none>"),
                "an unnamed audit says it read no battle rather than inventing one");
    }
}

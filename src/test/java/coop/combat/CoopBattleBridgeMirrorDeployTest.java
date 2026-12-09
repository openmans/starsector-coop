package coop.combat;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.fleet.CoopMirrorTags;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The drop-in half of an allied battle: the partner's mirror fleet has to exist in the FIGHTING
 * side's simulation. {@code battle.join(mirror)} makes it part of the campaign battle and deploys
 * nothing, which is how the guest ended up streamed an arena with no hull and {@code pilots={}}.
 *
 * <p>Every claim here is about the idempotency rule: a hull that is already in
 * {@code engine.getShips()} is never spawned twice, and the member id is read the same way the
 * ownership match reads it ({@code getFleetMemberId()} first, the member object second).
 */
class CoopBattleBridgeMirrorDeployTest {

    private final List<ShipAPI> engineShips = new ArrayList<>();
    private final List<FleetMemberAPI> reserves = new ArrayList<>();
    private final List<String> spawnedMemberIds = new ArrayList<>();
    private final List<CampaignFleetAPI> locationFleets = new ArrayList<>();
    /** When true the engine lists a hull it cannot name, the shape that defeats the id check. */
    private boolean hideSpawnedShips;

    @BeforeEach
    void setUp() {
        CoopBattleBridge.clearPartnerMirrorFleet();
        CoopAuthoritySpawnGate.instance().reset();
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
        CoopBattleBridge.clearPartnerMirrorFleet();
        CoopAuthoritySpawnGate.instance().reset();
    }

    @Test
    void everyMissingMirrorHullIsDeployedOnceAndTheSecondCallSpawnsNothing() {
        noteMirror("guest-a", "m-1", "m-2");
        reserves.add(member("m-1"));
        reserves.add(member("m-2"));

        CombatEngineAPI engine = engine();

        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "both missing mirror hulls are spawned into this engine");
        assertEquals(List.of("m-1", "m-2"), spawnedMemberIds);
        assertEquals(2, engineShips.size());

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "a hull already in engine.getShips() is never spawned a second time");
        assertEquals(2, spawnedMemberIds.size());
    }

    @Test
    void onlyTheHullsThatAreAbsentAreSpawned() {
        noteMirror("guest-a", "m-1", "m-2");
        reserves.add(member("m-1"));
        reserves.add(member("m-2"));
        engineShips.add(shipWithMemberId("m-1"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(List.of("m-2"), spawnedMemberIds,
                "the hull the engine already lists is skipped by member id");
    }

    @Test
    void aHullThatOnlyKnowsItsMemberObjectStillCountsAsPresent() {
        noteMirror("guest-a", "m-1", "m-2");
        reserves.add(member("m-1"));
        reserves.add(member("m-2"));
        // No getFleetMemberId() answer - exactly the shape that made a deployed mirror invisible.
        engineShips.add(shipWithoutFleetMemberId("m-1"));

        CombatEngineAPI engine = engine();

        assertEquals(Set.of("m-2"), CoopBattleBridge.missingPartnerMirrorMemberIds(engine, "guest-a"),
                "the member object is the fallback id");
        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(List.of("m-2"), spawnedMemberIds);
    }

    @Test
    void theCampaignMirrorFleetIsTheSourceWhenTheReservesHaveNothing() {
        // The old hot-deploy path, kept: a mirror whose members never made it into the reserves is
        // still deployable from the campaign fleet in the current location.
        CampaignFleetAPI mirror = noteMirror("guest-a", "m-1", "m-2");
        locationFleets.add(mirror);
        installSector();

        CombatEngineAPI engine = engine();

        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(List.of("m-1", "m-2"), spawnedMemberIds);
    }

    @Test
    void aHullTheEngineCannotNameBackIsNotSpawnedAgain() {
        noteMirror("guest-a", "m-1");
        reserves.add(member("m-1"));
        hideSpawnedShips = true; // the engine lists the hull but cannot say which member it is

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "the deployed latch is what keeps an unreadable hull from being spawned every second");
        assertEquals(List.of("m-1"), spawnedMemberIds);
    }

    @Test
    void aMirrorWithNoSourceAnywhereSpawnsNothingAndDoesNotThrow() {
        noteMirror("guest-a", "m-1");

        CombatEngineAPI engine = engine();

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "no reserve and no campaign fleet: nothing can be spawned");
        assertTrue(spawnedMemberIds.isEmpty());
        assertEquals(Set.of("m-1"), CoopBattleBridge.missingPartnerMirrorMemberIds(engine, "guest-a"),
                "and the hull is still reported missing, so a later frame retries");
    }

    @Test
    void oneCallDeploysAtMostTheCapAndTheNextCallTakesTheRest() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < CoopBattleBridge.MAX_MIRROR_DEPLOY_PER_CALL + 2; i++) {
            ids.add("m-" + i);
            reserves.add(member("m-" + i));
        }
        noteMirror("guest-a", ids.toArray(new String[0]));

        CombatEngineAPI engine = engine();

        assertEquals(CoopBattleBridge.MAX_MIRROR_DEPLOY_PER_CALL,
                CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "the remainder is deployed by a later attempt, not lost");
        assertEquals(ids.size(), engineShips.size());
    }

    @Test
    void deployTargetsPreferTheSessionRosterThenTheRecordedMirrorsThenTheOneToOneSlot() {
        assertEquals(List.of(""), CoopBattleBridge.mirrorDeployTargets(Set.of()),
                "nothing recorded anywhere: ask the anonymous 1:1 slot");

        noteMirror("guest-a", "m-1");
        assertEquals(List.of("guest-a"), CoopBattleBridge.mirrorDeployTargets(Set.of()),
                "a pre-battle join that never armed live combat still has a named mirror");

        assertEquals(List.of("guest-b"), CoopBattleBridge.mirrorDeployTargets(Set.of("guest-b")),
                "the live-combat roster is the answer when it is not empty");
    }

    @Test
    void theDefaultModeLeavesThePartnersFreightersInTheCampaign() {
        // The bug this guards: the ally's whole campaign fleet used to be spawned, tankers and all,
        // and an AI-flown Atlas in the line is a free kill. Only the warship goes in now.
        noteMirror("guest-a", "warship-1", "freighter-1", "tanker-1");
        reserves.add(member("warship-1"));
        reserves.add(member("freighter-1", true));
        reserves.add(member("tanker-1", true));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT),
                "one warship in, two civilian hulls left at home");
        assertEquals(List.of("warship-1"), spawnedMemberIds);
    }

    @Test
    void theCivilianFilterDoesNotCostDeploymentsOnLaterCalls() {
        noteMirror("guest-a", "warship-1", "freighter-1");
        reserves.add(member("warship-1"));
        reserves.add(member("freighter-1", true));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                CoopAllyDeployFilter.Mode.COMBAT));
        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT),
                "a hull the filter took is latched, so the once-a-second retry spawns nothing");
        assertEquals(List.of("warship-1"), spawnedMemberIds);
    }

    @Test
    void theAllModeRestoresTheWholeFleetMinusMothballedHulls() {
        noteMirror("guest-a", "warship-1", "freighter-1", "mothballed-1");
        reserves.add(member("warship-1"));
        reserves.add(member("freighter-1", true));
        reserves.add(member("mothballed-1", false, true));

        CombatEngineAPI engine = engine();

        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                CoopAllyDeployFilter.Mode.ALL),
                "all sends the freighter too, but never a mothballed hull");
        assertEquals(List.of("warship-1", "freighter-1"), spawnedMemberIds);
    }

    @Test
    void theCampaignMirrorIsFilteredTheSameWayAsTheReserves() {
        // Same rule when the member objects come from the campaign scan instead of the reserves.
        CampaignFleetAPI mirror = fleet("guest-a",
                List.of(member("warship-1"), member("freighter-1", true)));
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", mirror);
        locationFleets.add(mirror);
        installSector();

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                CoopAllyDeployFilter.Mode.COMBAT));
        assertEquals(List.of("warship-1"), spawnedMemberIds);
    }

    // ---- 0.4.5: the guest chose one ship ---------------------------------------------------------

    @Test
    void oneShipScopeDeploysExactlyOneHullAndTheRetryCannotPromoteTheNext() {
        // The guest asked for its flagship only; the rest of the fleet must not trickle in on the
        // once-a-second retry that still sees those hulls as "missing".
        noteMirror("guest-a", "w-1", "w-2", "w-3");
        reserves.add(member("w-1"));
        reserves.add(member("w-2"));
        reserves.add(member("w-3"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-2"),
                "the guest named w-2 as its flagship: exactly that one hull");
        assertEquals(List.of("w-2"), spawnedMemberIds);

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-2"),
                "the rest of the fleet is deliberately left behind, not deployed one per second");
        assertEquals(List.of("w-2"), spawnedMemberIds);
    }

    @Test
    void oneShipScopeWithoutAFlagshipSuppliesTheFirstWarship() {
        noteMirror("guest-a", "freighter-1", "w-1", "w-2");
        reserves.add(member("freighter-1", true));
        reserves.add(member("w-1"));
        reserves.add(member("w-2"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, ""));
        assertEquals(List.of("w-1"), spawnedMemberIds,
                "no hint and no flagship flag: the first hull that may fight, never the freighter");
    }

    @Test
    void aHintNamingACivilianHullStillSendsAWarship() {
        noteMirror("guest-a", "freighter-1", "w-1");
        reserves.add(member("freighter-1", true));
        reserves.add(member("w-1"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "freighter-1"));
        assertEquals(List.of("w-1"), spawnedMemberIds,
                "a stale or wrong hint must not put a freighter into the line");
    }

    @Test
    void aMothballedFlagshipIsNeverTheOneShip() {
        noteMirror("guest-a", "flagship-mothballed", "w-1");
        reserves.add(member("flagship-mothballed", false, true, true));
        reserves.add(member("w-1"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "flagship-mothballed"));
        assertEquals(List.of("w-1"), spawnedMemberIds,
                "a mothballed hull cannot be deployed even when it is the named flagship");
    }

    @Test
    void wholeFleetScopeStillDeploysEveryoneDeployable() {
        noteMirror("guest-a", "w-1", "w-2");
        reserves.add(member("w-1"));
        reserves.add(member("w-2"));

        CombatEngineAPI engine = engine();

        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, ""));
        assertEquals(List.of("w-1", "w-2"), spawnedMemberIds);
    }

    @Test
    void theDeployRequestLatchIsReadByTheProductionEntryPoint() {
        noteMirror("guest-a", "w-1", "w-2");
        reserves.add(member("w-1"));
        reserves.add(member("w-2"));
        CoopBattleBridge.notePartnerDeployRequest("guest-a",
                CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-1");

        CombatEngineAPI engine = engine();

        assertEquals(CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY,
                CoopBattleBridge.deployScopeFor("guest-a"));
        assertEquals("w-1", CoopBattleBridge.deployFlagshipHullFor("guest-a"));
        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(List.of("w-1"), spawnedMemberIds);
    }

    @Test
    void aClearForgetsTheDeployRequestWithTheMirror() {
        noteMirror("guest-a", "w-1");
        CoopBattleBridge.notePartnerDeployRequest("guest-a",
                CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-1");

        CoopBattleBridge.clearPartnerMirrorFleet("guest-a");

        assertEquals(CoopAllyDeployFilter.ShipScope.WHOLE_FLEET,
                CoopBattleBridge.deployScopeFor("guest-a"),
                "a departed guest's one-ship request must not outlive its mirror");
        assertEquals("", CoopBattleBridge.deployFlagshipHullFor("guest-a"));
    }

    // ---- 0.5.2: the fleet must not be deployed twice ---------------------------------------------

    @Test
    void aMirrorRebuiltUnderNewMemberIdsIsNotDeployedASecondTime() {
        // The player's report: joining a live battle with the whole fleet, the fleet could be
        // "called" again and every hull appeared twice. CoopFleetMirror.rebuildRoster recreates each
        // member, so the mirror comes back with new ids while the engine still reports the old ones:
        // both halves of the old member-id check go blind at the same time.
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", fleet("guest-a",
                List.of(memberOfHull("m-1", "hammerhead"), memberOfHull("m-2", "mule"))));
        reserves.add(memberOfHull("m-1", "hammerhead"));
        reserves.add(memberOfHull("m-2", "mule"));

        CombatEngineAPI engine = engine();

        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        assertEquals(List.of("m-1", "m-2"), spawnedMemberIds);

        // Same two hulls, brand new ids (a roster rebuild between two deploy passes).
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", fleet("guest-a",
                List.of(memberOfHull("n-1", "hammerhead"), memberOfHull("n-2", "mule"))));
        reserves.clear();
        reserves.add(memberOfHull("n-1", "hammerhead"));
        reserves.add(memberOfHull("n-2", "mule"));

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "the rebuilt roster describes the fleet this battle already has: nothing is spawned");
        assertEquals(List.of("m-1", "m-2"), spawnedMemberIds,
                "one hull, one ship: no second copy under a rebuilt member id");
    }

    @Test
    void aSecondPassCannotDeployAHullWhoseMemberIdChanged() {
        // Same story one layer down, with the engine unable to name its own ships: the per-hull
        // count is what still refuses the rebuilt id.
        CoopBattleBridge.notePartnerMirrorFleet("guest-a",
                fleet("guest-a", List.of(memberOfHull("m-1", "hammerhead"))));
        reserves.add(memberOfHull("m-1", "hammerhead"));
        hideSpawnedShips = true;

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));
        CoopBattleBridge.notePartnerMirrorFleet("guest-a",
                fleet("guest-a", List.of(memberOfHull("n-1", "hammerhead"))));
        reserves.clear();
        reserves.add(memberOfHull("n-1", "hammerhead"));

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "an unreadable engine plus a rebuilt id is exactly the hole this closes");
        assertEquals(List.of("m-1"), spawnedMemberIds);
    }

    @Test
    void aHullTheAuthorityAlreadyStreamsIsNotDeployedAgainAfterTheLatchWasReset() {
        // The 0.5.2 report: the fleet came back a second time even though the deploy guard knew it.
        // The guard is reset by every begin/end edge (and keyed per owner), so it forgets a fleet the
        // engine still holds; the spawn gate is fed by the authority's own discovery and does not.
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", fleet("guest-a",
                List.of(memberOfHull("m-1", "hammerhead"), memberOfHull("m-2", "mule"))));
        reserves.add(memberOfHull("m-1", "hammerhead"));
        reserves.add(memberOfHull("m-2", "mule"));

        CombatEngineAPI engine = engine();

        assertEquals(2, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"));

        // What the authority did next: it streamed both hulls, so its gate has them under netIds.
        CoopAuthoritySpawnGate gate = CoopAuthoritySpawnGate.instance();
        gate.admit("m-1", 0, "hammerhead", 1, CoopAuthoritySpawnGate.Source.SESSION, false, false);
        gate.admit("m-2", 0, "mule", 2, CoopAuthoritySpawnGate.Source.SESSION, false, false);

        // A begin/end edge resets the deploy latch, and the engine stops naming its own hulls - the
        // two conditions that used to spawn the whole mirror again.
        CoopBattleBridge.resetMirrorDeployLatch();
        hideSpawnedShips = true;

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a"),
                "the battle already streams these fleet members: no second copy");
        assertEquals(List.of("m-1", "m-2"), spawnedMemberIds,
                "one hull, one ship, one netId - across a latch reset");
        assertEquals(2, gate.refusedCount(), "and each refusal is booked against the deploy path");
    }

    @Test
    void theHotDeployRetryNamesItsOwnPathInTheAudit() {
        CoopBattleBridge.notePartnerMirrorFleet("guest-a",
                fleet("guest-a", List.of(memberOfHull("m-1", "hammerhead"))));
        reserves.add(memberOfHull("m-1", "hammerhead"));

        CombatEngineAPI engine = engine();
        CoopAuthoritySpawnGate gate = CoopAuthoritySpawnGate.instance();
        gate.admit("m-1", 0, "hammerhead", 1, CoopAuthoritySpawnGate.Source.SESSION, false, false);
        CoopBattleBridge.resetMirrorDeployLatch();

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                CoopAuthoritySpawnGate.Source.HOTDEPLOY));
        String audit = gate.auditLine();
        assertTrue(audit.contains("refusedBySource={deploy=0 hotdeploy=1 session=0 resync=0 reinforce=0 sandbox=0}"),
                audit);
    }

    @Test
    void oneInvitationJoinsABattleOnce() {
        assertTrue(CoopBattleBridge.noteDeployOfferJoined("guest-a", "ally-offer-1"),
                "the first reply to an invitation joins it");
        assertFalse(CoopBattleBridge.noteDeployOfferJoined("guest-a", "ally-offer-1"),
                "a repeat of the same invitation joins nothing");
        assertTrue(CoopBattleBridge.noteDeployOfferJoined("guest-a", "ally-offer-2"),
                "a fresh invitation is a fresh join");
        assertTrue(CoopBattleBridge.noteDeployOfferJoined("guest-b", "ally-offer-1"),
                "the latch is per player");
        assertTrue(CoopBattleBridge.hasDeployOfferJoined("guest-a", "ally-offer-1"));

        CoopBattleBridge.clearPartnerMirrorFleet();
        assertTrue(CoopBattleBridge.noteDeployOfferJoined("guest-a", "ally-offer-1"),
                "the next battle starts with no answered invitations");
        assertTrue(CoopBattleBridge.noteDeployOfferJoined("guest-a", ""),
                "an unnamed offer is never evidence of a repeat");
        assertFalse(CoopBattleBridge.hasDeployOfferJoined("guest-a", ""));
    }

    // ---- R12: reinforcement of a one-ship join ---------------------------------------------------

    @Test
    void reinforcementDeploysTheHullTheOneShipScopeLatchedAway() {
        noteMirror("guest-a", "w-1", "w-2", "w-3");
        reserves.add(member("w-1"));
        reserves.add(member("w-2"));
        reserves.add(member("w-3"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-1"));
        assertEquals(List.of("w-1"), spawnedMemberIds);

        CoopReinforcement.Result first = CoopBattleBridge.reinforcePartnerMirrorMember(
                engine, "battle-1", "guest-a", "w-2", "");
        assertTrue(first.granted(), "the player asked for w-2: it must not stay latched at home");
        assertEquals(CoopReinforcement.State.GRANTED, first.state());
        assertEquals(List.of("w-1", "w-2"), spawnedMemberIds);

        CoopReinforcement.Result repeat = CoopBattleBridge.reinforcePartnerMirrorMember(
                engine, "battle-1", "guest-a", "w-2", "");
        assertEquals(CoopReinforcement.State.ALREADY_PRESENT, repeat.state(),
                "one hull, one ship: a second request spawns nothing");
        assertEquals(List.of("w-1", "w-2"), spawnedMemberIds);

        assertEquals(0, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                        CoopAllyDeployFilter.Mode.COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-1"),
                "the retry neither re-spawns w-2 nor promotes w-3");
        assertEquals(List.of("w-1", "w-2"), spawnedMemberIds);
    }

    @Test
    void reinforcementResolvesARebuiltRosterByHullId() {
        // Every mirror rebuild hands the same hulls new member ids; a request written before it
        // names an id this roster does not hold, and the hull id is what still finds the ship.
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", fleet("guest-a",
                List.of(memberOfHull("m-1", "hammerhead"), memberOfHull("m-2", "enforcer"))));
        reserves.add(memberOfHull("m-1", "hammerhead"));
        reserves.add(memberOfHull("m-2", "enforcer"));

        CombatEngineAPI engine = engine();

        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                CoopAllyDeployFilter.Mode.COMBAT,
                CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "m-1"));

        CoopReinforcement.Result result = CoopBattleBridge.reinforcePartnerMirrorMember(
                engine, "battle-1", "guest-a", "pre-rebuild-id", "enforcer");

        assertTrue(result.granted());
        assertEquals("m-2", result.memberId(), "the resolved member is what the caller logs and streams");
        assertEquals(List.of("m-1", "m-2"), spawnedMemberIds);
    }

    @Test
    void reinforcementRefusesHullsThatAreNotTheMirrorsToSend() {
        noteMirror("guest-a", "w-1", "freighter-1", "mothballed-1");
        reserves.add(member("w-1"));
        reserves.add(member("freighter-1", true));
        reserves.add(member("mothballed-1", false, true));

        CombatEngineAPI engine = engine();

        assertEquals(CoopReinforcement.Reason.UNKNOWN_MEMBER,
                CoopBattleBridge.reinforcePartnerMirrorMember(engine, "battle-1", "guest-a",
                        "ghost", "ghost-hull").reason(),
                "a member the mirror never had is refused by name");
        assertEquals(CoopReinforcement.Reason.CIVILIAN,
                CoopBattleBridge.reinforcePartnerMirrorMember(engine, "battle-1", "guest-a",
                        "freighter-1", "mule").reason(),
                "a freighter stays home under the default mode");
        assertEquals(CoopReinforcement.Reason.MOTHBALLED,
                CoopBattleBridge.reinforcePartnerMirrorMember(engine, "battle-1", "guest-a",
                        "mothballed-1", "atlas").reason());
        assertTrue(spawnedMemberIds.isEmpty(), "a refusal spawns nothing");
    }

    @Test
    void reinforcementOfAnUnrecordedMirrorOrWithoutAnEngineIsRefused() {
        assertEquals(CoopReinforcement.Reason.NOT_IN_MIRROR,
                CoopBattleBridge.reinforcePartnerMirrorMember(engine(), "battle-1", "guest-a",
                        "m-1", "hammerhead").reason(),
                "no mirror recorded for this player: nothing can be resolved");

        noteMirror("guest-a", "m-1");
        reserves.add(member("m-1"));
        assertEquals(CoopReinforcement.Reason.NO_BATTLE,
                CoopBattleBridge.reinforcePartnerMirrorMember(null, "battle-1", "guest-a",
                        "m-1", "hammerhead").reason());
    }

    @Test
    void reinforcementStopsAtThePerBattleCap() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < CoopBattleBridge.MAX_MIRROR_DEPLOY_PER_CALL + 2; i++) {
            ids.add("w-" + i);
            reserves.add(member("w-" + i));
        }
        noteMirror("guest-a", ids.toArray(new String[0]));
        CombatEngineAPI engine = engine();
        assertEquals(1, CoopBattleBridge.deployPartnerMirrorIfMissing(engine, "guest-a",
                CoopAllyDeployFilter.Mode.COMBAT,
                CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "w-0"));

        for (int i = 1; i <= CoopReinforcement.MAX_PER_BATTLE; i++) {
            assertTrue(CoopBattleBridge.reinforcePartnerMirrorMember(engine, "battle-1", "guest-a",
                    "w-" + i, "").granted(), "hull " + i + " fits the cap");
        }
        CoopReinforcement.Result over = CoopBattleBridge.reinforcePartnerMirrorMember(
                engine, "battle-1", "guest-a", "w-11", "");
        assertEquals(CoopReinforcement.State.REFUSED, over.state());
        assertEquals(CoopReinforcement.Reason.LIMIT_REACHED, over.reason());
        assertEquals(1 + CoopReinforcement.MAX_PER_BATTLE, spawnedMemberIds.size());
    }

    // ---- fixtures -------------------------------------------------------------------------------

    /** A member proxy that also names its hull: what the per-hull deploy count is kept by. */
    private static FleetMemberAPI memberOfHull(String id, String hullId) {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopBattleBridgeMirrorDeployTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "getHullId" -> hullId;
                    case "isMothballed", "isCivilian", "isFlagship" -> false;
                    case "toString" -> "member:" + id + "/" + hullId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }


    /** Records one mirror fleet's membership the way the pump does, and returns the fleet proxy. */
    private CampaignFleetAPI noteMirror(String playerId, String... memberIds) {
        List<FleetMemberAPI> members = new ArrayList<>();
        for (String id : memberIds) {
            members.add(member(id));
        }
        CampaignFleetAPI fleet = fleet(playerId, members);
        CoopBattleBridge.notePartnerMirrorFleet(playerId, fleet);
        return fleet;
    }

    private void installSector() {
        Object location = Proxy.newProxyInstance(
                LocationAPI.class.getClassLoader(),
                new Class<?>[]{LocationAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleets" -> new ArrayList<>(locationFleets);
                    case "getName" -> "Corvus";
                    case "toString" -> "location";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        CampaignFleetAPI player = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContainingLocation" -> location;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "toString" -> "player";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        SectorAPI sector = (SectorAPI) Proxy.newProxyInstance(
                SectorAPI.class.getClassLoader(),
                new Class<?>[]{SectorAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayerFleet" -> player;
                    case "toString" -> "sector";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        Global.setSector(sector);
    }

    private static CampaignFleetAPI fleet(String playerId, List<FleetMemberAPI> members) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(CoopMirrorTags.PLAYER_MIRROR_TAG, Boolean.TRUE);
        values.put(CoopMirrorTags.PLAYER_MIRROR_OWNER_ID, playerId);
        MemoryAPI memory = (MemoryAPI) Proxy.newProxyInstance(
                MemoryAPI.class.getClassLoader(),
                new Class<?>[]{MemoryAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBoolean" -> Boolean.TRUE.equals(values.get((String) args[0]));
                    case "getString" -> (String) values.get((String) args[0]);
                    case "get" -> values.get((String) args[0]);
                    case "contains" -> values.containsKey((String) args[0]);
                    case "toString" -> "memory";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        FleetDataAPI data = (FleetDataAPI) Proxy.newProxyInstance(
                FleetDataAPI.class.getClassLoader(),
                new Class<?>[]{FleetDataAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMembersListCopy" -> List.copyOf(members);
                    case "toString" -> "fleetData";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> memory;
                    case "getFleetData" -> data;
                    case "getName" -> "Mirror " + playerId;
                    case "getLocation" -> new Vector2f(800f, 0f);
                    case "toString" -> "mirror:" + playerId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private static FleetMemberAPI member(String id) {
        return member(id, false, false, false);
    }

    /** A member proxy; {@code civilian} is the hull class the deploy filter looks at. */
    private static FleetMemberAPI member(String id, boolean civilian) {
        return member(id, civilian, false, false);
    }

    private static FleetMemberAPI member(String id, boolean civilian, boolean mothballed) {
        return member(id, civilian, mothballed, false);
    }

    private static FleetMemberAPI member(String id, boolean civilian, boolean mothballed,
                                         boolean flagship) {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopBattleBridgeMirrorDeployTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "isMothballed" -> mothballed;
                    case "isCivilian" -> civilian;
                    case "isFlagship" -> flagship;
                    case "toString" -> "member:" + id;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private ShipAPI shipWithMemberId(String id) {
        return ship(id, null);
    }

    private ShipAPI shipWithoutFleetMemberId(String memberId) {
        return ship(null, member(memberId));
    }

    /** A hull proxy: {@code fleetMemberId} null models getFleetMemberId() returning null. */
    private static ShipAPI ship(String fleetMemberId, FleetMemberAPI member) {
        return (ShipAPI) Proxy.newProxyInstance(
                CoopBattleBridgeMirrorDeployTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetMemberId" -> fleetMemberId;
                    case "getFleetMember" -> member;
                    case "isAlive" -> true;
                    case "isHulk" -> false;
                    case "toString" -> "ship:" + (fleetMemberId != null ? fleetMemberId : member);
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** The engine, its side-0 fleet manager and the spawn seam the bridge writes through. */
    private CombatEngineAPI engine() {
        CombatFleetManagerAPI fm = (CombatFleetManagerAPI) Proxy.newProxyInstance(
                CombatEngineAPI.class.getClassLoader(),
                new Class<?>[]{CombatFleetManagerAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getReservesCopy" -> List.copyOf(reserves);
                    case "spawnFleetMember" -> {
                        FleetMemberAPI member = (FleetMemberAPI) args[0];
                        String id = member.getId();
                        spawnedMemberIds.add(id);
                        ShipAPI spawned = ship(id, member);
                        engineShips.add(spawned);
                        yield spawned;
                    }
                    case "getDeployedCopyDFM" -> List.of();
                    case "toString" -> "fleetManager";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CombatEngineAPI.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getShips" -> hideSpawnedShips && !engineShips.isEmpty()
                            ? List.of(ship(null, null)) : List.copyOf(engineShips);
                    case "getFleetManager" -> fm;
                    case "getMapHeight" -> 14_000f;
                    case "getMapWidth" -> 18_000f;
                    case "toString" -> "engine";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}

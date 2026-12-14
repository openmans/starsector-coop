package coop.combat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reinforcement rule, headless: which hull a press offers, which hull a request resolves to,
 * and what the authority's latch does with it.
 *
 * <p>No engine, no sector, no clock: {@link CoopReinforcement} takes flags in and returns values, so
 * every branch below is the real branch the battle runs.
 */
class CoopReinforcementTest {

    private static CoopReinforcement.Candidate hull(String memberId, String hullId, boolean live,
                                                    boolean dead, boolean mothballed,
                                                    boolean civilian) {
        return new CoopReinforcement.Candidate(memberId, hullId, false, mothballed, civilian,
                live, dead);
    }

    // ---- which hull a press offers ---------------------------------------------------------------

    @Test
    void theNextHullSkipsEverythingThatCannotJoin() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", true, false, false, false),   // already in the fight
                hull("m-2", "mule", false, false, false, true),         // civilian in COMBAT mode
                hull("m-3", "condor", false, true, false, false),       // destroyed
                hull("m-4", "atlas", false, false, true, false),        // mothballed
                hull("m-5", "enforcer", false, false, false, false));   // the answer

        assertEquals("m-5", CoopReinforcement.next(roster,
                CoopAllyDeployFilter.Mode.COMBAT, Set.of()).memberId());
    }

    @Test
    void aHullWhoseVerdictIsStillInFlightIsNotOfferedAgain() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", false, false, false, false),
                hull("m-2", "enforcer", false, false, false, false));

        assertEquals("m-2", CoopReinforcement.next(roster, CoopAllyDeployFilter.Mode.COMBAT,
                Set.of("m-1")).memberId());
    }

    @Test
    void allModeLetsACivilianHullBeSentAndAnEmptyFleetOffersNothing() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "mule", false, false, false, true));

        assertEquals("m-1", CoopReinforcement.next(roster, CoopAllyDeployFilter.Mode.ALL,
                Set.of()).memberId());
        assertNull(CoopReinforcement.next(List.of(), CoopAllyDeployFilter.Mode.COMBAT, Set.of()),
                "nothing to send is a refusal, not an exception");
        assertNull(CoopReinforcement.next(roster, CoopAllyDeployFilter.Mode.COMBAT, Set.of()),
                "the only hull is a civilian and the mode keeps civilians home");
    }

    // ---- which hull a request resolves to --------------------------------------------------------

    @Test
    void aMemberIdWinsAndAHullIdIsTheRebuildFallback() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("new-1", "hammerhead", false, false, false, false),
                hull("new-2", "enforcer", false, false, false, false));

        assertEquals("new-1", CoopReinforcement.resolve("new-1", "enforcer", roster).memberId(),
                "the exact member is the identity even when the hull hint disagrees");
        assertEquals("new-2", CoopReinforcement.resolve("rebuilt-id", "enforcer", roster).memberId(),
                "a rebuilt roster hands the same hull a new id: the hull id still lands");
        assertNull(CoopReinforcement.resolve("rebuilt-id", "unknown-hull", roster));
        assertNull(CoopReinforcement.resolve("", "", roster));
    }

    // ---- local hulls and id spaces --------------------------------------------------------------

    @Test
    void aHullIdFallbackPrefersADeployableSiblingOverALiveOne() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", true, false, false, false),
                hull("m-2", "hammerhead", false, false, false, false));

        assertEquals("m-2", CoopReinforcement.resolve("rebuilt", "hammerhead", roster).memberId(),
                "with two Hammerheads the live one must not swallow the request for the second");
    }

    @Test
    void aLocalHullWhoseMemberIdIsNotInTheCampaignFleetResolvesByHullId() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("camp-shirt", "apogee", true, false, false, false),
                hull("camp-2", "hammerhead", false, false, false, false));

        CoopReinforcement.Candidate local = CoopReinforcement.resolveLocalDeploy(
                "arena-projected-77", "hammerhead", roster, CoopAllyDeployFilter.Mode.COMBAT,
                java.util.Set.of());

        assertEquals("camp-2", local.memberId(),
                "the arena's projected member id is not a campaign id; the hull class is the bridge");
        assertEquals("hammerhead", local.hullId());
    }

    @Test
    void aLocalArenaMarkerFallsBackToTheNextDeployableCampaignHull() {
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("camp-1", "apogee", true, false, false, false),
                hull("camp-2", "hammerhead", false, false, false, false));

        CoopReinforcement.Candidate local = CoopReinforcement.resolveLocalDeploy(
                "arena-marker", "hound", roster, CoopAllyDeployFilter.Mode.COMBAT,
                java.util.Set.of());

        assertEquals("camp-2", local.memberId(),
                "a marker the player did not own still becomes a real reinforcement they do own");
        assertNull(CoopReinforcement.resolveLocalDeploy("arena-marker", "hound", List.of(),
                CoopAllyDeployFilter.Mode.COMBAT, java.util.Set.of()),
                "an empty roster has nothing to ask for");
    }

    @Test
    void aCampaignHullIsLiveWhenTheStreamNamesItsShipNameOrItsIdWasSettled() {
        List<CoopReinforcement.LiveHull> live = List.of(
                new CoopReinforcement.LiveHull("mirror-engine-id-9", "apogee", "ISS Laika"));

        assertTrue(CoopReinforcement.isCampaignHullLive("campaign-id-1", "apogee", "ISS Laika",
                live, java.util.Set.of()),
                "mirror ids differ from campaign ids; the ship name closes the gap");
        assertTrue(CoopReinforcement.isCampaignHullLive("campaign-id-1", "apogee", "ISS Laika",
                List.of(), java.util.Set.of("campaign-id-1")),
                "a settled verdict marks the campaign hull itself");
        assertTrue(CoopReinforcement.isCampaignHullLive("mirror-engine-id-9", "apogee", "",
                live, java.util.Set.of()));
        assertFalse(CoopReinforcement.isCampaignHullLive("campaign-id-2", "hammerhead",
                "ISS Other", live, java.util.Set.of()),
                "a different hull and name is not live");
    }

    // ---- the authority's latch ------------------------------------------------------------------

    @Test
    void theFirstRequestIsGrantedAndASecondOneForTheSameHullIsNot() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", false, false, false, false));

        CoopReinforcement.Result first = latch.admit("battle-1", "guest-a", "m-1", "hammerhead",
                roster, CoopAllyDeployFilter.Mode.COMBAT);
        assertTrue(first.granted());
        assertEquals(CoopReinforcement.State.GRANTED, first.state());
        assertEquals("m-1", first.memberId());
        assertTrue(latch.wasGranted("battle-1", "guest-a", "m-1"));

        CoopReinforcement.Result repeat = latch.admit("battle-1", "guest-a", "m-1", "hammerhead",
                roster, CoopAllyDeployFilter.Mode.COMBAT);
        assertEquals(CoopReinforcement.State.ALREADY_PRESENT, repeat.state());
        assertEquals(CoopReinforcement.Reason.ALREADY_REQUESTED, repeat.reason(),
                "a reliable resend is absorbed, not spawned twice");
        assertEquals(1, latch.grantedCount("battle-1", "guest-a"));
    }

    @Test
    void aHullAlreadyLiveIsAlreadyPresent() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", true, false, false, false));

        CoopReinforcement.Result result = latch.admit("battle-1", "guest-a", "m-1", "hammerhead",
                roster, CoopAllyDeployFilter.Mode.COMBAT);

        assertEquals(CoopReinforcement.State.ALREADY_PRESENT, result.state());
        assertEquals(CoopReinforcement.Reason.ALREADY_PRESENT, result.reason());
        assertEquals(0, latch.grantedCount("battle-1", "guest-a"),
                "an already-present hull costs no cap");
    }

    @Test
    void deadMothballedAndCivilianHullsAreRefusedWithTheirOwnReason() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();

        assertEquals(CoopReinforcement.Reason.HULL_DEAD, latch.admit("b", "g", "m-1", "h",
                List.of(hull("m-1", "h", false, true, false, false)),
                CoopAllyDeployFilter.Mode.COMBAT).reason());
        assertEquals(CoopReinforcement.Reason.MOTHBALLED, latch.admit("b", "g", "m-1", "h",
                List.of(hull("m-1", "h", false, false, true, false)),
                CoopAllyDeployFilter.Mode.COMBAT).reason());
        assertEquals(CoopReinforcement.Reason.CIVILIAN, latch.admit("b", "g", "m-1", "h",
                List.of(hull("m-1", "h", false, false, false, true)),
                CoopAllyDeployFilter.Mode.COMBAT).reason());
        assertEquals(CoopReinforcement.State.GRANTED, latch.admit("b", "g", "m-1", "h",
                List.of(hull("m-1", "h", false, false, false, true)),
                CoopAllyDeployFilter.Mode.ALL).state(),
                "all mode is the one mode that may send a civilian hull");
    }

    @Test
    void unknownMemberAndNotInMirrorAreToldApart() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", false, false, false, false));

        assertEquals(CoopReinforcement.Reason.UNKNOWN_MEMBER, latch.admit("b", "g", "ghost", "h",
                roster, CoopAllyDeployFilter.Mode.COMBAT).reason());
        assertEquals(CoopReinforcement.Reason.NOT_IN_MIRROR, latch.admit("b", "g", "m-1", "other",
                List.of(), CoopAllyDeployFilter.Mode.COMBAT).reason(),
                "an empty mirror is not the same answer as a wrong member");
    }

    @Test
    void aRequestWithoutABattleIsRefusedAndTheCapIsTenPerBattlePerPlayer() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = new java.util.ArrayList<>();
        for (int i = 0; i < CoopReinforcement.MAX_PER_BATTLE + 1; i++) {
            roster.add(hull("m-" + i, "hull-" + i, false, false, false, false));
        }

        assertEquals(CoopReinforcement.Reason.NO_BATTLE, latch.admit("", "g", "m-0", "hull-0",
                roster, CoopAllyDeployFilter.Mode.COMBAT).reason());

        for (int i = 0; i < CoopReinforcement.MAX_PER_BATTLE; i++) {
            assertTrue(latch.admit("battle-1", "g", "m-" + i, "hull-" + i, roster,
                    CoopAllyDeployFilter.Mode.COMBAT).granted(), "hull " + i + " fits the cap");
        }
        CoopReinforcement.Result eleventh = latch.admit("battle-1", "g", "m-10", "hull-10", roster,
                CoopAllyDeployFilter.Mode.COMBAT);
        assertFalse(eleventh.granted());
        assertEquals(CoopReinforcement.Reason.LIMIT_REACHED, eleventh.reason());
        assertEquals(10, latch.grantedCount("battle-1", "g"));
        // Another player's cap is their own, and another battle starts from nothing.
        assertTrue(latch.admit("battle-1", "guest-b", "m-10", "hull-10", roster,
                CoopAllyDeployFilter.Mode.COMBAT).granted());
        assertTrue(latch.admit("battle-2", "g", "m-10", "hull-10", roster,
                CoopAllyDeployFilter.Mode.COMBAT).granted());
    }

    @Test
    void forgettingAFailedSpawnLetsThePlayerTryAgain() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", false, false, false, false));

        assertTrue(latch.admit("b", "g", "m-1", "hammerhead", roster,
                CoopAllyDeployFilter.Mode.COMBAT).granted());
        latch.forget("b", "g", "m-1");

        assertFalse(latch.wasGranted("b", "g", "m-1"));
        assertTrue(latch.admit("b", "g", "m-1", "hammerhead", roster,
                CoopAllyDeployFilter.Mode.COMBAT).granted());
    }

    @Test
    void aResetForgetsEveryBattle() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", false, false, false, false));

        latch.admit("b", "g", "m-1", "hammerhead", roster, CoopAllyDeployFilter.Mode.COMBAT);
        latch.reset();

        assertEquals(0, latch.grantedCount("b", "g"));
        assertEquals(Set.of(), latch.grantedMembers("b", "g"));
    }

    // ---- the wire -------------------------------------------------------------------------------

    @Test
    void aRequestRoundTripsAndEscapedFieldsSurvive() {
        CoopReinforcement.Request request = CoopReinforcement.Request.requested(
                "battle|1", "member\\1", "hammerhead");

        CoopReinforcement.Request decoded = CoopReinforcement.Request.decode(request.encode());

        assertNotNull(decoded);
        assertEquals(CoopReinforcement.State.REQUESTED, decoded.state());
        assertEquals("member\\1", decoded.memberId());
        assertEquals("hammerhead", decoded.hullId());
        assertEquals("battle|1", decoded.battleId());
    }

    @Test
    void aVerdictRoundTripsWithItsReason() {
        CoopReinforcement.Result result = CoopReinforcement.Result.refused(
                CoopReinforcement.Reason.LIMIT_REACHED, "m-1", "hammerhead");

        CoopReinforcement.Request decoded = CoopReinforcement.Request.decode(
                result.toRequest("b-1").encode());

        assertNotNull(decoded);
        assertEquals(CoopReinforcement.State.REFUSED, decoded.state());
        assertEquals(CoopReinforcement.Reason.LIMIT_REACHED, decoded.reason());
    }

    @Test
    void garbageAndOtherBuildsFramesDecodeToNull() {
        assertNull(CoopReinforcement.Request.decode(null));
        assertNull(CoopReinforcement.Request.decode(""));
        assertNull(CoopReinforcement.Request.decode("PVP1|O|battle"));
        assertNull(CoopReinforcement.Request.decode("R1|granted"));
        assertNull(CoopReinforcement.Request.decode("R2|requested|none|m|h|b"),
                "another protocol version is not this build's request");
        assertNull(CoopReinforcement.Request.decode("R1|maybe|none|m|h|b"),
                "an unknown state is dropped rather than acted on half-read");
    }

    @Test
    void theDiagnosticLineHasTheFixedGrepShape() {
        assertEquals(
                "Coop reinforcement: client requests member=m-1 hull=hammerhead battle=b-1"
                        + " state=requested reason=none",
                CoopReinforcement.diagnosticLine("m-1", "hammerhead", "b-1",
                        CoopReinforcement.State.REQUESTED, CoopReinforcement.Reason.NONE));
        assertEquals(
                "Coop reinforcement: client requests member=<unknown> hull=<unknown>"
                        + " battle=<unknown> state=refused reason=not-in-mirror",
                CoopReinforcement.diagnosticLine("", "", "",
                        CoopReinforcement.State.REFUSED, CoopReinforcement.Reason.NOT_IN_MIRROR));
    }

    @Test
    void refusedAlreadyPresentIsAnAlreadyPresentVerdict() {
        assertEquals(CoopReinforcement.State.ALREADY_PRESENT,
                CoopReinforcement.Result.refused(CoopReinforcement.Reason.ALREADY_PRESENT,
                        "m-1", "h").state());
        assertEquals(CoopReinforcement.State.REFUSED,
                CoopReinforcement.Result.refused(CoopReinforcement.Reason.HULL_DEAD,
                        "m-1", "h").state());
    }

    @Test
    void theGrantedMembersViewIsASnapshot() {
        CoopReinforcement.Latch latch = new CoopReinforcement.Latch();
        List<CoopReinforcement.Candidate> roster = List.of(
                hull("m-1", "hammerhead", false, false, false, false),
                hull("m-2", "enforcer", false, false, false, false));

        latch.admit("b", "g", "m-1", "hammerhead", roster, CoopAllyDeployFilter.Mode.COMBAT);
        latch.admit("b", "g", "m-2", "enforcer", roster, CoopAllyDeployFilter.Mode.COMBAT);

        assertEquals(new LinkedHashSet<>(List.of("m-1", "m-2")), latch.grantedMembers("b", "g"));
    }
}

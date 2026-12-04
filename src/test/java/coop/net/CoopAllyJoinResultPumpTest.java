package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.CoopAllyReinforceCoordinator;
import coop.combat.CoopBattleBridge;
import coop.combat.live.CoopStarsector3DGuard;
import coop.fleet.CoopMirrorTags;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.vector.Vector2f;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The pump ring around the drop-in fix:
 *
 * <ul>
 *   <li>every refusal of an accepted invitation answers the guest with an {@code ALLY_JOIN_RESULT}
 *       instead of returning in silence, and the success path says how many ships are in the fight;</li>
 *   <li>a {@code JOIN_AI} reply arms the guest as an arena observer;</li>
 *   <li>the authority combat frame puts the partner's mirror hulls into its own engine, at most
 *       once a second, and stops as soon as nothing is missing.</li>
 * </ul>
 */
class CoopAllyJoinResultPumpTest {

    private static final String OFFER = "ally-offer-9-1000";

    private final Map<CampaignFleetAPI, Mirror> mirrorsByProxy = new IdentityHashMap<>();
    private final List<CampaignFleetAPI> locationFleets = new ArrayList<>();
    private final List<String> feed = new ArrayList<>();
    private RecordingNetService service;

    @BeforeEach
    void setUp() {
        CoopBattleBridge.clearPartnerMirrorFleet();
        coop.ui.CoopHudNotice.clear();
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
        CoopBattleBridge.clearPartnerMirrorFleet();
        coop.ui.CoopSessionIntelFeed.uninstall();
        coop.ui.CoopHudNotice.clear();
    }

    // ---- the fighting side always answers ---------------------------------------------------------

    @Test
    void aBattleThatIsAlreadyOverIsAnsweredWithNoBattle() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(null); // the local player is in no battle any more

        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI));

        CoopAllyReinforceCoordinator.JoinResult result = onlyResult();
        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.NO_BATTLE, result.outcome());
        assertEquals(OFFER, result.offerId());
        assertTrue(result.detail().contains("no battle"),
                "the detail says why: " + result.detail());
        assertEquals(List.of("guest-a"), service.sendToTargets,
                "the answer is unicast to the player who asked");
        assertTrue(feed.stream().anyMatch(line -> line.contains("already over")),
                "the host is told too: " + feed);
    }

    @Test
    void aMissingMirrorIsAnsweredWithNoMirror() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(battle());
        // No mirror fleet at all in this location.

        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI));

        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.NO_MIRROR, onlyResult().outcome());
        assertTrue(feed.stream().anyMatch(line -> line.contains("not in this system")), feed.toString());
    }

    @Test
    void aMirrorTheBattleRefusesIsAnsweredWithJoinFailed() {
        CoopNetPump pump = pump(hostWithGuests(1));
        BattleAPI battle = battle();
        installSector(battle);
        Mirror mirror = mirror("guest-a", 800f, "a-1");
        mirror.battle = battle(); // engaged in somebody else's fight
        locationFleets.add(mirror.proxy);

        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI));

        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.JOIN_FAILED, onlyResult().outcome());
        assertEquals(0, mirror.joins);
    }

    @Test
    void anAcceptedAiJoinIsAnsweredJoinedAndArmsTheGuestAsAnObserver() {
        CoopNetPump pump = pump(hostWithGuests(1));
        BattleAPI battle = battle();
        installSector(battle);
        Mirror mirror = mirror("guest-a", 800f, "a-1", "a-2", "a-3");
        locationFleets.add(mirror.proxy);

        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI));

        CoopAllyReinforceCoordinator.JoinResult result = onlyResult();
        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.JOINED, result.outcome());
        assertEquals("3", result.detail(), "the guest's line needs the ship count as a number");
        assertEquals(battle, mirror.battle);
        assertEquals(1, mirror.joins);
        assertEquals(java.util.Set.of("a-1", "a-2", "a-3"),
                CoopBattleBridge.partnerMirrorMemberIds("guest-a"));
        // JOIN_AI: the fleet fights as an AI ally and the guest watches from a seat-less arena.
        assertTrue(pump.liveCombatClientsForTest().contains("guest-a"),
                "the observer must be on the live roster or it will never get an INIT");
        assertTrue(pump.liveCombatObserversForTest().contains("guest-a"),
                "the observer must be marked so the authority never seats it");
    }

    /**
     * R7.0: when the fuse says the battle is a 3D one and live piloting is off, the answer is its
     * own outcome - not JOIN_FAILED, which would blame the fleet - and the mirror is never pulled
     * into the battle. The feed says why, in the player's language.
     */
    @Test
    void aThreeDBattleRefusesLivePilotingBeforeTouchingTheMirror() {
        CoopNetPump pump = pump(hostWithGuests(1));
        BattleAPI battle = battle();
        installSector(battle);
        Mirror mirror = mirror("guest-a", 800f, "a-1");
        locationFleets.add(mirror.proxy);

        CoopStarsector3DGuard.forceDecisionForTests(
                CoopStarsector3DGuard.Decision.LIVE_PILOTING_BLOCKED);
        try {
            pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                    CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT));
        } finally {
            CoopStarsector3DGuard.clearForcedDecisionForTests();
        }

        CoopAllyReinforceCoordinator.JoinResult result = onlyResult();
        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.LIVE_3D_UNAVAILABLE,
                result.outcome());
        assertTrue(result.detail().contains("3D"), result.detail());
        assertEquals(0, mirror.joins, "a 3D battle must not take the mirror fleet");
        assertTrue(feed.stream().anyMatch(line -> line.contains("3D-бой")
                        || line.contains("3D battle")),
                "the host's own feed carries the sentence: " + feed);
    }

    @Test
    void aOneShipJoinIsAnsweredOneAndDeploysOnlyThatHull() {
        // The complaint: the guest asked for one ship and the whole fleet arrived. The reply now
        // carries the choice, the answer names 1, and the authority frame spawns exactly that hull.
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(battle());
        Mirror mirror = mirror("guest-a", 800f, "a-1", "a-2", "a-3");
        locationFleets.add(mirror.proxy);

        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI,
                coop.combat.CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "a-2"));

        CoopAllyReinforceCoordinator.JoinResult result = onlyResult();
        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.JOINED, result.outcome());
        assertEquals("1", result.detail(), "one ship means one, not the fleet's size");
        assertEquals(coop.combat.CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY,
                CoopBattleBridge.deployScopeFor("guest-a"));

        DeployEngine engine = new DeployEngine();
        assertEquals(1, pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_000L));
        assertEquals(List.of("a-2"), engine.spawned,
                "the guest's flagship hull, and nothing else");
        assertEquals(0, pump.ensurePartnerMirrorsSpawned(engine.proxy, 2_000L),
                "the rest of the fleet must not trickle in on the retry");
        assertEquals(List.of("a-2"), engine.spawned);
    }

    @Test
    void anOldPeerReplyStillDeploysTheWholeFleet() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(battle());
        Mirror mirror = mirror("guest-a", 800f, "a-1", "a-2");
        locationFleets.add(mirror.proxy);

        // The three-argument reply is the pre-0.4.5 wire shape: no scope field at all.
        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI));

        assertEquals("2", onlyResult().detail(), "unchanged behaviour: the whole deployable fleet");
        assertEquals(coop.combat.CoopAllyDeployFilter.ShipScope.WHOLE_FLEET,
                CoopBattleBridge.deployScopeFor("guest-a"));

        DeployEngine engine = new DeployEngine();
        assertEquals(2, pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_000L));
        assertEquals(List.of("a-1", "a-2"), engine.spawned);
    }

    @Test
    void aDeclineIsAnsweredToo() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(battle());

        pump.handleAllyJoinReply(replyFrom("guest-a", OFFER,
                CoopAllyReinforceCoordinator.JoinChoice.DECLINE));

        assertEquals(CoopAllyReinforceCoordinator.JoinOutcome.DECLINED, onlyResult().outcome());
    }

    // ---- the guest side of the answer --------------------------------------------------------------

    @Test
    void theGuestIsToldTheBattleIsOverAndLosesThePrompt() {
        CoopNetPump pump = pump(guestSession());
        installSector(null);
        CoopMessages.Message result = resultMessage(
                new CoopAllyReinforceCoordinator.JoinResult(OFFER,
                        CoopAllyReinforceCoordinator.JoinOutcome.NO_BATTLE,
                        "no battle is running on this side any more"), "host-player");
        pump.noteLastAllyJoinOfferForTest(OFFER);

        pump.handleAllyJoinResult(result);

        assertTrue(feed.stream().anyMatch(line -> line.contains("already over")),
                "the guest's 'joining ...' line is replaced by the truth: " + feed);
    }

    @Test
    void theGuestSeesTheShipCountOnAJoinedResult() {
        CoopNetPump pump = pump(guestSession());
        installSector(null);
        pump.noteLastAllyJoinOfferForTest(OFFER);

        pump.handleAllyJoinResult(resultMessage(
                new CoopAllyReinforceCoordinator.JoinResult(OFFER,
                        CoopAllyReinforceCoordinator.JoinOutcome.JOINED, "5"), "host-player"));

        assertTrue(feed.stream().anyMatch(line -> line.contains("5")),
                "the fleet-in-battle line carries the count: " + feed);
    }

    /** R7.0: the guest prints the same 3D sentence the host's feed carried, not a fleet failure. */
    @Test
    void theGuestSeesTheThreeDLineWhenTheHostRefusedLivePiloting() {
        CoopNetPump pump = pump(guestSession());
        installSector(null);
        pump.noteLastAllyJoinOfferForTest(OFFER);

        pump.handleAllyJoinResult(resultMessage(
                new CoopAllyReinforceCoordinator.JoinResult(OFFER,
                        CoopAllyReinforceCoordinator.JoinOutcome.LIVE_3D_UNAVAILABLE,
                        CoopStarsector3DGuard.blockedDetail()), "host-player"));

        assertTrue(feed.stream().anyMatch(line -> line.contains("3D-бой")
                        || line.contains("3D battle")),
                "the guest is told why live piloting was refused: " + feed);
        assertTrue(feed.stream().noneMatch(line -> line.contains("could not join")),
                "the fleet is fine; a 3D refusal must not read as a fleet failure: " + feed);
    }

    @Test
    void aResultForAnOlderOfferDoesNotTouchTheCurrentLine() {
        CoopNetPump pump = pump(guestSession());
        installSector(null);
        pump.noteLastAllyJoinOfferForTest(OFFER);

        pump.handleAllyJoinResult(resultMessage(
                new CoopAllyReinforceCoordinator.JoinResult("ally-offer-1-1",
                        CoopAllyReinforceCoordinator.JoinOutcome.JOINED, "5"), "host-player"));

        assertTrue(feed.isEmpty(),
                "a verdict on a battle that is over must not rewrite this one: " + feed);
    }

    // ---- the authority combat frame puts the mirror in the engine ----------------------------------

    @Test
    void theAuthorityFrameDeploysTheMirrorOnceAndThenStops() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(null);
        Mirror mirror = mirror("guest-a", 800f, "a-1", "a-2");
        locationFleets.add(mirror.proxy);
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", mirror.proxy);
        DeployEngine engine = new DeployEngine();

        assertEquals(2, pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_000L));
        assertEquals(List.of("a-1", "a-2"), engine.spawned);

        assertEquals(0, pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_500L),
                "nothing is missing any more");
        assertEquals(2, engine.spawned.size(), "and nothing is spawned a second time");
    }

    @Test
    void theDeployAttemptIsThrottledToOnceASecond() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(null);
        Mirror mirror = mirror("guest-a", 800f, "a-1");
        locationFleets.add(mirror.proxy);
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", mirror.proxy);
        DeployEngine engine = new DeployEngine();
        engine.refuseSpawns = true; // the hull never appears, so every frame still wants it

        pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_000L);
        assertEquals(1, engine.attempts, "first frame: one attempt");

        pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_200L);
        pump.ensurePartnerMirrorsSpawned(engine.proxy, 1_900L);
        assertEquals(1, engine.attempts, "not once a frame: three frames inside one second");

        pump.ensurePartnerMirrorsSpawned(engine.proxy, 2_100L);
        assertEquals(2, engine.attempts, "a second later the retry is allowed");
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private CoopNetPump pump(coop.session.CoopSessionState session) {
        service = new RecordingNetService(session.localPlayerId().equals("host-player")
                ? CoopConnectionRole.HOST : CoopConnectionRole.GUEST);
        return new CoopNetPump(service, session, () -> 1000L);
    }

    private static coop.session.CoopSessionState hostWithGuests(int guests) {
        coop.session.CoopSessionState session = new coop.session.CoopSessionState(
                TestSessions.sequencedIds("lobby-a", "host-player", "session-a"));
        session.setMaxGuests(3);
        session.startHost("Host");
        for (int i = 0; i < guests; i++) {
            session.hostAcceptGuest(new coop.session.CoopPlayerInfo("guest-" + (char) ('a' + i),
                    "Guest " + (char) ('A' + i)));
        }
        session.hostAcceptHandshake();
        session.recordSeedLock(TestSessions.SEED, "seed-a", "fingerprint-a");
        session.releaseLobby();
        return session;
    }

    private static coop.session.CoopSessionState guestSession() {
        coop.session.CoopSessionState session = TestSessions.activeGuestSession();
        session.releaseLobby();
        return session;
    }

    private CoopAllyReinforceCoordinator.JoinResult onlyResult() {
        List<CoopMessages.Message> results = service.sent.stream()
                .filter(m -> m.type() == CoopMessages.Type.ALLY_JOIN_RESULT).toList();
        assertEquals(1, results.size(), "exactly one answer per reply: " + service.sent);
        CoopAllyReinforceCoordinator.JoinResult decoded =
                CoopAllyReinforceCoordinator.decodeResult(CoopMessages.parseBody(results.get(0)));
        assertNotNull(decoded);
        return decoded;
    }

    private static CoopMessages.Message replyFrom(String playerId, String offerId,
                                                  CoopAllyReinforceCoordinator.JoinChoice choice) {
        return CoopMessages.allyJoinReply("session-a", 1L, 1000L,
                        CoopAllyReinforceCoordinator.encodeReply(
                                new CoopAllyReinforceCoordinator.JoinReply(offerId, playerId, choice)))
                .withSenderId(playerId);
    }

    private static CoopMessages.Message replyFrom(String playerId, String offerId,
                                                  CoopAllyReinforceCoordinator.JoinChoice choice,
                                                  coop.combat.CoopAllyDeployFilter.ShipScope scope,
                                                  String flagshipHullId) {
        return CoopMessages.allyJoinReply("session-a", 1L, 1000L,
                        CoopAllyReinforceCoordinator.encodeReply(
                                new CoopAllyReinforceCoordinator.JoinReply(
                                        offerId, playerId, choice, scope, flagshipHullId)))
                .withSenderId(playerId);
    }

    private static CoopMessages.Message resultMessage(CoopAllyReinforceCoordinator.JoinResult result,
                                                      String senderId) {
        return CoopMessages.allyJoinResult("session-a", 2L, 1100L,
                CoopAllyReinforceCoordinator.encodeResult(result)).withSenderId(senderId);
    }

    private static CoopMessages.Message offerMessage(String recipient) {
        return CoopMessages.allyJoinOffer("session-a", 3L, 1000L,
                        CoopAllyReinforceCoordinator.encodeOffer(
                                new CoopAllyReinforceCoordinator.JoinOffer("offer-1", "host-player",
                                        "Host", "Pirates", 700, 1000L, recipient)))
                .withSenderId("host-player");
    }

    /** A sector whose player is in {@code battle} (or in none) with this location's mirrors. */
    private void installSector(BattleAPI battle) {
        Object location = Proxy.newProxyInstance(
                LocationAPI.class.getClassLoader(),
                new Class<?>[]{LocationAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleets" -> new ArrayList<>(locationFleets);
                    case "getName" -> "Corvus";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "locationProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        CampaignUIAPI ui = (CampaignUIAPI) Proxy.newProxyInstance(
                CampaignUIAPI.class.getClassLoader(),
                new Class<?>[]{CampaignUIAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "addMessage" -> {
                        if (args != null && args.length > 0) {
                            feed.add(String.valueOf(args[0]));
                        }
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "campaignUiProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        CampaignFleetAPI player = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBattle" -> battle;
                    case "getContainingLocation" -> location;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "playerFleetProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        SectorAPI sector = (SectorAPI) Proxy.newProxyInstance(
                SectorAPI.class.getClassLoader(),
                new Class<?>[]{SectorAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayerFleet" -> player;
                    case "getCampaignUI" -> ui;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "sectorProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        Global.setSector(sector);
    }

    private BattleAPI battle() {
        return (BattleAPI) Proxy.newProxyInstance(
                BattleAPI.class.getClassLoader(),
                new Class<?>[]{BattleAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "join" -> {
                        Mirror joined = mirrorsByProxy.get((CampaignFleetAPI) args[0]);
                        if (joined != null) {
                            joined.battle = (BattleAPI) proxy;
                            joined.joins++;
                        }
                        yield Boolean.TRUE;
                    }
                    case "getNonPlayerSide" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "battleProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private Mirror mirror(String playerId, float distanceSu, String... memberIds) {
        Mirror mirror = new Mirror(playerId, memberIds, new Vector2f(distanceSu, 0f));
        Map<String, Object> memoryValues = new LinkedHashMap<>();
        memoryValues.put(CoopMirrorTags.PLAYER_MIRROR_TAG, Boolean.TRUE);
        memoryValues.put(CoopMirrorTags.PLAYER_MIRROR_OWNER_ID, playerId);
        MemoryAPI memory = (MemoryAPI) Proxy.newProxyInstance(
                MemoryAPI.class.getClassLoader(),
                new Class<?>[]{MemoryAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBoolean" -> Boolean.TRUE.equals(memoryValues.get((String) args[0]));
                    case "getString" -> (String) memoryValues.get((String) args[0]);
                    case "get" -> memoryValues.get((String) args[0]);
                    case "contains" -> memoryValues.containsKey((String) args[0]);
                    case "set" -> {
                        memoryValues.put((String) args[0], args[1]);
                        yield null;
                    }
                    case "unset" -> {
                        memoryValues.remove((String) args[0]);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "memoryProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        List<FleetMemberAPI> members = new ArrayList<>();
        for (String memberId : memberIds) {
            members.add((FleetMemberAPI) Proxy.newProxyInstance(
                    FleetMemberAPI.class.getClassLoader(),
                    new Class<?>[]{FleetMemberAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getId" -> memberId;
                        case "getHullId" -> memberId;
                        case "isMothballed" -> false;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "toString" -> "member:" + memberId;
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    }));
        }
        FleetDataAPI data = (FleetDataAPI) Proxy.newProxyInstance(
                FleetDataAPI.class.getClassLoader(),
                new Class<?>[]{FleetDataAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMembersListCopy" -> List.copyOf(members);
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "fleetDataProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        CampaignFleetAPI proxy = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (handler, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> memory;
                    case "getFleetData" -> data;
                    case "getBattle" -> mirror.battle;
                    case "getLocation" -> mirror.location;
                    case "getName" -> "Mirror " + playerId;
                    case "hashCode" -> System.identityHashCode(handler);
                    case "equals" -> handler == args[0];
                    case "toString" -> "mirrorProxy:" + playerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        mirror.proxy = proxy;
        mirrorsByProxy.put(proxy, mirror);
        return mirror;
    }

    private static final class Mirror {
        final String playerId;
        final List<String> memberIds;
        final Vector2f location;
        BattleAPI battle;
        int joins;
        CampaignFleetAPI proxy;

        Mirror(String playerId, String[] memberIds, Vector2f location) {
            this.playerId = playerId;
            this.memberIds = List.of(memberIds);
            this.location = location;
        }
    }

    /**
     * An engine whose side-0 fleet manager accepts spawns and, unless told to refuse them, makes
     * each spawned hull visible through {@code engine.getShips()} (which is what stops the retry).
     */
    private static final class DeployEngine {
        final List<ShipAPI> ships = new ArrayList<>();
        final List<String> spawned = new ArrayList<>();
        int attempts;
        boolean refuseSpawns;
        final CombatEngineAPI proxy;

        DeployEngine() {
            CombatFleetManagerAPI fm = (CombatFleetManagerAPI) Proxy.newProxyInstance(
                    CombatEngineAPI.class.getClassLoader(),
                    new Class<?>[]{CombatFleetManagerAPI.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getReservesCopy" -> List.of();
                        case "spawnFleetMember" -> {
                            attempts++;
                            if (refuseSpawns) {
                                yield null;
                            }
                            FleetMemberAPI member = (FleetMemberAPI) args[0];
                            String id = member.getId();
                            spawned.add(id);
                            ShipAPI ship = (ShipAPI) Proxy.newProxyInstance(
                                    CombatEngineAPI.class.getClassLoader(),
                                    new Class<?>[]{ShipAPI.class},
                                    (shipProxy, shipMethod, shipArgs) -> switch (shipMethod.getName()) {
                                        case "getFleetMemberId" -> id;
                                        case "getFleetMember" -> member;
                                        case "hashCode" -> System.identityHashCode(shipProxy);
                                        case "equals" -> shipProxy == shipArgs[0];
                                        case "toString" -> "ship:" + id;
                                        default -> ProxyDefaults.defaultValue(
                                                shipMethod.getReturnType());
                                    });
                            ships.add(ship);
                            yield ship;
                        }
                        case "getDeployedCopyDFM" -> List.of();
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        case "toString" -> "fleetManager";
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    });
            proxy = (CombatEngineAPI) Proxy.newProxyInstance(
                    CombatEngineAPI.class.getClassLoader(),
                    new Class<?>[]{CombatEngineAPI.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getShips" -> List.copyOf(ships);
                        case "getFleetManager" -> fm;
                        case "getMapHeight" -> 14_000f;
                        case "getMapWidth" -> 18_000f;
                        case "hashCode" -> System.identityHashCode(self);
                        case "equals" -> self == args[0];
                        case "toString" -> "engine";
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    });
        }
    }
}

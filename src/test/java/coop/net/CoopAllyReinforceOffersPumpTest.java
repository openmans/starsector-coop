package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.combat.CoopAllyReinforceCoordinator;
import coop.combat.CoopBattleBridge;
import coop.fleet.CoopMirrorTags;
import coop.session.CoopPlayerInfo;
import coop.session.CoopSessionState;
import coop.testing.ApiProxies;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5-2 M3 pump wiring: every mirror fleet gets its own addressed invitation, the per-player
 * throttle leaves the next guest alone, and the reply path joins the replier's OWN mirror.
 */
class CoopAllyReinforceOffersPumpTest {

    private final Map<CampaignFleetAPI, Mirror> mirrorsByProxy = new IdentityHashMap<>();
    private final List<CampaignFleetAPI> locationFleets = new ArrayList<>();
    private final List<String> feed = new ArrayList<>();
    private RecordingNetService service;

    @BeforeEach
    void setUp() {
        Global.setSettings(ApiProxies.whiteSettings());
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

    @Test
    void everyMirrorFleetInRangeGetsItsOwnAddressedOffer() {
        CoopNetPump pump = pump(hostWithGuests(2));
        installSector();
        Mirror a = mirror("guest-a", 800f, "a-1");
        Mirror b = mirror("guest-b", 1200f, "b-1");
        Mirror far = mirror("guest-c", 20_000f, "c-1");
        locationFleets.add(a.proxy);
        locationFleets.add(b.proxy);
        locationFleets.add(far.proxy);

        pump.tickAllyReinforce();

        List<CoopMessages.Message> offers = ofType(CoopMessages.Type.ALLY_JOIN_OFFER);
        assertEquals(2, offers.size(), "one offer per mirror in range");
        assertEquals(List.of("guest-a", "guest-b"), service.sendToTargets,
                "each offer is unicast to the fleet's owner");
        assertEquals("guest-a", offerOf(offers.get(0)).recipientPlayerId());
        assertEquals("guest-b", offerOf(offers.get(1)).recipientPlayerId());
        assertEquals(List.of(), feed.stream().filter(line -> line.contains("guest-c")).toList());
    }

    @Test
    void aPlayerAlreadyOfferedDoesNotGagTheNextOne() {
        CoopNetPump pump = pump(hostWithGuests(2));
        installSector();
        Mirror a = mirror("guest-a", 800f, "a-1");
        locationFleets.add(a.proxy);

        pump.tickAllyReinforce();
        assertEquals(List.of("guest-a"), service.sendToTargets);

        // The second guest's mirror arrives a tick later. A per-battle-only gate would have already
        // closed the scan; the per-player gate must let guest-b through and skip guest-a.
        Mirror b = mirror("guest-b", 900f, "b-1");
        locationFleets.add(b.proxy);
        pump.tickAllyReinforce();

        assertEquals(List.of("guest-a", "guest-b"), service.sendToTargets);
        assertEquals(2, ofType(CoopMessages.Type.ALLY_JOIN_OFFER).size(),
                "guest-a is not invited twice for the same battle");
    }

    @Test
    void aOneToOneSessionKeepsTheOldBroadcastOffer() {
        CoopNetPump pump = pump(hostWithOneGuest());
        installSector();
        Mirror partner = mirror("guest-player", 800f, "p-1");
        locationFleets.add(partner.proxy);

        pump.tickAllyReinforce();

        List<CoopMessages.Message> offers = ofType(CoopMessages.Type.ALLY_JOIN_OFFER);
        assertEquals(1, offers.size());
        assertEquals("", offerOf(offers.get(0)).recipientPlayerId(),
                "the pre-R5 broadcast body has no recipient");
        assertTrue(service.sendToTargets.isEmpty(),
                "a 1:1 offer goes out through send(), not sendTo()");
    }

    @Test
    void theSecondGuestsReplyJoinsItsOwnMirrorNotTheFirstGuests() {
        CoopNetPump pump = pump(hostWithGuests(2));
        BattleAPI battle = battle();
        installSector(battle);
        Mirror a = mirror("guest-a", 800f, "a-1");
        Mirror b = mirror("guest-b", 900f, "b-1");
        a.battle = battle; // guest-a joined first
        locationFleets.add(a.proxy);
        locationFleets.add(b.proxy);

        CoopAllyReinforceCoordinator.JoinReply reply =
                new CoopAllyReinforceCoordinator.JoinReply("ally-offer-9-1000", "guest-b",
                        CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI);
        CoopMessages.Message message = CoopMessages.allyJoinReply("session-a", 1L, 1000L,
                CoopAllyReinforceCoordinator.encodeReply(reply)).withSenderId("guest-b");

        pump.handleAllyJoinReply(message);

        assertEquals(battle, b.battle, "the replier's own mirror was pulled in");
        assertEquals(1, b.joins);
        assertEquals(0, a.joins, "the first guest's fleet is not joined a second time");
        assertEquals(java.util.Set.of("b-1"),
                CoopBattleBridge.partnerMirrorMemberIds("guest-b"));
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private CoopNetPump pump(CoopSessionState session) {
        service = new RecordingNetService(CoopConnectionRole.HOST);
        return new CoopNetPump(service, session, () -> 1000L);
    }

    private static CoopSessionState hostWithGuests(int guests) {
        CoopSessionState session = new CoopSessionState(
                TestSessions.sequencedIds("lobby-a", "host-player", "session-a"));
        session.setMaxGuests(3);
        session.startHost("Host");
        for (int i = 0; i < guests; i++) {
            session.hostAcceptGuest(new CoopPlayerInfo("guest-" + (char) ('a' + i),
                    "Guest " + (char) ('A' + i)));
        }
        session.hostAcceptHandshake();
        session.recordSeedLock(TestSessions.SEED, "seed-a", "fingerprint-a");
        session.releaseLobby();
        return session;
    }

    /** The standard 1:1 pair: the TestSessions guest is named {@code guest-player}. */
    private static CoopSessionState hostWithOneGuest() {
        CoopSessionState session = TestSessions.activeHostSession();
        session.releaseLobby();
        return session;
    }

    private void installSector() {
        installSector(battle());
    }

    /** A sector whose player is in {@code battle} with this location's mirror fleets. */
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
        Object ui = Proxy.newProxyInstance(
                com.fs.starfarer.api.campaign.CampaignUIAPI.class.getClassLoader(),
                new Class<?>[]{com.fs.starfarer.api.campaign.CampaignUIAPI.class},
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

    private Mirror mirror(String playerId, float distanceSu, String memberId) {
        Mirror mirror = new Mirror(playerId, memberId, new Vector2f(distanceSu, 0f));
        Map<String, Object> memoryValues = new java.util.LinkedHashMap<>();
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
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                FleetMemberAPI.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> memberId;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "member:" + memberId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        FleetDataAPI data = (FleetDataAPI) Proxy.newProxyInstance(
                FleetDataAPI.class.getClassLoader(),
                new Class<?>[]{FleetDataAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMembersListCopy" -> List.of(member);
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

    private List<CoopMessages.Message> ofType(CoopMessages.Type type) {
        return service.sent.stream().filter(message -> message.type() == type).toList();
    }

    private static CoopAllyReinforceCoordinator.JoinOffer offerOf(CoopMessages.Message message) {
        return CoopAllyReinforceCoordinator.decodeOffer(CoopMessages.parseBody(message));
    }

    private static final class Mirror {
        final String playerId;
        final String memberId;
        final Vector2f location;
        BattleAPI battle;
        int joins;
        CampaignFleetAPI proxy;

        Mirror(String playerId, String memberId, Vector2f location) {
            this.playerId = playerId;
            this.memberId = memberId;
            this.location = location;
        }
    }
}

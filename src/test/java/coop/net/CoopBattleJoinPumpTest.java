package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import coop.combat.CoopAllyReinforceCoordinator;
import coop.combat.CoopAllyReinforceCoordinator.JoinChoice;
import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;
import coop.combat.CoopAllyReinforceCoordinator.JoinOutcome;
import coop.combat.CoopBattleJoinPrompt;
import coop.fleet.CoopMirrorTags;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13 pump wiring: the standing join banner is raised from the same {@code ALLY_JOIN_OFFER} the
 * dialog is built from, its click leaves the machine as the existing {@code ALLY_JOIN_REPLY}, the
 * verdicts land on the prompt, and a partner who arrives after the fight started is still invited.
 */
class CoopBattleJoinPumpTest {

    private final List<CampaignFleetAPI> locationFleets = new ArrayList<>();
    private RecordingNetService service;
    private BattleAPI battle;

    @BeforeEach
    void setUp() {
        Global.setSettings(ApiProxies.whiteSettings());
        battle = battle();
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
    }

    @Test
    void anInboundOfferRaisesTheStandingBanner() {
        CoopNetPump pump = pump(guestSession(), CoopConnectionRole.GUEST);
        installSector(null);

        pump.handleAllyJoinOffer(offerMessage("ally-offer-1", 800));

        assertEquals(CoopBattleJoinPrompt.State.OFFERED, pump.battleJoinPromptForTest().prompt().state());
        assertTrue(pump.battleJoinBanner().contains("Бой ·"), pump.battleJoinBanner());
        assertTrue(pump.isBattleJoinActionEnabled());
    }

    @Test
    void theBannersClickLeavesAsTheExistingJoinReply() {
        CoopNetPump pump = pump(guestSession(), CoopConnectionRole.GUEST);
        installSector(null);
        pump.handleAllyJoinOffer(offerMessage("ally-offer-7", 800));

        assertTrue(pump.requestBattleJoin());

        List<CoopMessages.Message> replies = service.sent.stream()
                .filter(m -> m.type() == CoopMessages.Type.ALLY_JOIN_REPLY).toList();
        assertEquals(1, replies.size(), "one frame, the type the fighting side already parses");
        CoopAllyReinforceCoordinator.JoinReply reply =
                CoopAllyReinforceCoordinator.decodeReply(CoopMessages.parseBody(replies.get(0)));
        assertEquals("ally-offer-7", reply.offerId());
        assertEquals(JoinChoice.JOIN_LIVE_COMBAT, reply.choice());
        assertFalse(reply.partnerPlayerId().isEmpty(), "the reply names this player");
    }

    @Test
    void aNoMirrorVerdictPutsTheJoinBackOnTheBanner() {
        CoopNetPump pump = pump(guestSession(), CoopConnectionRole.GUEST);
        installSector(null);
        pump.handleAllyJoinOffer(offerMessage("ally-offer-3", 800));
        pump.requestBattleJoin();

        pump.handleAllyJoinResult(resultMessage("ally-offer-3", JoinOutcome.NO_MIRROR));

        assertEquals(CoopBattleJoinPrompt.State.DECLINED, pump.battleJoinPromptForTest().prompt().state());
        assertTrue(pump.isBattleJoinActionEnabled(), "a refusal is not a dead button");
    }

    @Test
    void aPartnerWhoArrivesAfterTheFightStartedIsStillInvited() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        // First frame: this player is fighting, the guest's mirror is not in the system yet.
        installSector(battle);

        pump.tickAllyReinforce();
        assertEquals(0, offers().size(), "nobody to invite yet");

        // R13: the guest jumps in mid-battle. The pre-R5 code had already latched this battle and
        // would never look again.
        locationFleets.add(mirror("guest-player", 900f).proxy);
        pump.tickAllyReinforce();

        assertEquals(1, offers().size(), "the arrival is the invitation");
        assertEquals(0, service.sendToTargets.size(),
                "the 1:1 path keeps its single broadcast offer");
    }

    // ---- fixtures -------------------------------------------------------------------------------

    private CoopNetPump pump(CoopSessionState session, CoopConnectionRole role) {
        service = new RecordingNetService(role);
        return new CoopNetPump(service, session, () -> 1_000L);
    }

    /** The shared guest fixture, in the campaign: this is the side that receives the invitation. */
    private static CoopSessionState guestSession() {
        CoopSessionState session = TestSessions.activeGuestSession();
        session.releaseLobby();
        return session;
    }

    /** The shared host fixture, released into the campaign. */
    private static CoopSessionState hostSession() {
        CoopSessionState session = TestSessions.activeHostSession();
        session.releaseLobby();
        return session;
    }

    private CoopMessages.Message offerMessage(String offerId, int distanceSu) {
        JoinOffer offer = new JoinOffer(offerId, "guest-player", "Host", "hostile fleet",
                distanceSu, 1_000L, "");
        return CoopMessages.allyJoinOffer("session-a", 1L, 1_000L,
                CoopAllyReinforceCoordinator.encodeOffer(offer)).withSenderId("host-player");
    }

    private CoopMessages.Message resultMessage(String offerId, JoinOutcome outcome) {
        return CoopMessages.allyJoinResult("session-a", 2L, 1_000L,
                CoopAllyReinforceCoordinator.encodeResult(
                        new CoopAllyReinforceCoordinator.JoinResult(offerId, outcome, "")))
                .withSenderId("host-player");
    }

    private List<JoinOffer> offers() {
        return service.sent.stream()
                .filter(m -> m.type() == CoopMessages.Type.ALLY_JOIN_OFFER)
                .map(m -> CoopAllyReinforceCoordinator.decodeOffer(CoopMessages.parseBody(m)))
                .toList();
    }

    private void installSector(BattleAPI playerBattle) {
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
        CampaignFleetAPI player = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBattle" -> playerBattle;
                    case "getContainingLocation" -> location;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getName" -> "Player";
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
                    case "getNonPlayerSide" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "battleProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private Mirror mirror(String playerId, float distanceSu) {
        Mirror fleet = new Mirror(playerId, new Vector2f(distanceSu, 0f));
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
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "memoryProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        fleet.proxy = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (handler, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> memory;
                    case "getBattle" -> fleet.battle;
                    case "getLocation" -> fleet.location;
                    case "getName" -> "Mirror " + playerId;
                    case "hashCode" -> System.identityHashCode(handler);
                    case "equals" -> handler == args[0];
                    case "toString" -> "mirrorProxy:" + playerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        return fleet;
    }

    private static final class Mirror {
        final String playerId;
        final Vector2f location;
        BattleAPI battle;
        CampaignFleetAPI proxy;

        Mirror(String playerId, Vector2f location) {
            this.playerId = playerId;
            this.location = location;
        }
    }
}

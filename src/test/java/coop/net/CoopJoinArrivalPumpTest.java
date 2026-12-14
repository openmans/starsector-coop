package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import coop.combat.CoopAllyReinforceCoordinator;
import coop.combat.CoopBattleJoinPrompt;
import coop.fleet.CoopMirrorTags;
import coop.session.CoopSessionState;
import coop.testing.ApiProxies;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;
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
 * Live defect (0.7.0-exp.6): the host was in hyperspace while the guest started a battle in a
 * system; the host jumped into that system and could not join. No prompt, no status line naming
 * the fight.
 *
 * <p>The wire-raised R13 banner was fixed to {@link CoopBattleJoinPrompt.REASON_OUT_OF_RANGE} with
 * {@code Float.NaN} on {@code BATTLE_BEGIN}, and the local scan only recognises a partner battle
 * when the partner's <em>mirror</em> carries a {@code BattleAPI}. A fight running in the partner's
 * own engine never gives the local mirror a battle, so entering the fight's system changed nothing:
 * the banner stayed "[Подлети ближе]" and the feed still said "another part of the map".
 *
 * <p>These tests drive the real pump frame against a proxy sector: the player and the partner's
 * mirror are both in Corvus, the mirror has no battle, and the wire says the partner's battle is in
 * Corvus. The prompt must become joinable on arrival (or name the real distance), the status row
 * must say the partner is in a battle in that system, and the frame must first log the arrival
 * under {@code Coop } so a live run can confirm it.
 */
class CoopJoinArrivalPumpTest {

    private final long[] clock = {10_000L};
    private final List<String> feed = new ArrayList<>();
    private final List<CampaignFleetAPI> locationFleets = new ArrayList<>();
    private RecordingNetService service;
    private LocationAPI location;

    @BeforeEach
    void setUp() {
        Global.setSettings(ApiProxies.whiteSettings());
        CoopUiLang.setRussian(true);
        CoopLog.clearRecent();
        location = location("Corvus");
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
        CoopUiLang.resetForTests();
    }

    @Test
    void enteringThePartnerBattleSystemTurnsTheWireBannerIntoAJoinablePrompt() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        addMirror(pump, "guest-player", 800f);
        announcePartnerBattle(pump, "Corvus");

        pump.tickAllyReinforce();

        assertEquals(CoopBattleJoinPrompt.State.OFFERED,
                pump.battleJoinPromptForTest().prompt().state(),
                "the banner must be offered, not stuck unavailable: "
                        + pump.battleJoinPromptForTest().prompt());
        assertTrue(pump.isBattleJoinActionEnabled());
        assertTrue(pump.battleJoinBanner().contains("[Вступить]"), pump.battleJoinBanner());
        assertTrue(pump.battleJoinBanner().contains("Corvus"), pump.battleJoinBanner());
        assertTrue(feed.stream().anyMatch(line -> line.contains("Можно вступить")),
                "the arrival must be spoken on the feed: " + feed);
        assertTrue(CoopLog.recent(20).stream().anyMatch(l -> l.message().startsWith("Coop battle join:")
                        && l.message().contains("joinable=true")
                        && l.message().contains("Corvus")),
                "a live run must find the arrival decision in the log: "
                        + CoopLog.recentLines(20));
    }

    @Test
    void arrivingTooFarInTheBattleSystemNamesTheDistanceNotAnotherPartOfTheMap() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        addMirror(pump, "guest-player", 20_000f);
        announcePartnerBattle(pump, "Corvus");

        pump.tickAllyReinforce();

        assertFalse(pump.isBattleJoinActionEnabled());
        assertTrue(pump.battleJoinBanner().contains("[Подлети ближе]"), pump.battleJoinBanner());
        assertTrue(feed.stream().anyMatch(line -> line.contains("20000 su") && line.contains("Corvus")),
                "the reason must name the real distance, not another part of the map: " + feed);
        assertFalse(feed.stream().anyMatch(line -> line.contains("другом участке карты")),
                "we are in the fight's system: " + feed);
    }

    @Test
    void aPartnerBattleInAnotherSystemStaysUnavailableWithTheOldReason() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        addMirror(pump, "guest-player", 800f);
        announcePartnerBattle(pump, "Al Gebbar");

        pump.tickAllyReinforce();

        assertFalse(pump.isBattleJoinActionEnabled());
        assertTrue(pump.battleJoinBanner().contains("[Подлети ближе]"), pump.battleJoinBanner());
        assertTrue(feed.stream().anyMatch(line -> line.contains("другом участке карты")), feed.toString());
    }

    @Test
    void theStatusRowNamesTheFightLocationWhileThePartnerFightsRemotely() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        addMirror(pump, "guest-player", 800f);
        announcePartnerBattle(pump, "Corvus");

        coop.ui.CoopPartnerWhere where = pump.partnerWhere();

        assertTrue(where.inBattle(), "the partner is fighting, even though the mirror has no battle: "
                + where);
        assertTrue(where.systemName().contains("Corvus"), where.toString());
        assertTrue(coop.ui.CoopPartnerWhere.format(where, null).contains("в бою"),
                coop.ui.CoopPartnerWhere.format(where, null));
    }

    @Test
    void theTickNeverJoinsOnItsOwnOnlyTheClickSendsTheReply() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        addMirror(pump, "guest-player", 800f);
        announcePartnerBattle(pump, "Corvus");

        pump.tickAllyReinforce();
        assertEquals(0, replies().size(), "consent stays the player's: entering the system sends nothing");

        assertTrue(pump.requestBattleJoin());
        assertEquals(1, replies().size(), "the banner click is the one join path");
        CoopAllyReinforceCoordinator.JoinReply reply =
                CoopAllyReinforceCoordinator.decodeReply(CoopMessages.parseBody(replies().get(0)));
        assertTrue(reply.offerId().startsWith("r13-join-"), reply.offerId());
    }

    @Test
    void thePanelJoinRowAppearsAndPressesTheStandingBanner() {
        CoopNetPump pump = pump(hostSession(), CoopConnectionRole.HOST);
        addMirror(pump, "guest-player", 800f);
        announcePartnerBattle(pump, "Corvus");
        pump.tickAllyReinforce();
        pump.refreshCoopOverlayRows();

        coop.ui.CoopOverlayModel.Row join = null;
        for (coop.ui.CoopOverlayModel.Row row
                : coop.ui.CoopOverlayHud.model().rows(coop.ui.CoopOverlayModel.Tab.PARTNER)) {
            if ("battle.join".equals(row.id())) {
                join = row;
            }
        }
        assertTrue(join != null, "the panel must offer Join for a wire-announced fight: "
                + coop.ui.CoopOverlayHud.model().rows(coop.ui.CoopOverlayModel.Tab.PARTNER));
        assertTrue(join.primary(), "it is the primary action while the fight is on");

        pump.onCoopOverlayAction("battle.join");

        assertEquals(1, replies().size(), "the panel's row joins through the same ALLY_JOIN_REPLY");
        pump.onCoopOverlayAction("battle.join");
        assertEquals(1, replies().size(),
                "a second press while the first join is in flight sends nothing");
        coop.ui.CoopOverlayHud.model().close();
    }

    // ---- fixtures -------------------------------------------------------------------------------

    private CoopNetPump pump(CoopSessionState session, CoopConnectionRole role) {
        service = new RecordingNetService(role);
        return new CoopNetPump(service, session, () -> clock[0]);
    }

    private static CoopSessionState hostSession() {
        CoopSessionState session = TestSessions.activeHostSession();
        session.releaseLobby();
        return session;
    }

    private void addMirror(CoopNetPump pump, String playerId, float distanceSu) {
        Mirror mirror = mirror(playerId, distanceSu);
        locationFleets.add(mirror.proxy);
        installSector();
    }

    private void announcePartnerBattle(CoopNetPump pump, String locationName) {
        installSector();
        pump.battleBridgeForTest().handle(CoopMessages.battleBegin(
                        "session-a", 1L, clock[0], "battle-1", "guest-player", locationName,
                        "Pirates", "", CoopMessages.BattleKind.PLAYER)
                .withSenderId("guest-player"));
    }

    private List<CoopMessages.Message> replies() {
        return service.sent.stream()
                .filter(m -> m.type() == CoopMessages.Type.ALLY_JOIN_REPLY)
                .toList();
    }

    private LocationAPI location(String name) {
        return (LocationAPI) Proxy.newProxyInstance(
                LocationAPI.class.getClassLoader(),
                new Class<?>[]{LocationAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleets" -> new ArrayList<>(locationFleets);
                    case "getName" -> name;
                    case "getId" -> "loc-" + name;
                    case "isHyperspace" -> false;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "location:" + name;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private void installSector() {
        if (location == null) {
            location = location("Corvus");
        }
        LocationAPI here = location;
        CampaignFleetAPI player = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBattle" -> null;
                    case "getContainingLocation" -> here;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getName" -> "Player";
                    case "getMemoryWithoutUpdate" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "playerFleetProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        CampaignUIAPI ui = (CampaignUIAPI) Proxy.newProxyInstance(
                CampaignUIAPI.class.getClassLoader(),
                new Class<?>[]{CampaignUIAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "addMessage" -> {
                        if (args != null && args.length > 0 && args[0] != null) {
                            feed.add(String.valueOf(args[0]));
                        }
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "campaignUiProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        SectorAPI sector = (SectorAPI) Proxy.newProxyInstance(
                SectorAPI.class.getClassLoader(),
                new Class<?>[]{SectorAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayerFleet" -> player;
                    case "getCampaignUI" -> ui;
                    case "getAllLocations" -> new ArrayList<>(List.of(here));
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "sectorProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        Global.setSector(sector);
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
                    case "getContainingLocation" -> fleet.locationApi;
                    case "getName" -> "Mirror " + playerId;
                    case "hashCode" -> System.identityHashCode(handler);
                    case "equals" -> handler == args[0];
                    case "toString" -> "mirrorProxy:" + playerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        fleet.locationApi = location;
        return fleet;
    }

    private final class Mirror {
        final String playerId;
        final Vector2f location;
        BattleAPI battle;
        LocationAPI locationApi;
        CampaignFleetAPI proxy;

        Mirror(String playerId, Vector2f location) {
            this.playerId = playerId;
            this.location = location;
        }
    }
}

package coop.combat;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import coop.combat.CoopAllyReinforceCoordinator.JoinChoice;
import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;
import coop.combat.CoopAllyReinforceCoordinator.JoinOutcome;
import coop.combat.CoopAllyReinforceCoordinator.JoinReply;
import coop.combat.CoopAllyReinforceCoordinator.JoinResult;
import coop.fleet.CoopMirrorTags;
import coop.testing.ApiProxies;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13: the bridge against a proxy sector — no engine, no transport. What is asserted here is the
 * contract the pump and the HUD rely on: the banner appears for a partner battle in this system, it
 * says the right thing at the wrong distance, a click produces the existing {@code ALLY_JOIN_REPLY},
 * and no path leaves the prompt in "вступаю…".
 */
class CoopBattleJoinPromptBridgeTest {

    private static final long T0 = 5_000L;

    private final long[] now = {T0};
    private final List<CampaignFleetAPI> locationFleets = new ArrayList<>();
    private final RecordingChannel channel = new RecordingChannel();
    private CoopBattleJoinPromptBridge bridge;
    private BattleAPI playerBattle;

    @BeforeEach
    void setUp() {
        Global.setSettings(ApiProxies.whiteSettings());
        bridge = new CoopBattleJoinPromptBridge(() -> now[0], channel,
                playerId -> "guest-a".equals(playerId) ? "Артур" : playerId);
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
    }

    @Test
    void aPartnerBattleInThisSystemRaisesAJoinableBanner() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);

        assertTrue(bridge.tick(now[0]));

        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state());
        assertEquals("Бой · Артур · Corvus [Вступить]", bridge.bannerText());
        assertTrue(bridge.actionEnabled());
        assertEquals("battle.join", bridge.actionId());
        assertEquals("guest-a", bridge.partnerPlayerId());
        assertEquals(1, channel.feed.stream().filter(l -> l.contains("воюет")).count());
    }

    @Test
    void noPartnerBattleMeansNoBanner() {
        Mirror partner = mirror("guest-a", 800f); // no battle
        installSector(partner);

        assertFalse(bridge.tick(now[0]));

        assertTrue(bridge.prompt().isIdle());
        assertEquals("", bridge.bannerText());
        assertTrue(channel.feed.isEmpty());
    }

    @Test
    void theScanOnlySpeaksOncePerBattle() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);

        bridge.tick(now[0]);
        now[0] += 16L;
        bridge.tick(now[0]);
        now[0] += 16L;
        bridge.tick(now[0]);

        assertEquals(1, channel.feed.stream().filter(l -> l.contains("воюет")).count(),
                "a banner is news once, not sixty times a second");
    }

    @Test
    void aPlayerFightingItsOwnBattleGetsNoJoinBanner() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        playerBattle = battle();
        installSector(partner);

        bridge.tick(now[0]);

        assertTrue(bridge.prompt().isIdle(), "there is nothing to join while you are in the fight");
        assertEquals("", bridge.bannerText());
    }

    @Test
    void farAwayTheBannerSaysComeCloserAndCannotBePressed() {
        Mirror partner = mirror("guest-a", 20_000f);
        partnerBattle(partner);
        installSector(partner);

        bridge.tick(now[0]);

        assertEquals("Бой · Артур · Corvus [Подлети ближе]", bridge.bannerText());
        assertFalse(bridge.actionEnabled());
        assertEquals(CoopBattleJoinPrompt.REASON_OUT_OF_RANGE, bridge.banner().reason());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("подлети ближе")),
                "the feed says why, not just that it did nothing");
    }

    @Test
    void flyingIntoRangeMakesTheButtonWorkWithoutATeleport() {
        Mirror partner = mirror("guest-a", 20_000f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);

        partner.location = new Vector2f(1_500f, 0f);
        now[0] += 500L;
        bridge.tick(now[0]);

        assertTrue(bridge.actionEnabled());
        assertEquals("Бой · Артур · Corvus [Вступить]", bridge.bannerText());
        assertTrue(channel.replies.isEmpty(), "the scan moves nobody: only a click sends a join");
    }

    @Test
    void theClickSendsTheExistingJoinReplyForTheScansBattle() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);

        assertTrue(bridge.requestJoin());

        assertEquals(CoopBattleJoinPrompt.State.JOINING, bridge.prompt().state());
        assertEquals(1, channel.replies.size());
        JoinReply reply = channel.replies.get(0);
        assertEquals(JoinChoice.JOIN_LIVE_COMBAT, reply.choice());
        assertEquals(CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, reply.scope());
        assertTrue(reply.offerId().startsWith("r13-join-"),
                "a battle discovered by the scan still answers with a stable per-battle id: "
                        + reply.offerId());
    }

    @Test
    void aDisabledClickSaysWhyAndSendsNothing() {
        Mirror partner = mirror("guest-a", 20_000f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);

        assertFalse(bridge.requestJoin());

        assertTrue(channel.replies.isEmpty());
        assertTrue(bridge.prompt().isIdle() || !bridge.prompt().isJoining());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("вступить нельзя")), channel.feed.toString());
    }

    @Test
    void aReplyThatNeverLeftRestoresTheButtonInsteadOfTheWatchdog() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);
        channel.accept = false;

        assertFalse(bridge.requestJoin());

        assertEquals(CoopBattleJoinPrompt.State.DECLINED, bridge.prompt().state());
        assertTrue(bridge.actionEnabled(), "nothing was sent, so the choice is still the player's");
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("не удалось отправить")));
    }

    @Test
    void aJoinedVerdictSettlesTheBanner() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);
        bridge.requestJoin();

        assertTrue(bridge.onJoinResult(new JoinResult("ally-offer-1", JoinOutcome.JOINED, "3"),
                now[0] + 200L));

        assertEquals(CoopBattleJoinPrompt.State.JOINED, bridge.prompt().state());
        assertFalse(bridge.actionEnabled());
    }

    @Test
    void aRefusalVerdictPutsTheJoinBackOnTheTable() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);
        bridge.requestJoin();

        assertTrue(bridge.onJoinResult(new JoinResult("ally-offer-1", JoinOutcome.NO_MIRROR, ""),
                now[0] + 200L));

        assertEquals(CoopBattleJoinPrompt.State.DECLINED, bridge.prompt().state());
        assertTrue(bridge.actionEnabled());
        assertEquals(JoinOutcome.NO_MIRROR, bridge.prompt().lastVerdict());
    }

    @Test
    void theEightSecondWatchdogHandsThePlayerBackToTheCampaign() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);
        bridge.requestJoin();

        now[0] += 8_000L;
        bridge.tick(now[0]);

        assertEquals(CoopBattleJoinPrompt.State.UNAVAILABLE, bridge.prompt().state());
        assertEquals(CoopBattleJoinPrompt.REASON_ARENA_TIMEOUT, bridge.prompt().reason());
        assertTrue(bridge.banner().text().endsWith("[Повторить]") || bridge.actionEnabled(),
                "a retry is offered: " + bridge.bannerText());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("вы вернулись в кампанию")),
                channel.feed.toString());
        // And the retry is not blocked by the watchdog state.
        assertTrue(bridge.requestJoin());
        assertEquals(2, channel.replies.size());
    }

    @Test
    void theBannerClosesWhenTheObservedBattleEnds() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);

        partner.battle = null; // the fight is over on the partner's side
        now[0] += CoopBattleJoinPromptBridge.BATTLE_GONE_GRACE_MILLIS + 1L;
        assertTrue(bridge.tick(now[0]));

        assertTrue(bridge.prompt().isIdle());
        assertEquals("", bridge.bannerText());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("закончился")), channel.feed.toString());
    }

    @Test
    void aJumpOutOfTheSystemRetiresAnOfferOnlyBannerAfterItsOwnGrace() {
        installSector(null);
        // The offer arrived while the partner's replica was not in this location: nothing to watch.
        bridge.onOffer(new JoinOffer("ally-offer-9", "guest-a", "Артур", "hostile fleet", 700, T0),
                now[0]);
        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state());

        now[0] += 1_000L;
        bridge.tick(now[0]);
        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state(),
                "an observed-battle grace would have closed this one far too early");

        now[0] = T0 + CoopBattleJoinPromptBridge.UNOBSERVED_BATTLE_END_MILLIS + 1L;
        bridge.tick(now[0]);
        assertTrue(bridge.prompt().isIdle());
    }

    @Test
    void anInboundOfferIsAnsweredWithItsOwnIdSoTheFighterCanDedupe() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);

        bridge.onOffer(new JoinOffer("ally-offer-42", "guest-a", "Артур", "hostile fleet", 800, T0),
                now[0]);

        assertEquals("Бой · Артур · Corvus [Вступить]", bridge.bannerText());
        assertTrue(bridge.requestJoin());
        assertEquals("ally-offer-42", channel.replies.get(0).offerId(),
                "the retry quotes the invitation's id, which is the join-once latch key");
    }

    @Test
    void aSecondOfferForTheSameBattleDoesNotReplaceTheFirstOne() {
        installSector(null);
        assertTrue(bridge.onOffer(new JoinOffer("ally-offer-1", "guest-a", "Артур", "", 700, T0), now[0]));
        assertFalse(bridge.onOffer(new JoinOffer("ally-offer-2", "guest-a", "Артур", "", 700, T0 + 10L),
                now[0] + 10L));

        assertEquals("ally-offer-1", bridge.prompt().offerId());
    }

    @Test
    void theBattleKeyIsPerPartnerAndSystem() {
        assertEquals("battle:guest-a@Corvus",
                CoopBattleJoinPromptBridge.battleKey(" guest-a ", " Corvus "));
        assertEquals("battle:partner@system", CoopBattleJoinPromptBridge.battleKey("", ""));
    }

    @Test
    void anR12GrantSettlesTheBanner() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);

        assertTrue(bridge.onReinforceVerdict(CoopReinforcement.State.GRANTED, now[0] + 10L));

        assertEquals(CoopBattleJoinPrompt.State.JOINED, bridge.prompt().state());
    }

    // ---- R13-0.6.6: a partner's battle in ANOTHER system is never silent ----------------------

    /**
     * The reported defect: the partner fights half a galaxy away, so his mirror is not in this
     * location, the scan sees nothing and no {@code ALLY_JOIN_OFFER} can be built (the fighting side
     * only offers to a mirror it can see). The player was left with no banner, no window and no line.
     * {@code BATTLE_BEGIN} carries the place name, so the prompt can be raised from the wire, and the
     * distance it cannot know is honestly "not here" — the same "подлети ближе" the scan says.
     */
    @Test
    void aPartnerBattleInAnotherSystemStillRaisesTheBannerAndSaysWhy() {
        installSector(null);

        assertTrue(bridge.onPartnerBattleStarted("guest-a", "Артур", "Al Gebbar",
                Float.NaN, now[0]));

        assertEquals("Бой · Артур · Al Gebbar [Подлети ближе]", bridge.bannerText());
        assertFalse(bridge.actionEnabled());
        assertEquals(CoopBattleJoinPrompt.REASON_OUT_OF_RANGE, bridge.banner().reason());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("подлети ближе")),
                "the wire path must say why, not just draw a disabled pill");
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("Al Gebbar")),
                channel.feed.toString());
    }

    @Test
    void theWireRaisedBannerSpeaksOnce() {
        installSector(null);

        assertTrue(bridge.onPartnerBattleStarted("guest-a", "Артур", "Al Gebbar", Float.NaN, now[0]));
        for (int i = 1; i <= 5; i++) {
            assertFalse(bridge.onPartnerBattleStarted("guest-a", "Артур", "Al Gebbar",
                    Float.NaN, now[0] + i * 16L), "the wire repeats every frame and says nothing new");
        }

        assertEquals(1, channel.feed.size(), channel.feed.toString());
    }

    @Test
    void theWireNeverSecondGuessesTheScanForABattleItCanSee() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);
        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state());

        assertFalse(bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus",
                Float.NaN, now[0] + 16L), "the scan owns a battle it can measure");

        assertTrue(bridge.actionEnabled());
        assertEquals("Бой · Артур · Corvus [Вступить]", bridge.bannerText());
    }

    @Test
    void theWireRaisedBannerClosesWhenTheFightEnds() {
        installSector(null);
        bridge.onPartnerBattleStarted("guest-a", "Артур", "Al Gebbar", Float.NaN, now[0]);

        assertTrue(bridge.onPartnerBattleEnded());

        assertTrue(bridge.prompt().isIdle());
        assertEquals("", bridge.bannerText());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("закончился")), channel.feed.toString());
        assertFalse(bridge.onPartnerBattleEnded(), "one line per fight");
    }

    @Test
    void aScanRaisedBannerIsNotTheWiresToClose() {
        Mirror partner = mirror("guest-a", 800f);
        partnerBattle(partner);
        installSector(partner);
        bridge.tick(now[0]);

        assertFalse(bridge.onPartnerBattleEnded(), "the scan retires its own banner");

        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state());
    }

    @Test
    void arrivingInTheBattleSystemTurnsTheWireBannerJoinableAndSaysWhy() {
        installSector(null);
        bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus", Float.NaN, now[0]);
        assertEquals(CoopBattleJoinPrompt.State.UNAVAILABLE, bridge.prompt().state());

        coop.util.CoopLog.clearRecent();
        assertTrue(bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus",
                CoopBattleJoinArrival.decide("Corvus", "Corvus", true, 800f, 3000), now[0] + 16L));

        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state());
        assertTrue(bridge.actionEnabled());
        assertEquals("Бой · Артур · Corvus [Вступить]", bridge.bannerText());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("Можно вступить")),
                channel.feed.toString());
        assertTrue(coop.util.CoopLog.recent(20).stream()
                        .anyMatch(l -> l.message().startsWith("Coop battle join:")
                                && l.message().contains("joinable=true")
                                && l.message().contains("sameSystem=true")),
                coop.util.CoopLog.recentLines(20).toString());
    }

    @Test
    void arrivingTooFarInTheBattleSystemNamesTheRealDistance() {
        installSector(null);
        bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus", Float.NaN, now[0]);
        channel.feed.clear();

        assertTrue(bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus",
                CoopBattleJoinArrival.decide("Corvus", "Corvus", true, 20_000f, 3000),
                now[0] + 16L));

        assertFalse(bridge.actionEnabled());
        assertTrue(channel.feed.stream().anyMatch(
                        l -> l.contains("20000 su") && l.contains("Corvus")),
                channel.feed.toString());
        assertFalse(channel.feed.stream().anyMatch(l -> l.contains("другом участке карты")),
                "we are in the fight's system: " + channel.feed);
    }

    @Test
    void leavingTheBattleSystemReturnsToTheOtherPartOfTheMapOnce() {
        installSector(null);
        bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus",
                CoopBattleJoinArrival.decide("Corvus", "Corvus", true, 800f, 3000), now[0]);
        channel.feed.clear();

        assertTrue(bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus",
                CoopBattleJoinArrival.decide("Corvus", "Hyperspace", false, Float.NaN, 3000),
                now[0] + 16L));
        int linesAfterJump = channel.feed.size();
        assertFalse(bridge.onPartnerBattleStarted("guest-a", "Артур", "Corvus",
                CoopBattleJoinArrival.decide("Corvus", "Hyperspace", false, Float.NaN, 3000),
                now[0] + 32L), "a repeated elsewhere frame says nothing new");
        assertEquals(linesAfterJump, channel.feed.size());
        assertTrue(channel.feed.stream().anyMatch(l -> l.contains("другом участке карты")),
                channel.feed.toString());
        assertFalse(bridge.actionEnabled());
    }

    // ---- fixtures -------------------------------------------------------------------------------

    private static final class RecordingChannel implements CoopBattleJoinPromptBridge.Channel {
        final List<JoinReply> replies = new ArrayList<>();
        final List<String> feed = new ArrayList<>();
        boolean accept = true;

        @Override
        public boolean sendJoinReply(JoinReply reply) {
            if (!accept) {
                return false;
            }
            replies.add(reply);
            return true;
        }

        @Override
        public void postFeed(String line, boolean important) {
            feed.add(line);
        }
    }

    private void installSector(Mirror partner) {
        Object location = Proxy.newProxyInstance(
                LocationAPI.class.getClassLoader(),
                new Class<?>[]{LocationAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleets" -> locationFleets;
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
        locationFleets.clear();
        if (partner != null) {
            locationFleets.add(partner.proxy);
        }
    }

    /** A partner mirror fleet at {@code distanceSu} on the x axis, not yet fighting. */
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
        fleet.bind(memory);
        return fleet;
    }

    private void partnerBattle(Mirror partner) {
        partner.battle = battle();
    }

    private BattleAPI battle() {
        return (BattleAPI) Proxy.newProxyInstance(
                BattleAPI.class.getClassLoader(),
                new Class<?>[]{BattleAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "battleProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private final class Mirror {
        final String playerId;
        Vector2f location;
        BattleAPI battle;
        CampaignFleetAPI proxy;

        Mirror(String playerId, Vector2f location) {
            this.playerId = playerId;
            this.location = location;
        }

        CampaignFleetAPI bind(MemoryAPI memory) {
            proxy = (CampaignFleetAPI) Proxy.newProxyInstance(
                    CampaignFleetAPI.class.getClassLoader(),
                    new Class<?>[]{CampaignFleetAPI.class},
                    (handler, method, args) -> switch (method.getName()) {
                        case "getMemoryWithoutUpdate" -> memory;
                        case "getBattle" -> battle;
                        case "getLocation" -> location;
                        case "getName" -> "Mirror " + playerId;
                        case "hashCode" -> System.identityHashCode(handler);
                        case "equals" -> handler == args[0];
                        case "toString" -> "mirrorProxy:" + playerId;
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    });
            return proxy;
        }
    }
}

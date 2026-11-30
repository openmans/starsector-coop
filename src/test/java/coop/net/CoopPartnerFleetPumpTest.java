package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.VisualPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.fleet.CoopFleetMirror;
import coop.fleet.CoopMirrorTags;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import coop.ui.CoopPartnerFleetCards;
import coop.ui.CoopUiLang;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6.4 at the pump boundary: {@link CoopNetPump#showPartnerFleetInfo()} must find the partner mirror
 * in this system, open the engine's passive card view on it, and answer with a feed line instead when
 * there is nothing to show.
 *
 * <p>The fake UI is deliberately a faithful little engine: {@code showInteractionDialog(plugin, …)}
 * builds a dialog and calls the plugin's {@code init}, exactly like the campaign UI, so the assertion
 * "the cards were drawn" is about the real {@code showFleetInfo} call inside
 * {@code CoopPartnerFleetInfoDialogPlugin}, not about a pump-side mock.
 */
class CoopPartnerFleetPumpTest {

    private final List<String> feed = new ArrayList<>();
    private final List<ShowFleetInfo> cards = new ArrayList<>();
    private int battlesStarted;
    private RecordingNetService service;

    /** One recorded {@code VisualPanelAPI.showFleetInfo} call. */
    private record ShowFleetInfo(String title, CampaignFleetAPI fleet, String description,
                                 CampaignFleetAPI other) {
    }

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
        coop.ui.CoopSessionIntelFeed.uninstall();
        CoopUiLang.resetForTests();
    }

    @Test
    void noMirrorIsAFeedLineAndNeverAnException() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector("Corvus");

        assertFalse(pump.showPartnerFleetInfo(), "nothing to open");
        assertFalse(pump.isPartnerFleetInfoAvailable());
        assertTrue(feed.stream().anyMatch(line -> line.equals(CoopPartnerFleetCards.noFleetLine())),
                "the player is told why, in the same words the page uses: " + feed);
        assertTrue(cards.isEmpty());
    }

    @Test
    void noSectorAtAllIsStillJustAFalse() {
        CoopNetPump pump = pump(hostWithGuests(1));
        Global.setSector(null);

        assertFalse(pump.showPartnerFleetInfo());
        assertFalse(pump.isPartnerFleetInfoAvailable());
        assertTrue(cards.isEmpty());
    }

    @Test
    void aMirrorInThisSystemOpensTheEnginesPassiveCards() {
        CoopNetPump pump = pump(hostWithGuests(1));
        LocationAPI here = installSector("Corvus");
        CampaignFleetAPI mirror = mirror("guest-a", here, 3);
        addFleet(here, mirror);

        assertTrue(pump.isPartnerFleetInfoAvailable());
        assertTrue(pump.showPartnerFleetInfo());

        assertEquals(1, cards.size(), "exactly one card window per press");
        ShowFleetInfo shown = cards.get(0);
        assertSame(mirror, shown.fleet(), "the card is the partner's own mirror, not the local fleet");
        assertEquals("Guest A", shown.title(), "the header is the partner's name");
        assertTrue(shown.description().contains("3"), shown.description());
        assertTrue(shown.description().contains("Corvus"), shown.description());
        assertNull(shown.other(), "the passive overload: no encounter context, no 'other' fleet");
        assertEquals(0, battlesStarted, "showFleetInfo must never start a battle");
    }

    @Test
    void aMirrorInAnotherSystemIsReportedAsNotHere() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector("Corvus");
        LocationAPI elsewhere = locationWithFleets("Jangala");
        CampaignFleetAPI mirror = mirror("guest-a", elsewhere, 2);
        addFleet(elsewhere, mirror);
        pump.installFleetMirrorForTest(new StubMirror(mirror));

        assertFalse(pump.isPartnerFleetInfoAvailable());
        assertFalse(pump.showPartnerFleetInfo());
        assertTrue(feed.stream().anyMatch(line -> line.equals(CoopPartnerFleetCards.noFleetLine())),
                feed.toString());
        assertTrue(cards.isEmpty());
    }

    @Test
    void theSessionsPartnerIsChosenWhenTwoGuestsAreInTheSameSystem() {
        coop.session.CoopSessionState session = hostWithGuests(2);
        CoopNetPump pump = pump(session);
        LocationAPI here = installSector("Corvus");
        CampaignFleetAPI first = mirror("guest-a", here, 1);
        CampaignFleetAPI second = mirror("guest-b", here, 4);
        addFleet(here, first);
        addFleet(here, second);

        String preferred = session.remotePlayerId();
        assertNotNull(preferred);
        assertTrue(pump.showPartnerFleetInfo());

        assertEquals(1, cards.size(), "a press opens one card, not one per guest");
        CampaignFleetAPI expected = "guest-b".equals(preferred) ? second : first;
        assertSame(expected, cards.get(0).fleet(),
                "the session's remote partner wins over another guest: preferred=" + preferred);
    }

    @Test
    void theIntelHookIsTheSameEntryPoint() {
        CoopNetPump pump = pump(hostWithGuests(1));
        LocationAPI here = installSector("Corvus");
        CampaignFleetAPI mirror = mirror("guest-a", here, 2);
        addFleet(here, mirror);

        // The pump registers both hooks in its constructor; the press must reach the same method.
        assertTrue(coop.ui.CoopSessionIntelFeed.requestShowPartnerFleetInfo());
        assertEquals(1, cards.size());
        assertSame(mirror, cards.get(0).fleet());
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

    /**
     * A location with a live fleet list. The list is the object the pump's scan reads, and the same
     * object the player's fleet is standing in — identity is what the pump compares, exactly as the
     * engine hands out one {@code LocationAPI} per star system.
     */
    private static LocationAPI locationWithFleets(String name) {
        List<CampaignFleetAPI> fleets = new ArrayList<>();
        return (LocationAPI) Proxy.newProxyInstance(
                LocationAPI.class.getClassLoader(), new Class<?>[]{LocationAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleets" -> fleets;
                    case "getName" -> name;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "location:" + name;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private static void addFleet(LocationAPI location, CampaignFleetAPI fleet) {
        location.getFleets().add(fleet);
    }

    /** A player mirror fleet: the tag the pump's location scan reads, and a readable roster. */
    private static CampaignFleetAPI mirror(String ownerId, LocationAPI where, int members) {
        Map<String, Object> memoryValues = new LinkedHashMap<>();
        memoryValues.put(CoopMirrorTags.PLAYER_MIRROR_TAG, Boolean.TRUE);
        memoryValues.put(CoopMirrorTags.PLAYER_MIRROR_OWNER_ID, ownerId);
        MemoryAPI memory = (MemoryAPI) Proxy.newProxyInstance(
                MemoryAPI.class.getClassLoader(), new Class<?>[]{MemoryAPI.class},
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
                    case "toString" -> "memory:" + ownerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        List<FleetMemberAPI> roster = new ArrayList<>();
        for (int i = 0; i < members; i++) {
            roster.add((FleetMemberAPI) Proxy.newProxyInstance(
                    FleetMemberAPI.class.getClassLoader(), new Class<?>[]{FleetMemberAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getId" -> ownerId + "-m" + roster.size();
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "toString" -> "member";
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    }));
        }
        FleetDataAPI data = (FleetDataAPI) Proxy.newProxyInstance(
                FleetDataAPI.class.getClassLoader(), new Class<?>[]{FleetDataAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMembersListCopy" -> List.copyOf(roster);
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "fleetData:" + ownerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate" -> memory;
                    case "getFleetData" -> data;
                    case "getContainingLocation" -> where;
                    case "getLocation" -> new Vector2f(1234f, -567f);
                    case "getName" -> "Mirror " + ownerId;
                    case "isAlive" -> true;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "mirror:" + ownerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /**
     * A sector whose player stands in a location of the given name, and a campaign UI that opens
     * dialogs the way the engine does. The returned location is the same object the player's fleet
     * reports, so a mirror added to it is "in this system" by identity, as in the game.
     */
    private LocationAPI installSector(String hereName) {
        LocationAPI here = locationWithFleets(hereName);
        CampaignFleetAPI player = (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContainingLocation" -> here;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getFleetData" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "playerFleet";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        CampaignUIAPI ui = campaignUi();
        SectorAPI sector = (SectorAPI) Proxy.newProxyInstance(
                SectorAPI.class.getClassLoader(), new Class<?>[]{SectorAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayerFleet" -> player;
                    case "getCampaignUI" -> ui;
                    case "getHyperspace" -> here;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "sector";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        Global.setSector(sector);
        return here;
    }

    /** The dialog the fake UI hands back, with the four surfaces the cards touch. */
    private InteractionDialogAPI newDialog() {
        OptionPanelAPI options = (OptionPanelAPI) Proxy.newProxyInstance(
                OptionPanelAPI.class.getClassLoader(), new Class<?>[]{OptionPanelAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasOption" -> false;
                    case "hasOptions" -> false;
                    case "clearOptions", "addOption", "setEnabled" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "optionPanel";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        TextPanelAPI text = (TextPanelAPI) Proxy.newProxyInstance(
                TextPanelAPI.class.getClassLoader(), new Class<?>[]{TextPanelAPI.class},
                (proxy, method, args) -> {
                    if ("addParagraph".equals(method.getName()) && args != null && args.length > 0) {
                        feed.add(String.valueOf(args[0]));
                    }
                    return ProxyDefaults.defaultValue(method.getReturnType());
                });
        VisualPanelAPI visual = (VisualPanelAPI) Proxy.newProxyInstance(
                VisualPanelAPI.class.getClassLoader(), new Class<?>[]{VisualPanelAPI.class},
                (proxy, method, args) -> {
                    if ("showFleetInfo".equals(method.getName()) && args != null && args.length == 4) {
                        cards.add(new ShowFleetInfo((String) args[0], (CampaignFleetAPI) args[1],
                                (String) args[2], (CampaignFleetAPI) args[3]));
                    }
                    return ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (InteractionDialogAPI) Proxy.newProxyInstance(
                InteractionDialogAPI.class.getClassLoader(),
                new Class<?>[]{InteractionDialogAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getVisualPanel" -> visual;
                    case "getOptionPanel" -> options;
                    case "getTextPanel" -> text;
                    case "getPlugin" -> null;
                    case "setOptionOnEscape", "dismiss" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "interactionDialog";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** Opens a dialog the way the engine does: build it, then {@code plugin.init(dialog)}. */
    private CampaignUIAPI campaignUi() {
        InteractionDialogAPI[] current = new InteractionDialogAPI[1];
        return (CampaignUIAPI) Proxy.newProxyInstance(
                CampaignUIAPI.class.getClassLoader(), new Class<?>[]{CampaignUIAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "showInteractionDialog" -> {
                        if (args != null && args.length == 2 && args[0] instanceof InteractionDialogPlugin) {
                            InteractionDialogAPI dialog = newDialog();
                            current[0] = dialog;
                            ((InteractionDialogPlugin) args[0]).init(dialog);
                            yield true;
                        }
                        yield false;
                    }
                    case "getCurrentInteractionDialog" -> current[0];
                    case "isShowingDialog" -> current[0] != null;
                    case "isShowingMenu" -> false;
                    case "startBattle" -> {
                        battlesStarted++;
                        yield null;
                    }
                    case "addMessage" -> {
                        if (args != null && args.length > 0) {
                            feed.add(String.valueOf(args[0]));
                        }
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "campaignUi";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** A mirror object whose only job is to hand the pump a fleet it cannot find by location. */
    private static final class StubMirror extends CoopFleetMirror {
        private final CampaignFleetAPI fleet;

        StubMirror(CampaignFleetAPI fleet) {
            this.fleet = fleet;
        }

        @Override
        public CampaignFleetAPI mirrorFleetOrNull() {
            return fleet;
        }
    }
}

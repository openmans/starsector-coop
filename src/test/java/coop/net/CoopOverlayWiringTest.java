package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.VisualPanelAPI;
import com.fs.starfarer.api.campaign.listeners.ListenerManagerAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.input.CoopCampaignInputBlocker;
import coop.ui.CoopOverlayHud;
import coop.ui.CoopOverlayModel;
import coop.ui.CoopUiLang;
import coop.fleet.CoopMirrorTags;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;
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
 * R13 wiring at its three seams: the registration {@code CoopModPlugin} performs, the guest input
 * blocker's pass-through clause, and the pump's action switch plus its 100 ms row refresh.
 *
 * <p>Everything here is engine-free where it can be: the sector, the fleet and the UI are proxies that
 * record the calls the real engine would receive, so "the panel's row fired the F9 cards" is asserted
 * against the same {@code showInteractionDialog} path the game uses rather than against a mock of the
 * pump.
 */
class CoopOverlayWiringTest {

    private final List<String> feed = new ArrayList<>();
    private final List<CoreUITabId> coreTabs = new ArrayList<>();
    private final List<String> shownFleets = new ArrayList<>();
    private long[] clock = {1000L};
    private RecordingNetService service;

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void tearDown() {
        Global.setSector(null);
        coop.ui.CoopSessionIntelFeed.uninstall();
        CoopUiLang.resetForTests();
        CoopOverlayHud.model().close();
    }

    // ---- 1. registration ---------------------------------------------------------------------------

    @Test
    void registrationInstallsThePanelAndNeverThrows() {
        CoopNetPump pump = pump(hostWithGuests(1));
        List<Object> listeners = new ArrayList<>();
        SectorAPI sector = sector(listeners, location(), null);

        CoopOverlayHud.install(sector, pump::onCoopOverlayAction);

        assertEquals(1, listeners.size(), "one panel listener per install");
        assertTrue(listeners.get(0) instanceof CoopOverlayHud, listeners.get(0).getClass().getName());
        assertFalse(CoopOverlayHud.isOpen(), "a game load must not resume behind an open panel");
    }

    @Test
    void registrationWithoutASectorIsStillSilent() {
        CoopNetPump pump = pump(hostWithGuests(1));
        CoopOverlayHud.install(null, pump::onCoopOverlayAction);
        assertFalse(CoopOverlayHud.isOpen());
    }

    // ---- 2. the guest input blocker ----------------------------------------------------------------

    @Test
    void blockedGuestKeepsThePanelsKeysAndClicks() {
        CoopCampaignInputBlocker blocker = new CoopCampaignInputBlocker();
        blocker.setInteractionBlocked(true);
        CoopOverlayHud.model().open();

        InputEvent f4 = keyEvent(CoopOverlayHud.TOGGLE_KEY);
        InputEvent esc = keyEvent(Keyboard.KEY_ESCAPE);
        InputEvent worldKey = keyEvent(Keyboard.KEY_A);
        // The panel is laid out at 1920x1080 by the model's constructor and anchored to the TOP
        // since R13, so the fixture reads the live panel instead of assuming a bottom-edge point.
        coop.ui.CoopOverlayModel.Layout layout = CoopOverlayHud.model().layout();
        int panelX = Math.round(layout.panel().x() + layout.panel().w() * 0.5f);
        int panelY = Math.round(layout.panel().y() + layout.panel().h() * 0.5f);
        InputEvent panelClick = mouseClick(panelX, panelY);
        InputEvent worldClick = mouseClick(100, 100);
        assertTrue(CoopOverlayHud.model().isPointOnPanel(panelX, panelY),
                "fixture: that point is on the panel");

        blocker.processCampaignInputPreCore(List.of(f4.proxy(), esc.proxy(), worldKey.proxy(),
                panelClick.proxy(), worldClick.proxy()));

        assertFalse(f4.consumed, "F4 must reach the panel's listener while the partner holds the claim");
        assertFalse(esc.consumed, "Esc is the panel's close key while it is open");
        assertFalse(panelClick.consumed, "a click on the panel belongs to the panel");
        assertTrue(worldKey.consumed, "every other key is still the partner's claim");
        assertTrue(worldClick.consumed, "a click beside the panel is still world input and still blocked");
    }

    @Test
    void aClosedPanelOwnsNothingButItsToggleKey() {
        CoopCampaignInputBlocker blocker = new CoopCampaignInputBlocker();
        blocker.setInteractionBlocked(true);
        CoopOverlayHud.model().close();

        InputEvent f4 = keyEvent(CoopOverlayHud.TOGGLE_KEY);
        InputEvent mouse = mouseClick(960, 40);

        blocker.processCampaignInputPreCore(List.of(f4.proxy(), mouse.proxy()));

        assertFalse(f4.consumed, "the toggle key opens the panel even for a blocked guest");
        assertTrue(mouse.consumed, "a closed panel must not become a hole in the block");
    }

    // ---- 3. the action switch ----------------------------------------------------------------------

    @Test
    void anUnknownActionIdIsOneFeedLineAndNoException() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(location(), null);

        pump.onCoopOverlayAction("trade.credits");
        pump.onCoopOverlayAction(null);
        pump.onCoopOverlayAction("");

        assertEquals(1, feed.stream().filter(line -> line.contains("trade.credits")).count(),
                "one line per unwired press: " + feed);
        assertTrue(feed.stream().anyMatch(line -> line.contains("\"?\"")), feed.toString());
    }

    @Test
    void theFleetCardRowIsTheSameEntryPointAsF9() {
        CoopNetPump pump = pump(hostWithGuests(1));
        LocationAPI here = installSector(location(), null);
        addFleet(here, mirror("guest-a", here, 2, null));

        pump.onCoopOverlayAction("partner.fleet");

        assertEquals(1, shownFleets.size(), "the passive card view opened once: " + shownFleets);
    }

    @Test
    void theTradeRowOpensTheNativeTradeDialogAndAddressesThePartner() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(location(), null);

        pump.onCoopOverlayAction("trade.open");

        assertTrue(service.sent.stream().anyMatch(m -> m.type() == CoopMessages.Type.TRADE_SYNC),
                "a trade frame went out: " + service.sent.stream().map(CoopMessages.Message::type).toList());
        assertEquals(List.of("guest-a"), service.sendToTargets,
                "the offer is unicast to the partner, not broadcast");
    }

    @Test
    void theMarkRowSendsTheSameMapMarkAsF10() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(location(), null);

        pump.onCoopOverlayAction("mark.here");

        assertTrue(service.sent.stream().anyMatch(m -> m.type() == CoopMessages.Type.MAP_MARK),
                "F10's message, from the panel: " + service.sent.stream().map(CoopMessages.Message::type).toList());
    }

    @Test
    void theKickRowRemovesTheOnlyGuestThroughTheExistingKick() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(location(), null);
        service.attachedPeers.add("guest-a");

        pump.onCoopOverlayAction("players.kick");

        CoopMessages.Message leave = service.lastOfType(CoopMessages.Type.SESSION_LEAVE);
        assertEquals(CoopNetPump.KICK_REASON, CoopMessages.parseSessionLeaveReason(leave),
                "the removal carries the kick reason");
        assertEquals(List.of("guest-a"), service.sendToTargets, "the kick is unicast");
    }

    @Test
    void aKickPrefixNamesItsTarget() {
        CoopNetPump pump = pump(hostWithGuests(2));
        installSector(location(), null);
        service.attachedPeers.add("guest-b");

        pump.onCoopOverlayAction(CoopNetPump.COOP_OVERLAY_KICK_PREFIX + "guest-b");

        assertEquals(List.of("guest-b"), service.sendToTargets,
                "the row that names its target kicks that target");
    }

    @Test
    void theOptionsRowOpensTheExistingIntelPageAndStandsThePanelDown() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(location(), null);
        CoopOverlayHud.model().open();

        pump.onCoopOverlayAction("options.page");

        assertEquals(List.of(CoreUITabId.INTEL), coreTabs,
                "the intel screen the Coop Options page lives on: " + coreTabs);
        assertFalse(CoopOverlayHud.isOpen(), "the panel steps aside for a full screen");
    }

    @Test
    void theWhereAndRosterRowsSpeakOnTheFeed() {
        CoopNetPump pump = pump(hostWithGuests(1));
        LocationAPI here = installSector(location(), null);
        addFleet(here, mirror("guest-a", here, 2, null));

        pump.onCoopOverlayAction("partner.where");
        pump.onCoopOverlayAction("players.roster");
        pump.onCoopOverlayAction("mark.clear");
        pump.onCoopOverlayAction("battle.join");
        pump.onCoopOverlayAction("partner.dialog");

        assertTrue(feed.stream().anyMatch(line -> line.contains("Guest A")), feed.toString());
        assertTrue(feed.stream().anyMatch(line -> line.startsWith("Co-op: in session")), feed.toString());
        assertTrue(feed.stream().anyMatch(line -> line.contains("mark was cleared")), feed.toString());
        assertTrue(feed.stream().anyMatch(line -> line.contains("reinforcement prompt")), feed.toString());
        assertFalse(feed.stream().anyMatch(line -> line.contains("not wired")),
                "no known id may fall through to the unwired line: " + feed);
    }

    // ---- 4. the live rows --------------------------------------------------------------------------

    @Test
    void theRowsDescribeTheLiveSession() {
        CoopNetPump pump = pump(hostWithGuests(1));
        LocationAPI here = installSector(location(), null);
        addFleet(here, mirror("guest-a", here, 3, null));

        pump.refreshCoopOverlayRows();

        CoopOverlayModel.Row where = row(CoopOverlayModel.Tab.PARTNER, "partner.where");
        assertNotNull(where, "the partner row is fed: " + CoopOverlayHud.model().rows(CoopOverlayModel.Tab.PARTNER));
        assertTrue(where.label(true).contains("Guest A"), where.label(true));
        assertTrue(where.label(true).contains("Corvus"), where.label(true));
        assertTrue(where.enabled(), "a mirror in this system makes the row actionable");

        CoopOverlayModel.Row fleet = row(CoopOverlayModel.Tab.PARTNER, "partner.fleet");
        assertTrue(fleet.enabled(), "F9 is available while the mirror is here");

        CoopOverlayModel.Row roster = row(CoopOverlayModel.Tab.PLAYERS, "players.roster");
        assertNotNull(roster);
        assertTrue(roster.label(false).contains("2"), "host + one guest: " + roster.label(false));
        assertNotNull(row(CoopOverlayModel.Tab.PLAYERS, CoopNetPump.COOP_OVERLAY_KICK_PREFIX + "guest-a"),
                "a named removal row per guest: "
                        + CoopOverlayHud.model().rows(CoopOverlayModel.Tab.PLAYERS));
        assertNull(row(CoopOverlayModel.Tab.PARTNER, "battle.join"),
                "no battle, no join row: " + CoopOverlayHud.model().rows(CoopOverlayModel.Tab.PARTNER));
    }

    @Test
    void aPartnerInBattleAddsTheJoinRowAsThePrimary() {
        CoopNetPump pump = pump(hostWithGuests(1));
        LocationAPI here = installSector(location(), null);
        addFleet(here, mirror("guest-a", here, 2, battle()));

        pump.refreshCoopOverlayRows();

        CoopOverlayModel.Row join = row(CoopOverlayModel.Tab.PARTNER, "battle.join");
        assertNotNull(join, "the battle row appears: " + CoopOverlayHud.model().rows(CoopOverlayModel.Tab.PARTNER));
        assertTrue(join.primary(), "it becomes the tab's one orange button");
        assertNull(row(CoopOverlayModel.Tab.PARTNER, "partner.mark"),
                "the mark button steps aside for the join");
    }

    @Test
    void aSecondRefreshInsideOneHundredMillisecondsRebuildsNothing() {
        CoopNetPump pump = pump(hostWithGuests(1));
        installSector(location(), null);

        pump.refreshCoopOverlayRows();
        pump.refreshCoopOverlayRows();
        assertEquals(1, pump.coopOverlayRowBuilds(), "two calls, one 100 ms tick, one rebuild");

        clock[0] += CoopNetPump.COOP_OVERLAY_REFRESH_MILLIS - 1;
        pump.refreshCoopOverlayRows();
        assertEquals(1, pump.coopOverlayRowBuilds(), "still inside the window");

        clock[0] += 1;
        pump.refreshCoopOverlayRows();
        assertEquals(2, pump.coopOverlayRowBuilds(), "the next tick rebuilds");
    }

    // ---- fixtures -----------------------------------------------------------------------------------

    private CoopNetPump pump(coop.session.CoopSessionState session) {
        service = new RecordingNetService("host-player".equals(session.localPlayerId())
                ? CoopConnectionRole.HOST : CoopConnectionRole.GUEST);
        return new CoopNetPump(service, session, () -> clock[0]);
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

    /** The one row with {@code id} on {@code tab}, or null. */
    private static CoopOverlayModel.Row row(CoopOverlayModel.Tab tab, String id) {
        for (CoopOverlayModel.Row row : CoopOverlayHud.model().rows(tab)) {
            if (row.id().equals(id)) {
                return row;
            }
        }
        return null;
    }

    private static void assertNull(Object value, String message) {
        org.junit.jupiter.api.Assertions.assertNull(value, message);
    }

    private LocationAPI location() {
        return (LocationAPI) Proxy.newProxyInstance(
                LocationAPI.class.getClassLoader(), new Class<?>[]{LocationAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> "loc-corvus";
                    case "getName" -> "Corvus";
                    case "isHyperspace" -> false;
                    case "getFleets" -> fleets;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "location:Corvus";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private final List<CampaignFleetAPI> fleets = new ArrayList<>();

    private void addFleet(LocationAPI location, CampaignFleetAPI fleet) {
        fleets.add(fleet);
    }

    /** A player mirror: the tags the pump's scan reads, plus a battle when one is given. */
    private static CampaignFleetAPI mirror(String ownerId, LocationAPI where, int members,
                                           BattleAPI battle) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(CoopMirrorTags.PLAYER_MIRROR_TAG, Boolean.TRUE);
        values.put(CoopMirrorTags.PLAYER_MIRROR_OWNER_ID, ownerId);
        MemoryAPI memory = (MemoryAPI) Proxy.newProxyInstance(
                MemoryAPI.class.getClassLoader(), new Class<?>[]{MemoryAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBoolean" -> Boolean.TRUE.equals(values.get((String) args[0]));
                    case "getString" -> (String) values.get((String) args[0]);
                    case "get" -> values.get((String) args[0]);
                    case "contains" -> values.containsKey((String) args[0]);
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
                    case "getBattle" -> battle;
                    case "getName" -> "Mirror " + ownerId;
                    case "isAlive" -> true;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "mirror:" + ownerId;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /** A battle id, as far as the panel's row is concerned: something that is not this player's. */
    private static BattleAPI battle() {
        return (BattleAPI) Proxy.newProxyInstance(
                BattleAPI.class.getClassLoader(), new Class<?>[]{BattleAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "battle";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    /**
     * A sector whose player stands in {@code here}, plus a campaign UI that records the two calls the
     * panel's actions make ({@code showCoreUITab}, {@code showInteractionDialog}) and the feed. The
     * returned value is the location itself, so a mirror added to it is "in this system" by identity.
     */
    private LocationAPI installSector(LocationAPI here, List<Object> listeners) {
        sector(listeners == null ? new ArrayList<>() : listeners, here, null);
        return here;
    }

    private SectorAPI sector(List<Object> listeners, LocationAPI here, BattleAPI playerBattle) {
        CampaignFleetAPI player = playerFleet(here, playerBattle);
        CampaignUIAPI ui = campaignUi();
        ListenerManagerAPI manager = listenerManager(listeners);
        SectorAPI sector = (SectorAPI) Proxy.newProxyInstance(
                SectorAPI.class.getClassLoader(), new Class<?>[]{SectorAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getPlayerFleet" -> player;
                    case "getCampaignUI" -> ui;
                    case "getListenerManager" -> manager;
                    case "getHyperspace" -> here;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "sector";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        Global.setSector(sector);
        return sector;
    }

    private static CampaignFleetAPI playerFleet(LocationAPI here, BattleAPI battle) {
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContainingLocation" -> here;
                    case "getLocation" -> new Vector2f(0f, 0f);
                    case "getBattle" -> battle;
                    case "getFleetData" -> null;
                    case "getName" -> "Player";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "playerFleet";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private static ListenerManagerAPI listenerManager(List<Object> listeners) {
        return (ListenerManagerAPI) Proxy.newProxyInstance(
                ListenerManagerAPI.class.getClassLoader(), new Class<?>[]{ListenerManagerAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "addListener" -> {
                        listeners.add(args[0]);
                        yield null;
                    }
                    case "removeListenerOfClass" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "listenerManager";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private CampaignUIAPI campaignUi() {
        InteractionDialogAPI[] current = new InteractionDialogAPI[1];
        return (CampaignUIAPI) Proxy.newProxyInstance(
                CampaignUIAPI.class.getClassLoader(), new Class<?>[]{CampaignUIAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "showCoreUITab" -> {
                        coreTabs.add((CoreUITabId) args[0]);
                        yield null;
                    }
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
                    case "isHideUI" -> false;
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

    /** The dialog the fake UI hands back, with the surfaces the cards and the trade dialog touch. */
    private InteractionDialogAPI newDialog() {
        OptionPanelAPI options = (OptionPanelAPI) Proxy.newProxyInstance(
                OptionPanelAPI.class.getClassLoader(), new Class<?>[]{OptionPanelAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasOption" -> false;
                    case "hasOptions" -> false;
                    case "getNumOptions" -> 0;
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
                        shownFleets.add(String.valueOf(args[0]));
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
                    case "getInteractionTarget" -> null;
                    case "setOptionOnEscape", "dismiss", "setTextWidth", "setPromptText" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "interactionDialog";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    // ---- input events ------------------------------------------------------------------------------

    /** One {@link InputEventAPI} the blocker can classify, with the one bit it records back. */
    private static final class InputEvent {
        private final boolean keyboard;
        private final boolean mouseDown;
        private final boolean keyDown;
        private final int value;
        private final int x;
        private final int y;
        private boolean consumed;

        private InputEvent(boolean keyboard, boolean mouseDown, boolean keyDown, int value,
                           int x, int y) {
            this.keyboard = keyboard;
            this.mouseDown = mouseDown;
            this.keyDown = keyDown;
            this.value = value;
            this.x = x;
            this.y = y;
        }

        private InputEventAPI proxy() {
            return (InputEventAPI) Proxy.newProxyInstance(
                    InputEventAPI.class.getClassLoader(), new Class<?>[]{InputEventAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "isKeyboardEvent" -> keyboard;
                        case "isMouseEvent" -> !keyboard;
                        case "isMouseDownEvent" -> mouseDown;
                        case "isMouseUpEvent", "isMouseMoveEvent", "isMouseScrollEvent" -> false;
                        case "isKeyDownEvent" -> keyDown;
                        case "isRepeat" -> false;
                        case "getEventValue" -> value;
                        case "getX" -> x;
                        case "getY" -> y;
                        case "isConsumed" -> consumed;
                        case "consume" -> {
                            consumed = true;
                            yield null;
                        }
                        case "isControlActivated", "isControlDownEvent", "isControlUpEvent" -> false;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "toString" -> keyboard ? "key:" + value : "mouse:" + x + "," + y;
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    });
        }
    }

    private static InputEvent keyEvent(int keyCode) {
        return new InputEvent(true, false, true, keyCode, 0, 0);
    }

    private static InputEvent mouseClick(int x, int y) {
        return new InputEvent(false, true, false, coop.ui.CoopPingMode.MOUSE_LEFT, x, y);
    }
}

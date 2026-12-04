package coop.ui;

import coop.config.CoopOptionsRegistry;
import coop.config.CoopOptionsStore;
import coop.net.CoopConnectionRole;
import coop.net.CoopInGameInvite;
import coop.net.CoopNetStartupConfig;
import coop.net.CoopPortMapper;
import coop.net.CoopPreGameLobby;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class CoopInGameLauncherTest {

    @AfterEach
    void clearSeedProp() {
        System.clearProperty(CoopOptionsRegistry.NEW_GAME_SEED);
        System.clearProperty(CoopOptionsRegistry.ADOPT_CAMPAIGN_ID);
        System.clearProperty(CoopOptionsRegistry.MAX_GUESTS);
        CoopUiLang.resetForTests();
    }

    @Test
    void theHostScreenShipsPort7777AndNoPasswordNoMatterWhatEarlierSessionsDid() {
        CoopInGameLauncherSession session = new CoopInGameLauncherSession();
        // The field defaults, before init() has touched the settings store at all: this is what the
        // host screen shows on a cold start. A remembered port or password must never appear here -
        // that is how the lobby came up on 7788 behind a password nobody chose.
        assertEquals("7777", session.hostPort());
        assertEquals("", session.hostPassword());
        assertEquals(CoopInGameLauncherSession.DEFAULT_PORT, 7777);
    }

    @Test
    void aPortRememberedInTheSettingsFileDoesNotComeBackAsTheHostPort() {
        // The settings file kept the port of the last session; the host screen used to adopt it, so
        // the game listened on 7788 while the guest was told 7777.
        org.json.JSONObject common = new org.json.JSONObject();
        try {
            common.put(CoopOptionsRegistry.HOST_PORT, "7788");
        } catch (org.json.JSONException ex) {
            throw new IllegalStateException(ex);
        }
        CoopOptionsStore.JsonSource source = new CoopOptionsStore.JsonSource() {
            @Override public org.json.JSONObject shipped() { return null; }
            @Override public org.json.JSONObject common() { return common; }
        };
        CoopOptionsStore store = new CoopOptionsStore(source, new Properties()::getProperty);

        CoopInGameLauncherSession session = new CoopInGameLauncherSession();
        session.syncFromStore(store);
        assertEquals("7777", session.hostPort(),
                "a remembered 7788 is not a launch port: the screen must open on 7777");

        // A port passed by the launcher IS the launch and must be shown as-is.
        System.setProperty(CoopOptionsRegistry.HOST_PORT, "7788");
        try {
            CoopInGameLauncherSession launched = new CoopInGameLauncherSession();
            launched.syncFromStore(store);
            assertEquals("7788", launched.hostPort(),
                    "a port the launcher passed is the port this session runs on");
        } finally {
            System.clearProperty(CoopOptionsRegistry.HOST_PORT);
        }
    }

    @Test
    void inGameLanguageToggleSwitchesSharedUiLangBetweenEnAndRu() {
        CoopUiLang.setRussian(false);
        assertFalse(CoopUiLang.isRussian());
        assertEquals("EN / RU", CoopUiLang.shortToggleLabel());
        assertEquals("Turn on", CoopUiLang.tr("Turn on", "Включить"));

        CoopOptionsPage optionsPage = new CoopOptionsPage();
        optionsPage.buttonPressConfirmed(CoopOptionsPage.BUTTON_TOGGLE_LANG, null);
        assertTrue(CoopUiLang.isRussian());
        assertEquals("RU / EN", CoopUiLang.shortToggleLabel());
        assertEquals("Включить", CoopUiLang.tr("Turn on", "Включить"));

        CoopSessionIntel sessionIntel = new CoopSessionIntel();
        sessionIntel.buttonPressConfirmed(CoopSessionIntel.BUTTON_TOGGLE_LANG, null);
        assertFalse(CoopUiLang.isRussian());
    }

    @Test
    void inviteFormatsAndRoundTripsIpv4Ipv6AndWorldParams() {
        String seed = CoopInGameInvite.generateSeed();
        assertNull(CoopNetStartupConfig.validateNewGameSeed(seed), "Generated seed must validate: " + seed);
        String pw = CoopInGameInvite.generatePassword();
        assertEquals(10, pw.length());

        String uri = CoopInGameInvite.format("203.0.113.9", 7777, seed, "p@ss w+1", "small", "young", "save_alpha");
        CoopInGameInvite.Parsed parsed = CoopInGameInvite.parse(uri);
        assertTrue(parsed.ok(), parsed.error());
        assertEquals("203.0.113.9", parsed.invite().host());
        assertEquals(7777, parsed.invite().port());
        assertEquals(seed, parsed.invite().seed());
        assertEquals("p@ss w+1", parsed.invite().password());
        assertEquals("small", parsed.invite().sectorSize());
        assertEquals("young", parsed.invite().sectorAge());
        assertEquals("save_alpha", parsed.invite().campaignId());

        String ipv6Uri = CoopInGameInvite.format("2001:db8::1", 8888, "", "", "", "", "");
        assertEquals("coop://[2001:db8::1]:8888/", ipv6Uri);
        CoopInGameInvite.Parsed parsedV6 = CoopInGameInvite.parse(ipv6Uri);
        assertTrue(parsedV6.ok(), parsedV6.error());
        assertEquals("2001:db8::1", parsedV6.invite().host());
        assertEquals(8888, parsedV6.invite().port());
    }

    @Test
    void inviteRejectsMalformedInputs() {
        assertFalse(CoopInGameInvite.parse("").ok());
        assertFalse(CoopInGameInvite.parse("http://1.2.3.4:7777").ok());
        assertFalse(CoopInGameInvite.parse("coop://1.2.3.4").ok());
        assertFalse(CoopInGameInvite.parse("coop://1.2.3.4:99999").ok());
    }

    @Test
    void sessionArmsHostGuestAndDisablesCleanlyThroughOptionsStore() {
        InMemoryJsonSource jsonSource = new InMemoryJsonSource();
        Properties props = new Properties();
        // R2c: the password is not a setting, so the store cannot carry it; the session hands it to
        // the process as a system property instead. This store reads the real property layer, which
        // is what CoopOptionsStore.system() does in the game.
        CoopOptionsStore store = new CoopOptionsStore(jsonSource, System::getProperty);
        System.clearProperty(CoopOptionsRegistry.PASSWORD);
        try {
            sessionArmsHostGuestAndDisablesCleanly(store, jsonSource);
        } finally {
            System.clearProperty(CoopOptionsRegistry.PASSWORD);
        }
    }

    private void sessionArmsHostGuestAndDisablesCleanly(CoopOptionsStore store,
                                                       InMemoryJsonSource jsonSource) {
        CoopInGameLauncherSession session = new CoopInGameLauncherSession();
        session.setRussian(false);
        session.setHostAddress("192.168.1.50");
        session.setHostPort("7788");
        session.setHostPassword("secret99");
        String seed = CoopInGameInvite.generateSeed();
        session.setHostSeed(seed);
        session.cycleSectorSize(); // small

        assertTrue(session.applyHostConfig(store));
        assertEquals(CoopConnectionRole.HOST, session.armedRole());
        assertEquals("CO-OP · HOST :7788", session.titleButtonLabel());
        assertEquals(seed, System.getProperty(CoopOptionsRegistry.NEW_GAME_SEED));

        CoopNetStartupConfig hostCfg = CoopNetStartupConfig.from(store);
        assertTrue(hostCfg.isPresent());
        assertEquals(CoopConnectionRole.HOST, hostCfg.role());
        assertEquals(7788, hostCfg.port());
        assertEquals("secret99", hostCfg.password());
        // R2c: the session carries it in memory; the settings file must not.
        assertEquals("secret99", System.getProperty(CoopOptionsRegistry.PASSWORD));
        assertFalse(jsonSource.common.has(CoopOptionsRegistry.PASSWORD),
                "the password must never be written to coop_options.json.data: " + jsonSource.common);
        assertEquals(seed, store.rawOneShot(CoopOptionsRegistry.NEW_GAME_SEED));
        assertEquals("small", store.rawOneShot(CoopOptionsRegistry.SECTOR_SIZE));

        // Now paste the host invite into a guest session
        String invite = session.buildHostInvite();
        assertTrue(invite.startsWith("coop://192.168.1.50:7788/?"));

        CoopInGameLauncherSession guest = new CoopInGameLauncherSession();
        guest.setRussian(true);
        assertTrue(guest.applyPastedInvite(invite));
        assertTrue(guest.applyGuestConfig(store));
        assertEquals(CoopConnectionRole.GUEST, guest.armedRole());
        assertEquals("CO-OP · ГОСТЬ", guest.titleButtonLabel());

        CoopNetStartupConfig guestCfg = CoopNetStartupConfig.from(store);
        assertTrue(guestCfg.isPresent());
        assertEquals(CoopConnectionRole.GUEST, guestCfg.role());
        assertEquals("192.168.1.50", guestCfg.host());
        assertEquals(7788, guestCfg.port());
        assertEquals("secret99", guestCfg.password());
        assertEquals(seed, store.rawOneShot(CoopOptionsRegistry.NEW_GAME_SEED));

        // Disabling restores singleplayer cleanly
        guest.disableCoop(store);
        assertEquals(CoopConnectionRole.NONE, guest.armedRole());
        assertEquals("CO-OP", guest.titleButtonLabel());
        assertFalse(CoopNetStartupConfig.from(store).isPresent());
        assertNull(System.getProperty(CoopOptionsRegistry.NEW_GAME_SEED));
        assertNull(System.getProperty(CoopOptionsRegistry.PASSWORD),
                "disabling co-op forgets the session password");
    }

    @Test
    void guestDownloadFromPreGameLobbyArmsOneShotAdoptCampaignId() throws Exception {
        CoopPreGameLobby host = new CoopPreGameLobby();
        CoopInGameLauncherSession guest = new CoopInGameLauncherSession();
        guest.setPlayerName("denis");
        try {
            assertTrue(host.startHost(0, "pw", "Host", "MN-11223344", "normal", "mixed", 1_000L));
            guest.setGuestHost("127.0.0.1");
            guest.setGuestPort(String.valueOf(host.boundPort()));
            guest.setGuestPassword("pw");
            assertTrue(guest.quickConnectLastSettings(null));

            long now = 1_000L;
            for (int i = 0; i < 40; i++) {
                now += 25L;
                host.tick(now);
                guest.tickPreGameLobby(null);
                if (guest.preGameLobby().state() == CoopPreGameLobby.State.IN_LOBBY) {
                    break;
                }
                Thread.sleep(10);
            }
            guest.toggleLobbyReady();
            for (int i = 0; i < 40; i++) {
                now += 25L;
                host.tick(now);
                guest.tickPreGameLobby(null);
                if (host.allReady()) {
                    break;
                }
                Thread.sleep(10);
            }
            assertTrue(host.allReady());

            byte[] zipBytes = new byte[1024];
            for (int i = 0; i < zipBytes.length; i++) {
                zipBytes[i] = (byte) (i & 0xFF);
            }
            assertTrue(host.triggerHostStartWithSave("save_shared", zipBytes, now + 25L));
            for (int i = 0; i < 60; i++) {
                now += 25L;
                host.tick(now);
                guest.tickPreGameLobby(null);
                if ("true".equals(System.getProperty(CoopOptionsRegistry.ADOPT_CAMPAIGN_ID))) {
                    break;
                }
                Thread.sleep(10);
            }
            assertEquals("true", System.getProperty(CoopOptionsRegistry.ADOPT_CAMPAIGN_ID));
        } finally {
            System.clearProperty(CoopOptionsRegistry.ADOPT_CAMPAIGN_ID);
            host.stop();
            guest.leavePreGameLobby();
        }
    }

    @Test
    void titleScreenHostLobbyStartsPortMapperPromotesLanIpAndKeepsLeaseOnCampaignTransition() throws Exception {
        assertTrue(CoopInGameLauncherSession.isPrivateIpv4Address(""));
        assertTrue(CoopInGameLauncherSession.isPrivateIpv4Address("10.2.3.12"));
        assertTrue(CoopInGameLauncherSession.isPrivateIpv4Address("192.168.1.50"));
        assertTrue(CoopInGameLauncherSession.isPrivateIpv4Address("172.16.0.1"));
        assertTrue(CoopInGameLauncherSession.isPrivateIpv4Address("100.64.1.2"));
        assertFalse(CoopInGameLauncherSession.isPrivateIpv4Address("46.160.242.48"));

        int freePort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            freePort = probe.getLocalPort();
        }
        CoopInGameLauncherSession session = new CoopInGameLauncherSession();
        session.setRussian(false);
        session.setPlayerName("Artur");
        session.setHostAddress("10.2.3.12");
        session.setHostPort(String.valueOf(freePort));

        java.util.List<Integer> startedPorts = new java.util.ArrayList<>();
        session.setLobbyPortMapperFactoryForTests((port, enabled) -> {
            startedPorts.add(port);
            return CoopPortMapper.start(port, false, System::currentTimeMillis);
        });
        try {
            assertTrue(session.openHostLobby(null));
            assertEquals(java.util.List.of(freePort), startedPorts);
            assertNotNull(session.lobbyPortMapperForTests());

            // Ticking ticks the mapper cleanly without failing
            session.tickPreGameLobby(null);

            // Mapped public IP promotes private LAN hostAddress and updates status
            assertTrue(session.applyLobbyPortMapperResult(new CoopPortMapper.Result(
                    CoopPortMapper.Tier.UPNP, "10.2.3.1", "MikroTik",
                    "46.160.242.48", freePort, false, "", true)));
            assertEquals("46.160.242.48", session.hostAddress());
            assertTrue(session.statusText().contains("46.160.242.48:" + freePort));

            // Explicit non-private hostAddress is preserved on re-map
            assertTrue(session.applyLobbyPortMapperResult(new CoopPortMapper.Result(
                    CoopPortMapper.Tier.UPNP, "10.2.3.1", "MikroTik",
                    "203.0.113.99", freePort, false, "", true)));
            assertEquals("46.160.242.48", session.hostAddress());

            // CGNAT warning and UPnP failure surface actionable status
            assertTrue(session.applyLobbyPortMapperResult(new CoopPortMapper.Result(
                    CoopPortMapper.Tier.UPNP, "10.2.3.1", "Router",
                    "100.64.5.5", freePort, true, "", true)));
            assertTrue(session.statusText().contains("CGNAT"));

            assertTrue(session.applyLobbyPortMapperResult(new CoopPortMapper.Result(
                    CoopPortMapper.Tier.NONE, "", "", "", 0, false, "no IGD", true)));
            assertTrue(session.statusText().contains("no IGD"));

            // Campaign transition closes local sockets without releasing router lease, then leave cleans up
            session.stopPreGameLobbyOnStateExit();
            assertNull(session.lobbyPortMapperForTests());
        } finally {
            session.leavePreGameLobby();
        }
    }

    private static final class InMemoryJsonSource implements CoopOptionsStore.JsonSource {
        private JSONObject common;

        InMemoryJsonSource() {
        }

        InMemoryJsonSource(JSONObject initial) {
            this.common = initial;
        }

        @Override
        public JSONObject shipped() {
            return null;
        }

        @Override
        public JSONObject common() {
            return common;
        }

        @Override
        public boolean writeCommon(JSONObject json) {
            this.common = json;
            return true;
        }
    }

    /**
     * R2: an empty nickname is "User" on both sides. It used to be the role literal, so a host with
     * no name showed up as "Хост" and its partner as "Гость" - two different placeholder words for
     * the same absence, and neither of them the default the docs promise.
     */
    @Test
    void anEmptyNicknameIsUserForBothTheHostAndTheGuest() {
        CoopInGameLauncherSession host = new CoopInGameLauncherSession();
        host.setPlayerName("");
        assertEquals("User", host.lobbyName());
        assertEquals(CoopInGameLauncherSession.DEFAULT_PLAYER_NAME, "User");

        CoopInGameLauncherSession guest = new CoopInGameLauncherSession();
        guest.setPlayerName("   ");
        assertEquals("User", guest.lobbyName());

        host.setPlayerName("Артур");
        assertEquals("Артур", host.lobbyName());
    }

    /** The name reaches the roster, not just the accessor: the host's own row is the lobby name. */
    @Test
    void theHostLobbySeatsTheConfiguredNameAndNotARoleLiteral() throws Exception {
        int freePort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            freePort = probe.getLocalPort();
        }
        CoopInGameLauncherSession session = new CoopInGameLauncherSession();
        session.setPlayerName("");
        session.setHostPort(String.valueOf(freePort));
        session.setHostSeed("MN-3333333");
        try {
            assertTrue(session.openHostLobby(null));
            assertEquals("User", session.preGameLobby().members().get(0).name());
        } finally {
            session.leavePreGameLobby();
        }
    }

    /**
     * R2: a guest that arrives at a full lobby is told so in words. Before this the host closed the
     * socket silently and the guest's status said "Host closed the lobby" - indistinguishable from
     * a crash.
     */
    @Test
    void aFullLobbyTellsTheRefusedGuestInWords() throws Exception {
        String previous = System.getProperty(CoopOptionsRegistry.MAX_GUESTS);
        System.setProperty(CoopOptionsRegistry.MAX_GUESTS, "1");
        int freePort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            freePort = probe.getLocalPort();
        }
        CoopInGameLauncherSession host = new CoopInGameLauncherSession();
        CoopInGameLauncherSession first = new CoopInGameLauncherSession();
        CoopInGameLauncherSession second = new CoopInGameLauncherSession();
        host.setRussian(false);
        try {
            host.setPlayerName("Host");
            host.setHostPort(String.valueOf(freePort));
            host.setHostSeed("MN-4444444");
            host.setLobbyPortMapperFactoryForTests((port, enabled) ->
                    CoopPortMapper.start(port, false, System::currentTimeMillis));
            assertTrue(host.openHostLobby(null));

            first.setPlayerName("First");
            first.setGuestHost("127.0.0.1");
            first.setGuestPort(String.valueOf(freePort));
            assertTrue(first.joinHostLobby(null));

            second.setPlayerName("Second");
            second.setGuestHost("127.0.0.1");
            second.setGuestPort(String.valueOf(freePort));
            assertTrue(second.joinHostLobby(null));

            for (int i = 0; i < 40; i++) {
                host.tickPreGameLobby(null);
                first.tickPreGameLobby(null);
                second.tickPreGameLobby(null);
                if (second.statusText().toLowerCase().contains("full")) {
                    break;
                }
                Thread.sleep(10);
            }

            assertTrue(second.statusText().toLowerCase().contains("full"),
                    "the refused guest must read why, not 'Host closed the lobby': "
                            + second.statusText());
            assertTrue(second.statusText().contains("1"),
                    "the line names the capacity that was reached: " + second.statusText());
        } finally {
            host.leavePreGameLobby();
            first.leavePreGameLobby();
            second.leavePreGameLobby();
            if (previous == null) {
                System.clearProperty(CoopOptionsRegistry.MAX_GUESTS);
            } else {
                System.setProperty(CoopOptionsRegistry.MAX_GUESTS, previous);
            }
        }
    }

    /**
     * R2: the Guest stepper is a real setting - it clamps to the 1..3 the wire supports, reaches the
     * live property the lobby and the next session read, and is persisted for the next launch.
     */
    @Test
    void theGuestsStepperClampsPersistsAndIsReadableWithoutRestart() {
        InMemoryJsonSource source = new InMemoryJsonSource(new JSONObject());
        CoopOptionsStore store = new CoopOptionsStore(source, new Properties()::getProperty);
        CoopInGameLauncherSession session = new CoopInGameLauncherSession();
        session.syncFromStore(store);

        assertEquals(1, session.guestSlots(), "the registry default seats one guest");
        assertEquals("1", store.string(CoopOptionsRegistry.MAX_GUESTS),
                "the launcher reads the capacity from the same store the session will");

        session.setGuestSlots(3, store);
        assertEquals(3, session.guestSlots());
        assertEquals("3", System.getProperty(CoopOptionsRegistry.MAX_GUESTS),
                "the property layer is live: the next accept and the next session see it");
        assertEquals("3", source.common().optString(CoopOptionsRegistry.MAX_GUESTS),
                "the choice is kept in the settings file for the next launch");

        session.setGuestSlots(9, store);
        assertEquals(3, session.guestSlots(), "4..9 is clamped to the Phase 27 cap");
        session.setGuestSlots(0, store);
        assertEquals(1, session.guestSlots(), "below one is clamped to one");

        session.cycleGuestSlots();
        assertEquals(2, session.guestSlots(), "1 -> 2 -> 3 -> 1, never a fourth slot");
        session.cycleGuestSlots();
        assertEquals(3, session.guestSlots());
        session.cycleGuestSlots();
        assertEquals(1, session.guestSlots());
    }
}

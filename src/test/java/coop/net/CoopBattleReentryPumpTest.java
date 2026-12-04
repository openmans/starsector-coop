package coop.net;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import coop.session.CoopSessionState;
import coop.testing.ProxyDefaults;
import coop.testing.RecordingNetService;
import coop.testing.TestSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.9 pump wiring: what a guest that dropped out of a battle does once the session resumes.
 *
 * <p>The decision table itself is {@code CoopBattleReentryTest}; here the two ends are pinned - the
 * reentry is armed on the guest's resume edge and eventually settles, with the honest feed line, when
 * there is no arena to rebuild, and the host never runs the guest half at all.
 */
class CoopBattleReentryPumpTest {

    @BeforeEach
    void clearHud() {
        coop.ui.CoopHudNotice.clear();
    }

    @AfterEach
    void clearGlobals() {
        Global.setSector(null);
        coop.ui.CoopHudNotice.clear();
        coop.ui.CoopSessionIntelFeed.uninstall();
    }

    @Test
    void anArenaLostToADropWithNothingToReturnToPostsTheCampaignLineOnce() {
        AtomicLong clock = new AtomicLong(1_000L);
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        RecordingUi ui = new RecordingUi();
        Global.setSector(ui.sector());
        CoopNetPump pump = new CoopNetPump(service, activeGuest(), clock::get);

        pump.noteClientArenaLostToDropForTest();
        pump.armBattleReentryForTest(1_000L);

        pump.advance(0f);
        assertTrue(ui.messages.isEmpty(), "still waiting for a battle that may still be there");
        assertEquals(1_000L, pump.battleReentryArmedAtForTest());

        clock.set(1_000L + 8_000L);
        pump.advance(0f);

        assertEquals(0L, pump.battleReentryArmedAtForTest(), "the wait is over, one way or another");
        assertEquals(1, ui.messages.size(), "one line, not one per frame: " + ui.messages);
        String line = ui.messages.get(0).toLowerCase();
        assertTrue(line.contains("кампании") || line.contains("campaign"),
                "the line says where the player ended up: " + ui.messages);
    }

    @Test
    void aPeerBattleKeepsTheWaitAliveAndThenSaysTheArenaCouldNotBeRebuilt() {
        AtomicLong clock = new AtomicLong(1_000L);
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        RecordingUi ui = new RecordingUi();
        Global.setSector(ui.sector());
        CoopNetPump pump = new CoopNetPump(service, activeGuest(), clock::get);

        pump.armBattleReentryForTest(1_000L);
        service.inbound.add(CoopMessages.battleBegin("session-a", 1L, 0L, "battle-h",
                "host-player", "Corvus", "Pirate Raiders", "", CoopMessages.BattleKind.PLAYER));

        pump.advance(0f);
        int before = ui.messages.size();
        assertEquals(1_000L, pump.battleReentryArmedAtForTest(),
                "a running battle is not given up on while its INIT may still be in flight");

        clock.set(1_000L + 8_000L);
        pump.advance(0f);

        assertEquals(0L, pump.battleReentryArmedAtForTest());
        assertEquals(before + 1, ui.messages.size(), "one give-up line: " + ui.messages);
        String line = ui.messages.get(ui.messages.size() - 1).toLowerCase();
        assertTrue(line.contains("бой") || line.contains("battle"),
                "the line names the battle it could not rebuild: " + ui.messages);
    }

    @Test
    void aPlainCampaignReconnectArmsNothingAndSaysNothing() {
        AtomicLong clock = new AtomicLong(1_000L);
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.GUEST);
        RecordingUi ui = new RecordingUi();
        Global.setSector(ui.sector());
        CoopNetPump pump = new CoopNetPump(service, activeGuest(), clock::get);

        pump.armBattleReentryForTest(1_000L);
        pump.advance(0f);

        assertEquals(0L, pump.battleReentryArmedAtForTest(),
                "nothing was lost to the drop, so the reentry is dropped silently");
        assertTrue(ui.messages.isEmpty());

        clock.set(1_000L + 8_000L);
        pump.advance(0f);
        assertTrue(ui.messages.isEmpty(), "and it stays silent: " + ui.messages);
    }

    @Test
    void theHostNeverRunsTheGuestHalf() {
        AtomicLong clock = new AtomicLong(1_000L);
        RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        RecordingUi ui = new RecordingUi();
        Global.setSector(ui.sector());
        CoopNetPump pump = new CoopNetPump(service, activeHost(), clock::get);

        pump.noteClientArenaLostToDropForTest();
        pump.armBattleReentryForTest(1_000L);
        pump.advance(0f);

        assertEquals(0L, pump.battleReentryArmedAtForTest(), "the authority has nothing to rebuild");
        assertTrue(ui.messages.isEmpty());
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static CoopSessionState activeHost() {
        CoopSessionState session = TestSessions.activeHostSession();
        session.releaseLobby();
        return session;
    }

    private static CoopSessionState activeGuest() {
        CoopSessionState session = TestSessions.activeGuestSession();
        session.releaseLobby();
        return session;
    }

    /** Just enough sector for {@link coop.ui.CoopFeed} to find a campaign UI to post into. */
    private static final class RecordingUi {
        private final List<String> messages = new ArrayList<>();

        SectorAPI sector() {
            CampaignUIAPI ui = (CampaignUIAPI) Proxy.newProxyInstance(
                    CampaignUIAPI.class.getClassLoader(),
                    new Class<?>[]{CampaignUIAPI.class},
                    (proxy, method, args) -> {
                        if ("addMessage".equals(method.getName()) && args != null && args.length > 0) {
                            messages.add(String.valueOf(args[0]));
                            return null;
                        }
                        return switch (method.getName()) {
                            case "toString" -> "CampaignUI";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> ProxyDefaults.defaultValue(method.getReturnType());
                        };
                    });
            return (SectorAPI) Proxy.newProxyInstance(
                    SectorAPI.class.getClassLoader(),
                    new Class<?>[]{SectorAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getCampaignUI" -> ui;
                        case "toString" -> "Sector";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    });
        }
    }
}

package coop.net;

import coop.ui.CoopSessionIntelFeed;
import coop.ui.CoopSessionStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R4: the one rule the HUD's session-health row cannot get wrong — it is drawn only while a gameplay
 * session is live, and it is silent otherwise.
 *
 * <p>Only the off-session side is asserted here. Reaching the live side needs a completed handshake,
 * a released lobby and a running clock; that path is the manual smoke pass, and everything the row
 * then says is covered by {@code CoopSessionStatusTest} against the formatter itself.
 */
class CoopPumpSessionStatusTest {

    @AfterEach
    void clearIntelFeed() {
        // Constructing a pump installs the intel feed as a static handle; leave the next class a clean
        // slate rather than a feed whose role nobody published.
        CoopSessionIntelFeed.uninstall();
    }

    @Test
    void aHostWithNoSessionReportsAnInactiveRow() {
        CoopNetPump pump = new CoopNetPump(new RoleService(CoopConnectionRole.HOST), () -> 1_000L);

        CoopSessionStatus status = pump.sessionStatus();

        assertFalse(status.active(), "a pump that has never hosted anything has no session");
        assertEquals("", CoopSessionStatus.format(status), "and the HUD draws nothing");
        assertFalse(status.healthy());
    }

    @Test
    void aGuestWithNoSessionReportsAnInactiveRow() {
        CoopNetPump pump = new CoopNetPump(new RoleService(CoopConnectionRole.GUEST), () -> 1_000L);

        CoopSessionStatus status = pump.sessionStatus();

        assertFalse(status.active());
        assertEquals("", CoopSessionStatus.format(status));
        assertTrue(status.players() <= CoopSessionStatus.DEFAULT_PLAYERS,
                "no session, no party: " + status.players());
    }

    @Test
    void aSoloPumpReportsAnInactiveRow() {
        CoopNetPump pump = new CoopNetPump(new RoleService(CoopConnectionRole.NONE), () -> 1_000L);

        assertFalse(pump.sessionStatus().active());
    }

    /** Only the role matters here; the rest of the transport is never reached by the accessor. */
    private static final class RoleService extends CoopNetService {
        private final CoopConnectionRole role;

        private RoleService(CoopConnectionRole role) {
            this.role = role;
        }

        @Override
        public CoopConnectionRole role() {
            return role;
        }
    }
}

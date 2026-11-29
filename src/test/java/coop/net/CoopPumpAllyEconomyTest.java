package coop.net;

import coop.ui.CoopAllyEconomy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HUD's half of the ally economy panel: a pump with no live session must answer "no panel" rather
 * than an empty one, because "solo" and "waiting for the partner's first sample" are different
 * screens. The live side needs a completed handshake and a released lobby, so what the panel says
 * once a sample arrives is covered by {@code CoopAllyEconomyTest} against the formatter itself.
 */
class CoopPumpAllyEconomyTest {

    @AfterEach
    void clearIntelFeed() {
        coop.ui.CoopSessionIntelFeed.uninstall();
        // Other tests in this suite flip the shared UI language; this file asserts English wording.
        coop.ui.CoopUiLang.resetForTests();
    }

    @Test
    void noSessionDrawsNoPanel() {
        assertNull(new CoopNetPump(new RoleService(CoopConnectionRole.HOST), () -> 1_000L).allyEconomy());
        assertNull(new CoopNetPump(new RoleService(CoopConnectionRole.GUEST), () -> 1_000L).allyEconomy());
        assertNull(new CoopNetPump(new RoleService(CoopConnectionRole.NONE), () -> 1_000L).allyEconomy());
    }

    /**
     * The panel is the formatter's decision, so an absent sample is "heading + no data", never a row
     * of zeroes that a player would read as an empty partner fleet.
     */
    @Test
    void anAbsentSampleWouldRenderAsNoData() {
        coop.ui.CoopUiLang.resetForTests();
        CoopAllyEconomy pending = CoopAllyEconomy.pending("Artur");

        assertTrue(CoopAllyEconomy.format(pending, 1_000L).get(1).contains("no data"));
    }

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

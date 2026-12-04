package coop.colony;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import coop.testing.ApiProxies;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R10.1: who governs a colony and who may therefore edit it.
 *
 * <p>The market is an interface proxy over a real map, which is exactly the shape the production
 * code reads: {@code getMemoryWithoutUpdate()} plus an id. Nothing here needs a sector.
 */
class CoopColonyGovernanceTest {

    @AfterEach
    void clearGlobals() {
        Global.setSector(null);
        Global.setSettings(null);
    }

    private static MarketAPI market(Map<String, Object> values) {
        MemoryAPI memory = ApiProxies.memory(values);
        return (MarketAPI) Proxy.newProxyInstance(
                MarketAPI.class.getClassLoader(), new Class<?>[]{MarketAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMemoryWithoutUpdate", "getMemory" -> memory;
                    case "getId" -> "market_test";
                    case "getName" -> "Test Colony";
                    case "toString" -> "Market";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    @Test
    void anUnassignedColonyIsEditableByAnybody() {
        CoopColonyGovernance.Governor governor = CoopColonyGovernance.Governor.UNASSIGNED;

        assertFalse(governor.isAssigned());
        assertTrue(CoopColonyGovernance.canEdit(governor, "host", false));
        assertTrue(CoopColonyGovernance.canEdit(governor, "guest", false));
    }

    @Test
    void onlyTheGovernorEditsAnAssignedUnsharedColony() {
        CoopColonyGovernance.Governor governor =
                new CoopColonyGovernance.Governor("host", "Host", false);

        assertTrue(CoopColonyGovernance.canEdit(governor, "host", false));
        assertFalse(CoopColonyGovernance.canEdit(governor, "guest", false));
    }

    @Test
    void sharedOrTheGlobalOptionLetsThePartnerEdit() {
        CoopColonyGovernance.Governor shared =
                new CoopColonyGovernance.Governor("host", "Host", true);

        assertTrue(CoopColonyGovernance.canEdit(shared, "guest", false));
        assertTrue(CoopColonyGovernance.canEdit(
                new CoopColonyGovernance.Governor("host", "Host", false), "guest", true));
    }

    @Test
    void theGovernorRecordRoundTripsThroughMarketMemory() {
        Map<String, Object> values = new LinkedHashMap<>();
        MarketAPI market = market(values);

        assertFalse(CoopColonyGovernance.read(market).isAssigned());

        CoopColonyGovernance.Governor written =
                new CoopColonyGovernance.Governor("guest-1", "Артур", true);
        assertTrue(CoopColonyGovernance.write(market, written));
        assertEquals(written, CoopColonyGovernance.read(market));
        assertEquals("guest-1", values.get(CoopColonyGovernance.MEMORY_GOVERNOR));
        assertEquals(Boolean.TRUE, values.get(CoopColonyGovernance.MEMORY_SHARED));

        CoopColonyGovernance.write(market, new CoopColonyGovernance.Governor("guest-1", "Артур", false));
        assertFalse(values.containsKey(CoopColonyGovernance.MEMORY_SHARED));
    }

    @Test
    void aSharedFlagWithoutAGovernorIsMeaningless() {
        CoopColonyGovernance.Governor governor =
                new CoopColonyGovernance.Governor("", "", true);

        assertFalse(governor.isAssigned());
        assertFalse(governor.shared());
    }

    @Test
    void founderIsTheDefaultGovernor() {
        CoopColonyGovernance.Governor resolved = CoopColonyGovernance.resolve(
                CoopColonyGovernance.Governor.UNASSIGNED, "guest-1", "host", "Host", true);

        assertEquals("guest-1", resolved.playerId());
        assertEquals("", resolved.name(), "only the founder's own client knows the name");
        assertFalse(resolved.shared());
    }

    @Test
    void theHostStampsItselfOnlyWhenNothingElseNamesAGovernor() {
        CoopColonyGovernance.Governor hostDefault = CoopColonyGovernance.resolve(
                CoopColonyGovernance.Governor.UNASSIGNED, "", "host", "Host", true);
        CoopColonyGovernance.Governor guestView = CoopColonyGovernance.resolve(
                CoopColonyGovernance.Governor.UNASSIGNED, "", "guest", "Guest", false);

        assertEquals("host", hostDefault.playerId());
        assertEquals("Host", hostDefault.name());
        assertFalse(guestView.isAssigned(), "a guest never invents a governor");
    }

    @Test
    void anExistingRecordWinsOverFounderAndHost() {
        CoopColonyGovernance.Governor stored =
                new CoopColonyGovernance.Governor("guest-1", "Guest", true);

        CoopColonyGovernance.Governor resolved = CoopColonyGovernance.resolve(
                stored, "host", "host", "Host", true);

        assertEquals(stored, resolved);
    }

    @Test
    void onlyTheGovernorMayMoveTheSeat() {
        CoopColonyGovernance.Governor local =
                new CoopColonyGovernance.Governor("host", "Host", false);

        assertTrue(CoopColonyGovernance.acceptsGovernorChange(local,
                new CoopColonyGovernance.Governor("host", "Host", true), "host", "guest"));
        assertTrue(CoopColonyGovernance.acceptsGovernorChange(local,
                new CoopColonyGovernance.Governor("guest", "Guest", false), "host", "guest"));
        assertFalse(CoopColonyGovernance.acceptsGovernorChange(local,
                new CoopColonyGovernance.Governor("guest", "Guest", false), "guest", "host"));
    }

    @Test
    void aTransferAddressedToThisClientIsAccepted() {
        CoopColonyGovernance.Governor local =
                new CoopColonyGovernance.Governor("host", "Host", false);

        assertTrue(CoopColonyGovernance.acceptsGovernorChange(local,
                new CoopColonyGovernance.Governor("guest", "Guest", false), "host", "guest"));
    }

    @Test
    void aStrangerCannotNameThemselvesGovernor() {
        CoopColonyGovernance.Governor local =
                new CoopColonyGovernance.Governor("host", "Host", false);

        assertFalse(CoopColonyGovernance.acceptsGovernorChange(local,
                new CoopColonyGovernance.Governor("guest", "Guest", false), "guest", "guest"));
    }

    @Test
    void systemClaimsLiveInSectorMemoryUnderAStableKey() {
        Map<String, Object> values = new LinkedHashMap<>();
        SectorAPI sector = ApiProxies.sectorWithMemory(ApiProxies.memory(values));
        Global.setSector(sector);

        assertEquals("", CoopColonyGovernance.readSystemClaim("corvus"));
        assertTrue(CoopColonyGovernance.writeSystemClaim("corvus", "host"));
        assertEquals("host", CoopColonyGovernance.readSystemClaim("corvus"));
        assertEquals("host", values.get(CoopColonyGovernance.systemClaimKey("corvus")));

        CoopColonyGovernance.writeSystemClaim("corvus", "");
        assertEquals("", CoopColonyGovernance.readSystemClaim("corvus"));
    }
}

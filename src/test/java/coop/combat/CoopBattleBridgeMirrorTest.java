package coop.combat;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.DeployedFleetMemberAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R5-2 M3: the battle bridge's mirror membership is per player now. Two guests must never be
 * seated on each other's hulls, and the old single-partner call must still answer the 1:1 question
 * exactly as it did.
 */
class CoopBattleBridgeMirrorTest {

    @BeforeEach
    void clearBefore() {
        CoopBattleBridge.clearPartnerMirrorFleet();
    }

    @AfterEach
    void clearAfter() {
        CoopBattleBridge.clearPartnerMirrorFleet();
    }

    @Test
    void twoMirrorSetsAreKeptApartAndTheAuthorityGetsTheRightOne() {
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", fleet("a-1", "a-2"));
        CoopBattleBridge.notePartnerMirrorFleet("guest-b", fleet("b-1"));

        assertEquals(Set.of("a-1", "a-2"), CoopBattleBridge.partnerMirrorMemberIds("guest-a"));
        assertEquals(Set.of("b-1"), CoopBattleBridge.partnerMirrorMemberIds("guest-b"));
        assertTrue(CoopBattleBridge.partnerMirrorMemberIds("guest-c").isEmpty(),
                "an unknown client does not inherit somebody else's mirror");

        CombatEngineAPI engine = engine("a-1", "a-2", "b-1", "unowned-ally");
        assertEquals(Set.of("a-1", "a-2"),
                CoopBattleBridge.collectAlliedShipIds(engine, "guest-a"));
        assertEquals(Set.of("b-1"),
                CoopBattleBridge.collectAlliedShipIds(engine, "guest-b"));
        assertEquals(Set.of("a-1", "a-2", "b-1"),
                CoopBattleBridge.collectAlliedShipIds(engine),
                "a generic ask is every remote mirror, and never the local fleet");
    }

    @Test
    void theOldSinglePartnerCallStillFeedsTheOneToOnePath() {
        CoopBattleBridge.notePartnerMirrorFleet(fleet("p-1", "p-2"));

        assertEquals(Set.of("p-1", "p-2"), CoopBattleBridge.partnerMirrorMemberIds(""));
        assertEquals(Set.of("p-1", "p-2"),
                CoopBattleBridge.partnerMirrorMemberIds("some-partner"),
                "one recorded mirror is the 1:1 answer for any caller");

        CombatEngineAPI engine = engine("p-1", "p-2", "unowned-ally");
        assertEquals(Set.of("p-1", "p-2"), CoopBattleBridge.collectAlliedShipIds(engine));
    }

    @Test
    void clearingOnePlayerLeavesTheOtherMirrorStanding() {
        CoopBattleBridge.notePartnerMirrorFleet("guest-a", fleet("a-1"));
        CoopBattleBridge.notePartnerMirrorFleet("guest-b", fleet("b-1"));

        CoopBattleBridge.clearPartnerMirrorFleet("guest-a");

        assertTrue(CoopBattleBridge.partnerMirrorMemberIds("guest-a").isEmpty());
        assertEquals(Set.of("b-1"), CoopBattleBridge.partnerMirrorMemberIds("guest-b"));
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static CampaignFleetAPI fleet(String... memberIds) {
        FleetDataAPI data = (FleetDataAPI) Proxy.newProxyInstance(
                FleetDataAPI.class.getClassLoader(),
                new Class<?>[]{FleetDataAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMembersListCopy" -> members(memberIds);
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "fleetDataProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(),
                new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetData" -> data;
                    case "getName" -> "Mirror Fleet";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "mirrorFleetProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private static List<FleetMemberAPI> members(String... ids) {
        List<FleetMemberAPI> members = new ArrayList<>();
        for (String id : ids) {
            members.add((FleetMemberAPI) Proxy.newProxyInstance(
                    FleetMemberAPI.class.getClassLoader(),
                    new Class<?>[]{FleetMemberAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getId" -> id;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "toString" -> "member:" + id;
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    }));
        }
        return members;
    }

    /** A side-0 battle where every listed member is deployed as an ally and the local ship is absent. */
    private static CombatEngineAPI engine(String... memberIds) {
        List<DeployedFleetMemberAPI> deployed = new ArrayList<>();
        for (String id : memberIds) {
            ShipAPI ship = ship(id);
            FleetMemberAPI member = members(id).get(0);
            deployed.add((DeployedFleetMemberAPI) Proxy.newProxyInstance(
                    DeployedFleetMemberAPI.class.getClassLoader(),
                    new Class<?>[]{DeployedFleetMemberAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "isAlly" -> true;
                        case "getShip" -> ship;
                        case "getMember" -> member;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "toString" -> "dfm:" + id;
                        default -> ProxyDefaults.defaultValue(method.getReturnType());
                    }));
        }
        CombatFleetManagerAPI manager = (CombatFleetManagerAPI) Proxy.newProxyInstance(
                CombatFleetManagerAPI.class.getClassLoader(),
                new Class<?>[]{CombatFleetManagerAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDeployedCopyDFM" -> deployed;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "fleetManagerProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (CombatEngineAPI) Proxy.newProxyInstance(
                CombatEngineAPI.class.getClassLoader(),
                new Class<?>[]{CombatEngineAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getFleetManager" -> manager;
                    case "getPlayerShip" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "combatEngineProxy";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private static ShipAPI ship(String id) {
        return (ShipAPI) Proxy.newProxyInstance(
                ShipAPI.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "ship:" + id;
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }
}

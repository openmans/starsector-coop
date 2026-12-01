package coop.combat.live;

import com.fs.starfarer.api.fleet.FleetMemberAPI;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static coop.testing.ProxyDefaults.defaultValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The arena's starter marker must never be promoted to the player ship: vanilla's
 * {@code CombatFleetManager} does that for a member that is owner 0, not an ally and a flagship.
 * The AI-ally arena therefore flags its marker as an ally — the difference between "the observer
 * watches the battle" and "the observer is stuck to the dummy commander's ship".
 */
class CoopArenaMarkerTest {

    @Test
    void theAllyMarkerIsFlaggedAsAnAlly() {
        List<String> calls = new ArrayList<>();
        FleetMemberAPI member = memberRecording(calls);

        CoopArenaMarker.neutralise(member);

        assertEquals(List.of("setAlly:true"), calls,
                "vanilla promotes owner-0 non-ally flagships, so the ally bit is the one that matters");
    }

    @Test
    void aMemberThatRefusesTheFlagDoesNotBreakTheArenaLaunch() {
        FleetMemberAPI member = (FleetMemberAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setAlly" -> throw new IllegalStateException("no ally flag here");
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });

        // Must not throw: a marker that cannot be flagged is swept by the client instead.
        CoopArenaMarker.neutralise(member);
    }

    @Test
    void aNullMemberIsIgnored() {
        CoopArenaMarker.neutralise(null);
    }

    private static FleetMemberAPI memberRecording(List<String> calls) {
        return (FleetMemberAPI) Proxy.newProxyInstance(
                CoopArenaMarkerTest.class.getClassLoader(),
                new Class<?>[]{FleetMemberAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setAlly" -> {
                        calls.add("setAlly:" + args[0]);
                        yield null;
                    }
                    case "setFlagship" -> {
                        calls.add("setFlagship:" + args[0]);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}

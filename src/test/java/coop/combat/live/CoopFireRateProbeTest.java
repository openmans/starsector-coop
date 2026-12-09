package coop.combat.live;

import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The fire-rate counter: what it counts, and the exact line the next report is grepped for.
 *
 * <p>It has to tell two things apart — a hull's own shots and the local copies of the authority's
 * shots, which the client spawns with zero damage — because on the client only the first is evidence
 * of the hull firing itself.
 */
class CoopFireRateProbeTest {

    @Test
    void everyShotIsCountedOncePerWindow() {
        CoopFireRateProbe probe = new CoopFireRateProbe();
        ShipAPI owner = ship();
        DamagingProjectileAPI a = projectile(owner, 100f);
        DamagingProjectileAPI b = projectile(owner, 100f);
        List<DamagingProjectileAPI> frame = List.of(a, b);

        probe.sample(frame, owner, false);
        probe.sample(frame, owner, false); // the same two, still alive next frame

        assertEquals(2, probe.drain(), "two shots, counted once each");
        assertEquals(0, probe.drain(), "and a drained window starts empty");
    }

    @Test
    void anotherHullSHotsAreNotThisHullSFire() {
        CoopFireRateProbe probe = new CoopFireRateProbe();
        ShipAPI owner = ship();
        ShipAPI other = ship();

        probe.sample(List.of(projectile(owner, 50f), projectile(other, 50f)), owner, false);

        assertEquals(1, probe.drain());
    }

    @Test
    void theClientSkipsTheZeroDamageCopiesOfTheAuthoritySShots() {
        CoopFireRateProbe probe = new CoopFireRateProbe();
        ShipAPI owner = ship();
        // A streamed shot: spawned locally with setDamageAmount(0f) and CollisionClass.NONE.
        DamagingProjectileAPI streamed = projectile(owner, 0f);

        probe.sample(List.of(streamed), owner, true);
        assertEquals(0, probe.drain(), "a visual copy is not the local hull firing");

        DamagingProjectileAPI own = projectile(owner, 120f);
        probe.sample(List.of(streamed, own), owner, true);
        assertEquals(1, probe.drain(), "a real local shot is");
    }

    @Test
    void theLineIsTheOneGrep() {
        assertEquals("Coop fire rate: netId=1 shotsLocal=0 shotsAuthority=37"
                        + " weaponTimeMult=1.0 engineTimeMult=1.0",
                CoopFireRateProbe.line(1, 0, 37, 1f, 1f));
        assertEquals("Coop fire rate: netId=4 shotsLocal=-1 shotsAuthority=0"
                        + " weaponTimeMult=2.5 engineTimeMult=0.33",
                CoopFireRateProbe.line(4, -1, 0, 2.5f, 1f / 3f));
        assertEquals("Coop fire rate: netId=2 shotsLocal=3 shotsAuthority=3"
                        + " weaponTimeMult=1.0 engineTimeMult=1.0",
                CoopFireRateProbe.line(2, 3, 3, Float.NaN, Float.POSITIVE_INFINITY),
                "a clock that cannot be read reads as 1.0");
    }

    // ---- fixtures --------------------------------------------------------------------------------

    private static ShipAPI ship() {
        return (ShipAPI) Proxy.newProxyInstance(CoopFireRateProbeTest.class.getClassLoader(),
                new Class<?>[]{ShipAPI.class}, (self, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    case "toString" -> "ship";
                    default -> null;
                });
    }

    private static DamagingProjectileAPI projectile(ShipAPI source, float damage) {
        InvocationHandler handler = (self, method, args) -> switch (method.getName()) {
            case "getSource" -> source;
            case "getDamageAmount" -> damage;
            case "hashCode" -> System.identityHashCode(self);
            case "equals" -> self == args[0];
            case "toString" -> "projectile(" + damage + ")";
            default -> null;
        };
        return (DamagingProjectileAPI) Proxy.newProxyInstance(
                CoopFireRateProbeTest.class.getClassLoader(),
                new Class<?>[]{DamagingProjectileAPI.class}, handler);
    }
}

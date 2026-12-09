package coop.combat.live;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The second half of the live-arena report: "shots — ours and theirs — fly a little way through the
 * shield and the hull, but the hits count correctly."
 *
 * <p>On the client a shot is a visual object with no collision; it is removed only by the
 * authority's hit packet, which is one round trip late. So the geometry the client uses to stop a
 * shot where it visibly hits has to be right, and the hold has to be reversible — a graze must be
 * let go again, or a wrong guess would delete a shot that was never going to hit.
 */
class CoopProjectileImpactTest {

    // ---- geometry ------------------------------------------------------------------------------

    @Test
    void aShotCrossingACircleStopsOnItsSurface() {
        CoopProjectileImpact.Blocker shield = CoopProjectileImpact.Blocker.circle(0f, 0f, 100f);
        CoopProjectileImpact.Impact hit = CoopProjectileImpact.first(
                -300f, 0f, 300f, 0f, List.of(shield));

        assertNotNull(hit, "a segment straight through the circle has to be an impact");
        assertEquals(-100f, hit.x(), 0.01f, "the entry point is on the near surface");
        assertEquals(0f, hit.y(), 0.01f);
        assertEquals(0, hit.blockerIndex());
        assertEquals(200f / 600f, hit.fraction(), 0.0001f);
    }

    @Test
    void aSegmentThatMissesIsNotAnImpact() {
        CoopProjectileImpact.Blocker shield = CoopProjectileImpact.Blocker.circle(0f, 0f, 100f);
        assertNull(CoopProjectileImpact.first(-300f, 150f, 300f, 150f, List.of(shield)));
    }

    @Test
    void aShotThatStartsInsideIsNotATrappedImpact() {
        // A projectile spawned inside a bubble (a nearby explosion, a held shot) must not be pinned
        // again: entry is the only event this predicts.
        CoopProjectileImpact.Blocker shield = CoopProjectileImpact.Blocker.circle(0f, 0f, 100f);
        assertNull(CoopProjectileImpact.first(0f, 0f, 50f, 0f, List.of(shield)));
        assertNull(CoopProjectileImpact.first(0f, 0f, -200f, 0f, List.of(shield)));
    }

    @Test
    void theNearestSurfaceWins() {
        CoopProjectileImpact.Blocker hull = CoopProjectileImpact.Blocker.circle(0f, 0f, 40f);
        CoopProjectileImpact.Blocker shield = CoopProjectileImpact.Blocker.circle(0f, 0f, 100f);
        CoopProjectileImpact.Impact hit = CoopProjectileImpact.first(
                -300f, 0f, 300f, 0f, List.of(hull, shield));

        assertNotNull(hit);
        assertEquals(1, hit.blockerIndex(), "the shield sits outside the hull and must be hit first");
        assertEquals(-100f, hit.x(), 0.01f);
    }

    @Test
    void twoShipsPickTheOneTheShotReachesFirst() {
        CoopProjectileImpact.Blocker near = CoopProjectileImpact.Blocker.circle(-120f, 0f, 60f);
        CoopProjectileImpact.Blocker far = CoopProjectileImpact.Blocker.circle(180f, 0f, 60f);
        CoopProjectileImpact.Impact hit = CoopProjectileImpact.first(
                -400f, 0f, 400f, 0f, List.of(far, near));

        assertNotNull(hit);
        assertEquals(1, hit.blockerIndex());
        assertEquals(-180f, hit.x(), 0.01f);
    }

    // ---- the arc window ------------------------------------------------------------------------

    @Test
    void aFrontShieldOnlyBlocksInsideItsArc() {
        // Facing east (0 degrees), 90 degrees wide: -45..45.
        CoopProjectileImpact.Blocker front = new CoopProjectileImpact.Blocker(0f, 0f, 100f, 0f, 90f);
        assertNotNull(CoopProjectileImpact.first(300f, 0f, 0f, 0f, List.of(front)),
                "a shot coming from dead ahead hits the shield");
        assertNull(CoopProjectileImpact.first(0f, 300f, 0f, 0f, List.of(front)),
                "a shot from the side passes outside a 90-degree front arc");
    }

    @Test
    void theArcWindowFollowsTheShieldsFacing() {
        // Facing north (90 degrees), 90 wide: 45..135.
        CoopProjectileImpact.Blocker front = new CoopProjectileImpact.Blocker(0f, 0f, 100f, 90f, 90f);
        assertNotNull(CoopProjectileImpact.first(0f, 300f, 0f, 0f, List.of(front)));
        assertNull(CoopProjectileImpact.first(300f, 0f, 0f, 0f, List.of(front)));
    }

    @Test
    void a360DegreeShieldBlocksFromEveryDirection() {
        // This is the arc the wire used to deliver as 0 (see CoopShieldPresentationTest) — a shield
        // that covers everything has to be able to block, and it is the ARRIVING arc value.
        float arc = CoopCombatNetCodec.unpackArc16(CoopCombatNetCodec.packArc16(360f));
        CoopProjectileImpact.Blocker all = new CoopProjectileImpact.Blocker(0f, 0f, 100f, 33f, arc);
        assertFalse(all.arcLimited());
        for (int deg = 0; deg < 360; deg += 15) {
            double rad = Math.toRadians(deg);
            float x = (float) (300f * Math.cos(rad));
            float y = (float) (300f * Math.sin(rad));
            assertNotNull(CoopProjectileImpact.first(x, y, 0f, 0f, List.of(all)),
                    "a 360-degree shield must block a shot from " + deg + " degrees");
        }
    }

    @Test
    void aWrappedBearingIsStillInsideTheArc() {
        // Facing -170 (=190), 90 wide: the window straddles the +-180 seam.
        CoopProjectileImpact.Blocker seam = new CoopProjectileImpact.Blocker(0f, 0f, 100f, 190f, 90f);
        assertTrue(seam.coversBearing(170f));
        assertTrue(seam.coversBearing(-170f));
        assertFalse(seam.coversBearing(0f));
    }

    // ---- the hold state machine ----------------------------------------------------------------

    @Test
    void aHeldShotWaitsOutTheRoundTripAndIsThenReleased() {
        CoopProjectileImpact.Holds holds = new CoopProjectileImpact.Holds();
        holds.hold(42, 10f, 20f, 300f, -50f, 1_000L);

        assertTrue(holds.isHeld(42));
        assertEquals(1, holds.size());
        assertFalse(holds.expired(42, 1_000L + CoopProjectileImpact.HOLD_MILLIS - 1));
        assertTrue(holds.expired(42, 1_000L + CoopProjectileImpact.HOLD_MILLIS));

        CoopProjectileImpact.Held released = holds.release(42);
        assertNotNull(released);
        assertEquals(300f, released.vx(), 0.001f, "a graze gets its own velocity back");
        assertEquals(-50f, released.vy(), 0.001f);
        assertEquals(10f, released.x(), 0.001f, "and it resumes from where it stopped");
        assertFalse(holds.isHeld(42));
    }

    @Test
    void aHitPacketForgetsTheHoldWithoutReleasingAnything() {
        CoopProjectileImpact.Holds holds = new CoopProjectileImpact.Holds();
        holds.hold(7, 0f, 0f, 1f, 1f, 0L);
        holds.forget(7);
        assertFalse(holds.isHeld(7));
        assertNull(holds.release(7), "the authority already ended this shot");
    }

    @Test
    void holdsDoNotLeakAcrossBattles() {
        CoopProjectileImpact.Holds holds = new CoopProjectileImpact.Holds();
        holds.hold(1, 0f, 0f, 0f, 0f, 0L);
        holds.hold(2, 0f, 0f, 0f, 0f, 0L);
        assertEquals(2, holds.size());
        holds.clear();
        assertEquals(0, holds.size());
        assertFalse(holds.isHeld(1));
    }

    @Test
    void noBlockersMeansNoImpact() {
        assertNull(CoopProjectileImpact.first(0f, 0f, 10f, 0f, List.of()));
        assertNull(CoopProjectileImpact.first(0f, 0f, 10f, 0f, null));
    }

    // ---- which hulls may stop a shot --------------------------------------------------------------

    @Test
    void aPhasedHullNeverStopsAShot() {
        // The phase-cloak half of the report: a phased ship is not on the projectile's layer, the
        // authority reports no impact there, so the visual must not freeze on it either.
        assertFalse(CoopProjectileImpact.blocksShots(0, 1, true, false, true),
                "an enemy phased hull is intangible");
        assertTrue(CoopProjectileImpact.blocksShots(0, 1, true, false, false),
                "the same hull stopped being intangible the moment it unphased");
    }

    @Test
    void ownSideWrecksAndDeadHullsDoNotStopShots() {
        assertFalse(CoopProjectileImpact.blocksShots(0, 0, true, false, false), "friendly hull");
        assertFalse(CoopProjectileImpact.blocksShots(0, 1, false, false, false), "dead hull");
        assertFalse(CoopProjectileImpact.blocksShots(0, 1, true, true, false), "wreck");
        // A phased wreck is still a wreck: one reason is enough.
        assertFalse(CoopProjectileImpact.blocksShots(0, 1, false, true, true));
        assertTrue(CoopProjectileImpact.blocksShots(1, 0, true, false, false), "enemy hull, alive");
    }
}

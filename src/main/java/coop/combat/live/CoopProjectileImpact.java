package coop.combat.live;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where a streamed projectile really stops — the half of the "shots fly through the shield" report
 * that belongs to the client's own eyes.
 *
 * <p>The authority streams a projectile's spawn over TCP and its hit over TCP. Between those two
 * packets the projectile exists only as a visual: it is spawned with {@code CollisionClass.NONE},
 * zero damage and the spawn velocity, and the engine simply moves it. The hit packet is one round
 * trip behind the moment the shot visually reaches the hull, so the shot keeps flying — through the
 * shield, through the ship — and only then vanishes, one round trip too late, and the impact flash
 * appears behind it. Ships, meanwhile, are drawn from an interpolated, extrapolated state, so the
 * two are not even in the same time frame.
 *
 * <p>The fix that costs the least is the one the report names: stop the projectile where it will
 * obviously hit, and let the authority's packet finish the job. This class is the geometry (a
 * swept segment against a list of circles, with an optional arc window for shields) plus the small
 * hold state machine; the client only wires engine objects to it.
 *
 * <p>A hold is deliberately reversible: a shot that grazes a shield edge but was never going to hit
 * still gets released with its original velocity after {@link #HOLD_MILLIS} without a hit packet,
 * so a wrong guess costs one short pause instead of a vanished shot.
 */
public final class CoopProjectileImpact {

    /** How long a held projectile waits for the authority's {@code ProjectileHit} before flying on. */
    public static final long HOLD_MILLIS = 450L;

    /** An arc at or above this covers the whole circle; no window test is applied. */
    private static final float FULL_ARC_DEG = 359.5f;

    private CoopProjectileImpact() {
    }

    /**
     * A circular surface in world coordinates: a shield bubble (centre, radius, facing and the
     * active arc) or a hull (centre, collision radius, full circle).
     */
    public record Blocker(float x, float y, float radius, float facingDeg, float arcDeg) {

        /** A full-circle blocker: a hull, a shield that covers everything, a rock. */
        public static Blocker circle(float x, float y, float radius) {
            return new Blocker(x, y, radius, 0f, 360f);
        }

        /** Whether only a window of the circle blocks (an arc shield facing a direction). */
        public boolean arcLimited() {
            return arcDeg > 0f && arcDeg < FULL_ARC_DEG;
        }

        /** Whether a world-space bearing from this centre falls inside the arc window. */
        public boolean coversBearing(float bearingDeg) {
            if (!arcLimited()) {
                return true;
            }
            float delta = ((bearingDeg - facingDeg + 540f) % 360f) - 180f;
            return Math.abs(delta) <= arcDeg * 0.5f;
        }
    }

    /** The first surface a segment crosses: where, and which blocker it was. */
    public record Impact(float x, float y, int blockerIndex, float fraction) {
    }

    /**
     * The nearest blocker the segment {@code (x0,y0)-(x1,y1)} enters, or {@code null}.
     *
     * <p>A segment that already starts inside a blocker is not an impact: that is a shot which
     * spawned inside a bubble (or was already held there), and trapping it would freeze it forever.
     */
    public static Impact first(float x0, float y0, float x1, float y1, List<Blocker> blockers) {
        if (blockers == null || blockers.isEmpty()) {
            return null;
        }
        Impact best = null;
        for (int i = 0; i < blockers.size(); i++) {
            Blocker b = blockers.get(i);
            if (b == null || b.radius() <= 0f) {
                continue;
            }
            float t = entryFraction(x0, y0, x1, y1, b);
            if (Float.isNaN(t)) {
                continue;
            }
            if (best == null || t < best.fraction()) {
                best = new Impact(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, i, t);
            }
        }
        return best;
    }

    /**
     * The fraction along the segment at which it enters the blocker's circle, or {@code NaN}.
     *
     * <p>Entry only (the near intersection): a segment that starts inside returns {@code NaN}, and
     * a segment whose entry point falls outside the arc window is not blocked.
     */
    static float entryFraction(float x0, float y0, float x1, float y1, Blocker b) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float fx = x0 - b.x();
        float fy = y0 - b.y();
        float c = fx * fx + fy * fy - b.radius() * b.radius();
        if (c <= 0f) {
            return Float.NaN;
        }
        float a = dx * dx + dy * dy;
        if (a <= 0f) {
            return Float.NaN;
        }
        float halfB = fx * dx + fy * dy;
        float disc = halfB * halfB - a * c;
        if (disc < 0f) {
            return Float.NaN;
        }
        float t = (-halfB - (float) Math.sqrt(disc)) / a;
        if (t < 0f || t > 1f) {
            return Float.NaN;
        }
        if (b.arcLimited()) {
            float ex = fx + dx * t;
            float ey = fy + dy * t;
            float bearing = (float) Math.toDegrees(Math.atan2(ey, ex));
            if (!b.coversBearing(bearing)) {
                return Float.NaN;
            }
        }
        return t;
    }

    /**
     * Whether a hull can stop a shot at all.
     *
     * <p>Three rules, and the last one is the phase-cloak rule that was missing: a shot passes
     * through a friendly hull (vanilla does not stop a fleet's own projectiles), through a wreck, and
     * <b>through a phased hull</b>. A phased ship is not on the same layer as the projectile — the
     * authority's engine never reports an impact there, so the client's prediction has no business
     * stopping the visual on it. Before this, every shot aimed at a phased hull visibly froze on its
     * bubble for up to {@link #HOLD_MILLIS} and then flew on: the "shots stop in mid-air on a phase
     * ship" half of the phase-cloak report.
     */
    public static boolean blocksShots(int shooterOwner, int shipOwner,
                                      boolean alive, boolean hulk, boolean phased) {
        if (!alive || hulk) {
            return false;
        }
        if (shipOwner == shooterOwner) {
            return false;
        }
        return !phased;
    }

    /** One stopped projectile: where it stopped, and the velocity to give it back if it was a graze. */
    public record Held(float x, float y, float vx, float vy, long sinceMillis) {
    }

    /**
     * The per-arena set of stopped projectiles.
     *
     * <p>Keyed by the wire's projectile id, which is what the hit packet names, so confirming and
     * forgetting are the same operation on both sides.
     */
    public static final class Holds {

        private final Map<Integer, Held> held = new HashMap<>();

        public void hold(int projId, float x, float y, float vx, float vy, long nowMillis) {
            held.put(projId, new Held(x, y, vx, vy, nowMillis));
        }

        public Held get(int projId) {
            return held.get(projId);
        }

        public boolean isHeld(int projId) {
            return held.containsKey(projId);
        }

        /** True when the wait is over and the shot has to be released with its own velocity. */
        public boolean expired(int projId, long nowMillis) {
            Held h = held.get(projId);
            return h != null && nowMillis - h.sinceMillis() >= HOLD_MILLIS;
        }

        /** Forgets a hold and returns it, so the caller can restore what it took away. */
        public Held release(int projId) {
            return held.remove(projId);
        }

        /** Forgets without restoring: the authority has spoken (hit or expiry). */
        public void forget(int projId) {
            held.remove(projId);
        }

        public void clear() {
            held.clear();
        }

        public int size() {
            return held.size();
        }
    }
}

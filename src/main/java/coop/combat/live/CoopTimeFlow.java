package coop.combat.live;

/**
 * How the co-op battle's <em>time flow</em> travels, and how the receiving side turns it into a
 * {@code MutableStat} modifier.
 *
 * <p>Two multipliers matter in a live battle, and both are the authority's to decide:
 *
 * <ul>
 *   <li><b>Global.</b> {@code CombatEngineAPI.getTimeMult()} — bullet time, a slow-motion hull
 *       system, the sandbox's 1x/0.5x/0.25x scene speed, fast time advance. One value for the whole
 *       battle, streamed in the {@code COMBAT_STATE} frame at the state cadence ({@code ~26 Hz}).</li>
 *   <li><b>Per ship.</b> {@code MutableShipStatsAPI.getTimeMult()} — vanilla's own phase cloak is the
 *       main source: {@code PhaseCloakStats.apply} writes {@code getTimeMult().modifyMult(id,
 *       1 + (MAX_TIME_MULT-1) * effectLevel * PHASE_TIME_BONUS_MULT)} (up to 3x) on the phased hull,
 *       and, <em>only for the engine's player ship</em>, the reciprocal
 *       {@code 1/shipTimeMult} onto the engine so the world slows instead of the ship speeding up.
 *       A phase-anchor-like hullmod or a modded slow-motion system lands in the same stat. Streamed
 *       per affected hull only, for the same reason: it is the same frame, but the list is usually
 *       short (a phased hull, a hullmod ship).</li>
 * </ul>
 *
 * <h2>Why a ratio, and why double-counting is impossible</h2>
 *
 * <p>The receiver never applies the authority's absolute multiplier with a blind
 * {@code modifyMult}. A puppet's own hullmods and its own phase-cloak state already push values into
 * the same {@code MutableStat}, and the puppet's copy of {@code PhaseCloakStats} computes its own
 * number — different from the authority's the moment the two copies differ in effect level or in the
 * phase-time bonus. Two concrete traps this design dodges, both real in vanilla:
 *
 * <ul>
 *   <li><b>Engine.</b> The client's own piloted hull <em>is</em> its engine's player ship, so vanilla's
 *       phase cloak slows the client's engine by {@code 1/shipTimeMult} while the authority's copy of
 *       the same hull is not a player ship and slows nothing. An absolute write of the authority's
 *       {@code 1.0} on top of the client's own {@code 0.33} would leave the arena three times too
 *       slow; the ratio reads the {@code 0.33}, computes {@code 1.0/0.33 = 3.0}, and lands on
 *       {@code 1.0} - the authority's value.</li>
 *   <li><b>Hull.</b> A puppet whose own cloak script already wrote 3x must not get another 3x on
 *       top; the ratio is {@code 3.0/3.0 = 1} and nothing is written at all.</li>
 * </ul>
 *
 * <p>So the client, in this exact order:
 *
 * <ol>
 *   <li>removes its own key ({@code unmodifyMult(coop_timeflow)} / {@code coop_engine_time}),</li>
 *   <li>reads what is left — the puppet's <em>local</em> value, hullmods and all,</li>
 *   <li>writes {@code ratio = authority / local} back under that key.</li>
 * </ol>
 *
 * <p>After step 3 the stat's product is exactly the authority's value, whatever the local copy
 * computed on its own; on the next frame the sequence repeats, so the field keeps tracking if a
 * hullmod appears mid-battle. Double counting would need the local value to be added <em>and</em>
 * the ratio applied; it is removed first, so there is nothing to double. When the ratio lands on
 * {@code 1} the client writes nothing at all ({@code MutableStat.modifyMult} with {@code 1} stores no
 * mod), which is the common case: two identical hulls already agree.
 *
 * <p>Pure: no engine types, no clocks — the whole decision table is pinned by unit tests.
 */
public final class CoopTimeFlow {

    /**
     * Lower bound of a multiplier either side is willing to apply. Nothing in vanilla or in a sane
     * mod slows time past this; a malformed or hostile value must not freeze a client's battle.
     */
    public static final float MIN_MULT = 0.05f;

    /** Upper bound, for the same reason (20x is already far past any fast-forward). */
    public static final float MAX_MULT = 20f;

    /** Quantisation of a per-ship multiplier on the wire: 1/1000, i.e. three decimal digits. */
    public static final float WIRE_SCALE = 1000f;

    /**
     * How far from {@code 1} a per-ship value has to be before it is worth sending. Below this the
     * puppet's own copy is indistinguishable from the authority's, and the bytes would be spent on
     * nothing; the state frame is a UDP stream on a 1.2 KB datagram budget.
     */
    public static final float SEND_EPSILON = 0.01f;

    /** A ratio outside this band is treated as garbage instead of being written into a stat. */
    private static final float RATIO_MIN = 0.01f;
    private static final float RATIO_MAX = 100f;

    private CoopTimeFlow() {
    }

    /**
     * A multiplier as it may be applied: non-finite input and non-positive input collapse to
     * {@code 1} (no effect), everything else is clamped into {@link #MIN_MULT}..{@link #MAX_MULT}.
     */
    public static float sanitise(float mult) {
        if (!Float.isFinite(mult) || mult <= 0f) {
            return 1f;
        }
        return Math.max(MIN_MULT, Math.min(MAX_MULT, mult));
    }

    /** Whether a per-ship value differs from {@code 1} enough to be worth a wire entry. */
    public static boolean worthSending(float mult) {
        return Math.abs(sanitise(mult) - 1f) >= SEND_EPSILON;
    }

    /** A per-ship multiplier packed into the wire's short (1/1000 resolution, clamped). */
    public static short encodeMult(float mult) {
        int scaled = Math.round(sanitise(mult) * WIRE_SCALE);
        return (short) Math.max(1, Math.min(Short.MAX_VALUE, scaled));
    }

    /** The inverse of {@link #encodeMult}: never returns zero or a negative value. */
    public static float decodeMult(short packed) {
        if (packed <= 0) {
            // Nothing this codec writes is zero or negative; a frame that says so is corrupt, and
            // "no modifier" is the only safe reading of it.
            return 1f;
        }
        float value = (packed & 0xFFFF) / WIRE_SCALE;
        return value <= 0f ? 1f : sanitise(value);
    }

    /**
     * The factor the receiver has to write so that {@code local * ratio == authority}.
     *
     * <p>{@code localMult} is what the stat says <em>after</em> the receiver removed its own key, so
     * it is the puppet's honest own value. Returns {@link Float#NaN} when there is nothing to apply:
     * either multipier is unusable, or the ratio is so far out of band that it can only be a
     * corrupted frame. A ratio of {@code 1} (within rounding) is returned as exactly {@code 1}, which
     * the caller reads as "remove the key and write nothing".
     */
    public static float ratioFor(float authorityMult, float localMult) {
        return ratioFor(authorityMult, localMult, RATIO_MIN, RATIO_MAX);
    }

    /** {@link #ratioFor(float, float)} with an explicit band, so the band itself is testable. */
    static float ratioFor(float authorityMult, float localMult, float ratioMin, float ratioMax) {
        float authority = sanitise(authorityMult);
        // The local value is divided as it is, not sanitised: clamping it would skew the ratio for a
        // puppet whose own hullmods went past the band. It only has to be a usable positive number.
        if (!Float.isFinite(localMult) || localMult <= 0f) {
            return Float.NaN;
        }
        float ratio = authority / localMult;
        if (!Float.isFinite(ratio) || ratio <= 0f) {
            return Float.NaN;
        }
        if (ratio < ratioMin || ratio > ratioMax) {
            return Float.NaN;
        }
        // 1/1000 is the wire's own resolution: anything closer than half a step is the same value.
        return Math.abs(ratio - 1f) < 0.0005f ? 1f : ratio;
    }
}

package coop.sandbox;

import java.util.List;
import java.util.Locale;

/**
 * R11.2: the deterministic half of the sandbox's new scene controls.
 *
 * <p>The hull controls (teleport, rotate, clone, kill, HP/flux/CR, invulnerability, freeze), the
 * scene (pause, time multiplier, spawn point, clear/reset/wave) and the observer's camera focus all
 * need one thing before they need an engine: a rule that says what the next value is. That rule is
 * here - a float in, a float out - so the whole control surface is unit-testable without a battle,
 * and the authority and the panel cannot disagree about what "0.5x" or "the next hull" means.
 *
 * <p><b>Time multipliers are a closed set.</b> The panel offers 1x, 0.5x and 0.25x and nothing else;
 * a state frame carrying any other number is snapped back to the nearest offered value, so a
 * hand-edited or future frame cannot slow the arena to a crawl or speed it past vanilla.
 *
 * <p><b>Spawn points are a mode, not a coordinate.</b> A spawn point answers "where does the next
 * hull appear": at the cursor, next to my own ship, or on a fixed line of battle. The mapping is
 * pure - a mode, the cursor, the pilot's hull and the hull index in - one point out - so a preset and
 * a single spawn place their hulls identically on both machines.
 *
 * <p><b>Guest rights live here too.</b> "A guest may do everything except delete somebody else's
 * hull" is one predicate ({@link #mayRemoveHull}) used by the panel (to grey the row out) and by the
 * authority (to refuse the op), never two copies of the rule that can drift.
 */
public final class CoopSandboxControls {

    /** Full speed: the arena runs as vanilla does. */
    public static final float TIME_FULL = 1f;
    /** Half speed: the usual setting for watching a beam or a missile connect. */
    public static final float TIME_HALF = 0.5f;
    /** Quarter speed: slow motion for a single frame of a hit. */
    public static final float TIME_QUARTER = 0.25f;

    /** The offered multipliers, in the order the panel cycles them: 1x -> 0.5x -> 0.25x -> 1x. */
    public static final List<Float> TIME_STEPS = List.of(TIME_FULL, TIME_HALF, TIME_QUARTER);

    /** How much one HP/flux/CR button press moves the fraction. */
    public static final float FRACTION_STEP = 0.1f;

    /** How far a fan-out spawn sits from the anchor, in world units. */
    public static final float FAN_RADIUS = 260f;

    /** How far the fixed battle line sits from the map centre, in world units. */
    public static final float LINE_DISTANCE = 700f;

    private CoopSandboxControls() {
    }

    // ---- scene: time ---------------------------------------------------------------------------

    /** True when {@code value} is one of the offered multipliers (bit-exact, they are literals). */
    public static boolean isOfferedTimeMult(float value) {
        for (float step : TIME_STEPS) {
            if (step == value) {
                return true;
            }
        }
        return false;
    }

    /** The next offered multiplier after {@code current}; unknown values restart at 1x. */
    public static float nextTimeMult(float current) {
        for (int i = 0; i < TIME_STEPS.size(); i++) {
            if (TIME_STEPS.get(i) == current) {
                return TIME_STEPS.get((i + 1) % TIME_STEPS.size());
            }
        }
        return TIME_FULL;
    }

    /** Snaps any number onto the nearest offered multiplier; used when a frame is applied. */
    public static float sanitiseTimeMult(float value) {
        if (!Float.isFinite(value) || value <= 0f) {
            return TIME_FULL;
        }
        float best = TIME_FULL;
        float bestDistance = Math.abs(value - TIME_FULL);
        for (float step : TIME_STEPS) {
            float distance = Math.abs(value - step);
            if (distance < bestDistance) {
                best = step;
                bestDistance = distance;
            }
        }
        return best;
    }

    /** {@code 1x}, {@code 0.5x}, {@code 0.25x} - the label the row and the feed use. */
    public static String timeLabel(float mult) {
        float value = sanitiseTimeMult(mult);
        if (value == TIME_FULL) {
            return "1x";
        }
        if (value == TIME_HALF) {
            return "0.5x";
        }
        return "0.25x";
    }

    // ---- scene: spawn point --------------------------------------------------------------------

    /** Where the next hull appears. */
    public enum SpawnPoint {
        /** At the mouse cursor: the sandbox's "put it exactly here". */
        CURSOR,
        /** Next to the pilot's own hull, fanned out - the R11 behaviour. */
        OWN_SHIP,
        /** On a fixed line of battle: allies south of the centre, enemies north of it. */
        LINE;

        public SpawnPoint next() {
            SpawnPoint[] all = values();
            return all[(ordinal() + 1) % all.length];
        }

        /** The label the panel row and the feed show. */
        public String label() {
            return switch (this) {
                case CURSOR -> "at the cursor";
                case OWN_SHIP -> "next to my ship";
                case LINE -> "on the line of battle";
            };
        }

        /** Stable wire id: the enum name, so a frame never depends on ordinal order. */
        public String id() {
            return name();
        }

        public static SpawnPoint byId(String id) {
            String value = id == null ? "" : id.trim().toUpperCase(Locale.ROOT);
            for (SpawnPoint point : values()) {
                if (point.name().equals(value)) {
                    return point;
                }
            }
            return OWN_SHIP;
        }

        public static SpawnPoint byOrdinal(int ordinal) {
            SpawnPoint[] all = values();
            return ordinal >= 0 && ordinal < all.length ? all[ordinal] : OWN_SHIP;
        }
    }

    /** One world point with a facing: what a spawn, a wave or a preset anchors on. */
    public record Spot(float x, float y, float facing) {

        public Spot {
            x = Float.isFinite(x) ? x : 0f;
            y = Float.isFinite(y) ? y : 0f;
            facing = Float.isFinite(facing) ? facing : 0f;
        }

        /** {@code 1200, -340}. */
        public String describe() {
            return Math.round(x) + ", " + Math.round(y);
        }
    }

    /**
     * Resolves one spawn point.
     *
     * @param mode      where the player asked for it
     * @param cursorX   the cursor's world x, read by the caller from its own viewport
     * @param cursorY   the cursor's world y
     * @param ownX      the local pilot's hull x
     * @param ownY      the local pilot's hull y
     * @param ownFacing the local pilot's hull facing, which a fanned spawn copies
     * @param team      the engine owner the hull will land on
     * @param index     how many hulls the arena already has, so a fan never stacks
     */
    public static Spot spot(SpawnPoint mode, float cursorX, float cursorY,
                           float ownX, float ownY, float ownFacing, int team, int index) {
        SpawnPoint value = mode == null ? SpawnPoint.OWN_SHIP : mode;
        int slot = Math.max(0, index);
        return switch (value) {
            case CURSOR -> new Spot(cursorX, cursorY, ownFacing);
            case OWN_SHIP -> {
                double angle = Math.toRadians(-90d + (slot % 8) * 40d);
                yield new Spot(ownX + (float) Math.cos(angle) * FAN_RADIUS,
                        ownY + (float) Math.sin(angle) * FAN_RADIUS, ownFacing);
            }
            case LINE -> {
                // The line is horizontal, centred on the map's x=0, five hulls wide, five rows deep.
                float x = (slot % 5 - 2) * FAN_RADIUS;
                float y = (slot / 5) * FAN_RADIUS;
                if (team == CoopSandboxShip.TEAM_ENEMY) {
                    y = LINE_DISTANCE + y;
                } else if (team == CoopSandboxShip.TEAM_NEUTRAL) {
                    y = LINE_DISTANCE * 0.5f + y;
                } else {
                    y = -LINE_DISTANCE - y;
                }
                float facing = team == CoopSandboxShip.TEAM_ENEMY ? 270f : 90f;
                yield new Spot(x, y, facing);
            }
        };
    }

    // ---- hull controls -------------------------------------------------------------------------

    /** Clamps a fraction onto [0, 1]; NaN becomes 0. */
    public static float clamp01(float value) {
        if (!Float.isFinite(value)) {
            return 0f;
        }
        return Math.max(0f, Math.min(1f, value));
    }

    /** One button step on an HP/flux/CR fraction, rounded so 0.1 steps do not drift. */
    public static float stepFraction(float value, int delta) {
        float next = clamp01(value) + delta * FRACTION_STEP;
        return Math.round(clamp01(next) * 100f) / 100f;
    }

    /** The facing after turning the hull by whole 90-degree steps, kept in [0, 360). */
    public static float facingAfterTurns(float facing, int quarterTurns) {
        float base = Float.isFinite(facing) ? facing : 0f;
        float turned = base + quarterTurns * 90f;
        float wrapped = turned % 360f;
        if (wrapped < 0f) {
            wrapped += 360f;
        }
        return wrapped;
    }

    /** {@code 73%} for a fraction; the panel's HP/flux/CR labels. */
    public static String percent(float fraction) {
        return Math.round(clamp01(fraction) * 100f) + "%";
    }

    /** The next focus index in a roster of {@code size}, wrapping; -1 records "no focus". */
    public static int nextFocusIndex(int current, int size, int step) {
        if (size <= 0) {
            return -1;
        }
        int start = current < 0 || current >= size ? (step >= 0 ? -1 : 0) : current;
        int next = (start + step) % size;
        if (next < 0) {
            next += size;
        }
        return next;
    }

    /**
     * Whether {@code requester} may remove a hull authored by {@code hullAuthor}.
     *
     * <p>The host removes anything nobody is flying. A guest removes its own hulls and the arena's
     * unowned ones, but never another player's: "the guest can do everything except delete somebody
     * else's hull" is the R11.2 rule, and a seated hull is refused for everybody - deleting the ship
     * under a pilot is a crash-shaped surprise, not a test.
     */
    public static boolean mayRemoveHull(String requester, String hullAuthor, boolean seated,
                                        boolean requesterIsHost) {
        if (seated) {
            return false;
        }
        if (requesterIsHost) {
            return true;
        }
        String who = requester == null ? "" : requester.trim();
        String author = hullAuthor == null ? "" : hullAuthor.trim();
        return !who.isEmpty() && (author.isEmpty() || author.equals(who));
    }

    /** Whether a hull's owner side admits a player seat: only the player side does. */
    public static boolean isSeatableTeam(int team) {
        return team == CoopSandboxShip.TEAM_PLAYER;
    }

    /** The team label the panel and the feed use: {@code ally}, {@code enemy}, {@code neutral}. */
    public static String teamLabel(int team) {
        return switch (team) {
            case CoopSandboxShip.TEAM_ENEMY -> "enemy";
            case CoopSandboxShip.TEAM_NEUTRAL -> "neutral";
            default -> "ally";
        };
    }

    /** Snaps an arbitrary team number onto the three the sandbox supports. */
    public static int normaliseTeam(int team) {
        return switch (team) {
            case CoopSandboxShip.TEAM_ENEMY, CoopSandboxShip.TEAM_NEUTRAL -> team;
            default -> CoopSandboxShip.TEAM_PLAYER;
        };
    }
}

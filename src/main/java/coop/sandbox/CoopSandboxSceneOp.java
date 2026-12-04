package coop.sandbox;

import coop.campaign.CoopDelimited;

import java.util.List;

/**
 * R11.2: one scene or hull-control command, in its own wire form.
 *
 * <p>The R11 command record ({@link CoopSandboxOp}) carries the roster's identity fields - hull,
 * variant, name, a seat - and every one of its kinds was written around those. The scene controls
 * are a different shape: a hull id, one number (a position, a fraction, a multiplier, a mode) and a
 * flag. Squeezing them into the roster record would have meant overloading {@code facing} with "the
 * HP fraction", which is exactly the kind of wire that reads fine until somebody maintains it.
 *
 * <p>So the scene has its own flat body and its own record, and both travel over the same transport:
 * a command toward the authority, applied on the combat frame; the authority's own copies of the
 * same calls never leave the host. The wire is {@code SBXSC1|<kind>|opId|author|netId|a|b|team|flag|text}
 * - one line, no nesting, text escaped last.
 *
 * <p><b>Fields by kind</b> (every kind ignores what it does not use, so a decoder never guesses):
 * <ul>
 *   <li>{@link Kind#TELEPORT} - {@code netId}, x={@code a}, y={@code b};</li>
 *   <li>{@link Kind#ROTATE} - {@code netId}, quarter turns={@code a} (1 or 2);</li>
 *   <li>{@link Kind#CLONE} - {@code netId}, offset x={@code a}, y={@code b};</li>
 *   <li>{@link Kind#KILL} - {@code netId};</li>
 *   <li>{@link Kind#HP}, {@link Kind#FLUX}, {@link Kind#CR} - {@code netId}, fraction={@code a};</li>
 *   <li>{@link Kind#INVULN}, {@link Kind#FREEZE}, {@link Kind#PAUSE} - flag;</li>
 *   <li>{@link Kind#TEAM} - {@code netId}, team (0/1/2);</li>
 *   <li>{@link Kind#TIME} - multiplier={@code a};</li>
 *   <li>{@link Kind#SPAWN_POINT} - team field carries the {@link CoopSandboxControls.SpawnPoint} ordinal;</li>
 *   <li>{@link Kind#CLEAR_ALL} - nothing;</li>
 *   <li>{@link Kind#RESET} - anchor x={@code a}, y={@code b};</li>
 *   <li>{@link Kind#WAVE} - template={@code text}, anchor x={@code a}, y={@code b};</li>
 *   <li>{@link Kind#PRESET} - preset id={@code text}, anchor x={@code a}, y={@code b}.</li>
 * </ul>
 *
 * <p>Validation is per kind, so a malformed frame is dropped rather than half-applied: a teleport
 * without a hull, a preset without an id, a non-finite coordinate all decode as {@code null}.
 */
public record CoopSandboxSceneOp(Kind kind, String opId, String authorPlayerId, int netId,
                                 float a, float b, int team, boolean flag, String text) {

    /** Wire version marker. */
    public static final String WIRE_VERSION = "SBXSC1";

    /** What a scene command asks for. */
    public enum Kind {
        /** Move a hull to a point, stopping it there. */
        TELEPORT,
        /** Turn a hull by whole quarter turns. */
        ROTATE,
        /** Spawn a copy of a hull next to it, with the same fit and team. */
        CLONE,
        /** Blow a hull up through the damage model, at full HP. */
        KILL,
        /** Set hull integrity as a fraction of max. */
        HP,
        /** Set current flux as a fraction of capacity; hard flux is cleared. */
        FLUX,
        /** Set combat readiness (current and at deployment). */
        CR,
        /** Turn damage immunity on or off for one hull. */
        INVULN,
        /** Freeze a hull: no movement, no fire, re-asserted every frame. */
        FREEZE,
        /** Move a hull to ally (0), enemy (1) or neutral (2). */
        TEAM,
        /** Set the arena's time multiplier (1x, 0.5x, 0.25x). */
        TIME,
        /** Pause or resume the arena. */
        PAUSE,
        /** Choose where the next hull appears. */
        SPAWN_POINT,
        /** Remove every hull nobody is flying. */
        CLEAR_ALL,
        /** Clear the arena and spawn the base pair again. */
        RESET,
        /** Spawn a wave from a named template. */
        WAVE,
        /** Spawn one of the eight feature presets. */
        PRESET
    }

    public CoopSandboxSceneOp {
        kind = kind == null ? Kind.CLEAR_ALL : kind;
        opId = opId == null ? "" : opId.trim();
        authorPlayerId = authorPlayerId == null ? "" : authorPlayerId.trim();
        a = Float.isFinite(a) ? a : 0f;
        b = Float.isFinite(b) ? b : 0f;
        team = CoopSandboxControls.normaliseTeam(team);
        text = text == null ? "" : text.trim();
    }

    // ---- factories ------------------------------------------------------------------------------

    public static CoopSandboxSceneOp teleport(String opId, String author, int netId, float x, float y) {
        return new CoopSandboxSceneOp(Kind.TELEPORT, opId, author, netId, x, y,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp rotate(String opId, String author, int netId, int quarterTurns) {
        return new CoopSandboxSceneOp(Kind.ROTATE, opId, author, netId, quarterTurns, 0f,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp clone(String opId, String author, int netId, float dx, float dy) {
        return new CoopSandboxSceneOp(Kind.CLONE, opId, author, netId, dx, dy,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp kill(String opId, String author, int netId) {
        return new CoopSandboxSceneOp(Kind.KILL, opId, author, netId, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp hp(String opId, String author, int netId, float fraction) {
        return fraction(Kind.HP, opId, author, netId, fraction);
    }

    public static CoopSandboxSceneOp flux(String opId, String author, int netId, float fraction) {
        return fraction(Kind.FLUX, opId, author, netId, fraction);
    }

    public static CoopSandboxSceneOp cr(String opId, String author, int netId, float fraction) {
        return fraction(Kind.CR, opId, author, netId, fraction);
    }

    private static CoopSandboxSceneOp fraction(Kind kind, String opId, String author, int netId,
                                               float fraction) {
        return new CoopSandboxSceneOp(kind, opId, author, netId, fraction, 0f,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp invuln(String opId, String author, int netId, boolean on) {
        return flagged(Kind.INVULN, opId, author, netId, on);
    }

    public static CoopSandboxSceneOp freeze(String opId, String author, int netId, boolean on) {
        return flagged(Kind.FREEZE, opId, author, netId, on);
    }

    public static CoopSandboxSceneOp paused(String opId, String author, boolean paused) {
        return flagged(Kind.PAUSE, opId, author, 0, paused);
    }

    private static CoopSandboxSceneOp flagged(Kind kind, String opId, String author, int netId,
                                              boolean on) {
        return new CoopSandboxSceneOp(kind, opId, author, netId, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, on, "");
    }

    public static CoopSandboxSceneOp team(String opId, String author, int netId, int team) {
        return new CoopSandboxSceneOp(Kind.TEAM, opId, author, netId, 0f, 0f, team, false, "");
    }

    public static CoopSandboxSceneOp time(String opId, String author, float multiplier) {
        return new CoopSandboxSceneOp(Kind.TIME, opId, author, 0, multiplier, 0f,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp spawnPoint(String opId, String author,
                                                CoopSandboxControls.SpawnPoint point) {
        CoopSandboxControls.SpawnPoint value = point == null
                ? CoopSandboxControls.SpawnPoint.OWN_SHIP : point;
        return new CoopSandboxSceneOp(Kind.SPAWN_POINT, opId, author, 0, 0f, 0f,
                value.ordinal(), false, "");
    }

    public static CoopSandboxSceneOp clearAll(String opId, String author) {
        return new CoopSandboxSceneOp(Kind.CLEAR_ALL, opId, author, 0, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp reset(String opId, String author, float x, float y) {
        return new CoopSandboxSceneOp(Kind.RESET, opId, author, 0, x, y,
                CoopSandboxShip.TEAM_PLAYER, false, "");
    }

    public static CoopSandboxSceneOp wave(String opId, String author, String template,
                                          float x, float y) {
        return new CoopSandboxSceneOp(Kind.WAVE, opId, author, 0, x, y,
                CoopSandboxShip.TEAM_ENEMY, false, template);
    }

    public static CoopSandboxSceneOp preset(String opId, String author, String presetId,
                                            float x, float y) {
        return new CoopSandboxSceneOp(Kind.PRESET, opId, author, 0, x, y,
                CoopSandboxShip.TEAM_PLAYER, false, presetId);
    }

    // ---- validation -----------------------------------------------------------------------------

    /** True when the command names an operation and every field its kind needs. */
    public boolean isValid() {
        if (opId.isEmpty()) {
            return false;
        }
        return switch (kind) {
            case TELEPORT -> netId > 0 && Float.isFinite(a) && Float.isFinite(b);
            case ROTATE -> netId > 0 && a >= 1f && a <= 3f;
            case CLONE, KILL -> netId > 0;
            case HP, FLUX, CR -> netId > 0 && a >= 0f && a <= 1f;
            case INVULN, FREEZE -> netId > 0;
            case TEAM -> netId > 0;
            case TIME -> CoopSandboxControls.isOfferedTimeMult(a);
            case PAUSE, CLEAR_ALL -> true;
            case SPAWN_POINT -> team >= 0 && team < CoopSandboxControls.SpawnPoint.values().length;
            case RESET -> Float.isFinite(a) && Float.isFinite(b);
            case WAVE -> !text.isEmpty();
            case PRESET -> !text.isEmpty();
        };
    }

    /** One line for the log and the feed. */
    public String describe() {
        String who = authorPlayerId.isEmpty() ? "someone" : authorPlayerId;
        return switch (kind) {
            case TELEPORT -> who + " teleports netId=" + netId + " to " + Math.round(a) + ", "
                    + Math.round(b);
            case ROTATE -> who + " turns netId=" + netId + " by " + Math.round(a * 90f) + " deg";
            case CLONE -> who + " clones netId=" + netId;
            case KILL -> who + " kills netId=" + netId;
            case HP -> who + " sets netId=" + netId + " hull to "
                    + CoopSandboxControls.percent(a);
            case FLUX -> who + " sets netId=" + netId + " flux to "
                    + CoopSandboxControls.percent(a);
            case CR -> who + " sets netId=" + netId + " CR to " + CoopSandboxControls.percent(a);
            case INVULN -> who + " turns invulnerability " + (flag ? "on" : "off")
                    + " for netId=" + netId;
            case FREEZE -> who + " turns freeze " + (flag ? "on" : "off") + " for netId=" + netId;
            case TEAM -> who + " moves netId=" + netId + " to " + CoopSandboxControls.teamLabel(team);
            case TIME -> who + " sets the arena to " + CoopSandboxControls.timeLabel(a) + " speed";
            case PAUSE -> who + (flag ? " pauses" : " resumes") + " the arena";
            case SPAWN_POINT -> who + " sets the spawn point to "
                    + CoopSandboxControls.SpawnPoint.byOrdinal(team).label();
            case CLEAR_ALL -> who + " clears every unseated hull";
            case RESET -> who + " resets the arena";
            case WAVE -> who + " spawns the wave \"" + text + "\"";
            case PRESET -> who + " places the \"" + text + "\" preset";
        };
    }

    // ---- wire -----------------------------------------------------------------------------------

    public String encode() {
        StringBuilder sb = new StringBuilder(96);
        sb.append(WIRE_VERSION).append('|').append(kind.name()).append('|')
                .append(CoopDelimited.field(opId)).append('|')
                .append(CoopDelimited.field(authorPlayerId)).append('|')
                .append(netId).append('|')
                .append(Float.toString(a)).append('|')
                .append(Float.toString(b)).append('|')
                .append(team).append('|')
                .append(flag ? '1' : '0').append('|')
                .append(CoopDelimited.field(text));
        return sb.toString();
    }

    /** Parses a scene body, or null when it is malformed, from another version, or not valid. */
    public static CoopSandboxSceneOp decode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> f = CoopDelimited.split(body);
        if (f.size() < 10 || !WIRE_VERSION.equals(f.get(0).trim())) {
            return null;
        }
        Kind kind;
        try {
            kind = Kind.valueOf(f.get(1).trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
        CoopSandboxSceneOp op = new CoopSandboxSceneOp(kind, f.get(2), f.get(3),
                parseInt(f.get(4), 0), parseFloat(f.get(5), 0f), parseFloat(f.get(6), 0f),
                parseInt(f.get(7), 0), "1".equals(f.get(8).trim()), f.get(9));
        return op.isValid() ? op : null;
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static float parseFloat(String raw, float fallback) {
        try {
            return Float.parseFloat(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}

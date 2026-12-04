package coop.sandbox;

import coop.campaign.CoopDelimited;

import java.util.List;

/**
 * R11: one command a sandbox player sends to the authority, and its wire form.
 *
 * <p>Every action the panel offers that changes the arena - spawn, remove, refit, AI, team, seat -
 * is one of these. The host applies its own commands locally and the guest sends them over
 * {@code SANDBOX_OP}; both go through the same record, so the authority has one code path and one
 * validation point, and a guest cannot do something the host's own UI cannot.
 *
 * <p><b>Author, not authority.</b> {@link #authorPlayerId} is stamped by the sender and checked
 * against the roster by the host. It exists for the feed ("Alice spawned Wolf #2") and for the
 * report; it never decides what a command may do. The host is the one that resolves the hull, the
 * position and the team.
 *
 * <p>Wire is one flat body per command: {@code SBXOP1|<kind>|opId|author|...}. The fit is the one
 * nested field, already newline-free from {@link CoopSandboxFit#encode()}.
 */
public record CoopSandboxOp(Kind kind, String opId, String authorPlayerId, int netId,
                            String hullId, String variantId, String name,
                            float x, float y, float facing, int team, boolean aiEnabled,
                            CoopSandboxFit fit, long sentAtMillis) {

    /** Wire version marker. */
    public static final String WIRE_VERSION = "SBXOP1";

    /** What a command asks for. */
    public enum Kind {
        SPAWN,
        /** Remove one hull by net id; net id 0 means "the newest one I can remove". */
        REMOVE,
        /** Remove every unseated hull. */
        CLEAR,
        REFIT,
        AI,
        TEAM,
        /** Seat the author on a hull; net id 0 releases the current seat. */
        SEAT,
        /** Ask for a fresh state snapshot (a late joiner's first move). */
        STATE
    }

    public CoopSandboxOp {
        kind = kind == null ? Kind.STATE : kind;
        opId = opId == null ? "" : opId.trim();
        authorPlayerId = authorPlayerId == null ? "" : authorPlayerId.trim();
        hullId = hullId == null ? "" : hullId.trim();
        variantId = variantId == null ? "" : variantId.trim();
        name = name == null ? "" : name.trim();
        team = team == CoopSandboxShip.TEAM_ENEMY ? CoopSandboxShip.TEAM_ENEMY
                : CoopSandboxShip.TEAM_PLAYER;
        fit = fit == null ? CoopSandboxFit.empty() : fit;
        sentAtMillis = Math.max(0L, sentAtMillis);
    }

    public static CoopSandboxOp spawn(String opId, String author, String hullId, String variantId,
                                      String name, float x, float y, float facing, int team) {
        return new CoopSandboxOp(Kind.SPAWN, opId, author, 0, hullId, variantId, name, x, y, facing,
                team, true, CoopSandboxFit.empty(), 0L);
    }

    public static CoopSandboxOp remove(String opId, String author, int netId) {
        return new CoopSandboxOp(Kind.REMOVE, opId, author, netId, "", "", "", 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, true, CoopSandboxFit.empty(), 0L);
    }

    public static CoopSandboxOp clear(String opId, String author) {
        return new CoopSandboxOp(Kind.CLEAR, opId, author, 0, "", "", "", 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, true, CoopSandboxFit.empty(), 0L);
    }

    public static CoopSandboxOp refit(String opId, String author, int netId, CoopSandboxFit fit) {
        return new CoopSandboxOp(Kind.REFIT, opId, author, netId, "", "", "", 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, true, fit, 0L);
    }

    public static CoopSandboxOp ai(String opId, String author, int netId, boolean enabled) {
        return new CoopSandboxOp(Kind.AI, opId, author, netId, "", "", "", 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, enabled, CoopSandboxFit.empty(), 0L);
    }

    public static CoopSandboxOp team(String opId, String author, int netId, int team) {
        return new CoopSandboxOp(Kind.TEAM, opId, author, netId, "", "", "", 0f, 0f, 0f,
                team, true, CoopSandboxFit.empty(), 0L);
    }

    public static CoopSandboxOp seat(String opId, String author, int netId) {
        return new CoopSandboxOp(Kind.SEAT, opId, author, netId, "", "", "", 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, true, CoopSandboxFit.empty(), 0L);
    }

    public static CoopSandboxOp releaseSeat(String opId, String author) {
        return seat(opId, author, 0);
    }

    public static CoopSandboxOp state(String opId, String author) {
        return new CoopSandboxOp(Kind.STATE, opId, author, 0, "", "", "", 0f, 0f, 0f,
                CoopSandboxShip.TEAM_PLAYER, true, CoopSandboxFit.empty(), 0L);
    }

    /** True when this command names an operation and the field it needs. */
    public boolean isValid() {
        if (opId.isEmpty()) {
            return false;
        }
        return switch (kind) {
            case SPAWN -> !hullId.isEmpty() && Float.isFinite(x) && Float.isFinite(y);
            case REMOVE, CLEAR -> true;
            case REFIT, AI, TEAM -> netId > 0;
            case SEAT -> netId >= 0;
            case STATE -> true;
        };
    }

    /** One line for the log and the feed. */
    public String describe() {
        String who = authorPlayerId.isEmpty() ? "someone" : authorPlayerId;
        return switch (kind) {
            case SPAWN -> who + " spawns " + hullId + " as " + (team == 1 ? "enemy" : "ally");
            case REMOVE -> who + " removes " + (netId == 0 ? "the newest hull" : "netId=" + netId);
            case CLEAR -> who + " removes every unseated hull";
            case REFIT -> who + " refits netId=" + netId + " (" + fit.summary() + ")";
            case AI -> who + " turns AI " + (aiEnabled ? "on" : "off") + " for netId=" + netId;
            case TEAM -> who + " moves netId=" + netId + " to team " + team;
            case SEAT -> netId == 0 ? who + " leaves their seat" : who + " takes netId=" + netId;
            case STATE -> who + " asks for the sandbox state";
        };
    }

    // ---- wire -----------------------------------------------------------------------------------

    public String encode() {
        StringBuilder sb = new StringBuilder(192);
        sb.append(WIRE_VERSION).append('|').append(kind.name()).append('|')
                .append(CoopDelimited.field(opId)).append('|')
                .append(CoopDelimited.field(authorPlayerId)).append('|')
                .append(netId);
        if (kind == Kind.SPAWN) {
            sb.append('|').append(CoopDelimited.field(hullId))
                    .append('|').append(CoopDelimited.field(variantId))
                    .append('|').append(CoopDelimited.field(name))
                    .append('|').append(Float.toString(x))
                    .append('|').append(Float.toString(y))
                    .append('|').append(Float.toString(facing))
                    .append('|').append(team);
        } else if (kind == Kind.REFIT) {
            sb.append('|').append(CoopDelimited.field(fit.encode()));
        } else if (kind == Kind.AI) {
            sb.append('|').append(aiEnabled ? '1' : '0');
        } else if (kind == Kind.TEAM) {
            sb.append('|').append(team);
        }
        return sb.toString();
    }

    /** Parses an op body, or null when it is malformed or from another wire version. */
    public static CoopSandboxOp decode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        List<String> f = CoopDelimited.split(body);
        if (f.size() < 5 || !WIRE_VERSION.equals(f.get(0).trim())) {
            return null;
        }
        Kind kind;
        try {
            kind = Kind.valueOf(f.get(1).trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
        String opId = f.get(2);
        String author = f.get(3);
        int netId = parseInt(f.get(4), 0);
        CoopSandboxOp op;
        switch (kind) {
            case SPAWN -> {
                if (f.size() < 12) {
                    return null;
                }
                op = new CoopSandboxOp(kind, opId, author, netId, f.get(5), f.get(6), f.get(7),
                        parseFloat(f.get(8), 0f), parseFloat(f.get(9), 0f),
                        parseFloat(f.get(10), 0f), parseInt(f.get(11), 0),
                        true, CoopSandboxFit.empty(), 0L);
            }
            case REFIT -> {
                if (f.size() < 6) {
                    return null;
                }
                op = new CoopSandboxOp(kind, opId, author, netId, "", "", "", 0f, 0f, 0f,
                        CoopSandboxShip.TEAM_PLAYER, true,
                        CoopSandboxFit.decode(f.get(5)), 0L);
            }
            case AI -> {
                if (f.size() < 6) {
                    return null;
                }
                op = new CoopSandboxOp(kind, opId, author, netId, "", "", "", 0f, 0f, 0f,
                        CoopSandboxShip.TEAM_PLAYER, "1".equals(f.get(5).trim()),
                        CoopSandboxFit.empty(), 0L);
            }
            case TEAM -> {
                if (f.size() < 6) {
                    return null;
                }
                op = new CoopSandboxOp(kind, opId, author, netId, "", "", "", 0f, 0f, 0f,
                        parseInt(f.get(5), 0), true, CoopSandboxFit.empty(), 0L);
            }
            default -> op = new CoopSandboxOp(kind, opId, author, netId, "", "", "", 0f, 0f, 0f,
                    CoopSandboxShip.TEAM_PLAYER, true, CoopSandboxFit.empty(), 0L);
        }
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

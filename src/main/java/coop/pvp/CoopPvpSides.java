package coop.pvp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * R5: which side a pilot and a hull fight on, as a pure table.
 *
 * <p>Three questions the PvP arena asks on every frame, answered here so none of them is re-derived
 * inside an engine call:
 *
 * <ul>
 *   <li><b>Seat &rarr; team.</b> {@code COMBAT_INIT} seats each pilot on one hull; the seat map is the
 *       authority's record of whose hull that is ({@link #seatTeams(List)}).</li>
 *   <li><b>Authority side &rarr; local side.</b> The host's engine calls its own fleet side 0 and the
 *       guest's side 1. The guest's puppet arena must call its own hull side 0 and the host's side 1,
 *       or vanilla draws and collides the two players inverted. {@link CoopPvpSetup#localSideFor}
 *       is the one conversion, and {@link #isTwoSided} validates a pair before it is trusted.</li>
 *   <li><b>Who is on which team.</b> {@link #pilotTeams} is the roster the invitation dialog and the
 *       end-of-battle result read, with {@code -1} for anyone this arena does not name.</li>
 * </ul>
 *
 * <p>No engine, no clock, no state: the whole truth table is unit-tested in {@code CoopPvpSidesTest}.
 */
public final class CoopPvpSides {

    private CoopPvpSides() {
    }

    /**
     * One pilot's seat: the hull it flies and the team that hull fights for. {@code netId <= 0} is a
     * seat that exists on the roster but has no hull yet (the late-seat case); it is kept, with team
     * {@link CoopPvpSetup#TEAM_UNKNOWN}, rather than silently dropped.
     */
    public record Seat(int netId, String playerId, int team) {

        public Seat {
            playerId = playerId == null ? "" : playerId.trim();
        }

        public boolean hasHull() {
            return netId > 0;
        }
    }

    /**
     * The hull-netId &rarr; team map for one arena. Every seat with a hull contributes one entry; a
     * later seat for the same hull wins, because a re-seat is the authority's newest answer about a
     * hull (a hull cannot be flown by two pilots, and if the stream ever says it is, the last word is
     * the one the engine acted on).
     */
    public static Map<Integer, Integer> seatTeams(List<Seat> seats) {
        if (seats == null || seats.isEmpty()) {
            return Map.of();
        }
        Map<Integer, Integer> teams = new LinkedHashMap<>();
        for (Seat seat : seats) {
            if (seat != null && seat.hasHull() && isTeam(seat.team())) {
                teams.put(seat.netId(), seat.team());
            }
        }
        return Collections.unmodifiableMap(teams);
    }

    /** Hulls one team may steer, in seat order. */
    public static Set<Integer> hullsOfTeam(List<Seat> seats, int team) {
        Set<Integer> hulls = new LinkedHashSet<>();
        if (seats == null) {
            return hulls;
        }
        for (Seat seat : seats) {
            if (seat != null && seat.hasHull() && seat.team() == team) {
                hulls.add(seat.netId());
            }
        }
        return hulls;
    }

    /** The team a hull fights for, or {@link CoopPvpSetup#TEAM_UNKNOWN}. */
    public static int teamOfHull(Map<Integer, Integer> teams, int netId) {
        if (teams == null) {
            return CoopPvpSetup.TEAM_UNKNOWN;
        }
        Integer team = teams.get(netId);
        return team == null ? CoopPvpSetup.TEAM_UNKNOWN : team;
    }

    /** The pilot ids on the roster, host first, in the order the seats were given. */
    public static List<String> pilots(List<Seat> seats) {
        List<String> pilots = new ArrayList<>();
        if (seats == null) {
            return pilots;
        }
        for (Seat seat : seats) {
            if (seat != null && !seat.playerId().isEmpty() && !pilots.contains(seat.playerId())) {
                pilots.add(seat.playerId());
            }
        }
        return pilots;
    }

    /** One line per pilot, for the log and the result screen: {@code id=team(hull)}. */
    public static String describe(List<Seat> seats) {
        if (seats == null || seats.isEmpty()) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (Seat seat : seats) {
            if (seat == null) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(seat.playerId().isEmpty() ? "<unnamed>" : seat.playerId())
                    .append('=').append(seat.team())
                    .append('(').append(seat.hasHull() ? String.valueOf(seat.netId()) : "-").append(')');
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    /** True for a real team id ({@code 0} or {@code 1}). */
    public static boolean isTeam(int team) {
        return team == CoopPvpSetup.TEAM_A || team == CoopPvpSetup.TEAM_B;
    }

    /** True when the two teams are the two different sides this arena needs. */
    public static boolean isTwoSided(int hostTeam, int guestTeam) {
        return isTeam(hostTeam) && isTeam(guestTeam) && hostTeam != guestTeam;
    }

    /**
     * The team a hull's <em>engine</em> owner stands for, given the two teams. Owner 0 is the
     * host's fleet, owner 1 the guest's - the only two sides a PvP arena is built with.
     */
    public static int teamForOwner(int owner, int hostTeam, int guestTeam) {
        if (owner == 0) {
            return hostTeam;
        }
        if (owner == 1) {
            return guestTeam;
        }
        return CoopPvpSetup.TEAM_UNKNOWN;
    }

    /**
     * The engine side a streamed hull must be built on in the client's arena, so the guest sees its
     * own hull as side 0 and the host's as side 1. Not PvP keeps the authority's side exactly.
     */
    public static int localSideFor(CoopPvpSetup setup, int authorityOwner, int localTeam) {
        if (setup == null) {
            return authorityOwner;
        }
        return setup.localSideFor(authorityOwner, localTeam);
    }
}

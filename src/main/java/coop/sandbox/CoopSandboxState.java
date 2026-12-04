package coop.sandbox;

import coop.campaign.CoopDelimited;

import java.util.ArrayList;
import java.util.List;

/**
 * R11: the authority's whole sandbox, on the wire, once per change and once a second.
 *
 * <p>The guest's panel cannot read the host's arena, and deriving the roster from the live-combat
 * stream alone would lose the things that only exist on the host: which hulls are enemy, which have
 * AI off, who is flying what, and the event log the feed prints. This snapshot carries all of it in
 * one small message.
 *
 * <p><b>Revision, not diffs.</b> A snapshot is absolute and a later one supersedes an earlier one;
 * the guest applies the highest revision it has seen. That makes a lost frame a one-second gap
 * rather than a permanent lie, and it makes a late joiner's first request ({@code STATE}) enough to
 * rebuild its panel - the same reason the INIT replays spawns.
 *
 * <p>Event lines carry their arena sequence so the guest prints each line once, even though the same
 * tail is re-sent in every snapshot.
 */
public record CoopSandboxState(String arenaId, long revision, String status,
                               List<Entry> ships, List<EventLine> events, long lastEventSeq) {

    /** Wire version marker. */
    public static final String WIRE_VERSION = "SBXS1";

    /** One hull in the snapshot. {@code alive} is the authority's last word on the engine hull. */
    public record Entry(int netId, String hullId, String variantId, String name, int team,
                        boolean aiEnabled, String seatPlayerId, boolean alive) {

        public Entry {
            hullId = hullId == null ? "" : hullId.trim();
            variantId = variantId == null ? "" : variantId.trim();
            name = name == null ? "" : name.trim();
            team = team == CoopSandboxShip.TEAM_ENEMY ? CoopSandboxShip.TEAM_ENEMY
                    : CoopSandboxShip.TEAM_PLAYER;
            seatPlayerId = seatPlayerId == null ? "" : seatPlayerId.trim();
        }

        static Entry of(CoopSandboxShip ship, boolean alive) {
            return new Entry(ship.netId(), ship.hullId(), ship.variantId(), ship.name(),
                    ship.team(), ship.aiEnabled(), ship.seatPlayerId(), alive);
        }
    }

    /** One event line, with its arena sequence, so the guest prints it exactly once. */
    public record EventLine(long seq, String line) {

        public EventLine {
            line = line == null ? "" : line.trim();
        }
    }

    public CoopSandboxState {
        arenaId = arenaId == null ? "" : arenaId.trim();
        status = status == null ? "" : status.trim();
        ships = ships == null ? List.of() : List.copyOf(ships);
        events = events == null ? List.of() : List.copyOf(events);
        lastEventSeq = Math.max(0L, lastEventSeq);
    }

    /** Builds the snapshot of an arena; the event tail is capped at {@link #EVENT_TAIL}. */
    public static CoopSandboxState of(CoopSandboxArena arena, String status, long revision,
                                      boolean hostSeesEngine) {
        if (arena == null) {
            return new CoopSandboxState("", revision, "", List.of(), List.of(), 0L);
        }
        List<Entry> ships = new ArrayList<>();
        for (CoopSandboxShip ship : arena.ships()) {
            ships.add(Entry.of(ship, hostSeesEngine || ship.isLive()));
        }
        List<EventLine> events = new ArrayList<>();
        for (CoopSandboxArena.Event event : arena.recentEvents(EVENT_TAIL)) {
            events.add(new EventLine(event.seq(), event.line()));
        }
        return new CoopSandboxState(arena.arenaId(), revision, status, ships, events,
                arena.lastEventSeq());
    }

    /** How many event lines a snapshot carries; the feed only needs the newest few. */
    public static final int EVENT_TAIL = 12;

    public boolean isEmpty() {
        return ships.isEmpty();
    }

    public Entry byNetId(int netId) {
        for (Entry entry : ships) {
            if (entry.netId() == netId) {
                return entry;
            }
        }
        return null;
    }

    // ---- wire -----------------------------------------------------------------------------------

    /**
     * The snapshot as one body: a {@code SBXS1} header line, one {@code S|} line per hull and one
     * {@code E|} line per event. Newlines are the record separator, exactly like {@code COMBAT_INIT}.
     */
    public String encode() {
        StringBuilder sb = new StringBuilder(256);
        sb.append(WIRE_VERSION).append('|')
                .append(CoopDelimited.field(arenaId)).append('|')
                .append(revision).append('|')
                .append(lastEventSeq).append('|')
                .append(CoopDelimited.field(status));
        for (Entry entry : ships) {
            sb.append("\nS|").append(entry.netId()).append('|')
                    .append(CoopDelimited.field(entry.hullId())).append('|')
                    .append(CoopDelimited.field(entry.variantId())).append('|')
                    .append(CoopDelimited.field(entry.name())).append('|')
                    .append(entry.team()).append('|')
                    .append(entry.aiEnabled() ? '1' : '0').append('|')
                    .append(CoopDelimited.field(entry.seatPlayerId())).append('|')
                    .append(entry.alive() ? '1' : '0');
        }
        for (EventLine event : events) {
            sb.append("\nE|").append(event.seq()).append('|')
                    .append(CoopDelimited.field(event.line()));
        }
        return sb.toString();
    }

    /** Parses {@link #encode()}, or null when the header is missing or from another version. */
    public static CoopSandboxState decode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String arenaId = "";
        long revision = 0L;
        long lastEventSeq = 0L;
        String status = "";
        List<Entry> ships = new ArrayList<>();
        List<EventLine> events = new ArrayList<>();
        boolean header = false;
        for (String line : body.split("\n")) {
            if (line == null || line.isBlank()) {
                continue;
            }
            List<String> f = CoopDelimited.split(line);
            if ("SBXS1".equals(f.get(0).trim()) && f.size() >= 5) {
                header = true;
                arenaId = f.get(1);
                revision = parseLong(f.get(2), 0L);
                lastEventSeq = parseLong(f.get(3), 0L);
                status = f.get(4);
            } else if ("S".equals(f.get(0).trim()) && f.size() >= 9) {
                ships.add(new Entry(parseInt(f.get(1), 0), f.get(2), f.get(3), f.get(4),
                        parseInt(f.get(5), 0), "1".equals(f.get(6).trim()), f.get(7),
                        "1".equals(f.get(8).trim())));
            } else if ("E".equals(f.get(0).trim()) && f.size() >= 3) {
                events.add(new EventLine(parseLong(f.get(1), 0L), f.get(2)));
            }
        }
        if (!header) {
            return null;
        }
        return new CoopSandboxState(arenaId, revision, status, ships, events, lastEventSeq);
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return Long.parseLong(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}

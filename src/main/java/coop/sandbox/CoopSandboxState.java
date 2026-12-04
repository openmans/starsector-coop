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
 *
 * <p><b>R11.2 additions.</b> Each hull row carries the live numbers the hull-controls panel needs -
 * hull/flux/CR fractions, frozen, invulnerable - read by the authority off the engine handle; a hull
 * with no handle reports "not alive" rather than a plausible 100%. The snapshot also carries the
 * scene ({@link Flags}: paused, time multiplier, spawn point, verbose log) and the session's
 * counters, so the guest's panel shows exactly what the host's does. Every R11.2 field is trailing
 * and optional on the wire: a row of the old shape still decodes, as 100% hull and no flags.
 */
public record CoopSandboxState(String arenaId, long revision, String status,
                               List<Entry> ships, List<EventLine> events, long lastEventSeq,
                               Flags flags, CoopSandboxDiagnostics.Counters counters) {

    /** Wire version marker. */
    public static final String WIRE_VERSION = "SBXS1";

    /** The scene half of the snapshot: what the arena is doing, not which hulls exist. */
    public record Flags(boolean paused, float timeMult, String spawnPoint, boolean verbose) {

        /** A fresh arena: running at 1x, spawning next to the pilot, no verbose log. */
        public static final Flags NONE = new Flags(false, CoopSandboxControls.TIME_FULL,
                CoopSandboxControls.SpawnPoint.OWN_SHIP.id(), false);

        public Flags {
            timeMult = CoopSandboxControls.sanitiseTimeMult(timeMult);
            spawnPoint = CoopSandboxControls.SpawnPoint.byId(spawnPoint).id();
        }

        public CoopSandboxControls.SpawnPoint spawnPointMode() {
            return CoopSandboxControls.SpawnPoint.byId(spawnPoint);
        }

        /** {@code running, 0.5x, spawn next to my ship} - the panel's status line. */
        public String describe() {
            return (paused ? "paused" : "running") + ", "
                    + CoopSandboxControls.timeLabel(timeMult) + ", spawn "
                    + spawnPointMode().label() + (verbose ? ", verbose log on" : "");
        }
    }

    /** One hull's live engine numbers, as the authority read them this frame. */
    public record HullStatus(float hpFraction, float fluxFraction, float crFraction,
                             boolean frozen, boolean invulnerable, boolean alive) {

        /** What a hull with no engine handle reports: not alive, and nothing else claimed. */
        public static final HullStatus MISSING = new HullStatus(0f, 0f, 0f, false, false, false);

        public HullStatus {
            hpFraction = CoopSandboxControls.clamp01(hpFraction);
            fluxFraction = CoopSandboxControls.clamp01(fluxFraction);
            crFraction = CoopSandboxControls.clamp01(crFraction);
        }

        /** The verbose line's per-hull brace block. */
        public String describe() {
            return "hp=" + CoopSandboxControls.percent(hpFraction)
                    + " flux=" + CoopSandboxControls.percent(fluxFraction)
                    + " cr=" + CoopSandboxControls.percent(crFraction)
                    + (frozen ? " frozen" : "") + (invulnerable ? " invulnerable" : "")
                    + (alive ? "" : " dead");
        }
    }

    /** One hull in the snapshot. {@code alive} is the authority's last word on the engine hull. */
    public record Entry(int netId, String hullId, String variantId, String name, int team,
                        boolean aiEnabled, String seatPlayerId, boolean alive,
                        float hpFraction, float fluxFraction, float crFraction,
                        boolean frozen, boolean invulnerable, String authorPlayerId) {

        /** The R11 shape, for a caller that only knows the roster flags. */
        public Entry(int netId, String hullId, String variantId, String name, int team,
                     boolean aiEnabled, String seatPlayerId, boolean alive) {
            this(netId, hullId, variantId, name, team, aiEnabled, seatPlayerId, alive,
                    1f, 0f, 1f, false, false, "");
        }

        /** The R11.2 shape without an author: the hull belongs to nobody in particular. */
        public Entry(int netId, String hullId, String variantId, String name, int team,
                     boolean aiEnabled, String seatPlayerId, boolean alive, float hpFraction,
                     float fluxFraction, float crFraction, boolean frozen, boolean invulnerable) {
            this(netId, hullId, variantId, name, team, aiEnabled, seatPlayerId, alive, hpFraction,
                    fluxFraction, crFraction, frozen, invulnerable, "");
        }

        public Entry {
            hullId = hullId == null ? "" : hullId.trim();
            variantId = variantId == null ? "" : variantId.trim();
            name = name == null ? "" : name.trim();
            team = CoopSandboxControls.normaliseTeam(team);
            seatPlayerId = seatPlayerId == null ? "" : seatPlayerId.trim();
            hpFraction = CoopSandboxControls.clamp01(hpFraction);
            fluxFraction = CoopSandboxControls.clamp01(fluxFraction);
            crFraction = CoopSandboxControls.clamp01(crFraction);
            authorPlayerId = authorPlayerId == null ? "" : authorPlayerId.trim();
        }

        static Entry of(CoopSandboxShip ship, HullStatus status) {
            HullStatus value = status == null ? HullStatus.MISSING : status;
            return new Entry(ship.netId(), ship.hullId(), ship.variantId(), ship.name(),
                    ship.team(), ship.aiEnabled(), ship.seatPlayerId(), value.alive(),
                    value.hpFraction(), value.fluxFraction(), value.crFraction(),
                    value.frozen() || ship.frozen(),
                    value.invulnerable() || ship.invulnerable(), ship.authorPlayerId());
        }

        /** The "no engine numbers" shape: alive per the caller, with nothing measured. */
        static Entry of(CoopSandboxShip ship, boolean alive) {
            return new Entry(ship.netId(), ship.hullId(), ship.variantId(), ship.name(),
                    ship.team(), ship.aiEnabled(), ship.seatPlayerId(), alive,
                    1f, 0f, 1f, ship.frozen(), ship.invulnerable(), ship.authorPlayerId());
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
        flags = flags == null ? Flags.NONE : flags;
        counters = counters == null ? CoopSandboxDiagnostics.Counters.NONE : counters;
    }

    /** The R11 shape: no engine numbers, the default scene, no counters. */
    public CoopSandboxState(String arenaId, long revision, String status, List<Entry> ships,
                            List<EventLine> events, long lastEventSeq) {
        this(arenaId, revision, status, ships, events, lastEventSeq, Flags.NONE,
                CoopSandboxDiagnostics.Counters.NONE);
    }

    /** Builds the snapshot of an arena; the event tail is capped at {@link #EVENT_TAIL}. */
    public static CoopSandboxState of(CoopSandboxArena arena, String status, long revision,
                                      boolean hostSeesEngine) {
        return of(arena, status, revision, hostSeesEngine, null, Flags.NONE,
                CoopSandboxDiagnostics.Counters.NONE);
    }

    /**
     * The full snapshot: roster, scene and counters, with each hull's live numbers read through
     * {@code statuses} (null means "no engine numbers", as in a pure test).
     */
    public static CoopSandboxState of(CoopSandboxArena arena, String status, long revision,
                                      boolean hostSeesEngine,
                                      java.util.function.Function<Long, HullStatus> statuses,
                                      Flags flags, CoopSandboxDiagnostics.Counters counters) {
        if (arena == null) {
            return new CoopSandboxState("", revision, "", List.of(), List.of(), 0L, flags,
                    counters);
        }
        List<Entry> ships = new ArrayList<>();
        for (CoopSandboxShip ship : arena.ships()) {
            if (statuses == null) {
                ships.add(Entry.of(ship, hostSeesEngine || ship.isLive()));
            } else {
                HullStatus measured = statuses.apply(ship.id());
                ships.add(measured == null
                        ? Entry.of(ship, hostSeesEngine || ship.isLive())
                        : Entry.of(ship, measured));
            }
        }
        List<EventLine> events = new ArrayList<>();
        for (CoopSandboxArena.Event event : arena.recentEvents(EVENT_TAIL)) {
            events.add(new EventLine(event.seq(), event.line()));
        }
        return new CoopSandboxState(arena.arenaId(), revision, status, ships, events,
                arena.lastEventSeq(), flags, counters);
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
     * The snapshot as one body: a {@code SBXS1} header line, one {@code S|} line per hull, one
     * {@code E|} line per event and one {@code D|} line of counters. Newlines are the record
     * separator, exactly like {@code COMBAT_INIT}.
     */
    public String encode() {
        StringBuilder sb = new StringBuilder(256);
        sb.append(WIRE_VERSION).append('|')
                .append(CoopDelimited.field(arenaId)).append('|')
                .append(revision).append('|')
                .append(lastEventSeq).append('|')
                .append(CoopDelimited.field(status)).append('|')
                .append(flags.paused() ? '1' : '0').append('|')
                .append(Float.toString(flags.timeMult())).append('|')
                .append(CoopDelimited.field(flags.spawnPoint())).append('|')
                .append(flags.verbose() ? '1' : '0');
        for (Entry entry : ships) {
            sb.append("\nS|").append(entry.netId()).append('|')
                    .append(CoopDelimited.field(entry.hullId())).append('|')
                    .append(CoopDelimited.field(entry.variantId())).append('|')
                    .append(CoopDelimited.field(entry.name())).append('|')
                    .append(entry.team()).append('|')
                    .append(entry.aiEnabled() ? '1' : '0').append('|')
                    .append(CoopDelimited.field(entry.seatPlayerId())).append('|')
                    .append(entry.alive() ? '1' : '0').append('|')
                    .append(Float.toString(entry.hpFraction())).append('|')
                    .append(Float.toString(entry.fluxFraction())).append('|')
                    .append(Float.toString(entry.crFraction())).append('|')
                    .append(entry.frozen() ? '1' : '0').append('|')
                    .append(entry.invulnerable() ? '1' : '0').append('|')
                    .append(CoopDelimited.field(entry.authorPlayerId()));
        }
        for (EventLine event : events) {
            sb.append("\nE|").append(event.seq()).append('|')
                    .append(CoopDelimited.field(event.line()));
        }
        sb.append("\nD|").append(counters.encode());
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
        boolean paused = false;
        float timeMult = CoopSandboxControls.TIME_FULL;
        String spawnPoint = CoopSandboxControls.SpawnPoint.OWN_SHIP.id();
        boolean verbose = false;
        CoopSandboxDiagnostics.Counters counters = CoopSandboxDiagnostics.Counters.NONE;
        List<Entry> ships = new ArrayList<>();
        List<EventLine> events = new ArrayList<>();
        boolean header = false;
        for (String line : body.split("\n")) {
            if (line == null || line.isBlank()) {
                continue;
            }
            List<String> f = CoopDelimited.split(line);
            if (WIRE_VERSION.equals(f.get(0).trim()) && f.size() >= 5) {
                header = true;
                arenaId = f.get(1);
                revision = parseLong(f.get(2), 0L);
                lastEventSeq = parseLong(f.get(3), 0L);
                status = f.get(4);
                if (f.size() >= 9) {
                    paused = "1".equals(f.get(5).trim());
                    timeMult = parseFloat(f.get(6), CoopSandboxControls.TIME_FULL);
                    spawnPoint = f.get(7);
                    verbose = "1".equals(f.get(8).trim());
                }
            } else if ("S".equals(f.get(0).trim()) && f.size() >= 9) {
                boolean alive = "1".equals(f.get(8).trim());
                if (f.size() >= 14) {
                    ships.add(new Entry(parseInt(f.get(1), 0), f.get(2), f.get(3), f.get(4),
                            parseInt(f.get(5), 0), "1".equals(f.get(6).trim()), f.get(7), alive,
                            parseFloat(f.get(9), 1f), parseFloat(f.get(10), 0f),
                            parseFloat(f.get(11), 1f), "1".equals(f.get(12).trim()),
                            "1".equals(f.get(13).trim()),
                            f.size() >= 15 ? f.get(14) : ""));
                } else {
                    ships.add(new Entry(parseInt(f.get(1), 0), f.get(2), f.get(3), f.get(4),
                            parseInt(f.get(5), 0), "1".equals(f.get(6).trim()), f.get(7), alive));
                }
            } else if ("E".equals(f.get(0).trim()) && f.size() >= 3) {
                events.add(new EventLine(parseLong(f.get(1), 0L), f.get(2)));
            } else if ("D".equals(f.get(0).trim()) && f.size() >= 2) {
                counters = CoopSandboxDiagnostics.Counters.decode(f.get(1));
            }
        }
        if (!header) {
            return null;
        }
        return new CoopSandboxState(arenaId, revision, status, ships, events, lastEventSeq,
                new Flags(paused, timeMult, spawnPoint, verbose), counters);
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

    private static float parseFloat(String raw, float fallback) {
        try {
            return Float.parseFloat(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}

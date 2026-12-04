package coop.sandbox;

import coop.ui.CoopReport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * R11: the sandbox's section of the session report.
 *
 * <p>The requirement is "copy the sandbox report" and the R8.4 report already answers the hard part -
 * build identity, mods, game version and the log tail. The sandbox adds what only it knows: which
 * arena ran, how many hulls each player made, how often they were refitted, and the event lines the
 * feed printed. Appending instead of replacing means one button still produces one report a support
 * reader can use for a bug that has nothing to do with the sandbox.
 *
 * <p>Pure: an arena in, text out. The section is inserted before {@link CoopReport#END} so the
 * report keeps its bracketed shape and {@code starsector.log} stays greppable in one range.
 */
public final class CoopSandboxReport {

    /** Event lines a report quotes; more than this is a log, and the log is already in the report. */
    public static final int MAX_EVENT_LINES = 40;

    private CoopSandboxReport() {
    }

    /**
     * The section for one arena, or an empty string when there is nothing to say. Never null.
     */
    public static String section(CoopSandboxArena arena) {
        if (arena == null) {
            return "";
        }
        CoopSandboxArena.Stats stats = arena.stats();
        List<String> lines = new ArrayList<>();
        lines.add("== sandbox ==");
        lines.add("arena: " + CoopReport.scrub(arena.arenaId())
                + " host=" + CoopReport.scrub(arena.hostPlayerId())
                + " guest=" + CoopReport.scrub(arena.guestPlayerId()));
        lines.add("ships: " + stats.ships()
                + " spawned: " + stats.spawns()
                + " fits: " + stats.fits()
                + " removals: " + stats.removals()
                + " seats: " + stats.seats()
                + " team flips: " + stats.teamFlips()
                + " AI toggles: " + stats.aiToggles());
        if (!stats.spawnsByPlayer().isEmpty()) {
            StringBuilder byPlayer = new StringBuilder("spawned by:");
            for (Map.Entry<String, Integer> entry : stats.spawnsByPlayer().entrySet()) {
                byPlayer.append(' ').append(CoopReport.scrub(entry.getKey())).append('=')
                        .append(entry.getValue());
            }
            lines.add(byPlayer.toString());
        }
        List<CoopSandboxArena.Event> events = arena.recentEvents(MAX_EVENT_LINES);
        lines.add("events (last " + events.size() + "):");
        if (events.isEmpty()) {
            lines.add("  (none)");
        } else {
            for (CoopSandboxArena.Event event : events) {
                lines.add("  " + CoopReport.scrub(event.line()));
            }
        }
        lines.add("== end sandbox ==");
        return String.join("\n", lines);
    }

    /**
     * The guest's version of the same section: it has a snapshot, not an arena, so the counters a
     * host keeps are replaced by the roster and the event tail the snapshot carries.
     */
    public static String sectionFromState(CoopSandboxState state) {
        if (state == null || state.arenaId().isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        lines.add("== sandbox (guest view) ==");
        lines.add("arena: " + CoopReport.scrub(state.arenaId()));
        lines.add("ships: " + state.ships().size() + " revision: " + state.revision());
        if (!state.status().isEmpty()) {
            lines.add("status: " + CoopReport.scrub(state.status()));
        }
        for (CoopSandboxState.Entry entry : state.ships()) {
            lines.add("  #" + entry.netId() + " " + CoopReport.scrub(entry.name())
                    + " (" + (entry.team() == 1 ? "enemy" : "ally")
                    + (entry.aiEnabled() ? "" : ", AI off")
                    + (entry.seatPlayerId().isEmpty() ? "" : ", flown by " + entry.seatPlayerId())
                    + ")");
        }
        lines.add("events (last " + state.events().size() + "):");
        if (state.events().isEmpty()) {
            lines.add("  (none)");
        } else {
            for (CoopSandboxState.EventLine event : state.events()) {
                lines.add("  " + CoopReport.scrub(event.line()));
            }
        }
        lines.add("== end sandbox ==");
        return String.join("\n", lines);
    }

    /**
     * {@code baseReport} with {@code section} inserted before its final {@link CoopReport#END}.
     * A missing or empty base produces the section alone; a section is never half-inserted.
     */
    public static String append(String baseReport, String section) {
        String block = section == null ? "" : section.trim();
        if (block.isEmpty()) {
            return baseReport == null ? "" : baseReport;
        }
        String base = baseReport == null ? "" : baseReport;
        if (base.isBlank()) {
            return block;
        }
        int end = base.lastIndexOf(CoopReport.END);
        if (end < 0) {
            return base + "\n" + block;
        }
        int lineStart = base.lastIndexOf('\n', end);
        String head = lineStart < 0 ? "" : base.substring(0, lineStart);
        String tail = base.substring(end);
        return (head.isEmpty() ? "" : head + "\n") + block + "\n" + tail;
    }
}

package coop.sandbox;

import coop.util.CoopLog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R11.2: the sandbox's session counters, the hit/group watchers behind them, and the verbose log.
 *
 * <p>Two players describing a sandbox test need numbers, not adjectives: how many hulls were spawned,
 * how many state samples went out, how many projectiles were alive, how many hits actually landed,
 * how often a player switched ships or a weapon group changed. Those counters are kept here, in one
 * object owned by the arena's authority, and they travel in the state snapshot so the guest's panel
 * shows the same numbers the host's does and the copied report quotes them on both sides.
 *
 * <p><b>Hits and group changes are observed, not reported.</b> The sandbox does not sit on the
 * live-combat stream, so it cannot count the stream's own hit events; it watches the engine instead:
 * a hull's HP dropping between two authority frames is a hit, and a change in a hull's weapon-group
 * signature (autofire mask plus per-slot weapon ids) is a group change. Both watchers are plain maps
 * keyed by net id, which makes them testable without a battle and honest about what they measure -
 * the panel labels them "hits seen" and "group changes seen", not "damage events".
 *
 * <p><b>The verbose log is a session switch, not a setting.</b> It is off on every arena start and is
 * reported in the snapshot, so a player can see that the other side turned it on. Turning it on
 * raises the coop loggers to DEBUG for the duration: the live-combat stream logs its per-second
 * counter line at DEBUG exactly so that a sandbox session can ask for it without shipping a verbose
 * build.
 */
public final class CoopSandboxDiagnostics {

    /** The counters, as one value: what the panel, the report and the snapshot quote. */
    public record Counters(int spawns, int fits, int removals, int seats, int teamFlips,
                           int aiToggles, int presets, int waves, int kills, int teleports,
                           int clones, int freezes, int invulns, int timeChanges, int pauses,
                           int shipSwitches, int groupChanges, int samples, int snapshots,
                           int projectiles, int peakProjectiles, int hits) {

        /** All zero, for a fresh arena and for a snapshot that carries no counters. */
        public static final Counters NONE = new Counters(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0);

        public Counters {
            spawns = Math.max(0, spawns);
            fits = Math.max(0, fits);
            removals = Math.max(0, removals);
            seats = Math.max(0, seats);
            teamFlips = Math.max(0, teamFlips);
            aiToggles = Math.max(0, aiToggles);
            presets = Math.max(0, presets);
            waves = Math.max(0, waves);
            kills = Math.max(0, kills);
            teleports = Math.max(0, teleports);
            clones = Math.max(0, clones);
            freezes = Math.max(0, freezes);
            invulns = Math.max(0, invulns);
            timeChanges = Math.max(0, timeChanges);
            pauses = Math.max(0, pauses);
            shipSwitches = Math.max(0, shipSwitches);
            groupChanges = Math.max(0, groupChanges);
            samples = Math.max(0, samples);
            snapshots = Math.max(0, snapshots);
            projectiles = Math.max(0, projectiles);
            peakProjectiles = Math.max(0, peakProjectiles);
            hits = Math.max(0, hits);
        }

        /** The one line the panel and the report print, in the order the fields appear. */
        public String line() {
            return "spawns " + spawns + " | presets " + presets + " | waves " + waves
                    + " | kills " + kills + " | samples " + samples
                    + " | projectiles " + projectiles + " (peak " + peakProjectiles + ")"
                    + " | hits " + hits + " | ship switches " + shipSwitches
                    + " | group changes " + groupChanges;
        }

        /** Wire form: 22 comma-separated integers. */
        public String encode() {
            return spawns + "," + fits + "," + removals + "," + seats + "," + teamFlips + ","
                    + aiToggles + "," + presets + "," + waves + "," + kills + "," + teleports + ","
                    + clones + "," + freezes + "," + invulns + "," + timeChanges + "," + pauses
                    + "," + shipSwitches + "," + groupChanges + "," + samples + ","
                    + snapshots + "," + projectiles + "," + peakProjectiles + "," + hits;
        }

        /** Parses {@link #encode()}; a short, long or malformed body decodes to what it can. */
        public static Counters decode(String body) {
            if (body == null || body.isBlank()) {
                return NONE;
            }
            String[] parts = body.trim().split(",");
            int[] values = new int[22];
            for (int i = 0; i < Math.min(values.length, parts.length); i++) {
                values[i] = parseInt(parts[i]);
            }
            return new Counters(values[0], values[1], values[2], values[3], values[4], values[5],
                    values[6], values[7], values[8], values[9], values[10], values[11],
                    values[12], values[13], values[14], values[15], values[16], values[17],
                    values[18], values[19], values[20], values[21]);
        }

        private static int parseInt(String raw) {
            try {
                return Integer.parseInt(raw == null ? "" : raw.trim());
            } catch (NumberFormatException ex) {
                return 0;
            }
        }
    }

    private int spawns;
    private int fits;
    private int removals;
    private int seats;
    private int teamFlips;
    private int aiToggles;
    private int presets;
    private int waves;
    private int kills;
    private int teleports;
    private int clones;
    private int freezes;
    private int invulns;
    private int timeChanges;
    private int pauses;
    private int shipSwitches;
    private int groupChanges;
    private int samples;
    private int snapshots;
    private int projectiles;
    private int peakProjectiles;
    private int hits;

    private final Map<Integer, Float> lastHitpoints = new LinkedHashMap<>();
    private final Map<Integer, String> lastGroupSignature = new LinkedHashMap<>();
    private boolean verbose;

    /** The arena restarted: counters and watchers start from zero, the verbose switch does not. */
    public void resetCounters() {
        spawns = 0;
        fits = 0;
        removals = 0;
        seats = 0;
        teamFlips = 0;
        aiToggles = 0;
        presets = 0;
        waves = 0;
        kills = 0;
        teleports = 0;
        clones = 0;
        freezes = 0;
        invulns = 0;
        timeChanges = 0;
        pauses = 0;
        shipSwitches = 0;
        groupChanges = 0;
        samples = 0;
        snapshots = 0;
        projectiles = 0;
        peakProjectiles = 0;
        hits = 0;
        lastHitpoints.clear();
        lastGroupSignature.clear();
    }

    // ---- increments -----------------------------------------------------------------------------

    public void noteSpawn() {
        spawns++;
    }

    public void noteFit() {
        fits++;
    }

    public void noteRemoval() {
        removals++;
    }

    public void noteSeat(boolean movedFromAnotherHull) {
        seats++;
        if (movedFromAnotherHull) {
            shipSwitches++;
        }
    }

    public void noteTeamFlip() {
        teamFlips++;
    }

    public void noteAiToggle() {
        aiToggles++;
    }

    public void notePresets(int count) {
        if (count > 0) {
            presets += count;
        }
    }

    public void noteWaves(int count) {
        if (count > 0) {
            waves += count;
        }
    }

    public void noteKill() {
        kills++;
    }

    public void noteTeleport() {
        teleports++;
    }

    public void noteClone() {
        clones++;
    }

    public void noteFreeze() {
        freezes++;
    }

    public void noteInvuln() {
        invulns++;
    }

    public void noteTimeChange() {
        timeChanges++;
    }

    public void notePause() {
        pauses++;
    }

    /** One published snapshot, and how many hull rows it carried. */
    public void noteSnapshot(int hullRows) {
        snapshots++;
        samples += Math.max(0, hullRows);
    }

    /** How many projectiles are alive this frame; the peak is what a report wants. */
    public void noteProjectiles(int count) {
        projectiles = Math.max(0, count);
        if (projectiles > peakProjectiles) {
            peakProjectiles = projectiles;
        }
    }

    /**
     * Watches one hull's hitpoints. Returns true when they dropped since the last look, i.e. when
     * something landed on it. A hull seen for the first time is not a hit.
     */
    public boolean noteHitpoints(int netId, float hitpoints) {
        if (netId <= 0) {
            return false;
        }
        float value = Float.isFinite(hitpoints) ? hitpoints : 0f;
        Float previous = lastHitpoints.put(netId, value);
        if (previous == null) {
            return false;
        }
        if (value < previous - 0.01f) {
            hits++;
            return true;
        }
        return false;
    }

    /**
     * Watches one hull's weapon-group signature ({@code autofireMask|slot=weapon,...}). Returns true
     * when it changed since the last look; the first look is not a change.
     */
    public boolean noteGroups(int netId, String signature) {
        if (netId <= 0) {
            return false;
        }
        String value = signature == null ? "" : signature.trim();
        if (value.isEmpty()) {
            // No readable group layout is not "the layout changed": a hull whose groups cannot be
            // read must not burn a group-change counter once per frame.
            return false;
        }
        String previous = lastGroupSignature.put(netId, value);
        if (previous == null) {
            return false;
        }
        if (!previous.equals(value)) {
            groupChanges++;
            return true;
        }
        return false;
    }

    /** Forgets a hull that left the arena: a re-created hull must not count as a hit on the next frame. */
    public void forgetHull(int netId) {
        lastHitpoints.remove(netId);
        lastGroupSignature.remove(netId);
    }

    // ---- verbose log ----------------------------------------------------------------------------

    public boolean verbose() {
        return verbose;
    }

    /**
     * Turns the session's verbose log on or off. The coop loggers named here are the ones a sandbox
     * test needs: the arena itself, this class, and the live-combat authority and client, whose
     * per-second counter lines are written at DEBUG precisely so this switch can surface them.
     */
    public void setVerbose(boolean on) {
        verbose = on;
        CoopLog.setDebugLevel(CoopSandboxAuthority.class, on);
        CoopLog.setDebugLevel(CoopSandboxDiagnostics.class, on);
        CoopLog.setDebugLevel(coop.combat.live.CoopLiveCombatAuthority.class, on);
        CoopLog.setDebugLevel(coop.combat.live.CoopLiveCombatClient.class, on);
    }

    /** The banner a verbose session writes once, so the log explains itself. */
    public String verboseBanner() {
        return "Coop sandbox: verbose live-combat log ON for this session"
                + " (DEBUG for coop sandbox + live combat; off when the arena ends)";
    }

    /** One detailed line per second while verbose: the counters plus every hull's live numbers. */
    public String verboseLine(String status, List<CoopSandboxShip> ships,
                              Map<Integer, String> hullStates) {
        StringBuilder sb = new StringBuilder("Coop sandbox verbose: ");
        sb.append(status == null ? "" : status.trim());
        sb.append(" | ").append(counters().line());
        if (ships != null) {
            for (CoopSandboxShip ship : ships) {
                if (ship == null) {
                    continue;
                }
                sb.append(" | #").append(ship.netId()).append(' ').append(ship.name());
                String state = hullStates == null ? null : hullStates.get(ship.netId());
                if (state != null && !state.isEmpty()) {
                    sb.append(" {").append(state).append('}');
                }
            }
        }
        return sb.toString();
    }

    // ---- views ----------------------------------------------------------------------------------

    public Counters counters() {
        return new Counters(spawns, fits, removals, seats, teamFlips, aiToggles, presets, waves,
                kills, teleports, clones, freezes, invulns, timeChanges, pauses, shipSwitches,
                groupChanges, samples, snapshots, projectiles, peakProjectiles, hits);
    }

    /** What the panel prints under the scene controls: two short lines, never a wall. */
    public List<String> panelLines() {
        Counters value = counters();
        List<String> out = new ArrayList<>();
        out.add("spawns " + value.spawns() + "  presets " + value.presets() + "  waves "
                + value.waves() + "  kills " + value.kills());
        out.add("samples " + value.samples() + "  shots " + value.projectiles() + "/"
                + value.peakProjectiles() + "  hits " + value.hits() + "  switches "
                + value.shipSwitches() + "  groups " + value.groupChanges());
        return out;
    }

    /** The report block: label/value pairs, one per line, nothing that needs a second read. */
    public List<String> reportLines() {
        Counters value = counters();
        List<String> out = new ArrayList<>();
        out.add("counters: spawns=" + value.spawns() + " fits=" + value.fits()
                + " removals=" + value.removals() + " seats=" + value.seats()
                + " teamFlips=" + value.teamFlips() + " aiToggles=" + value.aiToggles());
        out.add("scene: presets=" + value.presets() + " waves=" + value.waves()
                + " kills=" + value.kills() + " teleports=" + value.teleports()
                + " clones=" + value.clones() + " freezes=" + value.freezes()
                + " invulns=" + value.invulns() + " timeChanges=" + value.timeChanges()
                + " pauses=" + value.pauses());
        out.add("stream: samples=" + value.samples() + " snapshots=" + value.snapshots()
                + " projectiles=" + value.projectiles() + " peak=" + value.peakProjectiles()
                + " hits=" + value.hits() + " shipSwitches=" + value.shipSwitches()
                + " groupChanges=" + value.groupChanges());
        out.add("verbose log: " + (verbose ? "on" : "off"));
        return out;
    }
}

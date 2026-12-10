package coop.sandbox;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * R11: one sandbox arena's roster, counters and event log - the whole truth the panel and the
 * report read.
 *
 * <p>The arena is deliberately not an engine object. It holds what the host authority decided (which
 * hulls exist, on which side, flown by whom, with AI on or off) and nothing that only an engine can
 * answer. The authority keeps the {@code ShipAPI} handles next to it; this class keeps the story.
 * Splitting it that way is what lets the whole state machine - remove-last, remove-all, seat one
 * player on one hull, flip a team - be exercised in a plain unit test.
 *
 * <p><b>Ship identity.</b> A refit re-creates the hull and therefore changes its {@code netId}, but
 * not its arena {@code id}. Rows, selections and "the ship I spawned" follow the arena id; only the
 * stream follows the net id. {@link #replaceShip} is the one operation that keeps the id while the
 * net id moves.
 *
 * <p><b>A seated hull is protected.</b> {@link #removeLast} and {@link #removeAll} skip ships a
 * player is flying and report how many they skipped: pulling the floor out from under a pilot is a
 * crash-shaped surprise, not a test, and quietly reporting "removed" when nothing went is worse.
 *
 * <p><b>The log is bounded</b> at {@link #MAX_EVENTS} lines. A sandbox session can spawn for hours
 * and the report only ever quotes the tail.
 */
public final class CoopSandboxArena {

    /** Event lines kept for the feed and the report; older lines are dropped. */
    public static final int MAX_EVENTS = 256;

    /** What an event line describes. */
    public enum EventKind {
        SPAWN,
        FIT,
        REMOVE,
        SEAT,
        TEAM,
        AI,
        CLEAR,
        ARENA,
        /** R11.2: a scene command - pause, time, spawn point, teleport, HP/flux/CR, invulnerability,
         * kill, freeze, clone, wave, reset. */
        SCENE,
        /** R11.2: a preset or a wave placed its hulls. */
        PRESET
    }

    /** One line in the arena's event log. {@code seq} is monotonic and is the dedupe key. */
    public record Event(long seq, long atMillis, EventKind kind, String authorPlayerId,
                        String authorName, String text) {

        public Event {
            kind = kind == null ? EventKind.ARENA : kind;
            authorPlayerId = authorPlayerId == null ? "" : authorPlayerId.trim();
            authorName = authorName == null ? "" : authorName.trim();
            text = text == null ? "" : text.trim();
        }

        /** {@code Alice: spawned Wolf #2}; the author is named when known, never printed as an id. */
        public String line() {
            String who = !authorName.isEmpty() ? authorName : authorPlayerId;
            return who.isEmpty() ? text : who + ": " + text;
        }
    }

    /** What the panel and the report show about how busy the arena was. */
    public record Stats(int ships, int spawns, int fits, int removals, int seats, int teamFlips,
                        int aiToggles, Map<String, Integer> spawnsByPlayer) {

        public Stats {
            spawnsByPlayer = spawnsByPlayer == null ? Map.of() : Map.copyOf(spawnsByPlayer);
        }

        public int spawnsBy(String playerId) {
            Integer value = spawnsByPlayer.get(playerId == null ? "" : playerId.trim());
            return value == null ? 0 : value;
        }
    }

    private final String arenaId;
    private final String hostPlayerId;
    private final String guestPlayerId;
    private final List<CoopSandboxShip> ships = new ArrayList<>();
    private final Deque<Event> events = new ArrayDeque<>(MAX_EVENTS + 1);
    private final Map<String, Integer> spawnsByPlayer = new LinkedHashMap<>();
    /** Optional id -> display-name resolver for the event lines; null keeps the raw id. */
    private java.util.function.Function<String, String> authorNames;

    private long nextShipId = 1L;
    private long nextEventSeq = 1L;
    private int spawns;
    private int fits;
    private int removals;
    private int seats;
    private int teamFlips;
    private int aiToggles;

    public CoopSandboxArena(String arenaId, String hostPlayerId, String guestPlayerId) {
        this.arenaId = trim(arenaId);
        this.hostPlayerId = trim(hostPlayerId);
        this.guestPlayerId = trim(guestPlayerId);
    }

    public String arenaId() {
        return arenaId;
    }

    public String hostPlayerId() {
        return hostPlayerId;
    }

    public String guestPlayerId() {
        return guestPlayerId;
    }

    /** True when both players are named and different; an arena with one pilot is not one. */
    public boolean hasTwoPilots() {
        return !hostPlayerId.isEmpty() && !guestPlayerId.isEmpty()
                && !hostPlayerId.equals(guestPlayerId);
    }

    /** The roster in spawn order, immutable. */
    public List<CoopSandboxShip> ships() {
        return List.copyOf(ships);
    }

    /**
     * Names the authors in the event lines. The arena stays a plain data structure; the engine side
     * supplies the resolver because only it knows the session's display names.
     */
    public void setAuthorNames(java.util.function.Function<String, String> resolver) {
        this.authorNames = resolver;
    }

    public int size() {
        return ships.size();
    }

    public boolean isEmpty() {
        return ships.isEmpty();
    }

    public CoopSandboxShip findById(long id) {
        for (CoopSandboxShip ship : ships) {
            if (ship.id() == id) {
                return ship;
            }
        }
        return null;
    }

    public CoopSandboxShip findByNetId(int netId) {
        if (netId <= 0) {
            return null;
        }
        for (CoopSandboxShip ship : ships) {
            if (ship.netId() == netId) {
                return ship;
            }
        }
        return null;
    }

    /** The ship {@code playerId} is flying, or null. */
    public CoopSandboxShip seatOf(String playerId) {
        String id = trim(playerId);
        if (id.isEmpty()) {
            return null;
        }
        for (CoopSandboxShip ship : ships) {
            if (ship.seatPlayerId().equals(id)) {
                return ship;
            }
        }
        return null;
    }

    /**
     * Adds a hull to the roster and returns the stored record (with its arena id assigned).
     * The caller's record may carry id 0; the arena is the one authority on ids.
     */
    /**
     * R11.3: a hull the player spawned is a target on a range, so the default is <b>no AI</b> - it
     * stands where it was put until somebody turns AI on. The live test that produced this rule:
     * "корабли сразу улетают".
     */
    public CoopSandboxShip add(String hullId, String variantId, String name, int team,
                               String authorPlayerId, long nowMillis) {
        return add(hullId, variantId, name, team, false, authorPlayerId, nowMillis);
    }

    public CoopSandboxShip add(String hullId, String variantId, String name, int team,
                               boolean aiEnabled, String authorPlayerId, long nowMillis) {
        long id = nextShipId++;
        CoopSandboxShip ship = new CoopSandboxShip(id, 0, hullId, variantId, name, team, aiEnabled,
                "", authorPlayerId, nowMillis);
        ships.add(ship);
        spawns++;
        String author = trim(authorPlayerId);
        spawnsByPlayer.merge(author, 1, Integer::sum);
        note(EventKind.SPAWN, authorPlayerId, "", "spawned " + ship.describe(), nowMillis);
        return ship;
    }

    /** Binds the stream's net id to an arena ship once the authority has discovered it. */
    public boolean bindNetId(long id, int netId) {
        if (netId <= 0) {
            return false;
        }
        for (int i = 0; i < ships.size(); i++) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.id() == id) {
                ships.set(i, ship.withNetId(netId));
                return true;
            }
        }
        return false;
    }

    /** Replaces a ship record in place; used by a refit, which keeps the arena id. */
    public boolean replaceShip(long id, CoopSandboxShip replacement) {
        if (replacement == null) {
            return false;
        }
        for (int i = 0; i < ships.size(); i++) {
            if (ships.get(i).id() == id) {
                ships.set(i, replacement);
                return true;
            }
        }
        return false;
    }

    /** Removes one ship by arena id; a seated hull is refused. */
    public CoopSandboxShip remove(long id, String authorPlayerId, long nowMillis) {
        for (int i = 0; i < ships.size(); i++) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.id() != id) {
                continue;
            }
            if (ship.isSeated()) {
                return null;
            }
            ships.remove(i);
            removals++;
            note(EventKind.REMOVE, authorPlayerId, "", "removed " + ship.describe(), nowMillis);
            return ship;
        }
        return null;
    }

    /** Removes the newest unseated ship, or null when every hull is flown. */
    public CoopSandboxShip removeLast(String authorPlayerId, long nowMillis) {
        for (int i = ships.size() - 1; i >= 0; i--) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.isSeated()) {
                continue;
            }
            ships.remove(i);
            removals++;
            note(EventKind.REMOVE, authorPlayerId, "", "removed " + ship.describe(), nowMillis);
            return ship;
        }
        return null;
    }

    /**
     * R11.2: removes the newest unseated hull {@code authorPlayerId} may remove - its own, or an
     * unowned one. A guest's "remove the newest" must not take the host's hull with it, and the
     * authority and the panel both read this rule from {@link CoopSandboxControls#mayRemoveHull}.
     */
    public CoopSandboxShip removeLastOwnedBy(String authorPlayerId, long nowMillis) {
        String who = trim(authorPlayerId);
        for (int i = ships.size() - 1; i >= 0; i--) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.isSeated()) {
                continue;
            }
            String owner = trim(ship.authorPlayerId());
            if (!owner.isEmpty() && !owner.equals(who)) {
                continue;
            }
            ships.remove(i);
            removals++;
            note(EventKind.REMOVE, authorPlayerId, "", "removed " + ship.describe(), nowMillis);
            return ship;
        }
        return null;
    }

    /**
     * Removes every unseated hull. Returns the removed list, which is empty when every hull is
     * flown - the caller says so instead of claiming a clear that did nothing.
     */
    public List<CoopSandboxShip> removeAll(String authorPlayerId, long nowMillis) {
        List<CoopSandboxShip> removed = new ArrayList<>();
        for (int i = ships.size() - 1; i >= 0; i--) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.isSeated()) {
                continue;
            }
            ships.remove(i);
            removed.add(ship);
        }
        if (!removed.isEmpty()) {
            removals += removed.size();
            note(EventKind.CLEAR, authorPlayerId, "",
                    "removed " + removed.size() + (removed.size() == 1 ? " ship" : " ships"),
                    nowMillis);
        }
        return removed;
    }

    /** How many hulls "remove all" would leave alone because a player is flying them. */
    public int seatedCount() {
        int count = 0;
        for (CoopSandboxShip ship : ships) {
            if (ship.isSeated()) {
                count++;
            }
        }
        return count;
    }

    /** Seats {@code playerId} on one hull, releasing that player's previous seat. */
    public CoopSandboxShip seat(long id, String playerId, long nowMillis) {
        String player = trim(playerId);
        if (player.isEmpty()) {
            return null;
        }
        CoopSandboxShip target = null;
        for (int i = 0; i < ships.size(); i++) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.id() == id) {
                target = ship;
                continue;
            }
            if (ship.seatPlayerId().equals(player)) {
                ships.set(i, ship.withSeat(""));
            }
        }
        if (target == null) {
            return null;
        }
        CoopSandboxShip seated = target.withSeat(player);
        replaceShip(id, seated);
        seats++;
        note(EventKind.SEAT, player, "", "took " + seated.describe(), nowMillis);
        return seated;
    }

    /** Releases a player's seat, wherever it is. Returns the ship, or null when not seated. */
    public CoopSandboxShip releaseSeat(String playerId, long nowMillis) {
        String player = trim(playerId);
        if (player.isEmpty()) {
            return null;
        }
        for (int i = 0; i < ships.size(); i++) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.seatPlayerId().equals(player)) {
                CoopSandboxShip released = ship.withSeat("");
                ships.set(i, released);
                note(EventKind.SEAT, player, "", "left " + released.describe(), nowMillis);
                return released;
            }
        }
        return null;
    }

    /**
     * R11: makes the roster's seat match what the live authority actually has, without counting it
     * as a player action and without an event line. Used every authority frame: a seat can move
     * because a hull died, a client reconnected, or the engine handed a client its next hull, and
     * the panel must not keep claiming a pilot is somewhere they are not.
     */
    public void syncSeat(long id, String playerId) {
        String player = trim(playerId);
        for (int i = 0; i < ships.size(); i++) {
            CoopSandboxShip ship = ships.get(i);
            if (ship.id() == id) {
                if (!ship.seatPlayerId().equals(player)) {
                    ships.set(i, ship.withSeat(player));
                }
                return;
            }
        }
    }

    /** Flips a hull's team. A seated hull is refused; leaving it first is the caller's job. */
    public CoopSandboxShip setTeam(long id, int team, String authorPlayerId, long nowMillis) {
        CoopSandboxShip ship = findById(id);
        if (ship == null || ship.isSeated()) {
            return null;
        }
        int next = CoopSandboxControls.normaliseTeam(team);
        if (next == ship.team()) {
            return ship;
        }
        CoopSandboxShip updated = ship.withTeam(next);
        replaceShip(id, updated);
        teamFlips++;
        note(EventKind.TEAM, authorPlayerId, "",
                "made " + updated.describe(), nowMillis);
        return updated;
    }

    /**
     * R11.2: freezes a hull or releases it. A seated hull is refused, exactly as an AI toggle is:
     * freezing the ship under a pilot would take the controls away without telling them.
     */
    public CoopSandboxShip setFrozen(long id, boolean frozen, String authorPlayerId, long nowMillis) {
        CoopSandboxShip ship = findById(id);
        if (ship == null || (frozen && ship.isSeated())) {
            return null;
        }
        if (ship.frozen() == frozen) {
            return ship;
        }
        CoopSandboxShip updated = ship.withFrozen(frozen);
        replaceShip(id, updated);
        note(EventKind.SCENE, authorPlayerId, "",
                (frozen ? "froze " : "released ") + updated.describe(), nowMillis);
        return updated;
    }

    /**
     * R11.2: turns damage immunity on or off. Allowed on a seated hull - a pilot testing a weapon
     * against their own ship wants exactly that - and it survives a refit.
     */
    public CoopSandboxShip setInvulnerable(long id, boolean invulnerable, String authorPlayerId,
                                           long nowMillis) {
        CoopSandboxShip ship = findById(id);
        if (ship == null) {
            return null;
        }
        if (ship.invulnerable() == invulnerable) {
            return ship;
        }
        CoopSandboxShip updated = ship.withInvulnerable(invulnerable);
        replaceShip(id, updated);
        note(EventKind.SCENE, authorPlayerId, "",
                (invulnerable ? "made " : "unmade ") + updated.describe()
                        + (invulnerable ? " invulnerable" : ""), nowMillis);
        return updated;
    }

    /** R11.2: one scene line in the log - pause, time, teleport, kill and the rest. */
    public Event noteScene(String authorPlayerId, String text, long nowMillis) {
        return note(EventKind.SCENE, authorPlayerId, "", text, nowMillis);
    }

    /** R11.2: one preset/wave line in the log, with how many hulls it placed. */
    public Event notePreset(String authorPlayerId, String text, long nowMillis) {
        return note(EventKind.PRESET, authorPlayerId, "", text, nowMillis);
    }

    /** Turns a hull's AI on or off. A seated hull is refused for the same reason a team flip is. */
    public CoopSandboxShip setAi(long id, boolean enabled, String authorPlayerId, long nowMillis) {
        CoopSandboxShip ship = findById(id);
        if (ship == null || ship.isSeated()) {
            return null;
        }
        if (ship.aiEnabled() == enabled) {
            return ship;
        }
        CoopSandboxShip updated = ship.withAi(enabled);
        replaceShip(id, updated);
        aiToggles++;
        note(EventKind.AI, authorPlayerId, "",
                "turned AI " + (enabled ? "on" : "off") + " for " + updated.describe(), nowMillis);
        return updated;
    }

    /** Records a refit: the hull stayed, its fit changed, so the net id will. */
    public CoopSandboxShip noteRefit(long id, String newVariantId, String authorPlayerId,
                                     String summary, long nowMillis) {
        CoopSandboxShip ship = findById(id);
        if (ship == null) {
            return null;
        }
        CoopSandboxShip updated = ship.asRefit(newVariantId);
        replaceShip(id, updated);
        fits++;
        note(EventKind.FIT, authorPlayerId, "",
                "refit " + ship.describe() + ": " + (summary == null ? "" : summary), nowMillis);
        return updated;
    }

    /** Appends one event and returns it. The log keeps only {@link #MAX_EVENTS} lines. */
    public Event note(EventKind kind, String authorPlayerId, String authorName, String text,
                      long nowMillis) {
        String who = trim(authorName);
        if (who.isEmpty() && authorNames != null && !trim(authorPlayerId).isEmpty()) {
            try {
                who = trim(authorNames.apply(trim(authorPlayerId)));
            } catch (RuntimeException ignored) {
                who = "";
            }
        }
        Event event = new Event(nextEventSeq++, nowMillis, kind, authorPlayerId, who, text);
        events.addLast(event);
        while (events.size() > MAX_EVENTS) {
            events.removeFirst();
        }
        return event;
    }

    /** Events after {@code seq}, oldest first. Used by the guest to print only what is new. */
    public List<Event> eventsSince(long seq) {
        List<Event> out = new ArrayList<>();
        for (Event event : events) {
            if (event.seq() > seq) {
                out.add(event);
            }
        }
        return out;
    }

    /** The newest {@code max} event lines, oldest first. */
    public List<Event> recentEvents(int max) {
        if (max <= 0 || events.isEmpty()) {
            return List.of();
        }
        List<Event> out = new ArrayList<>(events);
        int from = Math.max(0, out.size() - max);
        return List.copyOf(out.subList(from, out.size()));
    }

    public long lastEventSeq() {
        Event last = events.peekLast();
        return last == null ? 0L : last.seq();
    }

    public List<Event> events() {
        return List.copyOf(events);
    }

    public Stats stats() {
        return new Stats(ships.size(), spawns, fits, removals, seats, teamFlips, aiToggles,
                spawnsByPlayer);
    }

    /** Drops every hull and counter: the arena is over. */
    public void clear() {
        ships.clear();
        events.clear();
        spawnsByPlayer.clear();
        nextShipId = 1L;
        nextEventSeq = 1L;
        spawns = 0;
        fits = 0;
        removals = 0;
        seats = 0;
        teamFlips = 0;
        aiToggles = 0;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}

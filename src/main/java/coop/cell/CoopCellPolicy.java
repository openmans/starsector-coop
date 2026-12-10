package coop.cell;

import java.util.Objects;

/**
 * P0: the one place that says who owns a piece of campaign state - {@link Scope#GLOBAL},
 * {@link Scope#INTEREST} or {@link Scope#LOCAL} - and whether that state may leave the machine.
 *
 * <p>Before this class the classification lived only in {@code docs/ROADMAP_V2.md} § R13
 * ("Классификация"), so every new feature re-decided on its own whether its state should be
 * replicated, and two features could disagree about the same fact. Now a feature names its state as
 * a {@link Kind} and asks: {@link #scopeOf(Kind)} for the owner, {@link #travelsOverWire(Kind)}
 * before it builds a payload. {@link CoopCellSnapshotCache} is the first consumer: it refuses to
 * hold a {@code LOCAL} kind, because a LOCAL kind has no canonical value anybody else could hand
 * back.
 *
 * <p>The three scopes are not degrees of importance; they are three different mechanisms:
 * <ul>
 *   <li>{@link Scope#GLOBAL} - one authoritative value for the whole world, written as a ledger fact
 *       (relations, planet capture, colonies, missions, deaths, player builds). It outlives the cell
 *       a player happens to sit in, and a player who reconnects catches up from the ledger rather
 *       than from a snapshot of the room they left.</li>
 *   <li>{@link Scope#INTEREST} - state of one interest cell: NPC fleets, wrecks, salvage, anomalies,
 *       storms, encounters. It travels, but only to the peers inside that cell - a snapshot on
 *       entry, then deltas/motion while inside. Outside the cell there is no traffic and no
 *       simulation of it for that peer.</li>
 *   <li>{@link Scope#LOCAL} - a player's own fleet, cargo, fits, screens, pause and camera. It never
 *       travels: not replicated, not cached for a peer, not a ledger fact. Vanilla keeps running it
 *       on its own machine, which is the point - the partner's screen and clock must not move
 *       because somebody opened the refit tab.</li>
 * </ul>
 *
 * <p>Cross-reference: {@link coop.ledger.CoopFactKind} is the serialized form of some of the GLOBAL
 * kinds. Every fact kind belongs to {@link Scope#GLOBAL} by construction, so a feature that writes
 * ledger facts does not need to re-classify them here; it asks this registry only about state that
 * is not already a fact.
 *
 * <p>Engine-free by contract: no game API, no I/O, no reflection, no threads. The mapping is carried
 * by each constant's constructor argument rather than by a lookup table, so a constant cannot be
 * added without a scope, and {@link #scopeOf(Kind)} can never fall out of sync with the enum.
 */
public final class CoopCellPolicy {

    /** Who owns a piece of campaign state. */
    public enum Scope {
        /** One authoritative value for the whole world, carried as a ledger fact. */
        GLOBAL,
        /** State of one interest cell; travels only to the peers inside that cell. */
        INTEREST,
        /** A player's own machine: never replicated, never cached for a peer. */
        LOCAL
    }

    /**
     * A class of campaign state, classified once here so two features cannot disagree about it.
     *
     * <p>Adding a constant is the only correct way to introduce a new kind of state: give it a scope
     * and use {@link #scopeOf(Kind)} / {@link #travelsOverWire(Kind)} instead of hard-coding the
     * answer at the call site.
     */
    public enum Kind {

        // GLOBAL: ledger facts, independent of which cell the player is in.

        /** Faction-to-faction relations and player reputation. */
        FACTION_RELATIONS(Scope.GLOBAL),
        /** A planet or market changed hands, was destroyed or decivilised. */
        PLANET_CAPTURE(Scope.GLOBAL),
        /** A player placed a stable-location construction: relay, station, outpost, buoy. */
        PLAYER_BUILDING(Scope.GLOBAL),
        /** A story checkpoint advanced. */
        STORY_CHECKPOINT(Scope.GLOBAL),
        /** A mission, contract or bounty changed status: accepted, completed, failed, expired. */
        MISSION_STATUS(Scope.GLOBAL),
        /** A colony changed: owner, industries, queue, income - a settlement's market included. */
        COLONY_CHANGE(Scope.GLOBAL),
        /** A player died or respawned, including iron-mode outcomes. */
        PLAYER_DEATH(Scope.GLOBAL),

        // INTEREST: one cell's state - snapshot on entry, no traffic outside.

        /** NPC fleets: existence, position, roster, raid. */
        NPC_FLEETS(Scope.INTEREST),
        /** Wrecks and debris fields. */
        WRECKS(Scope.INTEREST),
        /** Salvage opportunities and their remaining uses. */
        SALVAGE(Scope.INTEREST),
        /** Anomalies and other point-of-interest terrain. */
        ANOMALY(Scope.INTEREST),
        /** Storms and hyperspace effects. */
        WEATHER(Scope.INTEREST),
        /** Encounters and battles happening in the cell. */
        ENCOUNTER(Scope.INTEREST),
        /**
         * The identity of a running co-op battle in the cell: its battle id, room, the member
         * running it and the member being seated, and whether that seat is a cockpit or a camera.
         * P9 uses it to answer a late {@code COMBAT_INIT} from the snapshot cache when the
         * authority has no live state to rebuild one from.
         */
        COMBAT_STATE(Scope.INTEREST),

        // LOCAL: never leaves the machine.

        /** The player's own fleet: ships, positions, orders. */
        OWN_FLEET(Scope.LOCAL),
        /** The player's own cargo. */
        OWN_CARGO(Scope.LOCAL),
        /** The player's own ship fits and loadouts. */
        OWN_FIT(Scope.LOCAL),
        /** The player's own screens: fleet, refit, cargo, intel, map. */
        OWN_SCREEN(Scope.LOCAL),
        /** The player's own pause state. */
        OWN_PAUSE(Scope.LOCAL),
        /** The player's own camera. */
        OWN_CAMERA(Scope.LOCAL);

        private final Scope scope;

        Kind(Scope scope) {
            this.scope = scope;
        }

        /** The scope this kind was classified into; the constant cannot exist unclassified. */
        public Scope scope() {
            return scope;
        }
    }

    private CoopCellPolicy() {
    }

    /**
     * The scope of a kind.
     *
     * @param kind the kind of campaign state
     * @return its scope, never null
     * @throws NullPointerException when {@code kind} is null - "no kind" is a caller bug, and a
     *                              silent answer would hide it
     */
    public static Scope scopeOf(Kind kind) {
        return Objects.requireNonNull(kind, "kind").scope();
    }

    /**
     * Whether state of this kind may cross the wire at all.
     *
     * <p>{@link Scope#GLOBAL} travels as a ledger fact and {@link Scope#INTEREST} as a cell snapshot,
     * so both are true; {@link Scope#LOCAL} is false for every kind. This is the check a feature
     * must make before it assembles a payload - a LOCAL kind must never be encoded, cached or
     * queued, not even to be dropped later.
     *
     * @param kind the kind of campaign state
     * @return false exactly for {@link Scope#LOCAL} kinds
     * @throws NullPointerException when {@code kind} is null
     */
    public static boolean travelsOverWire(Kind kind) {
        return scopeOf(kind) != Scope.LOCAL;
    }
}

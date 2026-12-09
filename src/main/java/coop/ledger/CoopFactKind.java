package coop.ledger;

/**
 * The kinds of world fact that live in the R13 global ledger.
 *
 * <p>The split follows {@code docs/ROADMAP_V2.md} § R13: only facts that every player must observe
 * the same way belong here. Fleets, wrecks, terrain and encounters are per-cell interest state and
 * never become ledger facts; a player's own fleet, cargo, fit and camera never leave the client.
 *
 * <p>The enum name is part of the fact's canonical serialization, so a constant may be appended but
 * must not be renamed or reordered without accepting that two peers on different builds will
 * compute different ledger hashes.
 */
public enum CoopFactKind {
    /** Faction-to-faction relations and player reputation: one number both players must share. */
    FACTION_RELATIONS,
    /** A planet or market changed hands (captured, transferred, colonised by force). */
    PLANET_CAPTURED,
    /** A planet or market was destroyed, decivilised or otherwise removed from the sector. */
    PLANET_DESTROYED,
    /** A player placed a stable-location construction: relay, station, outpost, buoy. */
    PLAYER_BUILDING,
    /** A story checkpoint advanced (main plot, gate, quest chain). */
    STORY_CHECKPOINT,
    /** A mission, contract or bounty changed status: accepted, completed, failed, expired. */
    MISSION_STATUS,
    /** A colony changed: owner, industry, queue entry, income, AI core. */
    COLONY_CHANGE,
    /** Who finished a fleet — the credit is a global fact, not a local combat detail. */
    KILL_CREDIT,
    /** A player died or respawned, including iron-mode outcomes. */
    PLAYER_DEATH
}

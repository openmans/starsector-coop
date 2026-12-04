package coop.sandbox;

/**
 * R11: one hull in the sandbox, as the roster and the panel know it.
 *
 * <p>A sandbox ship has two identities on purpose. {@link #id} is the arena's own, assigned once and
 * never changed, so "the ship I selected" survives every refit and every team flip. {@link #netId} is
 * the live combat stream's identity, and a refit re-creates the hull, so the netId <em>changes</em>:
 * the engine does not apply hullmods to a live hull, which is why the requirement is a re-created
 * one. Rows, actions and the report key on {@code id}; the wire and the seat key on {@code netId}.
 *
 * <p>{@link #seatPlayerId} is the player currently flying the hull, or empty. A seated hull is not
 * removed by "remove all" and not handed to another pilot: deleting the ship under a player is a
 * crash-shaped surprise, not a test.
 *
 * @param id             arena-local identity, monotonic within one arena
 * @param netId          live-combat net id; 0 until the stream has discovered the hull
 * @param hullId         engine hull id
 * @param variantId      the variant the hull was created from (diagnostics and the next refit base)
 * @param name           display name, as the feed and the rows show it
 * @param team           engine owner side: 0 the player side, 1 the enemy side
 * @param aiEnabled      false when the arena has parked the hull on its idle AI
 * @param seatPlayerId   player id flying the hull, or empty
 * @param authorPlayerId player who spawned it, for the feed line and the guest-removal rule
 * @param spawnedAtMillis wall clock of the spawn, for the event line
 * @param frozen         true while the scene holds the hull still and silent (R11.2)
 * @param invulnerable   true while the hull takes no hull damage (R11.2)
 */
public record CoopSandboxShip(long id, int netId, String hullId, String variantId, String name,
                              int team, boolean aiEnabled, String seatPlayerId,
                              String authorPlayerId, long spawnedAtMillis,
                              boolean frozen, boolean invulnerable) {

    /** The player side; the only side a player may be seated on. */
    public static final int TEAM_PLAYER = 0;
    /** The enemy side, used to test weapons, shields and hits. */
    public static final int TEAM_ENEMY = 1;
    /**
     * R11.2, the neutral side: a hull nobody is at war with. The combat engine exposes two fleet
     * managers, so the authority spawns a neutral hull on the second one and parks it on the idle AI -
     * the roster, the panel and the report still call it neutral, which is what the player asked for.
     */
    public static final int TEAM_NEUTRAL = 2;

    /** The R11 shape - not frozen, not invulnerable - so every older call site keeps compiling. */
    public CoopSandboxShip(long id, int netId, String hullId, String variantId, String name, int team,
                           boolean aiEnabled, String seatPlayerId, String authorPlayerId,
                           long spawnedAtMillis) {
        this(id, netId, hullId, variantId, name, team, aiEnabled, seatPlayerId, authorPlayerId,
                spawnedAtMillis, false, false);
    }

    public CoopSandboxShip {
        hullId = hullId == null ? "" : hullId.trim();
        variantId = variantId == null ? "" : variantId.trim();
        name = name == null ? "" : name.trim();
        seatPlayerId = seatPlayerId == null ? "" : seatPlayerId.trim();
        authorPlayerId = authorPlayerId == null ? "" : authorPlayerId.trim();
        team = CoopSandboxControls.normaliseTeam(team);
        spawnedAtMillis = Math.max(0L, spawnedAtMillis);
        if (frozen && !seatPlayerId.isEmpty()) {
            // A hull cannot be frozen and flown at once; the seat wins, exactly as it does for AI.
            frozen = false;
        }
    }

    /** A fresh arena hull: no net id yet, unseated, AI on. */
    public static CoopSandboxShip spawn(long id, String hullId, String variantId, String name,
                                        int team, String authorPlayerId, long nowMillis) {
        return new CoopSandboxShip(id, 0, hullId, variantId, name, team, true, "",
                authorPlayerId, nowMillis, false, false);
    }

    public boolean isSeated() {
        return !seatPlayerId.isEmpty();
    }

    public boolean isEnemy() {
        return team == TEAM_ENEMY;
    }

    public boolean isNeutral() {
        return team == TEAM_NEUTRAL;
    }

    /** True while the scene holds this hull still and silent. */
    public boolean isFrozen() {
        return frozen;
    }

    /** True while this hull ignores hull damage. */
    public boolean isInvulnerable() {
        return invulnerable;
    }

    /** True when the stream has given this hull a live identity. */
    public boolean isLive() {
        return netId > 0;
    }

    public CoopSandboxShip withNetId(int value) {
        return new CoopSandboxShip(id, Math.max(0, value), hullId, variantId, name, team,
                aiEnabled, seatPlayerId, authorPlayerId, spawnedAtMillis, frozen, invulnerable);
    }

    public CoopSandboxShip withTeam(int value) {
        return new CoopSandboxShip(id, netId, hullId, variantId, name, value, aiEnabled,
                seatPlayerId, authorPlayerId, spawnedAtMillis, frozen, invulnerable);
    }

    public CoopSandboxShip withAi(boolean enabled) {
        return new CoopSandboxShip(id, netId, hullId, variantId, name, team, enabled,
                seatPlayerId, authorPlayerId, spawnedAtMillis, frozen, invulnerable);
    }

    public CoopSandboxShip withSeat(String playerId) {
        return new CoopSandboxShip(id, netId, hullId, variantId, name, team, aiEnabled,
                playerId, authorPlayerId, spawnedAtMillis, frozen, invulnerable);
    }

    /** The same hull, frozen or released. A seated hull's flag is dropped by the record's own rule. */
    public CoopSandboxShip withFrozen(boolean value) {
        return new CoopSandboxShip(id, netId, hullId, variantId, name, team, aiEnabled,
                seatPlayerId, authorPlayerId, spawnedAtMillis, value, invulnerable);
    }

    /** The same hull, invulnerable or not. Kept across a refit, like the team and the AI flag. */
    public CoopSandboxShip withInvulnerable(boolean value) {
        return new CoopSandboxShip(id, netId, hullId, variantId, name, team, aiEnabled,
                seatPlayerId, authorPlayerId, spawnedAtMillis, frozen, value);
    }

    /** A refit keeps the arena identity, the name, the author, the team, the AI flag and both R11.2
     * flags; the net id is cleared until the re-created hull is discovered by the stream. */
    public CoopSandboxShip asRefit(String newVariantId) {
        return new CoopSandboxShip(id, 0, hullId, newVariantId, name, team, aiEnabled,
                seatPlayerId, authorPlayerId, spawnedAtMillis, frozen, invulnerable);
    }

    /** What the feed says: {@code Wolf #3 (enemy, AI off, frozen, flown by guest-1)}. */
    public String describe() {
        StringBuilder sb = new StringBuilder(name.isEmpty() ? hullId : name);
        sb.append(" (").append(CoopSandboxControls.teamLabel(team));
        if (!aiEnabled) {
            sb.append(", AI off");
        }
        if (frozen) {
            sb.append(", frozen");
        }
        if (invulnerable) {
            sb.append(", invulnerable");
        }
        if (isSeated()) {
            sb.append(", flown by ").append(seatPlayerId);
        }
        sb.append(')');
        return sb.toString();
    }
}

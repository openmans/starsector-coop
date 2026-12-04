package coop.sandbox;

/**
 * R11: one sandbox arena, as both machines must agree on it.
 *
 * <p>Unlike a PvP duel this arena has no sides a pilot owns: either player may fly any friendly hull,
 * and any hull can be flipped to the enemy side to see what a weapon does to it. The setup therefore
 * carries only the identity of the arena and its two players - who is the authority and who was
 * invited - plus the map size the authority streamed, so a guest can allocate its puppet arena before
 * the first spawn arrives.
 *
 * <p>Pure: no engine class, no clock. Validation trims and refuses a setup that does not name two
 * different players; the guest's copy is the same record, and {@link #roleOf(String)} says which end
 * the local player is.
 *
 * @param arenaId            the invite id the arena was agreed under
 * @param hostPlayerId       the authority's player id
 * @param guestPlayerId      the invited guest's player id
 * @param hostShipVariantId  the hull the host started in (diagnostics; the arena spawns more)
 * @param mapWidth           authority map width, for the client's arena
 * @param mapHeight          authority map height
 */
public record CoopSandboxSetup(String arenaId, String hostPlayerId, String guestPlayerId,
                               String hostShipVariantId, float mapWidth, float mapHeight) {

    /** No side in this arena is owned by a pilot; the constants are the engine's own sides. */
    public static final int SIDE_PLAYER = 0;
    public static final int SIDE_ENEMY = 1;

    /** The engine's default combat map, used when a frame carries no size. */
    public static final float DEFAULT_MAP_SIZE = 14_000f;

    public CoopSandboxSetup {
        arenaId = trim(arenaId);
        hostPlayerId = trim(hostPlayerId);
        guestPlayerId = trim(guestPlayerId);
        hostShipVariantId = trim(hostShipVariantId);
        mapWidth = mapWidth > 0f && Float.isFinite(mapWidth) ? mapWidth : DEFAULT_MAP_SIZE;
        mapHeight = mapHeight > 0f && Float.isFinite(mapHeight) ? mapHeight : DEFAULT_MAP_SIZE;
    }

    /** The ordinary shape, with the engine's default map. */
    public static CoopSandboxSetup create(String arenaId, String hostPlayerId, String guestPlayerId,
                                          String hostShipVariantId) {
        return new CoopSandboxSetup(arenaId, hostPlayerId, guestPlayerId, hostShipVariantId,
                DEFAULT_MAP_SIZE, DEFAULT_MAP_SIZE);
    }

    /** True when this names an arena and two different players. */
    public boolean isValid() {
        return !arenaId.isEmpty() && !hostPlayerId.isEmpty() && !guestPlayerId.isEmpty()
                && !hostPlayerId.equals(guestPlayerId);
    }

    public boolean isHost(String playerId) {
        return !hostPlayerId.isEmpty() && hostPlayerId.equals(trim(playerId));
    }

    public boolean isGuest(String playerId) {
        return !guestPlayerId.isEmpty() && guestPlayerId.equals(trim(playerId));
    }

    /** The local player's role: {@code HOST}, {@code GUEST}, or {@code NONE} for a stranger. */
    public Role roleOf(String playerId) {
        if (isHost(playerId)) {
            return Role.HOST;
        }
        if (isGuest(playerId)) {
            return Role.GUEST;
        }
        return Role.NONE;
    }

    /** Which end of the arena a player is. */
    public enum Role {
        HOST,
        GUEST,
        NONE
    }

    // ---- wire -----------------------------------------------------------------------------------

    /** The INIT group: {@code SBX|arenaId|host|guest|hostVariant|mapW|mapH}. */
    public String encode() {
        return "SBX|" + escape(arenaId) + "|" + escape(hostPlayerId) + "|" + escape(guestPlayerId)
                + "|" + escape(hostShipVariantId) + "|" + fmt(mapWidth) + "|" + fmt(mapHeight);
    }

    /**
     * Parses the fields of a {@code CI} line starting at {@code index} (where {@code SBX} sits).
     * Returns null when the marker is not there or the setup names nobody.
     */
    public static CoopSandboxSetup decode(java.util.List<String> fields, int index) {
        if (fields == null || index < 0 || fields.size() < index + 7) {
            return null;
        }
        if (!"SBX".equals(fields.get(index).trim())) {
            return null;
        }
        CoopSandboxSetup setup = new CoopSandboxSetup(fields.get(index + 1),
                fields.get(index + 2), fields.get(index + 3), fields.get(index + 4),
                parseFloat(fields.get(index + 5), DEFAULT_MAP_SIZE),
                parseFloat(fields.get(index + 6), DEFAULT_MAP_SIZE));
        return setup.isValid() ? setup : null;
    }

    private static String escape(String value) {
        // The INIT body is line/pipe delimited; CoopDelimited is the shared escaper.
        return coop.campaign.CoopDelimited.field(value);
    }

    private static String fmt(float value) {
        return Float.toString(value);
    }

    private static float parseFloat(String raw, float fallback) {
        try {
            return Float.parseFloat(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}

package coop.combat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * P9: the identity of a running co-op battle, in the shape a late {@code COMBAT_INIT} needs.
 *
 * <p>R8.9 already re-sends an init when a client's socket comes back, but that answer is built from
 * the live authority: its seat table, its geometry, its objective list. When that live state is not
 * there - a battle the authority object has not initialised yet, a pump rebuilt around a battle
 * still running in the engine - the reconnect was a cold start: the client sat in the campaign with
 * no arena until the next first frame, and a pilot whose hull was gone waited out the seat timeout.
 * This record is the small, durable answer instead: the battle's id, the room it belongs to, the
 * member running it, the member being seated and whether that member gets a cockpit or a camera.
 *
 * <p>It travels as an opaque byte body under
 * {@link coop.cell.CoopCellPolicy.Kind#COMBAT_STATE}, keyed by the battle id in
 * {@link coop.cell.CoopCellSnapshotCache}. The layout is fixed and versioned ({@link #VERSION});
 * {@link #decode} treats anything it does not recognise as a cache miss rather than throwing,
 * because the alternative is an exception inside a combat frame.
 *
 * <p><b>"host" and "guest" are the battle's sides, not the session role:</b> the host member is the
 * one whose authority sent the init, the guest member is the one it was addressed to. On a battle
 * run by the guest's machine those two swap with the session roles, and the record still says the
 * truth about who is being seated.
 */
public record CoopCombatCellState(String battleId, String room, String hostMemberId,
                                  String guestMemberId, boolean seat) {

    /** Body layout version. A body from another version is a miss, never a half-read. */
    public static final byte VERSION = 1;

    /**
     * Longest single field the body will carry. Battle ids and player ids are short strings; a
     * megabyte body would mean the caller assembled a roster, not a cell identity, and the cache
     * budget is shared with markets and wreck sets.
     */
    public static final int MAX_FIELD_BYTES = 512;

    private static final int HEADER_BYTES = 2;

    public CoopCombatCellState {
        battleId = clean(battleId);
        room = clean(room);
        hostMemberId = clean(hostMemberId);
        guestMemberId = clean(guestMemberId);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    /** Whether this is a battle identity at all: both the battle and its room must be named. */
    public boolean complete() {
        return !battleId.isEmpty() && !room.isEmpty();
    }

    /** Whether this state belongs to the room the caller is in now. */
    public boolean matchesRoom(String currentRoom) {
        return currentRoom != null && room.equals(currentRoom.trim());
    }

    /**
     * The compact body: {@code version, flags, battle, room, host, guest}, each string a two-byte
     * length followed by its UTF-8 bytes. No {@code java.io} - the game's script classloader refuses
     * it - and no Base64, because this body never has to be JSON.
     */
    public byte[] encode() {
        byte[] battle = utf8(battleId);
        byte[] roomBytes = utf8(room);
        byte[] host = utf8(hostMemberId);
        byte[] guest = utf8(guestMemberId);
        int size = HEADER_BYTES + 2 * 4 + Math.min(battle.length, MAX_FIELD_BYTES)
                + Math.min(roomBytes.length, MAX_FIELD_BYTES)
                + Math.min(host.length, MAX_FIELD_BYTES) + Math.min(guest.length, MAX_FIELD_BYTES);
        ByteBuffer buffer = ByteBuffer.allocate(size);
        buffer.put(VERSION);
        buffer.put((byte) (seat ? 1 : 0));
        putString(buffer, battle);
        putString(buffer, roomBytes);
        putString(buffer, host);
        putString(buffer, guest);
        return buffer.array();
    }

    /**
     * Decodes a body, or answers null when it is absent, empty, foreign or truncated. Never throws:
     * a cache that has been ticking for hours is exactly where a partial write would show up, and a
     * late init that cannot be read is the same as one that was never cached.
     */
    public static CoopCombatCellState decode(byte[] body) {
        if (body == null || body.length < HEADER_BYTES) {
            return null;
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(body);
            byte version = buffer.get();
            if (version != VERSION) {
                return null;
            }
            boolean seat = (buffer.get() & 1) != 0;
            String battleId = getString(buffer);
            String room = getString(buffer);
            String hostMemberId = getString(buffer);
            String guestMemberId = getString(buffer);
            if (battleId == null || room == null || hostMemberId == null || guestMemberId == null) {
                return null;
            }
            return new CoopCombatCellState(battleId, room, hostMemberId, guestMemberId, seat);
        } catch (RuntimeException ex) {
            // A BufferUnderflow (truncated), a bad length: all of it reads as "not cached here".
            return null;
        }
    }

    /** One line for a log or a report; the ids are the part that answers "whose battle was that". */
    public String describe() {
        return "battle=" + orDash(battleId) + " room=" + orDash(room)
                + " host=" + orDash(hostMemberId) + " guest=" + orDash(guestMemberId)
                + " seat=" + seat;
    }

    private static String orDash(String value) {
        return value.isEmpty() ? "-" : value;
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void putString(ByteBuffer buffer, byte[] bytes) {
        int length = Math.min(bytes.length, MAX_FIELD_BYTES);
        buffer.putShort((short) length);
        buffer.put(bytes, 0, length);
    }

    private static String getString(ByteBuffer buffer) {
        int length = buffer.getShort() & 0xffff;
        if (length > MAX_FIELD_BYTES || length > buffer.remaining()) {
            return null;
        }
        byte[] bytes = new byte[length];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}

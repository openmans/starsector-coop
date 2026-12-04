package coop.net;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure room and addressing model for the CGNAT relay ({@code coop.relayAddress}, Item 5).
 *
 * <p>The relay bridges raw TCP byte streams, so it has no frames to inspect and no player ids to
 * parse: one room is the host's set of register connections plus one guest on each of them. This
 * class owns every decision that used to be spread through {@code CoopRelayServer}'s socket code —
 * which host connection a joining guest gets, when a room is full, which connections a release
 * takes down — and holds no socket, thread, clock or file. That is what makes three-guest routing
 * provable in a plain unit test instead of through a timing-sensitive socket test.
 *
 * <p>Addressing follows the pairs, and that is deliberately narrower than a broadcast mesh:
 * <ul>
 *   <li>a <b>guest</b> connection reaches exactly its own host connection;</li>
 *   <li>a <b>host</b> connection reaches exactly the one guest paired with it. "Host to all guests"
 *       is the host writing the same frame to each of its own connections — the relay never fans a
 *       host byte out to several guests;</li>
 *   <li>a guest can never reach another guest: there is no pair between them, so a frame a guest
 *       writes is only ever read by its host.</li>
 * </ul>
 *
 * <p>Not thread-safe: the server calls every method under its own rooms lock, and the tests call
 * them from one thread.
 */
public final class CoopRelayRouter {

    /** No room with this code is live. */
    public static final String ERROR_ROOM_NOT_FOUND = CoopRelayProtocol.ERROR_ROOM_NOT_FOUND;
    /** The room exists but its shared token is different. */
    public static final String ERROR_BAD_TOKEN = CoopRelayProtocol.ERROR_BAD_TOKEN;
    /** The host asked for a slot while every announced slot was already paired with a guest. */
    public static final String ERROR_ROOM_FULL = CoopRelayProtocol.ERROR_ROOM_FULL;
    /**
     * A guest asked to join while every slot the host announced was taken. The same token the
     * direct lobby sends ({@link CoopPreGameLobby#REJECT_LOBBY_FULL}), so the guest's UI can word a
     * relay refusal exactly like a full direct lobby instead of an unreachable relay.
     */
    public static final String ERROR_LOBBY_FULL = CoopRelayProtocol.ERROR_LOBBY_FULL;

    /** Which side of the bridge a connection is. */
    public enum Role {
        HOST,
        GUEST
    }

    /**
     * The outcome of a register or join.
     *
     * @param accepted         whether the connection was taken into the room
     * @param error            one of the {@code ERROR_*} tokens when {@code accepted} is false
     * @param connectionId     the connection this call was about
     * @param hostConnectionId the host connection a joined guest was paired with, else null
     * @param evicted          host connections the caller must close to make room (register only)
     */
    public record Result(boolean accepted, String error, String connectionId, String hostConnectionId,
                         List<String> evicted) {
        static Result accepted(String connectionId, String hostConnectionId, List<String> evicted) {
            return new Result(true, null, connectionId, hostConnectionId,
                    evicted == null ? List.of() : List.copyOf(evicted));
        }

        static Result rejected(String error) {
            return new Result(false, error, "", null, List.of());
        }
    }

    /** One live room. {@code token} and {@code capacity} survive as long as any connection does. */
    private static final class Room {
        final String code;
        String token = "";
        int capacity = 1;
        /** Host connections no guest has claimed yet, oldest first. */
        final Deque<String> pendingHosts = new ArrayDeque<>();
        final Map<String, String> guestToHost = new LinkedHashMap<>();
        final Map<String, String> hostToGuest = new LinkedHashMap<>();

        Room(String code) {
            this.code = code;
        }

        boolean idle() {
            return pendingHosts.isEmpty() && guestToHost.isEmpty();
        }
    }

    private final Map<String, Room> rooms = new LinkedHashMap<>();

    /**
     * Adds one host connection to a room. A multi-guest host opens one connection per guest slot and
     * calls this once for each; registering again after a guest left is how that slot is refilled.
     * At capacity with no guest bridged, the oldest still-unclaimed host socket is evicted, which
     * also heals a room left behind by a host that restarted. While any guest is bridged the
     * registration is refused instead: evicting an idle socket then would let a host whose slot
     * list is out of date churn through its own sockets without freeing anything.
     */
    public Result registerHost(String roomCode, String token, int capacity, String connectionId) {
        requireText(roomCode, "roomCode");
        requireText(connectionId, "connectionId");
        Room room = rooms.computeIfAbsent(roomCode, Room::new);
        if (!room.token.isEmpty() && !room.token.equals(token)) {
            return Result.rejected(ERROR_BAD_TOKEN);
        }
        if (room.token.isEmpty()) {
            room.token = token;
        }
        room.capacity = Math.max(room.capacity,
                Math.max(1, Math.min(CoopRelayProtocol.MAX_GUESTS_PER_ROOM, capacity)));
        List<String> evicted = new ArrayList<>();
        while (room.pendingHosts.size() + room.guestToHost.size() >= room.capacity) {
            if (!room.guestToHost.isEmpty()) {
                // Evicting an unclaimed socket while a guest is bridged would disconnect nobody,
                // but it would also let a host that keeps re-registering churn through its idle
                // slots while a paired socket it thinks is gone is still counted. The room is full
                // as far as this registration is concerned; the caller retries after a real pair
                // ends.
                return Result.rejected(ERROR_ROOM_FULL);
            }
            String oldest = room.pendingHosts.pollFirst();
            if (oldest == null) {
                return Result.rejected(ERROR_ROOM_FULL);
            }
            evicted.add(oldest);
        }
        room.pendingHosts.addLast(connectionId);
        return Result.accepted(connectionId, null, evicted);
    }

    /**
     * Pairs a joining guest with the oldest unclaimed host connection. The room's slots are filled
     * in registration order, so the second and third guest each get their own host socket exactly as
     * the first one did.
     */
    public Result join(String roomCode, String token, String guestConnectionId) {
        requireText(guestConnectionId, "guestConnectionId");
        Room room = rooms.get(roomCode);
        if (room == null) {
            return Result.rejected(ERROR_ROOM_NOT_FOUND);
        }
        if (!room.token.isEmpty() && !room.token.equals(token)) {
            return Result.rejected(ERROR_BAD_TOKEN);
        }
        String host = room.pendingHosts.pollFirst();
        if (host == null) {
            // Not silence and not a silent pairing to somebody else's stream: the guest is told the
            // room is at its configured guest limit.
            return Result.rejected(ERROR_LOBBY_FULL);
        }
        room.guestToHost.put(guestConnectionId, host);
        room.hostToGuest.put(host, guestConnectionId);
        return Result.accepted(guestConnectionId, host, List.of());
    }

    /**
     * Removes a connection that went away, returning every connection the caller must close with
     * it. A guest takes only its own host socket down; a host socket takes the guest paired with it.
     * The room forgets itself once nothing is left in it.
     */
    public List<String> release(String roomCode, String connectionId) {
        Room room = rooms.get(roomCode);
        if (room == null) {
            return List.of();
        }
        List<String> closed = new ArrayList<>(2);
        if (room.pendingHosts.remove(connectionId)) {
            closed.add(connectionId);
        } else if (room.guestToHost.containsKey(connectionId)) {
            String host = room.guestToHost.remove(connectionId);
            room.hostToGuest.remove(host);
            closed.add(connectionId);
            closed.add(host);
        } else if (room.hostToGuest.containsKey(connectionId)) {
            String guest = room.hostToGuest.remove(connectionId);
            room.guestToHost.remove(guest);
            closed.add(connectionId);
            closed.add(guest);
        }
        if (room.idle()) {
            rooms.remove(roomCode, room);
        }
        return closed;
    }

    /**
     * The single connection a byte written on {@code connectionId} reaches, or null when the
     * connection is unpaired (a host socket waiting for its guest) or unknown.
     */
    public String destinationOf(String roomCode, String connectionId) {
        Room room = rooms.get(roomCode);
        if (room == null) {
            return null;
        }
        String host = room.guestToHost.get(connectionId);
        if (host != null) {
            return host;
        }
        return room.hostToGuest.get(connectionId);
    }

    /**
     * Whether a byte written on {@code fromConnectionId} is delivered to {@code toConnectionId}.
     * False for two guests on the same room, which is the relay's guest-to-guest isolation.
     */
    public boolean allows(String roomCode, String fromConnectionId, String toConnectionId) {
        return toConnectionId != null && toConnectionId.equals(destinationOf(roomCode, fromConnectionId));
    }

    /** What side of a bridge a connection is on, or null when the room does not hold it. */
    public Role roleOf(String roomCode, String connectionId) {
        Room room = rooms.get(roomCode);
        if (room == null) {
            return null;
        }
        if (room.guestToHost.containsKey(connectionId)) {
            return Role.GUEST;
        }
        if (room.hostToGuest.containsKey(connectionId) || room.pendingHosts.contains(connectionId)) {
            return Role.HOST;
        }
        return null;
    }

    /** Host connections this room announced but no guest has claimed, oldest first. */
    public List<String> pendingHostConnections(String roomCode) {
        Room room = rooms.get(roomCode);
        return room == null ? List.of() : List.copyOf(room.pendingHosts);
    }

    /** Host connections currently bridged to a guest. */
    public List<String> pairedHostConnections(String roomCode) {
        Room room = rooms.get(roomCode);
        return room == null ? List.of() : List.copyOf(room.hostToGuest.keySet());
    }

    /** Guests currently bridged to a host connection, in join order. */
    public List<String> guests(String roomCode) {
        Room room = rooms.get(roomCode);
        return room == null ? List.of() : List.copyOf(room.guestToHost.keySet());
    }

    /** The host connection a guest is paired with, or null. */
    public String hostOfGuest(String roomCode, String guestConnectionId) {
        Room room = rooms.get(roomCode);
        return room == null ? null : room.guestToHost.get(guestConnectionId);
    }

    /** The guest paired with a host connection, or null while it waits for one. */
    public String guestOfHost(String roomCode, String hostConnectionId) {
        Room room = rooms.get(roomCode);
        return room == null ? null : room.hostToGuest.get(hostConnectionId);
    }

    /** The announced guest slots for a room; 0 when the room does not exist. */
    public int capacity(String roomCode) {
        Room room = rooms.get(roomCode);
        return room == null ? 0 : room.capacity;
    }

    /** The shared room token, for tests and diagnostics; empty when absent. */
    public String token(String roomCode) {
        Room room = rooms.get(roomCode);
        return room == null ? "" : room.token;
    }

    public boolean exists(String roomCode) {
        return rooms.containsKey(roomCode);
    }

    public boolean idle(String roomCode) {
        Room room = rooms.get(roomCode);
        return room != null && room.idle();
    }

    public int roomCount() {
        return rooms.size();
    }

    /** The live room codes, in first-registration order. */
    public List<String> roomCodes() {
        return Collections.unmodifiableList(new ArrayList<>(rooms.keySet()));
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
    }
}

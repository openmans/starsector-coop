package coop.net;

import java.util.Locale;

/**
 * Text handshake protocol for the optional CGNAT TCP relay ({@code coop.relayAddress}, Item 5).
 *
 * <p>Kept pure and sandbox-safe inside {@code coop.net} so both the mod client and the standalone
 * {@code CoopRelayServer} (in {@code coop-launcher.jar}) speak the exact same handshake lines:
 * <pre>
 *   Host  -&gt; Relay: RELAY_REGISTER &lt;roomCode&gt; &lt;token&gt; [capacity]\n
 *   Relay -&gt; Host : RELAY_OK\n
 *   Guest -&gt; Relay: RELAY_JOIN &lt;roomCode&gt; &lt;token&gt;\n
 *   Relay -&gt; Guest: RELAY_OK\n
 * </pre>
 * After {@code RELAY_OK}, the relay transparently bridges raw TCP bytes between paired sockets.
 *
 * <p>R5-1: a room is no longer one host/guest pair. The host opens one relay connection per guest
 * slot it can accept and announces the count as the optional {@code capacity} field (absent means
 * 1, the old single-pair room; an older relay parses the extra field but keeps only one host
 * connection per room, so a multi-slot host needs a relay build at least as new as its own — both
 * ship in {@code coop-launcher.jar}). Every {@code RELAY_JOIN} is paired with a different host
 * connection and bridged on its own socket, so each guest stream stays a plain, untagged TCP byte
 * stream and neither side has to multiplex frames. The room lives while at least one of the host's
 * connections does.
 */
public final class CoopRelayProtocol {

    public static final String CMD_REGISTER = "RELAY_REGISTER";
    public static final String CMD_JOIN = "RELAY_JOIN";
    public static final String RESP_OK = "RELAY_OK";
    public static final String RESP_ERR = "RELAY_ERR";
    /**
     * Refusal reasons. {@link #ERROR_LOBBY_FULL} deliberately reuses the direct lobby's
     * {@link CoopPreGameLobby#REJECT_LOBBY_FULL} token, so a guest can word a relay room at its
     * guest limit exactly like a full direct lobby instead of as an unreachable relay.
     */
    public static final String ERROR_LOBBY_FULL = CoopPreGameLobby.REJECT_LOBBY_FULL;
    public static final String ERROR_ROOM_NOT_FOUND = "room-not-found";
    public static final String ERROR_BAD_TOKEN = "bad-token";
    public static final String ERROR_ROOM_FULL = "room-full";
    public static final int DEFAULT_RELAY_PORT = 7790;
    /**
     * Upper bound on guest slots per room. Mirrors {@code CoopNetStartupConfig.MAX_GUESTS_CAP}
     * (which lives in the session-config layer); the protocol stays self-contained so the launcher
     * relay does not need to load the mod's settings stack.
     */
    public static final int MAX_GUESTS_PER_ROOM = 3;

    public record Endpoint(String host, int port) {
    }

    public record Command(String verb, String roomCode, String token, int capacity) {
        /** The pre-R5-1 three-field form: a command with no announced capacity is a single slot. */
        public Command(String verb, String roomCode, String token) {
            this(verb, roomCode, token, 1);
        }
    }

    private CoopRelayProtocol() {
    }

    /** Parses {@code host:port} (or {@code host} defaulting to {@value #DEFAULT_RELAY_PORT}). */
    public static Endpoint parseAddress(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        int colon = trimmed.lastIndexOf(':');
        if (colon < 0) {
            return new Endpoint(trimmed, DEFAULT_RELAY_PORT);
        }
        String host = trimmed.substring(0, colon).trim();
        if (host.isEmpty()) {
            return null;
        }
        try {
            int port = Integer.parseInt(trimmed.substring(colon + 1).trim());
            if (port < 1 || port > 65535) {
                return null;
            }
            return new Endpoint(host, port);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static String formatRegister(String roomCode, String token) {
        return CMD_REGISTER + " " + cleanToken(roomCode) + " " + cleanToken(token) + "\n";
    }

    /**
     * R5-1: the host's registration for a room that accepts more than one guest. Emits the old
     * two-field line for a capacity of 1, so a single-guest host is byte-for-byte what it was.
     */
    public static String formatRegister(String roomCode, String token, int capacity) {
        int slots = Math.max(1, Math.min(MAX_GUESTS_PER_ROOM, capacity));
        if (slots == 1) {
            return formatRegister(roomCode, token);
        }
        return CMD_REGISTER + " " + cleanToken(roomCode) + " " + cleanToken(token)
                + " " + slots + "\n";
    }

    public static String formatJoin(String roomCode, String token) {
        return CMD_JOIN + " " + cleanToken(roomCode) + " " + cleanToken(token) + "\n";
    }

    public static String formatOk() {
        return RESP_OK + "\n";
    }

    public static String formatError(String reason) {
        return RESP_ERR + " " + cleanToken(reason) + "\n";
    }

    public static Command parseCommand(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 2) {
            return null;
        }
        String verb = parts[0].toUpperCase(Locale.ROOT);
        if (!CMD_REGISTER.equals(verb) && !CMD_JOIN.equals(verb)) {
            return null;
        }
        String room = cleanToken(parts[1]);
        String token = parts.length >= 3 ? cleanToken(parts[2]) : "";
        // R5-1: the optional fourth field is the host's guest-slot capacity. Absent or malformed
        // means one slot, which is exactly what every pre-R5-1 host meant.
        int capacity = 1;
        if (parts.length >= 4) {
            try {
                capacity = Math.max(1, Math.min(MAX_GUESTS_PER_ROOM,
                        Integer.parseInt(parts[3])));
            } catch (NumberFormatException ignored) {
                capacity = 1;
            }
        }
        return room.isEmpty() ? null : new Command(verb, room, token, capacity);
    }

    private static String cleanToken(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().replaceAll("[^A-Za-z0-9._:-]", "");
    }
}

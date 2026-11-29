package coop.launcher;

import coop.net.CoopRelayProtocol;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight standalone CGNAT TCP relay server (Item 5) runnable directly from
 * {@code coop-launcher.jar --relay <port>} for players behind double NAT / CGNAT who cannot forward
 * ports or use VPN.
 *
 * <p>R5-1: a room carries a host plus up to {@link CoopRelayProtocol#MAX_GUESTS_PER_ROOM} guests,
 * not one pair. The host opens one {@code RELAY_REGISTER} connection per guest slot
 * ({@code RELAY_REGISTER <room> <token> <capacity>}); the relay keeps those unpaired connections in
 * the room and pairs every {@code RELAY_JOIN} with a different one. Each pair is then pumped as a
 * private raw TCP stream, including encrypted {@code ENC1:} frames the relay never inspects — no
 * frame tags are needed because the streams never share a socket.
 *
 * <p>The room lives as long as one of the host's connections does. When a guest leaves, only its
 * own pair is torn down; the other guests' pairs keep running. A host that reopens a slot (for
 * instance after a guest disconnected) simply registers another connection: if the room is at
 * capacity the oldest still-unpaired host socket is dropped to make room, which also heals a room
 * left behind by a host that restarted.
 */
public final class CoopRelayServer implements Closeable {

    /**
     * One room: the host's unpaired register connections, the host sockets currently bridged to a
     * guest, and the announced slot capacity. Guarded by {@link #roomsLock}.
     */
    private static final class Room {
        final String code;
        String token = "";
        int capacity = 1;
        final Deque<Socket> pendingHosts = new ArrayDeque<>();
        final Set<Socket> pairedHosts =
                Collections.newSetFromMap(new IdentityHashMap<>());

        Room(String code) {
            this.code = code;
        }

        boolean isIdle() {
            return pendingHosts.isEmpty() && pairedHosts.isEmpty();
        }
    }

    private record Claim(Room room, Socket host, String error) {
        static Claim error(String reason) {
            return new Claim(null, null, reason);
        }
    }

    private final ServerSocket serverSocket;
    /** Guards {@link #rooms}: every add/remove/claim and the idle-room cleanup runs under it. */
    private final Object roomsLock = new Object();
    private final Map<String, Room> rooms = new HashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "coop-relay-worker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    public CoopRelayServer(int port) throws IOException {
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(port));
    }

    public int boundPort() {
        return serverSocket.getLocalPort();
    }

    /** Starts the accept loop on a background daemon thread. */
    public void startAsync() {
        workers.submit(this::acceptLoop);
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                workers.submit(() -> handleClient(client));
            } catch (IOException ex) {
                if (running) {
                    // continue until closed
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(15_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String line = readHeaderLine(in);
            CoopRelayProtocol.Command cmd = CoopRelayProtocol.parseCommand(line);
            if (cmd == null) {
                writeUtf8(out, CoopRelayProtocol.formatError("invalid-command"));
                closeQuietly(socket);
                return;
            }
            socket.setSoTimeout(0);
            if (CoopRelayProtocol.CMD_REGISTER.equals(cmd.verb())) {
                registerHost(socket, out, cmd);
                return;
            }
            if (CoopRelayProtocol.CMD_JOIN.equals(cmd.verb())) {
                Claim claim = claimHost(cmd);
                if (claim.error() != null) {
                    writeUtf8(out, CoopRelayProtocol.formatError(claim.error()));
                    closeQuietly(socket);
                    return;
                }
                writeUtf8(out, CoopRelayProtocol.formatOk());
                bridge(claim.room(), claim.host(), socket);
            }
        } catch (IOException ex) {
            closeQuietly(socket);
        }
    }

    /**
     * Adds one host connection to a room's pool. Registering no longer replaces the previous host
     * socket: every slot of a multi-guest room registers its own connection, and a host that
     * reopens a slot registers another one. At capacity the oldest unpaired socket is dropped,
     * which is also how a room left behind by a restarted host is healed.
     */
    private void registerHost(Socket socket, OutputStream out, CoopRelayProtocol.Command cmd)
            throws IOException {
        String error = null;
        synchronized (roomsLock) {
            Room room = rooms.get(cmd.roomCode());
            if (room == null) {
                room = new Room(cmd.roomCode());
                rooms.put(room.code, room);
            } else if (!room.token.isEmpty() && !room.token.equals(cmd.token())) {
                error = "bad-token";
            }
            if (error == null) {
                if (room.token.isEmpty()) {
                    room.token = cmd.token();
                }
                room.capacity = Math.max(room.capacity,
                        Math.min(CoopRelayProtocol.MAX_GUESTS_PER_ROOM, cmd.capacity()));
                while (room.pendingHosts.size() + room.pairedHosts.size() >= room.capacity) {
                    Socket oldest = room.pendingHosts.peekFirst();
                    if (oldest == null) {
                        error = "room-full";
                        break;
                    }
                    room.pendingHosts.pollFirst();
                    closeQuietly(oldest);
                }
            }
            if (error == null) {
                room.pendingHosts.addLast(socket);
                // Written before the lock is released, so a JOIN racing this registration cannot
                // claim the socket and pump guest bytes into a host that has not yet read its
                // RELAY_OK line (which would be consumed as the handshake reply).
                writeUtf8(out, CoopRelayProtocol.formatOk());
                return;
            }
        }
        writeUtf8(out, CoopRelayProtocol.formatError(error));
        closeQuietly(socket);
    }

    /** Pops one unpaired host connection for this guest, in the order the host opened them. */
    private Claim claimHost(CoopRelayProtocol.Command cmd) {
        synchronized (roomsLock) {
            Room room = rooms.get(cmd.roomCode());
            if (room == null) {
                return Claim.error("room-not-found");
            }
            if (!room.token.isEmpty() && !room.token.equals(cmd.token())) {
                return Claim.error("bad-token");
            }
            while (!room.pendingHosts.isEmpty()) {
                Socket host = room.pendingHosts.pollFirst();
                if (host == null || host.isClosed()) {
                    closeQuietly(host);
                    continue;
                }
                room.pairedHosts.add(host);
                return new Claim(room, host, null);
            }
            // The room exists but every slot it was promised is already in use. A slot freed by a
            // leaving guest has no host connection until the host re-registers it, so this is also
            // the answer for "2 of 3 guests connected, host registered only 2 sockets".
            return Claim.error("room-full");
        }
    }

    private void bridge(Room room, Socket host, Socket guest) {
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            synchronized (roomsLock) {
                room.pairedHosts.remove(host);
                if (room.isIdle()) {
                    rooms.remove(room.code, room);
                }
            }
        };
        workers.submit(() -> pump(host, guest, release));
        workers.submit(() -> pump(guest, host, release));
    }

    private static void pump(Socket from, Socket to, Runnable onEnd) {
        byte[] buf = new byte[8192];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
            // peer closed
        } finally {
            closeQuietly(from);
            closeQuietly(to);
            onEnd.run();
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                sb.append((char) b);
                if (sb.length() > 256) {
                    break;
                }
            }
        }
        return sb.toString();
    }

    private static void writeUtf8(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void closeQuietly(Socket s) {
        try {
            if (s != null) {
                s.close();
            }
        } catch (IOException ignored) {
            // ignore
        }
    }

    @Override
    public void close() throws IOException {
        running = false;
        serverSocket.close();
        synchronized (roomsLock) {
            for (Room room : rooms.values()) {
                for (Socket pending : room.pendingHosts) {
                    closeQuietly(pending);
                }
                for (Socket paired : room.pairedHosts) {
                    closeQuietly(paired);
                }
            }
            rooms.clear();
        }
        workers.shutdownNow();
    }
}

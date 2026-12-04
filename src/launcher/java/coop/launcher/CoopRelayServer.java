package coop.launcher;

import coop.net.CoopRelayProtocol;
import coop.net.CoopRelayRouter;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight standalone CGNAT TCP relay server (Item 5) runnable directly from
 * {@code coop-launcher.jar --relay <port>} for players behind double NAT / CGNAT who cannot forward
 * ports or use VPN.
 *
 * <p>A room carries a host plus up to {@link CoopRelayProtocol#MAX_GUESTS_PER_ROOM} guests, not one
 * pair. The host opens one {@code RELAY_REGISTER} connection per guest slot
 * ({@code RELAY_REGISTER <room> <token> <capacity>}); the relay keeps those unclaimed connections in
 * the room and pairs every {@code RELAY_JOIN} with a different one, in registration order. Each pair
 * is then pumped as a private raw TCP stream, including encrypted {@code ENC1:} frames the relay
 * never inspects — no frame tags are needed because the streams never share a socket.
 *
 * <p>Which connection gets which guest, when a room is full, and what a release tears down are
 * decided by {@link CoopRelayRouter}; this class owns only the sockets and the byte pumps. A guest
 * joining a room whose host slots are all taken is answered {@code RELAY_ERR lobby_full} — the same
 * token the direct lobby uses — rather than left waiting.
 *
 * <p>The room lives as long as one of the host's connections does. When a guest leaves, only its
 * own pair is torn down; the other guests' pairs keep running, and the host's next
 * {@code RELAY_REGISTER} fills the freed slot for a replacement guest. A host that restarts simply
 * registers its slots again: at capacity with no guest bridged, the oldest still-unclaimed host
 * socket is dropped to make room, which also heals a room left behind by the previous process.
 */
public final class CoopRelayServer implements Closeable {

    private final ServerSocket serverSocket;
    /**
     * Guards {@link #router} and the two connection maps: every register/join/release runs under it,
     * so the pure router is only ever touched by one thread at a time.
     */
    private final Object roomsLock = new Object();
    private final CoopRelayRouter router = new CoopRelayRouter();
    /** Connection id (assigned here) to its socket. A connection id is never reused. */
    private final Map<String, Socket> connections = new HashMap<>();
    private final AtomicLong connectionIds = new AtomicLong();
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
                joinRoom(socket, out, cmd);
            }
        } catch (IOException ex) {
            closeQuietly(socket);
        }
    }

    /**
     * Adds one host connection to a room's pool. Registering does not replace the previous host
     * socket: every slot of a multi-guest room registers its own connection, and a host that
     * refills a freed slot registers another one. At capacity the oldest unclaimed socket is
     * dropped, which is also how a room left behind by a restarted host is healed.
     */
    private void registerHost(Socket socket, OutputStream out, CoopRelayProtocol.Command cmd)
            throws IOException {
        String connectionId = nextConnectionId();
        CoopRelayRouter.Result result;
        synchronized (roomsLock) {
            result = router.registerHost(cmd.roomCode(), cmd.token(), cmd.capacity(), connectionId);
            if (result.accepted()) {
                for (String evicted : result.evicted()) {
                    dropConnectionLocked(evicted);
                }
                rememberConnectionLocked(connectionId, socket);
                // Written before the lock is released, so a JOIN racing this registration cannot
                // claim the socket and pump guest bytes into a host that has not yet read its
                // RELAY_OK line (which would be consumed as the handshake reply).
                writeUtf8(out, CoopRelayProtocol.formatOk());
                return;
            }
        }
        writeUtf8(out, CoopRelayProtocol.formatError(result.error()));
        closeQuietly(socket);
    }

    /**
     * Pairs a guest with the oldest unclaimed host connection. When the room's announced slots are
     * all in use the guest is told {@code lobby_full} immediately: a queue of joining guests would
     * only hold sockets open against a host that has not offered them a slot.
     */
    private void joinRoom(Socket socket, OutputStream out, CoopRelayProtocol.Command cmd)
            throws IOException {
        String connectionId = nextConnectionId();
        Socket host = null;
        String error = null;
        synchronized (roomsLock) {
            pruneClosedPendingLocked(cmd.roomCode());
            CoopRelayRouter.Result result = router.join(cmd.roomCode(), cmd.token(), connectionId);
            if (!result.accepted()) {
                error = result.error();
            } else {
                String hostConnectionId = result.hostConnectionId();
                host = connections.get(hostConnectionId);
                if (host == null || host.isClosed()
                        || !router.allows(cmd.roomCode(), connectionId, hostConnectionId)) {
                    // The slot's owner vanished between the prune and the claim, or the pair does
                    // not name this bridge. Take the pair back rather than answering RELAY_OK for
                    // a stream with no other end.
                    router.release(cmd.roomCode(), connectionId);
                    dropConnectionLocked(hostConnectionId);
                    host = null;
                    error = CoopRelayRouter.ERROR_LOBBY_FULL;
                } else {
                    rememberConnectionLocked(connectionId, socket);
                    // Written before the lock is released, so a pump racing this join cannot send
                    // host bytes into a guest that has not yet read its RELAY_OK line.
                    writeUtf8(out, CoopRelayProtocol.formatOk());
                }
            }
        }
        if (error != null) {
            writeUtf8(out, CoopRelayProtocol.formatError(error));
            closeQuietly(socket);
            return;
        }
        bridge(cmd.roomCode(), host, socket, connectionId);
    }

    /** Forgets unclaimed host sockets that their owner closed before any guest could use them. */
    private void pruneClosedPendingLocked(String roomCode) {
        for (String pending : router.pendingHostConnections(roomCode)) {
            Socket pendingSocket = connections.get(pending);
            if (pendingSocket == null || pendingSocket.isClosed()) {
                router.release(roomCode, pending);
                connections.remove(pending);
                closeQuietly(pendingSocket);
            }
        }
    }

    private String nextConnectionId() {
        return "conn-" + connectionIds.incrementAndGet();
    }

    private void rememberConnectionLocked(String connectionId, Socket socket) {
        connections.put(connectionId, socket);
    }

    /** Removes and closes one connection; idempotent, since both pump ends may race here. */
    private void dropConnectionLocked(String connectionId) {
        closeQuietly(connections.remove(connectionId));
    }

    private void bridge(String roomCode, Socket host, Socket guest, String guestConnectionId) {
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            synchronized (roomsLock) {
                for (String connectionId : router.release(roomCode, guestConnectionId)) {
                    dropConnectionLocked(connectionId);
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
            for (Socket socket : connections.values()) {
                closeQuietly(socket);
            }
            connections.clear();
        }
        workers.shutdownNow();
    }
}

package coop.net;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Item 5's client half: the mod dials the relay itself instead of listening or connecting to the
 * host. A hand-rolled relay is enough to prove the two things that matter - the right handshake verb
 * with the configured room and token, and that the bridged socket becomes the peer channel.
 */
class CoopRelayTransportTest {

    private static final String ADDRESS = "coop.relayAddress";
    private static final String ROOM = "coop.relayRoom";
    private static final String TOKEN = "coop.relayToken";

    @AfterEach
    void clear() {
        System.clearProperty(ADDRESS);
        System.clearProperty(ROOM);
        System.clearProperty(TOKEN);
    }

    @Test
    void theHostRegistersOnTheRelayAndUsesTheBridgedSocket() throws Exception {
        List<String> handshakes = new CopyOnWriteArrayList<>();
        try (ServerSocket relay = new ServerSocket(0)) {
            Thread worker = acceptOne(relay, handshakes);
            configure(relay.getLocalPort());

            CoopNetService service = new CoopNetService();
            service.setLocalSenderId("host-1");
            service.startHost(7799);

            awaitHandshake(handshakes);
            assertEquals(CoopConnectionRole.HOST, service.role());
            assertTrue(service.isConnected(),
                    "a registered relay socket is the host's peer channel, exactly like an accepted one");
            assertEquals(List.of(CoopRelayProtocol.CMD_REGISTER + " room-1 tok-1"), handshakes);
            assertTrue(service.relayTransportActive(),
                    "the pump reads this to pin the state stream to TCP on the first frame");
        }
    }

    @Test
    void theGuestJoinsTheRoomInsteadOfDiallingTheHost() throws Exception {
        List<String> handshakes = new CopyOnWriteArrayList<>();
        try (ServerSocket relay = new ServerSocket(0)) {
            Thread worker = acceptOne(relay, handshakes);
            configure(relay.getLocalPort());

            CoopNetService service = new CoopNetService();
            service.setLocalSenderId("guest-1");
            service.connect("some-lan-host", 7777);

            awaitHandshake(handshakes);
            assertEquals(CoopConnectionRole.GUEST, service.role());
            assertTrue(service.isConnected(), "the joined relay socket carries the session");
            assertEquals(List.of(CoopRelayProtocol.CMD_JOIN + " room-1 tok-1"), handshakes);
            assertTrue(service.relayTransportActive(),
                    "the pump reads this to pin the state stream to TCP on the first frame");
        }
    }

    @Test
    void aFullRelayRoomIsReportedAsLobbyFullNotAsAnUnreachableRelay() throws Exception {
        try (ServerSocket relay = new ServerSocket(0)) {
            Thread worker = new Thread(() -> {
                try (Socket socket = relay.accept()) {
                    socket.setSoTimeout(5_000);
                    socket.getInputStream().read();
                    socket.getOutputStream().write(CoopRelayProtocol
                            .formatError(CoopRelayProtocol.ERROR_LOBBY_FULL)
                            .getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    Thread.sleep(500L);
                } catch (Exception ignored) {
                    // the fake relay's life ends with the test
                }
            }, "fake-full-relay");
            worker.setDaemon(true);
            worker.start();
            configure(relay.getLocalPort());

            CoopNetService service = new CoopNetService();
            service.setLocalSenderId("guest-1");
            CoopNetService.RelayRefusalException ex = assertThrows(
                    CoopNetService.RelayRefusalException.class,
                    () -> service.connect("some-lan-host", 7777));

            assertTrue(ex.lobbyFull(), ex.getMessage());
            assertEquals(CoopRelayProtocol.ERROR_LOBBY_FULL, ex.relayReason());
            assertTrue(ex.getMessage().contains(CoopRelayProtocol.ERROR_LOBBY_FULL),
                    "the reason must survive the connect() wrap: " + ex.getMessage());
            assertEquals(CoopConnectionRole.NONE, service.role(),
                    "a refused guest is not left in GUEST with a direct-connect loop armed");
            service.shutdown();
        }
    }

    /**
     * One relay room, the host plus every guest slot it configured, and a guest leaving does not
     * disturb the rest. The fake relay pairs each RELAY_JOIN with a different host connection,
     * which is exactly what the launcher's CoopRelayServer does.
     */
    @Test
    void twoGuestsShareOneRelayRoomAndOneLeavingLeavesTheOtherConnected() throws Exception {
        String capacityProperty = CoopNetStartupConfig.MAX_GUESTS_PROPERTY;
        String previousCapacity = System.getProperty(capacityProperty);
        FakeRelay relay = new FakeRelay();
        CoopNetService host = new CoopNetService();
        CoopNetService guestA = new CoopNetService();
        CoopNetService guestB = new CoopNetService();
        try {
            System.setProperty(capacityProperty, "2");
            configure(relay.port());
            host.setLocalSenderId("host-1");
            host.startHost(7799);

            assertTrue(waitUntil(() -> relay.handshakes().size() == 2, 5000L),
                    "the host must register one relay connection per guest slot: "
                            + relay.handshakes());
            assertEquals(2, host.peerCapacity());
            assertEquals(List.of(
                            CoopRelayProtocol.CMD_REGISTER + " room-1 tok-1 2",
                            CoopRelayProtocol.CMD_REGISTER + " room-1 tok-1 2"),
                    relay.handshakes());
            assertTrue(host.peerForTest(0).channelLive());
            assertTrue(host.peerForTest(1).channelLive(),
                    "both registered slots must be attachable, not just the first");

            guestA.setLocalSenderId("guest-a");
            guestA.connect("some-lan-host", 7777);
            guestB.setLocalSenderId("guest-b");
            guestB.connect("some-lan-host", 7777);

            assertTrue(waitUntil(() -> relay.handshakes().size() == 4, 5000L),
                    "both guests must complete their own RELAY_JOIN: " + relay.handshakes());
            assertTrue(waitUntil(() -> relay.joinCount() == 2, 5000L));
            assertTrue(waitUntil(guestA::isConnected, 5000L));
            assertTrue(waitUntil(guestB::isConnected, 5000L));

            guestA.shutdown();
            assertTrue(waitUntil(() -> {
                host.pollInbound(); // what the game pump does every frame
                return liveHostChannels(host) == 1;
            }, 5000L), "the host should keep exactly the surviving guest's channel");
            assertTrue(guestB.isConnected(), "guest B must still be connected after guest A left");
            assertEquals(1, liveHostChannels(host));
        } finally {
            guestA.shutdown();
            guestB.shutdown();
            host.shutdown();
            relay.close();
            if (previousCapacity == null) {
                System.clearProperty(capacityProperty);
            } else {
                System.setProperty(capacityProperty, previousCapacity);
            }
        }
    }

    @Test
    void aHostWithRelayAddressButNoRoomOrTokenRefusesToStartInsteadOfListeningDirectly() {
        System.setProperty(ADDRESS, "127.0.0.1:7799");
        // ROOM and TOKEN deliberately absent.

        CoopNetService service = new CoopNetService();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.startHost(0));

        assertTrue(ex.getMessage().startsWith(CoopNetService.RELAY_CONFIG_ERROR_PREFIX),
                ex.getMessage());
        assertTrue(ex.getMessage().contains("coop.relayRoom"), ex.getMessage());
        assertTrue(ex.getMessage().contains("coop.relayToken"), ex.getMessage());
        assertEquals(CoopConnectionRole.NONE, service.role(),
                "no role, no listening socket: the launch was refused, not downgraded");
        service.shutdown();
    }

    @Test
    void aGuestWithRelayAddressButNoRoomOrTokenRefusesToConnectDirectly() {
        System.setProperty(ADDRESS, "127.0.0.1:7799");
        System.setProperty(ROOM, "room-1");
        // TOKEN deliberately absent. Before R2b this fell through to a direct connect to the host.

        CoopNetService service = new CoopNetService();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.connect("some-lan-host", 7777));

        assertTrue(ex.getMessage().startsWith(CoopNetService.RELAY_CONFIG_ERROR_PREFIX),
                ex.getMessage());
        assertTrue(ex.getMessage().contains("coop.relayToken"), ex.getMessage());
        assertEquals(CoopConnectionRole.NONE, service.role(),
                "the guest must not be left in GUEST with a direct-connect loop armed");
        service.shutdown();
    }

    @Test
    void aRelayAddressThatIsNotHostPortIsARefusalNotASilentDirectSession() {
        System.setProperty(ADDRESS, "relay.example.com:0");
        System.setProperty(ROOM, "room-1");
        System.setProperty(TOKEN, "tok-1");

        CoopNetService service = new CoopNetService();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.connect("some-lan-host", 7777));

        assertTrue(ex.getMessage().startsWith(CoopNetService.RELAY_CONFIG_ERROR_PREFIX),
                ex.getMessage());
        assertTrue(ex.getMessage().contains("not host:port"), ex.getMessage());
        service.shutdown();
    }

    /** Waits for the fake relay to see the handshake; the dial itself has already completed. */
    private static void awaitHandshake(List<String> handshakes) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (handshakes.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        assertFalse(handshakes.isEmpty(), "the relay never saw a handshake line");
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20L);
        }
        return condition.getAsBoolean();
    }

    private static int liveHostChannels(CoopNetService host) {
        int live = 0;
        for (int slot = 0; slot < host.peerCapacity(); slot++) {
            if (host.peerForTest(slot).channelLive()) {
                live++;
            }
        }
        return live;
    }

    /**
     * A hand-rolled multi-room relay for the transport tests: it records every handshake, holds
     * unpaired REGISTER sockets, pairs each JOIN with a different one, and pumps raw bytes. That is
     * the minimum needed to prove the client half - the real launcher server has its own test.
     */
    private static final class FakeRelay implements Closeable {

        private final ServerSocket server;
        private final List<String> handshakes = new CopyOnWriteArrayList<>();
        private final Deque<Socket> waitingHosts = new ArrayDeque<>();
        private final List<Socket> accepted = new CopyOnWriteArrayList<>();
        private volatile boolean running = true;

        FakeRelay() throws IOException {
            server = new ServerSocket(0);
            Thread acceptor = new Thread(this::acceptLoop, "fake-coop-relay");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        List<String> handshakes() {
            return handshakes;
        }

        long joinCount() {
            return handshakes.stream().filter(line -> line.startsWith(CoopRelayProtocol.CMD_JOIN))
                    .count();
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket socket = server.accept();
                    accepted.add(socket);
                    Thread worker = new Thread(() -> handle(socket), "fake-coop-relay-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ex) {
                    return;
                }
            }
        }

        private void handle(Socket socket) {
            try {
                socket.setSoTimeout(5000);
                String line = readHandshakeLine(socket);
                if (line == null) {
                    closeQuietly(socket);
                    return;
                }
                handshakes.add(line);
                CoopRelayProtocol.Command command = CoopRelayProtocol.parseCommand(line);
                OutputStream out = socket.getOutputStream();
                if (command != null && CoopRelayProtocol.CMD_REGISTER.equals(command.verb())) {
                    synchronized (waitingHosts) {
                        waitingHosts.addLast(socket);
                    }
                    writeUtf8(out, CoopRelayProtocol.formatOk());
                    socket.setSoTimeout(0);
                    return;
                }
                Socket host;
                synchronized (waitingHosts) {
                    host = waitingHosts.pollFirst();
                }
                if (host == null) {
                    writeUtf8(out, CoopRelayProtocol.formatError(CoopRelayProtocol.ERROR_LOBBY_FULL));
                    closeQuietly(socket);
                    return;
                }
                socket.setSoTimeout(0);
                writeUtf8(out, CoopRelayProtocol.formatOk());
                pump(host, socket);
                pump(socket, host);
            } catch (IOException ex) {
                closeQuietly(socket);
            }
        }

        private static void pump(Socket from, Socket to) {
            Thread worker = new Thread(() -> {
                byte[] buffer = new byte[8192];
                try {
                    InputStream in = from.getInputStream();
                    OutputStream out = to.getOutputStream();
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        out.write(buffer, 0, n);
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // peer closed
                } finally {
                    closeQuietly(from);
                    closeQuietly(to);
                }
            }, "fake-coop-relay-pump");
            worker.setDaemon(true);
            worker.start();
        }

        private static String readHandshakeLine(Socket socket) throws IOException {
            InputStream in = socket.getInputStream();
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

        private static void closeQuietly(Socket socket) {
            try {
                if (socket != null) {
                    socket.close();
                }
            } catch (IOException ignored) {
                // ignore
            }
        }

        @Override
        public void close() throws IOException {
            running = false;
            server.close();
            for (Socket socket : accepted) {
                closeQuietly(socket);
            }
            accepted.clear();
        }
    }

    /** Accepts one socket, records its handshake line, and answers RELAY_OK. */
    private static Thread acceptOne(ServerSocket relay, List<String> handshakes) {
        Thread worker = new Thread(() -> {
            try (Socket socket = relay.accept()) {
                socket.setSoTimeout(5000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.UTF_8));
                String line = reader.readLine();
                if (line != null) {
                    handshakes.add(line.trim());
                }
                socket.getOutputStream().write(
                        CoopRelayProtocol.formatOk().getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                // Hold the bridge open while the assertions run; the transport only needs the socket
                // to stay up long enough to be attached and reported connected.
                Thread.sleep(2000L);
            } catch (Exception ignored) {
                // The socket closing is the normal end of this fake relay's life.
            }
        }, "fake-coop-relay");
        worker.setDaemon(true);
        worker.start();
        return worker;
    }

    private static void configure(int port) {
        System.setProperty(ADDRESS, "127.0.0.1:" + port);
        System.setProperty(ROOM, "room-1");
        System.setProperty(TOKEN, "tok-1");
    }
}

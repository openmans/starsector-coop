package coop.launcher;

import coop.net.CoopRelayProtocol;
import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * R5's actual three-client session: one host plus two guests on the real
 * {@link CoopRelayServer}, which drives {@code coop.net.CoopRelayRouter} for every register, join
 * and release decision. Everything here is the raw relay protocol over IPv4 loopback on an
 * ephemeral port, so the assertions see exactly the bytes a guest's game would see on its own
 * bridge — no mod client, no fake relay in between.
 *
 * <p>The point of this class, one player-visible property at a time:
 * <ul>
 *   <li>each host frame reaches both guests along its own slot — and only there;</li>
 *   <li>a guest frame reaches its paired host slot and never the other guest or the other host
 *       slot (the relay has no guest-to-guest edge at all);</li>
 *   <li>a third guest is answered {@code RELAY_ERR lobby_full} and the two bridged guests keep
 *       playing;</li>
 *   <li>one guest dropping tears down only its own pair: the host and the surviving guest keep
 *       exchanging frames in both directions;</li>
 *   <li>the host re-registers the freed slot and a replacement guest is bridged to it while the
 *       survivor keeps its own bridge.</li>
 * </ul>
 *
 * <p>The router's rules are asserted without sockets in {@code CoopRelayRouterTest}; this class is
 * the proof that the server wires them onto real sockets for the three-client case R5 concluded.
 */
class CoopRelayThreeClientTest {

    private static final String ROOM = "R5-THREE";
    private static final String TOKEN = "sec-5";
    /** Host plus two guests: exactly the three-client session this test is about. */
    private static final int CAPACITY = 2;
    private static final long REPLY_TIMEOUT_MS = 5_000L;
    /** How long "nothing arrived" is observed before it counts as silence. */
    private static final long SILENCE_MS = 400L;

    @Test
    void hostFramesReachBothGuestsAndEachGuestFrameReachesOnlyItsOwnHostSlot() throws Exception {
        try (CoopRelayServer relay = new CoopRelayServer(0)) {
            relay.startAsync();
            int port = relay.boundPort();
            try (Peer hostSlot1 = registerSlot(port, CAPACITY);
                 Peer hostSlot2 = registerSlot(port, CAPACITY);
                 Peer guest1 = joinRoom(port);
                 Peer guest2 = joinRoom(port)) {

                // The host's "broadcast" is the same frame written to each of its own slots. Both
                // guests must get it once, and the second copy must not cross to the other pair.
                hostSlot1.send("HOST-FRAME\n");
                hostSlot2.send("HOST-FRAME\n");
                guest1.expectLine("HOST-FRAME");
                guest2.expectLine("HOST-FRAME");
                guest1.expectSilence(SILENCE_MS);
                guest2.expectSilence(SILENCE_MS);

                // Guest 1 -> only its paired host slot. The other host slot and the other guest
                // must stay silent: there is no guest-to-guest path and no fan-out.
                guest1.send("GUEST-1-FRAME\n");
                hostSlot1.expectLine("GUEST-1-FRAME");
                hostSlot2.expectSilence(SILENCE_MS);
                guest2.expectSilence(SILENCE_MS);

                // Guest 2 the same way, in the opposite direction of pairing.
                guest2.send("GUEST-2-FRAME\n");
                hostSlot2.expectLine("GUEST-2-FRAME");
                hostSlot1.expectSilence(SILENCE_MS);
                guest1.expectSilence(SILENCE_MS);
            }
        }
    }

    @Test
    void aThirdGuestIsRefusedLobbyFullAndTheTwoBridgedGuestsKeepPlaying() throws Exception {
        try (CoopRelayServer relay = new CoopRelayServer(0)) {
            relay.startAsync();
            int port = relay.boundPort();
            try (Peer hostSlot1 = registerSlot(port, CAPACITY);
                 Peer hostSlot2 = registerSlot(port, CAPACITY);
                 Peer guest1 = joinRoom(port);
                 Peer guest2 = joinRoom(port);
                 Peer third = openPeer(port)) {

                third.send(CoopRelayProtocol.formatJoin(ROOM, TOKEN));
                // Exactly the direct lobby's own token, not an unreachable-relay or room-full
                // wording: the guest's UI can word this as a full lobby.
                assertEquals("RELAY_ERR lobby_full", third.readLine(REPLY_TIMEOUT_MS));
                third.expectEof();

                // The refusal was about that socket only; both bridges are still live.
                guest1.send("AFTER-REFUSAL-1\n");
                hostSlot1.expectLine("AFTER-REFUSAL-1");
                guest2.send("AFTER-REFUSAL-2\n");
                hostSlot2.expectLine("AFTER-REFUSAL-2");
                hostSlot1.send("HOST-AFTER-REFUSAL-1\n");
                guest1.expectLine("HOST-AFTER-REFUSAL-1");
                hostSlot2.send("HOST-AFTER-REFUSAL-2\n");
                guest2.expectLine("HOST-AFTER-REFUSAL-2");
            }
        }
    }

    @Test
    void oneGuestDroppingTearsDownOnlyItsOwnPair() throws Exception {
        try (CoopRelayServer relay = new CoopRelayServer(0)) {
            relay.startAsync();
            int port = relay.boundPort();
            try (Peer hostSlot1 = registerSlot(port, CAPACITY);
                 Peer hostSlot2 = registerSlot(port, CAPACITY);
                 Peer guest1 = joinRoom(port);
                 Peer guest2 = joinRoom(port)) {

                hostSlot1.send("BEFORE-DROP-1\n");
                guest1.expectLine("BEFORE-DROP-1");
                hostSlot2.send("BEFORE-DROP-2\n");
                guest2.expectLine("BEFORE-DROP-2");

                // Guest 1 quits. The relay must take only the socket paired with it, and tell the
                // host so by closing that slot (the host's refill loop waits for this EOF).
                guest1.close();
                hostSlot1.expectEof();

                // Host <-> surviving guest keeps flowing in both directions.
                guest2.send("SURVIVOR-TO-HOST\n");
                hostSlot2.expectLine("SURVIVOR-TO-HOST");
                hostSlot2.send("HOST-TO-SURVIVOR\n");
                guest2.expectLine("HOST-TO-SURVIVOR");
                guest2.expectSilence(SILENCE_MS);
            }
        }
    }

    @Test
    void theHostReregistersTheFreedSlotAndAReplacementGuestIsBridgedToIt() throws Exception {
        try (CoopRelayServer relay = new CoopRelayServer(0)) {
            relay.startAsync();
            int port = relay.boundPort();
            try (Peer hostSlot1 = registerSlot(port, CAPACITY);
                 Peer hostSlot2 = registerSlot(port, CAPACITY);
                 Peer guest1 = joinRoom(port);
                 Peer guest2 = joinRoom(port)) {

                guest1.close();
                hostSlot1.expectEof();

                // A fresh register connection for the freed slot, exactly what a real host does.
                // It can race the relay's own release by a few milliseconds (answered room-full);
                // retrying is the host's contract, not a workaround for a lost slot.
                try (Peer reopened = registerSlotWhenFreed(port, CAPACITY);
                     Peer replacement = joinRoom(port)) {

                    replacement.send("REPLACEMENT-TO-HOST\n");
                    reopened.expectLine("REPLACEMENT-TO-HOST");
                    reopened.send("HOST-TO-REPLACEMENT\n");
                    replacement.expectLine("HOST-TO-REPLACEMENT");

                    // The survivor is still on its original pair and never sees the replacement's
                    // frames — the refill repaired one slot, it did not reshuffle the room.
                    guest2.send("SURVIVOR-STILL-HERE\n");
                    hostSlot2.expectLine("SURVIVOR-STILL-HERE");
                    hostSlot2.send("HOST-STILL-HERE\n");
                    guest2.expectLine("HOST-STILL-HERE");
                    guest2.expectSilence(SILENCE_MS);
                    replacement.expectSilence(SILENCE_MS);
                }
            }
        }
    }

    /** Opens one host register connection and asserts the relay accepted the slot. */
    private static Peer registerSlot(int port, int capacity) throws Exception {
        Peer peer = openPeer(port);
        try {
            peer.send(CoopRelayProtocol.formatRegister(ROOM, TOKEN, capacity));
            assertEquals(CoopRelayProtocol.RESP_OK, peer.readLine(REPLY_TIMEOUT_MS),
                    "the host's own slot must be accepted");
            return peer;
        } catch (Exception ex) {
            peer.close();
            throw ex;
        }
    }

    /** Opens one guest join connection and asserts it was paired with its own host slot. */
    private static Peer joinRoom(int port) throws Exception {
        Peer peer = openPeer(port);
        try {
            peer.send(CoopRelayProtocol.formatJoin(ROOM, TOKEN));
            assertEquals(CoopRelayProtocol.RESP_OK, peer.readLine(REPLY_TIMEOUT_MS),
                    "a guest inside the limit must be bridged");
            return peer;
        } catch (Exception ex) {
            peer.close();
            throw ex;
        }
    }

    /**
     * Registers the dropped guest's slot, retrying while the relay's release is still in flight.
     * A failed attempt is answered {@code RELAY_ERR room-full} and the server closes that socket,
     * so each retry opens a new one rather than reusing a refused connection.
     */
    private static Peer registerSlotWhenFreed(int port, int capacity) throws Exception {
        long deadline = System.currentTimeMillis() + REPLY_TIMEOUT_MS;
        String last = "no reply";
        while (System.currentTimeMillis() < deadline) {
            Peer peer = openPeer(port);
            try {
                peer.send(CoopRelayProtocol.formatRegister(ROOM, TOKEN, capacity));
                String reply = peer.readLine(REPLY_TIMEOUT_MS);
                if (CoopRelayProtocol.RESP_OK.equals(reply)) {
                    return peer;
                }
                last = reply;
                peer.close();
            } catch (IOException ex) {
                last = ex.toString();
                peer.close();
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("the relay never freed the dropped guest's slot: " + last);
    }

    private static Peer openPeer(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        return new Peer(socket);
    }

    /**
     * One raw relay socket. Reads are byte-at-a-time so "nothing arrived" is a real observation on
     * the socket, not a buffered reader's opinion, and EOF is distinguishable from a timeout.
     */
    private static final class Peer implements Closeable {

        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;

        private Peer(Socket socket) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
        }

        void send(String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        /** One bridged line, or null on EOF. Times out rather than hanging the suite. */
        String readLine(long timeoutMillis) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMillis;
            StringBuilder line = new StringBuilder();
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw new SocketTimeoutException("no line within " + timeoutMillis + " ms");
                }
                socket.setSoTimeout((int) remaining);
                int b = in.read();
                if (b < 0) {
                    return line.isEmpty() ? null : line.toString();
                }
                if (b == '\n') {
                    return line.toString();
                }
                if (b != '\r') {
                    line.append((char) b);
                }
            }
        }

        void expectLine(String expected) throws IOException {
            assertEquals(expected, readLine(REPLY_TIMEOUT_MS));
        }

        /** No byte may arrive for the whole window; the relay closing this socket is a failure. */
        void expectSilence(long windowMillis) throws IOException {
            long deadline = System.currentTimeMillis() + windowMillis;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return;
                }
                socket.setSoTimeout((int) remaining);
                try {
                    int b = in.read();
                    if (b < 0) {
                        fail("the relay closed a socket that had to stay bridged");
                    }
                    fail("unexpected byte from the relay: " + (char) b);
                } catch (SocketTimeoutException expected) {
                    // The whole window elapsed with nothing on this socket: that is isolation.
                }
            }
        }

        /** The relay must close this socket now; a reset instead of a clean FIN counts the same. */
        void expectEof() throws IOException {
            try {
                assertNull(readLine(REPLY_TIMEOUT_MS),
                        "the relay must close the socket whose guest left");
            } catch (SocketException reset) {
                // A reset is the same teardown event for the host's refill loop.
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}

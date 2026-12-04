package coop.launcher;

import coop.net.CoopPreGameLobby;
import coop.net.CoopRelayProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopRelayAndDigesterTest {

    @Test
    void modJarDigesterComputesDeterministicSha256PerJar(@TempDir Path tempDir) throws Exception {
        Path jarsDir = tempDir.resolve("demo_mod").resolve("jars");
        Files.createDirectories(jarsDir);
        Path jarFile = jarsDir.resolve("demo.jar");
        Files.writeString(jarFile, "fake-jar-bytes-v1", StandardCharsets.UTF_8);

        Map<String, String> digests = CoopModJarDigester.digestModsDirectory(tempDir);
        assertEquals(1, digests.size());
        String hash = digests.get("demo_mod/jars/demo.jar");
        assertTrue(hash != null && hash.length() == 64);

        String encoded = CoopModJarDigester.encodeProperty(digests);
        assertEquals("demo_mod/jars/demo.jar=" + hash, encoded);
    }

    @Test
    void modJarDigesterIgnoresStagedAndBackupUpdateFolders(@TempDir Path tempDir) throws Exception {
        Path jarsDir = tempDir.resolve("demo_mod").resolve("jars");
        Files.createDirectories(jarsDir);
        Files.writeString(jarsDir.resolve("demo.jar"), "fake-jar-bytes-v1", StandardCharsets.UTF_8);
        // The auto-updater's own folders: a staged release and the previous version it keeps.
        // Neither is loaded by the game, so neither may enter the handshake digest.
        Path stagedJars = tempDir.resolve("coop.new").resolve("jars");
        Files.createDirectories(stagedJars);
        Files.writeString(stagedJars.resolve("coop.jar"), "staged-bytes", StandardCharsets.UTF_8);
        Path backupJars = tempDir.resolve("coop.bak-0.4.5").resolve("jars");
        Files.createDirectories(backupJars);
        Files.writeString(backupJars.resolve("coop.jar"), "old-bytes", StandardCharsets.UTF_8);

        Map<String, String> digests = CoopModJarDigester.digestModsDirectory(tempDir);

        assertEquals(1, digests.size(), "only the live mod's jars are part of the handshake");
        assertTrue(digests.containsKey("demo_mod/jars/demo.jar"));
    }

    @Test
    void relayServerPairsHostAndGuestSocketsAndBridgesTraffic() throws Exception {
        try (CoopRelayServer relay = new CoopRelayServer(0)) {
            relay.startAsync();
            int port = relay.boundPort();

            try (Socket host = new Socket("127.0.0.1", port);
                 Socket guest = new Socket("127.0.0.1", port)) {
                host.setSoTimeout(5_000);
                guest.setSoTimeout(5_000);

                OutputStream hostOut = host.getOutputStream();
                BufferedReader hostIn = new BufferedReader(
                        new InputStreamReader(host.getInputStream(), StandardCharsets.UTF_8));
                hostOut.write(CoopRelayProtocol.formatRegister("ALPHA1", "sec").getBytes(StandardCharsets.UTF_8));
                hostOut.flush();
                assertEquals(CoopRelayProtocol.RESP_OK, hostIn.readLine());

                OutputStream guestOut = guest.getOutputStream();
                BufferedReader guestIn = new BufferedReader(
                        new InputStreamReader(guest.getInputStream(), StandardCharsets.UTF_8));
                guestOut.write(CoopRelayProtocol.formatJoin("ALPHA1", "sec").getBytes(StandardCharsets.UTF_8));
                guestOut.flush();
                assertEquals(CoopRelayProtocol.RESP_OK, guestIn.readLine());

                // Bidirectional payload forwarding
                hostOut.write("HELLO-FROM-HOST\n".getBytes(StandardCharsets.UTF_8));
                hostOut.flush();
                assertEquals("HELLO-FROM-HOST", guestIn.readLine());

                guestOut.write("HELLO-FROM-GUEST\n".getBytes(StandardCharsets.UTF_8));
                guestOut.flush();
                assertEquals("HELLO-FROM-GUEST", hostIn.readLine());
            }
        }
    }

    /**
     * R5-1: the room is the host plus its guest slots, not one pair. Three guests get three
     * independent byte streams; one leaving tears down only its own stream; and the host can
     * re-register the freed slot for a replacement while the survivors keep playing.
     */
    @Test
    void relayServerHoldsHostAndThreeGuestsAndOneLeavingDoesNotStopTheOthers() throws Exception {
        List<Peer> peers = new ArrayList<>();
        try (CoopRelayServer relay = new CoopRelayServer(0)) {
            relay.startAsync();
            int port = relay.boundPort();

            List<Peer> hosts = new ArrayList<>();
            for (int slot = 0; slot < 3; slot++) {
                Peer host = openPeer(port);
                peers.add(host);
                send(host, CoopRelayProtocol.formatRegister("BRAVO2", "sec", 3));
                assertEquals(CoopRelayProtocol.RESP_OK, host.in().readLine(),
                        "host slot " + slot + " must be accepted");
                hosts.add(host);
            }

            List<Peer> guests = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                Peer guest = openPeer(port);
                peers.add(guest);
                send(guest, CoopRelayProtocol.formatJoin("BRAVO2", "sec"));
                assertEquals(CoopRelayProtocol.RESP_OK, guest.in().readLine(),
                        "guest " + i + " must be paired with its own host slot");
                guests.add(guest);
            }

            for (int i = 0; i < 3; i++) {
                send(hosts.get(i), "HOST-TO-G" + (i + 1) + "\n");
                assertEquals("HOST-TO-G" + (i + 1), guests.get(i).in().readLine(),
                        "each guest must receive only its own slot's bytes");
                send(guests.get(i), "G" + (i + 1) + "-TO-HOST\n");
                assertEquals("G" + (i + 1) + "-TO-HOST", hosts.get(i).in().readLine());
            }

            guests.get(1).socket().close();
            peers.remove(guests.get(1));
            try {
                assertTrue(hosts.get(1).in().readLine() == null,
                        "the dropped guest's host slot must see EOF");
            } catch (java.io.IOException expected) {
                // a reset instead of a clean FIN is the same event for this test
            }

            send(guests.get(0), "G1-AFTER-DROP\n");
            assertEquals("G1-AFTER-DROP", hosts.get(0).in().readLine());
            send(guests.get(2), "G3-AFTER-DROP\n");
            assertEquals("G3-AFTER-DROP", hosts.get(2).in().readLine());

            // Capacity is full: a fourth guest is refused with the lobby's own token instead of
            // being bridged to somebody.
            Peer fourth = openPeer(port);
            peers.add(fourth);
            send(fourth, CoopRelayProtocol.formatJoin("BRAVO2", "sec"));
            String refused = fourth.in().readLine();
            assertTrue(refused != null && refused.startsWith(CoopRelayProtocol.RESP_ERR),
                    "a fourth guest must be refused: " + refused);
            assertTrue(refused.contains(CoopRelayProtocol.ERROR_LOBBY_FULL), refused);
            assertTrue(refused.contains(CoopPreGameLobby.REJECT_LOBBY_FULL), refused);

            // The host re-opens the slot the departed guest owned; a replacement joins it.
            Peer reopened = registerSlotWhenFreed(port, "BRAVO2", "sec", 3);
            peers.add(reopened);

            Peer replacement = openPeer(port);
            peers.add(replacement);
            send(replacement, CoopRelayProtocol.formatJoin("BRAVO2", "sec"));
            assertEquals(CoopRelayProtocol.RESP_OK, replacement.in().readLine());
            send(reopened, "HOST-TO-G4\n");
            assertEquals("HOST-TO-G4", replacement.in().readLine(),
                    "the replacement must be bridged to the re-registered slot, not to a survivor");

            send(guests.get(0), "G1-STILL-HERE\n");
            assertEquals("G1-STILL-HERE", hosts.get(0).in().readLine());
            send(guests.get(2), "G3-STILL-HERE\n");
            assertEquals("G3-STILL-HERE", hosts.get(2).in().readLine());
        } finally {
            for (Peer peer : peers) {
                try {
                    peer.socket().close();
                } catch (java.io.IOException ignored) {
                    // test cleanup
                }
            }
        }
    }

    /** One socket plus the raw streams the relay bridges; reads are line-oriented for assertions. */
    private record Peer(Socket socket, OutputStream out, BufferedReader in) {
    }

    private static Peer openPeer(int port) throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5_000);
        return new Peer(socket, socket.getOutputStream(),
                new BufferedReader(new InputStreamReader(socket.getInputStream(),
                        StandardCharsets.UTF_8)));
    }

    private static void send(Peer peer, String text) throws Exception {
        peer.out().write(text.getBytes(StandardCharsets.UTF_8));
        peer.out().flush();
    }

    /**
     * Registers a host slot, retrying briefly: the relay releases the departed guest's slot in the
     * pump's finally block, which can land a few milliseconds after the client sees EOF.
     */
    private static Peer registerSlotWhenFreed(int port, String room, String token, int capacity)
            throws Exception {
        long deadline = System.currentTimeMillis() + 3_000L;
        String reply = null;
        while (System.currentTimeMillis() < deadline) {
            Peer peer = openPeer(port);
            send(peer, CoopRelayProtocol.formatRegister(room, token, capacity));
            reply = peer.in().readLine();
            if (CoopRelayProtocol.RESP_OK.equals(reply)) {
                return peer;
            }
            peer.socket().close();
            Thread.sleep(50L);
        }
        throw new AssertionError("the relay never freed a slot for re-registration: " + reply);
    }
}

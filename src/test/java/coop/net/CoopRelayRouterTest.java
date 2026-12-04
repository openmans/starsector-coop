package coop.net;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The relay's room and addressing rules with no socket in sight. Three guests, one limit, and the
 * guest-to-guest isolation are asserted here; {@code CoopRelayAndDigesterTest} only has to prove
 * that the server plugs these rules onto real sockets.
 */
class CoopRelayRouterTest {

    private static final String ROOM = "ALPHA1";
    private static final String TOKEN = "sec";

    private final CoopRelayRouter router = new CoopRelayRouter();

    /** A host that announced {@code capacity} slots and registered all of them. */
    private List<String> hostSlots(int capacity) {
        List<String> hosts = new ArrayList<>();
        for (int slot = 0; slot < capacity; slot++) {
            String id = "host-" + slot;
            CoopRelayRouter.Result result = router.registerHost(ROOM, TOKEN, capacity, id);
            assertTrue(result.accepted(), "host slot " + slot + " was refused: " + result.error());
            assertTrue(result.evicted().isEmpty(), "nothing should be evicted while filling an empty room");
            hosts.add(id);
        }
        return hosts;
    }

    private CoopRelayRouter.Result join(String guest) {
        return router.join(ROOM, TOKEN, guest);
    }

    @Test
    void threeGuestsEachGetTheirOwnHostConnection() {
        List<String> hosts = hostSlots(3);

        CoopRelayRouter.Result first = join("guest-1");
        CoopRelayRouter.Result second = join("guest-2");
        CoopRelayRouter.Result third = join("guest-3");

        assertTrue(first.accepted() && second.accepted() && third.accepted());
        assertEquals(hosts.get(0), first.hostConnectionId());
        assertEquals(hosts.get(1), second.hostConnectionId());
        assertEquals(hosts.get(2), third.hostConnectionId());
        assertEquals(List.of("guest-1", "guest-2", "guest-3"), router.guests(ROOM));
        assertEquals(3, router.capacity(ROOM));
        assertEquals(List.of(), router.pendingHostConnections(ROOM));
        assertTrue(router.pairedHostConnections(ROOM).containsAll(hosts));
    }

    @Test
    void slotsAreFilledInRegistrationOrder() {
        List<String> hosts = hostSlots(3);

        assertEquals(hosts.get(0), join("guest-1").hostConnectionId());
        assertEquals(hosts.get(1), join("guest-2").hostConnectionId());
    }

    @Test
    void aPendingHostConnectionHasNoDestinationUntilAGuestClaimsIt() {
        List<String> hosts = hostSlots(3);

        assertNull(router.destinationOf(ROOM, hosts.get(0)));
        assertFalse(router.allows(ROOM, hosts.get(0), "guest-1"));
        assertEquals(CoopRelayRouter.Role.HOST, router.roleOf(ROOM, hosts.get(0)));

        join("guest-1");

        assertEquals("guest-1", router.destinationOf(ROOM, hosts.get(0)));
        assertTrue(router.allows(ROOM, hosts.get(0), "guest-1"));
        assertEquals(CoopRelayRouter.Role.GUEST, router.roleOf(ROOM, "guest-1"));
    }

    /**
     * "Host to all guests" is the host writing the same frame to each of its own connections: every
     * guest must be the destination of exactly one host slot, and a host slot must reach exactly
     * that guest rather than fanning out on its own.
     */
    @Test
    void aHostBroadcastReachesEveryGuestExactlyOnceThroughItsOwnSlot() {
        List<String> hosts = hostSlots(3);
        join("guest-1");
        join("guest-2");
        join("guest-3");

        List<String> reached = new ArrayList<>();
        for (String host : hosts) {
            String destination = router.destinationOf(ROOM, host);
            assertTrue(destination != null, "every slot of a full room has one guest");
            reached.add(destination);
        }
        assertEquals(3, new HashSet<>(reached).size(), "one guest must not be reached through two slots");
        assertEquals(Set.of("guest-1", "guest-2", "guest-3"), new HashSet<>(reached));
    }

    @Test
    void aGuestReachesItsHostAndNeverAnotherGuest() {
        List<String> hosts = hostSlots(3);
        join("guest-1");
        join("guest-2");
        join("guest-3");

        assertTrue(router.allows(ROOM, "guest-1", hosts.get(0)));
        assertFalse(router.allows(ROOM, "guest-1", hosts.get(1)));
        assertFalse(router.allows(ROOM, "guest-1", "guest-2"),
                "a guest's bytes must never be delivered to another guest");
        assertFalse(router.allows(ROOM, "guest-2", "guest-3"));
        assertFalse(router.allows(ROOM, "guest-3", "guest-1"));
        assertEquals(hosts.get(1), router.destinationOf(ROOM, "guest-2"));
        assertEquals("guest-3", router.guestOfHost(ROOM, hosts.get(2)));
    }

    @Test
    void aFourthGuestIsRefusedWithLobbyFullNotSilence() {
        hostSlots(3);
        join("guest-1");
        join("guest-2");
        join("guest-3");

        CoopRelayRouter.Result fourth = join("guest-4");

        assertFalse(fourth.accepted());
        assertEquals(CoopRelayRouter.ERROR_LOBBY_FULL, fourth.error());
        assertEquals(CoopPreGameLobby.REJECT_LOBBY_FULL, fourth.error(),
                "a relay refusal must use the direct lobby's own token");
        assertEquals(List.of("guest-1", "guest-2", "guest-3"), router.guests(ROOM),
                "a refused guest must not disturb the three that are playing");
        assertEquals(1, router.roomCount());
    }

    @Test
    void anUnknownRoomIsRefusedClearly() {
        assertEquals(CoopRelayRouter.ERROR_ROOM_NOT_FOUND, join("guest-1").error());
        assertEquals(CoopRelayRouter.ERROR_ROOM_NOT_FOUND,
                router.join("NO-SUCH-ROOM", TOKEN, "guest-1").error());
    }

    @Test
    void aWrongTokenIsRefusedForBothSides() {
        hostSlots(2);

        assertEquals(CoopRelayRouter.ERROR_BAD_TOKEN,
                router.registerHost(ROOM, "wrong", 2, "host-x").error());
        assertEquals(CoopRelayRouter.ERROR_BAD_TOKEN,
                router.join(ROOM, "wrong", "guest-1").error());
        assertNull(router.roleOf(ROOM, "host-x"));
    }

    @Test
    void releasingAGuestLeavesTheOtherTwoUntouched() {
        List<String> hosts = hostSlots(3);
        join("guest-1");
        join("guest-2");
        join("guest-3");

        List<String> closed = router.release(ROOM, "guest-2");

        assertEquals(Set.of("guest-2", hosts.get(1)), new HashSet<>(closed),
                "the departing guest and its own host slot, nobody else");
        assertNull(router.destinationOf(ROOM, "guest-2"));
        assertEquals(hosts.get(0), router.destinationOf(ROOM, "guest-1"));
        assertEquals(hosts.get(2), router.destinationOf(ROOM, "guest-3"));
        assertEquals(2, router.guests(ROOM).size());
        assertFalse(router.idle(ROOM));
    }

    @Test
    void releasingAHostConnectionTakesItsGuestDownWithIt() {
        List<String> hosts = hostSlots(2);
        join("guest-1");
        join("guest-2");

        List<String> closed = router.release(ROOM, hosts.get(0));

        assertEquals(Set.of(hosts.get(0), "guest-1"), new HashSet<>(closed));
        assertEquals(hosts.get(1), router.destinationOf(ROOM, "guest-2"));
        assertTrue(router.pendingHostConnections(ROOM).isEmpty(),
                "the survivor stays paired, not pending");
        assertEquals("guest-2", router.guestOfHost(ROOM, hosts.get(1)));
    }

    @Test
    void aSlotsGuestCanBeReplacedAfterReleaseAndReRegister() {
        List<String> hosts = hostSlots(3);
        join("guest-1");
        join("guest-2");
        join("guest-3");

        router.release(ROOM, "guest-2");
        CoopRelayRouter.Result replacementSlot =
                router.registerHost(ROOM, TOKEN, 3, "host-replacement");
        assertTrue(replacementSlot.accepted(), replacementSlot.error());

        CoopRelayRouter.Result replacement = join("guest-4");

        assertTrue(replacement.accepted());
        assertEquals("host-replacement", replacement.hostConnectionId());
        assertEquals(hosts.get(0), router.destinationOf(ROOM, "guest-1"));
        assertEquals(hosts.get(2), router.destinationOf(ROOM, "guest-3"));
        assertFalse(hosts.get(0).equals(router.destinationOf(ROOM, "guest-4")),
                "the replacement must not be bridged into a survivor's stream");
        assertEquals(3, router.guests(ROOM).size());
    }

    @Test
    void theRoomForgetsItselfWhenTheLastConnectionLeaves() {
        hostSlots(1);
        join("guest-1");
        assertTrue(router.exists(ROOM));

        router.release(ROOM, "guest-1");

        assertFalse(router.exists(ROOM));
        assertEquals(0, router.roomCount());
        assertEquals(0, router.capacity(ROOM));
        assertEquals(List.of(), router.release(ROOM, "guest-1"), "releasing twice is a no-op");
    }

    @Test
    void capacityIsClampedToOneToTheProtocolMaximum() {
        CoopRelayRouter.Result huge = router.registerHost("BIG", TOKEN, 99, "host-1");
        assertTrue(huge.accepted());
        assertEquals(CoopRelayProtocol.MAX_GUESTS_PER_ROOM, router.capacity("BIG"));

        CoopRelayRouter.Result none = router.registerHost("TINY", TOKEN, 0, "host-1");
        assertTrue(none.accepted());
        assertEquals(1, router.capacity("TINY"),
                "a missing or zero capacity is the old single-pair room, not a zero-slot one");
    }

    @Test
    void moreHostConnectionsThanCapacityEvictTheOldestUnclaimedOne() {
        CoopRelayRouter.Result first = router.registerHost(ROOM, TOKEN, 2, "host-1");
        CoopRelayRouter.Result second = router.registerHost(ROOM, TOKEN, 2, "host-2");
        assertTrue(first.accepted() && second.accepted());

        // A host that restarts (or re-registers a slot it thought was free) while the old pending
        // socket is still in the room: the oldest unclaimed socket is dropped, not the live pair.
        CoopRelayRouter.Result third = router.registerHost(ROOM, TOKEN, 2, "host-3");

        assertTrue(third.accepted());
        assertEquals(List.of("host-1"), third.evicted());
        assertEquals(List.of("host-2", "host-3"), router.pendingHostConnections(ROOM));
    }

    @Test
    void aHostCannotEvictALivePairToTakeItsSlotBack() {
        hostSlots(2);
        join("guest-1");
        join("guest-2");

        CoopRelayRouter.Result extra = router.registerHost(ROOM, TOKEN, 2, "host-3");

        assertFalse(extra.accepted());
        assertEquals(CoopRelayRouter.ERROR_ROOM_FULL, extra.error());
        assertEquals(2, router.guests(ROOM).size(), "nobody is disconnected to admit a spare socket");
    }

    @Test
    void anEmptyRoomCodeIsAProgrammingErrorNotASilentAllocation() {
        assertThrows(IllegalArgumentException.class,
                () -> router.registerHost("", TOKEN, 1, "host-1"));
        assertThrows(IllegalArgumentException.class,
                () -> router.registerHost(ROOM, TOKEN, 1, ""));
        assertThrows(IllegalArgumentException.class, () -> router.join(ROOM, TOKEN, ""));
    }
}

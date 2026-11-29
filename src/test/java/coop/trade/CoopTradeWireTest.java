package coop.trade;

import coop.trade.CoopTradeSession.CargoItem;
import coop.trade.CoopTradeSession.Offer;
import coop.trade.CoopTradeSession.ShipTransfer;
import coop.trade.CoopTradeSession.WireFrame;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code TRADE_SYNC} body: ships have to carry enough to be rebuilt on the other machine, and the
 * encoding has to stay readable by a peer that predates the ship fields.
 */
class CoopTradeWireTest {

    @Test
    void shipDescriptorsRoundTripThroughTheTradeBody() {
        ShipTransfer ship = new ShipTransfer("member-7", "hammerhead_Assault", "hammerhead",
                "ISS Nomad", 0.42f, 0.87f);
        Offer offer = new Offer(12_345L, List.of(new CargoItem("supplies", 40)), List.of(), List.of(ship),
                true, true);

        WireFrame frame = CoopTradeSession.decodeOffer(
                CoopTradeSession.encodeOffer("t-1", "host", "OFFER", offer));

        assertNotNull(frame);
        assertEquals("t-1", frame.tradeId());
        assertEquals("host", frame.playerId());
        assertEquals("OFFER", frame.action());
        assertEquals(12_345L, frame.offer().credits());
        assertEquals(1, frame.offer().ships().size());
        ShipTransfer decoded = frame.offer().ships().get(0);
        assertEquals("member-7", decoded.memberId());
        assertEquals("hammerhead_Assault", decoded.variantId());
        assertEquals("hammerhead", decoded.hullId());
        assertEquals("ISS Nomad", decoded.shipName());
        assertEquals(0.42f, decoded.hullFraction(), 0.0001f);
        assertEquals(0.87f, decoded.cr(), 0.0001f);
        assertTrue(decoded.hasDescriptor());
        assertEquals(List.of("member-7"), frame.offer().shipMemberIds());
        assertTrue(frame.offer().locked());
        assertTrue(frame.offer().confirmed());
    }

    @Test
    void aShipNameWithASeparatorSurvivesTheRoundTrip() {
        ShipTransfer ship = new ShipTransfer("m|1", "hammerhead_Assault", "hammerhead",
                "Odd|Name\\with\\chars", 1f, 1f);
        Offer offer = new Offer(0L, List.of(), List.of(), List.of(ship), false, false);

        WireFrame frame = CoopTradeSession.decodeOffer(
                CoopTradeSession.encodeOffer("t-1", "host", "OFFER", offer));

        assertNotNull(frame);
        assertEquals("Odd|Name\\with\\chars", frame.offer().ships().get(0).shipName());
        assertEquals("m|1", frame.offer().ships().get(0).memberId());
    }

    @Test
    void aBareShipLineStaysReferenceOnly() {
        // Exactly what a pre-R3a peer emits: S|memberId and no descriptor.
        String body = "T|t-2|guest|OFFER|0|false|false\nS|their-ship";

        WireFrame frame = CoopTradeSession.decodeOffer(body);

        assertNotNull(frame);
        assertEquals(List.of("their-ship"), frame.offer().shipMemberIds());
        assertFalse(frame.offer().ships().get(0).hasDescriptor());
        assertEquals("", frame.offer().ships().get(0).hullId());
    }

    @Test
    void abortCarriesItsReason() {
        WireFrame frame = CoopTradeSession.decodeOffer(
                CoopTradeSession.encodeAbort("t-3", "guest", "prepare-failed:ship-not-in-fleet:ghost"));

        assertNotNull(frame);
        assertEquals(CoopTradeSession.ACTION_ABORT, frame.action());
        assertEquals("guest", frame.playerId());
        assertEquals("prepare-failed:ship-not-in-fleet:ghost", frame.reason());
        assertTrue(frame.offer().isEmpty());
    }

    @Test
    void aPreR3aBodyWithoutShipLinesStillDecodes() {
        WireFrame frame = CoopTradeSession.decodeOffer("T|t-4|host|LOCK|5000|true|false"
                + "\nC|supplies|40");

        assertNotNull(frame);
        assertEquals("LOCK", frame.action());
        assertEquals(5_000L, frame.offer().credits());
        assertTrue(frame.offer().ships().isEmpty());
        assertTrue(frame.offer().locked());
    }

    @Test
    void offerIdsAlwaysFollowTheDescriptors() {
        // A caller that passes a stale id list alongside fresh descriptors must not get a hybrid offer:
        // the descriptors are what the sender actually means.
        Offer offer = new Offer(0L, List.of(), List.of("stale-id"),
                List.of(CoopTradeFakes.transfer("real-id")), false, false);

        assertEquals(List.of("real-id"), offer.shipMemberIds());
        assertEquals(1, offer.ships().size());
        assertFalse(offer.isEmpty());
    }
}

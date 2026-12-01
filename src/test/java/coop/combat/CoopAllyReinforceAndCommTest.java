package coop.combat;

import coop.config.CoopOptionsRegistry;
import coop.ui.CoopDialogArbiter;
import coop.ui.CoopOptionsView;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopAllyReinforceAndCommTest {

    @Test
    void allyJoinRangeOptionDefaultsTo3000AndClampsBounds() {
        CoopOptionsRegistry.Option opt = CoopOptionsRegistry.require(CoopOptionsRegistry.ALLY_JOIN_RANGE);
        assertEquals("3000", opt.defaultValue());
        assertEquals(700, opt.min());
        assertEquals(10000, opt.max());
        assertEquals("700", opt.coerce("200").value());
        assertEquals("10000", opt.coerce("25000").value());
        assertEquals("3250", CoopOptionsView.nextValue(CoopOptionsRegistry.ALLY_JOIN_RANGE, "3000", 1));
        assertEquals("2750", CoopOptionsView.nextValue(CoopOptionsRegistry.ALLY_JOIN_RANGE, "3000", -1));
    }

    @Test
    void rangeCheckAllowsUpToConfigured3000SuWithoutTouchingGlobalNpcRange() {
        assertTrue(CoopAllyReinforceCoordinator.isWithinJoinRange(0f, 3000));
        assertTrue(CoopAllyReinforceCoordinator.isWithinJoinRange(1850f, 3000));
        assertTrue(CoopAllyReinforceCoordinator.isWithinJoinRange(3000f, 3000));
        assertFalse(CoopAllyReinforceCoordinator.isWithinJoinRange(3001f, 3000));
        assertTrue(CoopAllyReinforceCoordinator.isWithinJoinRange(4500f, 5000));
        assertFalse(CoopAllyReinforceCoordinator.isWithinJoinRange(-10f, 3000));
        assertFalse(CoopAllyReinforceCoordinator.isWithinJoinRange(Float.NaN, 3000));
    }

    @Test
    void offerAndReplyRoundTripForLiveCombatAiAndDeclineChoices() {
        CoopAllyReinforceCoordinator coord = new CoopAllyReinforceCoordinator();
        CoopAllyReinforceCoordinator.JoinOffer offer = coord.createOffer(
                "host-1", "Captain Rex", "Pirate Armada", 2450.4f, 50_000L);
        assertEquals(2450, offer.distanceSu());
        assertEquals("", offer.recipientPlayerId(), "the old call stays the anonymous broadcast form");
        assertTrue(coord.hasPendingOutgoingOffers());

        String encodedOffer = CoopAllyReinforceCoordinator.encodeOffer(offer);
        CoopAllyReinforceCoordinator.JoinOffer decodedOffer =
                CoopAllyReinforceCoordinator.decodeOffer(encodedOffer);
        assertEquals(offer, decodedOffer);

        for (CoopAllyReinforceCoordinator.JoinChoice choice
                : CoopAllyReinforceCoordinator.JoinChoice.values()) {
            CoopAllyReinforceCoordinator.JoinReply reply =
                    new CoopAllyReinforceCoordinator.JoinReply(offer.offerId(), "guest-1", choice);
            CoopAllyReinforceCoordinator.JoinReply decodedReply =
                    CoopAllyReinforceCoordinator.decodeReply(
                            CoopAllyReinforceCoordinator.encodeReply(reply));
            assertEquals(reply, decodedReply);
            assertEquals(choice != CoopAllyReinforceCoordinator.JoinChoice.DECLINE,
                    choice.joinsBattle());
        }

        coord.noteLocalChoice(CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT);
        assertTrue(coord.isLiveCombatRequested());

        coord.noteLocalChoice(CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI);
        assertFalse(coord.isLiveCombatRequested(),
                "JOIN_AI is the observer join: the fleet is AI-flown and there is no pilot seat");

        assertNotNull(coord.consumeOutgoingOffer(offer.offerId()));
        assertNull(coord.consumeOutgoingOffer(offer.offerId()));
    }

    /** A peer from the removed tactical-map build said JOIN_TACTICAL; the fleet still joins. */
    @Test
    void aLegacyTacticalChoiceDegradesToTheAiObserverJoin() {
        CoopAllyReinforceCoordinator.JoinReply reply = CoopAllyReinforceCoordinator.decodeReply(
                "ally-offer-1-5|guest-1|JOIN_TACTICAL");

        assertNotNull(reply);
        assertEquals(CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI, reply.choice(),
                "the old choice must not fail the decode or drop the join");
        assertEquals(CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, reply.scope(),
                "a reply with no scope field keeps the pre-0.4.5 whole-fleet behaviour");
    }

    @Test
    void theShipCountChoiceAndFlagshipHullRoundTripOnTheWire() {
        CoopAllyReinforceCoordinator.JoinReply reply =
                new CoopAllyReinforceCoordinator.JoinReply("offer-7", "guest-1",
                        CoopAllyReinforceCoordinator.JoinChoice.JOIN_LIVE_COMBAT,
                        CoopAllyDeployFilter.ShipScope.FLAGSHIP_ONLY, "onslaught");

        CoopAllyReinforceCoordinator.JoinReply decoded = CoopAllyReinforceCoordinator.decodeReply(
                CoopAllyReinforceCoordinator.encodeReply(reply));

        assertEquals(reply, decoded);
        assertEquals("offer-7|guest-1|JOIN_LIVE_COMBAT|FLAGSHIP_ONLY|onslaught",
                CoopAllyReinforceCoordinator.encodeReply(reply),
                "the new fields are trailing, so an old peer's three-field parser still works");
    }

    @Test
    void anOldThreeFieldReplyDecodesAsTheWholeFleetWithNoFlagshipHint() {
        CoopAllyReinforceCoordinator.JoinReply reply = CoopAllyReinforceCoordinator.decodeReply(
                "offer-7|guest-1|JOIN_AI");

        assertNotNull(reply);
        assertEquals(CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, reply.scope());
        assertEquals("", reply.flagshipHullId());
    }

    @Test
    void anUnknownScopeFieldReadsAsTheWholeFleetRatherThanFailingTheReply() {
        CoopAllyReinforceCoordinator.JoinReply reply = CoopAllyReinforceCoordinator.decodeReply(
                "offer-7|guest-1|JOIN_AI|ONE_OF_EVERYTHING|onslaught");

        assertNotNull(reply, "a newer peer's vocabulary must not drop the join");
        assertEquals(CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, reply.scope());
        assertEquals("onslaught", reply.flagshipHullId());
    }

    @Test
    void theThreeArgumentReplyConstructorStaysTheHistoricalWholeFleet() {
        CoopAllyReinforceCoordinator.JoinReply reply =
                new CoopAllyReinforceCoordinator.JoinReply("offer-7", "guest-1",
                        CoopAllyReinforceCoordinator.JoinChoice.JOIN_AI);

        assertEquals(CoopAllyDeployFilter.ShipScope.WHOLE_FLEET, reply.scope());
        assertEquals("", reply.flagshipHullId());
    }

    /** R5-2 M3: the fan-out that used to stop at the first mirror fleet. */
    @Test
    void everyMirrorFleetInRangeGetsItsOwnJoinTarget() {
        List<CoopAllyReinforceCoordinator.JoinTarget> targets =
                CoopAllyReinforceCoordinator.joinOfferTargets(List.of(
                        new CoopAllyReinforceCoordinator.JoinTarget("guest-a", 800f),
                        new CoopAllyReinforceCoordinator.JoinTarget("guest-b", 2100f),
                        new CoopAllyReinforceCoordinator.JoinTarget("guest-c", 3200f)),
                        3000);

        assertEquals(2, targets.size(), "guest-c is outside coop.allyJoinRange");
        assertEquals("guest-a", targets.get(0).playerId(), "nearest first");
        assertEquals("guest-b", targets.get(1).playerId());

        List<CoopAllyReinforceCoordinator.JoinTarget> deduped =
                CoopAllyReinforceCoordinator.joinOfferTargets(List.of(
                        new CoopAllyReinforceCoordinator.JoinTarget("guest-a", 2900f),
                        new CoopAllyReinforceCoordinator.JoinTarget("guest-a", 400f)),
                        3000);
        assertEquals(1, deduped.size(), "one invitation per guest");
        assertEquals(400f, deduped.get(0).distanceSu(), 0.001f);
    }

    /** R5-2 M3: an outstanding offer throttles its own player, never the next guest. */
    @Test
    void anOutstandingOfferThrottlesOnlyItsOwnPlayer() {
        CoopAllyReinforceCoordinator coord = new CoopAllyReinforceCoordinator();
        CoopAllyReinforceCoordinator.JoinOffer a = coord.createOffer(
                "host-player", "guest-a", "Host", "Pirates", 500f, 1000L);

        assertTrue(coord.hasOutstandingOfferFor("guest-a"));
        assertFalse(coord.hasOutstandingOfferFor("guest-b"),
                "the first guest's dialog must not gag the second one");
        assertNull(coord.consumeOutgoingOffer("guest-b", a.offerId()),
                "only the addressed guest can retire the offer");

        CoopAllyReinforceCoordinator.JoinOffer b = coord.createOffer(
                "host-player", "guest-b", "Host", "Pirates", 900f, 1000L);
        assertNotNull(coord.consumeOutgoingOffer("guest-a", a.offerId()));
        assertFalse(coord.hasOutstandingOfferFor("guest-a"));
        assertTrue(coord.hasOutstandingOfferFor("guest-b"));
        assertNotNull(coord.consumeOutgoingOffer("guest-b", b.offerId()));
    }

    /** R5-2 M3 wire compatibility: the recipient is a trailing field old peers never read. */
    @Test
    void anAddressedOfferRoundTripsAndAPreR5SixFieldBodyStillDecodes() {
        CoopAllyReinforceCoordinator coord = new CoopAllyReinforceCoordinator();
        CoopAllyReinforceCoordinator.JoinOffer offer = coord.createOffer(
                "host-1", "guest-a", "Captain Rex", "Pirate Armada", 1200f, 7L);

        assertTrue(CoopAllyReinforceCoordinator.encodeOffer(offer).endsWith("|guest-a"));
        assertEquals(offer, CoopAllyReinforceCoordinator.decodeOffer(
                CoopAllyReinforceCoordinator.encodeOffer(offer)));

        CoopAllyReinforceCoordinator.JoinOffer legacy = CoopAllyReinforceCoordinator.decodeOffer(
                "ally-offer-1-5|host-1|Captain Rex|Pirate Armada|1000|5");
        assertNotNull(legacy);
        assertEquals("", legacy.recipientPlayerId(), "a pre-R5 body is a broadcast invitation");
        assertEquals(1000, legacy.distanceSu());
    }

    @Test
    void dialogArbiterPrioritizesAllyJoinAboveChatAndTrade() {
        assertTrue(CoopDialogArbiter.RECONNECT.outranks(CoopDialogArbiter.ALLY_JOIN));
        assertTrue(CoopDialogArbiter.LOBBY.outranks(CoopDialogArbiter.ALLY_JOIN));
        assertTrue(CoopDialogArbiter.ALLY_JOIN.outranks(CoopDialogArbiter.CHAT));
        assertTrue(CoopDialogArbiter.ALLY_JOIN.outranks(CoopDialogArbiter.TRADE));
    }
}

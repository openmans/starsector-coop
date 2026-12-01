package coop.combat.live;

import org.junit.jupiter.api.Test;

import coop.combat.live.CoopCombatNetCodec.ShipStateSample;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The 0.4.4 "the shield disappears the moment it finishes unfolding" report, pinned at both ends:
 * the wire and the puppet.
 *
 * <p>The engine draws a shield as {@code (arc + 10) * unfoldFraction} and draws nothing when that
 * is {@code <= 0} ({@code com.fs.starfarer.combat.systems.void#render}). The unfold fraction is what
 * {@code ShieldAPI.setActiveArc} writes, so an arc of 0 means "no shield on screen". A fully
 * deployed 360-degree shield used to reach the client as 0, because the arc was angle-packed into
 * {@code [0, 360)} — 360 normalises to 0. Every vanilla hull with a 360-degree shield (paragon,
 * omen, apogee, astral, cobra, gargoyle, shrouded_eye) therefore drew its shield while unfolding and
 * lost it exactly at full deployment, which is the report verbatim.
 */
class CoopShieldPresentationTest {

    // ---- the wire: an arc is a magnitude, not a bearing -----------------------------------------

    @Test
    void aFullyDeployed360ShieldDoesNotArriveAsZero() {
        assertTrue(CoopCombatNetCodec.packArc16(360f) != 0,
                "360 degrees wrapped to 0 on the wire and the puppet drew no shield at all");
        assertEquals(360f, CoopCombatNetCodec.unpackArc16(CoopCombatNetCodec.packArc16(360f)), 0.01f);
    }

    @Test
    void everyVanillaShieldArcSurvivesTheWire() {
        float[] arcs = {0f, 30f, 90f, 120f, 150f, 160f, 180f, 210f, 270f, 300f, 359.9f, 360f};
        for (float arc : arcs) {
            float back = CoopCombatNetCodec.unpackArc16(CoopCombatNetCodec.packArc16(arc));
            assertEquals(arc, back, 0.01f, "arc " + arc + " did not survive the wire");
        }
    }

    @Test
    void aHighArcSurvivesAFullShipStateRoundTrip() {
        ShipStateLine line = new ShipStateLine(360f);
        List<String> chunks = CoopCombatNetCodec.encodeShipStateChunks(
                "b-arc", 1, List.of(line.sample()), CoopCombatNetCodec.DEFAULT_UDP_BODY_LIMIT);
        assertEquals(1, chunks.size());
        ShipStateSample decoded = CoopCombatNetCodec.decodeShipState(chunks.get(0)).ships().get(0);
        assertEquals(360f, decoded.shieldArc(), 0.01f,
                "a 360-degree shield must reach the client as 360, not as 0");
        assertEquals(120f, decoded.shieldFacing(), 0.01f);
    }

    // ---- the puppet: never write an arc that draws nothing ---------------------------------------

    @Test
    void aLiveStreamedArcIsAppliedAsIs() {
        assertEquals(180f, CoopShieldPresentation.arcToApply(180f, 90f, 180f), 0.01f);
        assertEquals(360f, CoopShieldPresentation.arcToApply(360f, 0f, 360f), 0.01f);
    }

    @Test
    void aStreamedZeroKeepsWhatThePuppetAlreadyDraws() {
        // A state frame that left the authority before the click: its shield is down, arc 0. The
        // puppet has already raised one locally, and it must not collapse to nothing for a round trip.
        assertEquals(150f, CoopShieldPresentation.arcToApply(0f, 150f, 150f), 0.01f);
        assertEquals(12f, CoopShieldPresentation.arcToApply(0f, 12f, 150f), 0.01f,
                "mid-unfold is a real arc and has to be kept");
    }

    @Test
    void aStreamedZeroOnAFreshRaiseFallsBackToTheHullArc() {
        assertEquals(120f, CoopShieldPresentation.arcToApply(0f, 0f, 120f), 0.01f);
        assertEquals(360f, CoopShieldPresentation.arcToApply(-5f, 0f, 360f), 0.01f,
                "a nonsensical negative arc is still not a reason to hide the shield");
    }

    @Test
    void aDeployedShieldAlwaysDrawsSomething() {
        float[] arcs = {30f, 90f, 150f, 180f, 270f, 300f, 360f};
        for (float arc : arcs) {
            float applied = CoopShieldPresentation.arcToApply(arc, 0f, arc);
            assertTrue(CoopShieldPresentation.drawsAnything(applied, arc),
                    "arc " + arc + " would draw nothing");
            assertEquals(1f, CoopShieldPresentation.unfoldFraction(applied, arc), 0.0001f);
        }
    }

    @Test
    void aHullWithoutAnArcNeverClaimsAFraction() {
        assertEquals(0f, CoopShieldPresentation.unfoldFraction(90f, 0f), 0.0001f);
        assertFalse(CoopShieldPresentation.drawsAnything(0f, 360f));
    }

    /** One minimal ship state sample, only the shield fields matter here. */
    private record ShipStateLine(float arc) {
        ShipStateSample sample() {
            return new ShipStateSample(7, 100f, 200f, 0f, 0f, 90f, 0f,
                    1000f, 1000f, 0.8f,
                    0f, 0f, 0f,
                    CoopCombatNetCodec.FLAG_SHIELD_ON, 120f, arc,
                    0, 0f, 0, 0f,
                    new int[0], new int[0], 0, 0);
        }
    }
}

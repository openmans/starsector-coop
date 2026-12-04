package coop.rewards;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9.4: the ordinary-loot split as arithmetic. The rule itself lives in {@link CoopRewardSplitter}
 * (rounded once, remainder to the partner); this pins the wiring around it - the policy names, the
 * payout of a two-player battle, the saturation of a sum, and the grant clamp.
 */
class CoopLootShareTest {

    @Test
    void equalSplitsEvenlyAndTheRemainderGoesToThePartner() {
        CoopLootShare.Share share = CoopLootShare.split(101L, 2, "equal");

        assertEquals(50L, share.fightingShare());
        assertEquals(51L, share.partnerShare(), "one credit of remainder, on the partner's side");
        assertEquals(101L, share.total(), "the two shares always add up to the loot exactly");
    }

    @Test
    void pilotKeepsLeavesEverythingWithTheFightingPlayer() {
        CoopLootShare.Share share = CoopLootShare.split(4_000L, 2, "pilot-keeps");

        assertEquals(4_000L, share.fightingShare());
        assertEquals(0L, share.partnerShare());
    }

    @Test
    void aSinglePlayerKeepsEverythingWhateverThePolicy() {
        assertEquals(0L, CoopLootShare.split(500L, 1, "equal").partnerShare(),
                "with nobody to share with there is no partner share");
    }

    @Test
    void nothingDestroyedMeansNothingOwed() {
        assertTrue(CoopLootShare.split(0L, 2, "equal").isZero());
        assertTrue(CoopLootShare.split(-50L, 2, "equal").isZero(), "a negative value is not loot");
    }

    @Test
    void threeWaySplitGivesEachPlayerAnEqualPart() {
        CoopLootShare.Share share = CoopLootShare.split(300L, 3, "equal");

        assertEquals(100L, share.fightingShare());
        assertEquals(200L, share.partnerShare(), "the rest is what the other two players are owed");
    }

    @Test
    void thePolicyStringIsNormalised() {
        assertEquals("equal", CoopLootShare.policyName(null));
        assertEquals("equal", CoopLootShare.policyName("  "));
        assertEquals("pilot-keeps", CoopLootShare.policyName(" pilot-keeps "));
        assertTrue(CoopLootShare.shares(null), "a blank policy is the equal default");
        assertTrue(CoopLootShare.shares("EQUAL"));
        assertFalse(CoopLootShare.shares("pilot-keeps"));
    }

    @Test
    void aSumOfHullValuesSaturatesInsteadOfWrapping() {
        assertEquals(0L, CoopLootShare.totalValue(List.of()));
        assertEquals(0L, CoopLootShare.totalValue(null));
        assertEquals(300L, CoopLootShare.totalValue(java.util.Arrays.asList(100L, null, 200L)),
                "an unpriceable hull contributes nothing");
        assertEquals(Long.MAX_VALUE,
                CoopLootShare.totalValue(List.of(Long.MAX_VALUE - 5L, 10L)),
                "a sum past the ceiling must not wrap negative and turn loot into a debt");
    }

    @Test
    void aGrantIsClampedToWhatTheWireCanCarry() {
        assertEquals(0, CoopLootShare.grantAmount(0L, 1_000));
        assertEquals(0, CoopLootShare.grantAmount(-5L, 1_000));
        assertEquals(400, CoopLootShare.grantAmount(400L, 1_000));
        assertEquals(1_000, CoopLootShare.grantAmount(4_000L, 1_000));
    }

    @Test
    void aTypicalBattlePricesTheSalvageValueOfTheHullsItDestroyed() {
        // Two enemy hulls at 30k and 12k of base value: 42k of loot, 21k each under equal.
        long loot = CoopLootShare.totalValue(List.of(30_000L, 12_000L));
        CoopLootShare.Share share = CoopLootShare.split(loot, 2, "equal");

        assertEquals(42_000L, loot);
        assertEquals(21_000L, share.partnerShare());
        assertEquals(21_000L, share.fightingShare());
    }
}

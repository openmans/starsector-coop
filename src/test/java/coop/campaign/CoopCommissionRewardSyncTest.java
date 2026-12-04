package coop.campaign;

import com.fs.starfarer.api.combat.ShipAPI;
import coop.combat.CoopBattleResult;
import coop.net.CoopMessages;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopCommissionRewardSyncTest {

    private static final CoopCommissionRewardSync.Commission COMMISSION =
            new CoopCommissionRewardSync.Commission("hegemony", 18_500, 500f);

    private final FakeWorld world = new FakeWorld();
    private final List<String> grants = new ArrayList<>();
    private final CoopCommissionRewardSync sync =
            new CoopCommissionRewardSync(world, (ledger, amount, reason) ->
                    grants.add(ledger + "|" + amount + "|" + reason));

    @Test
    void theStipendIsGrantedOncePerSettledMonth() {
        world.commission = COMMISSION;

        sync.onMonthEnd("session-a", 1_000L);
        sync.onMonthEnd("session-a", 1_000L);
        sync.onMonthEnd("session-a", 2_000L);

        assertEquals(List.of(
                "session-a-commission-salary-1000|18500|commission:salary:1000",
                "session-a-commission-salary-2000|18500|commission:salary:2000"), grants);
    }

    @Test
    void noCommissionMeansNoStipendAndNoBattleBounty() {
        world.commission = null;
        world.losses = List.of(ShipAPI.HullSize.CRUISER);

        sync.onMonthEnd("session-a", 1_000L);
        sync.onGuestBattleResult("session-a", "guest-1", battle("b1"));

        assertTrue(grants.isEmpty());
    }

    @Test
    void aMissingMonthTimestampIsNotPaid() {
        world.commission = COMMISSION;

        sync.onMonthEnd("session-a", 0L);

        assertTrue(grants.isEmpty(),
                "no dedup key means no at-most-once guarantee, so the stipend is not sent");
    }

    @Test
    void theBattleBountyUsesVanillaHullSizePointsAndDeduplicatesByBattleId() {
        world.commission = COMMISSION;
        world.losses = List.of(ShipAPI.HullSize.CRUISER, ShipAPI.HullSize.DESTROYER,
                ShipAPI.HullSize.CAPITAL_SHIP);

        sync.onGuestBattleResult("session-a", "guest-1", battle("battle-42"));
        sync.onGuestBattleResult("session-a", "guest-1", battle("battle-42"));

        assertEquals(1, grants.size(), "a re-delivered BATTLE_RESULT must never double-pay");
        String[] fields = grants.get(0).split("\\|", 3);
        assertEquals(5_000, Integer.parseInt(fields[1]), "3 + 2 + 5 hull-size points, 500 each");
        assertTrue(fields[0].startsWith("session-a-commission-battle-"), fields[0]);
        assertEquals("commission:battle:battle-42", fields[2]);
    }

    @Test
    void aFailedSendDoesNotMarkTheBattleAndRetriesWithTheSameLedgerId() {
        world.commission = COMMISSION;
        world.losses = List.of(ShipAPI.HullSize.FRIGATE);
        List<String> attempted = new ArrayList<>();
        List<String> sent = new ArrayList<>();
        CoopCommissionRewardSync retrying = new CoopCommissionRewardSync(world,
                (ledger, amount, reason) -> {
                    attempted.add(ledger);
                    if (attempted.size() == 1) {
                        throw new IllegalStateException("transport not ready");
                    }
                    sent.add(ledger + "|" + amount);
                });

        retrying.onGuestBattleResult("session-a", "guest-1", battle("battle-retry"));
        retrying.onGuestBattleResult("session-a", "guest-1", battle("battle-retry"));

        assertEquals(2, attempted.size());
        assertEquals(attempted.get(0), attempted.get(1),
                "the ledger id is derived from the battle id, so a retry cannot mint a second payment");
        assertEquals(List.of(attempted.get(1) + "|500"), sent);
    }

    @Test
    void emptyBattlesAndZeroRewardsSendNothing() {
        world.commission = COMMISSION;
        world.losses = List.of();

        sync.onGuestBattleResult("session-a", "guest-1", battle("battle-empty"));
        sync.onGuestBattleResult("session-a", "guest-1",
                new CoopBattleResult("", "guest-1", "WIN", 1, List.of(), List.of()));

        assertTrue(grants.isEmpty());
    }

    @Test
    void theGrantIsCappedAtTheWireMaximum() {
        world.commission = new CoopCommissionRewardSync.Commission("hegemony", 18_500,
                1_000_000_000f);
        world.losses = List.of(ShipAPI.HullSize.CAPITAL_SHIP);

        sync.onGuestBattleResult("session-a", "guest-1", battle("battle-huge"));

        String[] fields = grants.get(0).split("\\|", 3);
        assertEquals(CoopMessages.MAX_CREDITS_GRANT, Integer.parseInt(fields[1]));
    }

    private static CoopBattleResult battle(String id) {
        return new CoopBattleResult(id, "guest-1", "WIN", 3, List.of("fleet-1"), List.of());
    }

    private static final class FakeWorld implements CoopCommissionRewardSync.World {
        private CoopCommissionRewardSync.Commission commission;
        private List<ShipAPI.HullSize> losses = List.of();

        @Override
        public CoopCommissionRewardSync.Commission captureCommission() {
            return commission;
        }

        @Override
        public List<ShipAPI.HullSize> hostileLosses(
                CoopCommissionRewardSync.Commission ignored, CoopBattleResult result) {
            return losses;
        }
    }
}

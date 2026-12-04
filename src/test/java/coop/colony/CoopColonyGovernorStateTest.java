package coop.colony;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R10.1: the governor record is part of the absolute colony-management payload. */
class CoopColonyGovernorStateTest {

    private static CoopColonyManagement.State state(CoopColonyGovernance.Governor governor) {
        return new CoopColonyManagement.State("host:1", "market_eos", "host", true, false, false,
                false, List.of(), List.of(), CoopColonyManagement.AdminState.UNSET, "", governor);
    }

    @Test
    void theGovernorSurvivesTheWire() {
        CoopColonyGovernance.Governor governor =
                new CoopColonyGovernance.Governor("guest|1", "Артур", true);

        CoopColonyManagement.State decoded =
                CoopColonyManagement.decode(state(governor).encode());

        assertEquals(governor, decoded.governor());
    }

    @Test
    void anUnassignedColonyCarriesNoGovernorLine() {
        String encoded = state(CoopColonyGovernance.Governor.UNASSIGNED).encode();

        assertFalse(encoded.contains("\nG|"), encoded);
        assertEquals(CoopColonyGovernance.Governor.UNASSIGNED,
                CoopColonyManagement.decode(encoded).governor());
    }

    @Test
    void theGovernorIsPartOfTheContentAndItsStableFingerprint() {
        CoopColonyManagement.State host = state(
                new CoopColonyGovernance.Governor("host", "Host", false));
        CoopColonyManagement.State guest = state(
                new CoopColonyGovernance.Governor("guest", "Guest", false));

        assertNotEquals(host.contentHash(), guest.contentHash());
        assertNotEquals(host.stableContentFingerprint(), guest.stableContentFingerprint());
        assertFalse(host.sameStateAs(guest));
        assertFalse(host.conflictsWith(host.stableContentFingerprint()),
                "a state always agrees with its own fingerprint");
    }

    @Test
    void sharingIsPartOfTheState() {
        CoopColonyManagement.State unshared = state(
                new CoopColonyGovernance.Governor("host", "Host", false));
        CoopColonyManagement.State shared = state(
                new CoopColonyGovernance.Governor("host", "Host", true));

        assertNotEquals(unshared.stableContentFingerprint(), shared.stableContentFingerprint());
        assertTrue(shared.withGovernor(unshared.governor()).stableContentFingerprint()
                .equals(unshared.stableContentFingerprint()));
    }

    @Test
    void changingOnlyTheGovernorKeepsEverythingElse() {
        CoopColonyManagement.State original = state(
                new CoopColonyGovernance.Governor("host", "Host", false));

        CoopColonyManagement.State moved = original.withGovernor(
                new CoopColonyGovernance.Governor("guest", "Guest", true));

        assertEquals(original.marketId(), moved.marketId());
        assertEquals(original.reportId(), moved.reportId());
        assertEquals("guest", moved.governor().playerId());
        assertTrue(moved.governor().shared());
    }
}

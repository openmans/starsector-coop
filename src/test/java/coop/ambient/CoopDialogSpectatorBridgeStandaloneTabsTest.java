package coop.ambient;

import com.fs.starfarer.api.campaign.CoreUITabId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * R13, first live run: «Оснащение» and the fleet screen opened on the partner's machine.
 *
 * <p>The capture used to treat a standalone core tab as a capturable "view of the campaign", so
 * the partner received a {@code REFIT}/{@code FLEET}/{@code CARGO} frame and a mirror window
 * appeared for a screen that belongs to one player's own ships. Those tabs are LOCAL: no dialog, no
 * frame, nothing to show.
 */
class CoopDialogSpectatorBridgeStandaloneTabsTest {

    @Test
    void noStandaloneCoreTabIsCaptured() {
        assertNull(CoopDialogSpectatorBridge.capture(null, CoreUITabId.REFIT),
                "refit is the player's own fit and must not leave the machine");
        assertNull(CoopDialogSpectatorBridge.capture(null, CoreUITabId.FLEET),
                "the fleet screen is local");
        assertNull(CoopDialogSpectatorBridge.capture(null, CoreUITabId.CARGO),
                "cargo is local");
        assertNull(CoopDialogSpectatorBridge.capture(null, CoreUITabId.MAP),
                "the map is local");
        assertNull(CoopDialogSpectatorBridge.capture(null, null),
                "no dialog and no tab means nothing to capture");
    }
}

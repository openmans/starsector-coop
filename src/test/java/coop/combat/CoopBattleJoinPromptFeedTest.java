package coop.combat;

import coop.combat.CoopAllyReinforceCoordinator.JoinOffer;
import coop.combat.CoopAllyReinforceCoordinator.JoinReply;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13 (0.6.6): what the join prompt <em>says</em> when it refuses.
 *
 * <p><b>The defect this pins.</b> The prompt has always been able to refuse for range — the pill
 * turns into "[Подлети ближе]" — but only the frame scan spoke the reason. An invitation that
 * arrived on the wire (the fighting side's {@code ALLY_JOIN_OFFER}) was answered in the feed by
 * nothing at all: the player saw a pill he could not press, pressed it anyway, and got "вступить
 * нельзя - подлети ближе" with no distance and no place. "Nothing happened" and "you are 120 000 su
 * away" have to read differently.
 *
 * <p>No engine here on purpose: the offer path is decided entirely by the prompt and the option
 * store, both of which answer with a default when there is no sector, so the whole refusal is
 * testable as text.
 */
class CoopBattleJoinPromptFeedTest {

    private static final long T0 = 7_000L;

    private final RecordingChannel channel = new RecordingChannel();
    private final CoopBattleJoinPromptBridge bridge =
            new CoopBattleJoinPromptBridge(() -> T0, channel, playerId -> playerId);

    @Test
    void anInvitationIAmTooFarFromSaysWhyInTheFeed() {
        bridge.onOffer(new JoinOffer("ally-offer-far", "guest-a", "Артур", "hostile fleet",
                20_000, T0), T0);

        assertEquals(CoopBattleJoinPrompt.State.UNAVAILABLE, bridge.prompt().state());
        assertFalse(bridge.actionEnabled());
        assertTrue(channel.feed.stream().anyMatch(
                        line -> line.contains("подлети ближе") && line.contains("20000")),
                "the refusal must say how far: " + channel.feed);
    }

    @Test
    void anInvitationInsideTheRadiusSaysNothingAboutDistance() {
        bridge.onOffer(new JoinOffer("ally-offer-near", "guest-a", "Артур", "hostile fleet",
                700, T0), T0);

        assertEquals(CoopBattleJoinPrompt.State.OFFERED, bridge.prompt().state());
        assertTrue(bridge.actionEnabled());
        assertTrue(channel.feed.stream().noneMatch(line -> line.contains("подлети ближе")),
                channel.feed.toString());
    }

    private static final class RecordingChannel implements CoopBattleJoinPromptBridge.Channel {
        final List<String> feed = new ArrayList<>();

        @Override
        public boolean sendJoinReply(JoinReply reply) {
            return true;
        }

        @Override
        public void postFeed(String line, boolean important) {
            feed.add(line);
        }
    }
}

package coop.ui;

import coop.trade.CoopTradeSession;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cancelling from the UI: the bug R3a had to close is that a locally dismissed dialog used to leave
 * the partner with a live trade — the session cancelled here and the {@code ABORT} frame never left
 * this machine. These tests pin the frame, not just the local state.
 */
class CoopTradeDialogCloseTest {

    /** The dialog never settles anything itself; the session owns the bridge. */
    private static final class NoopBridge implements CoopTradeSession.TradeBridge {
        @Override
        public boolean prepare(String localPlayerId, String partnerId,
                               CoopTradeSession.Offer outgoing, CoopTradeSession.Offer incoming) {
            return true;
        }

        @Override
        public boolean commit(String localPlayerId, String partnerId,
                              CoopTradeSession.Offer outgoing, CoopTradeSession.Offer incoming) {
            return true;
        }

        @Override
        public void rollback() {
        }

        @Override
        public String failureReason() {
            return "";
        }
    }

    private static CoopTradeDialogPlugin plugin(CoopTradeSession session, List<String> sent,
                                                boolean[] closed) {
        return new CoopTradeDialogPlugin(session, "host", "Guest", sent::add, new NoopBridge(),
                () -> closed[0] = true);
    }

    @Test
    void closingTheDialogSendsAnAbortFrameToThePartner() {
        CoopTradeSession session = new CoopTradeSession("t-close", "host", "guest");
        List<String> sent = new ArrayList<>();
        boolean[] closed = {false};
        CoopTradeDialogPlugin plugin = plugin(session, sent, closed);

        plugin.close();

        assertEquals(CoopTradeSession.State.CANCELLED, session.state());
        assertEquals("dialog-closed", session.cancelReason());
        assertEquals(1, sent.size(), "the partner must be told, not left holding the trade");
        CoopTradeSession.WireFrame frame = CoopTradeSession.decodeOffer(sent.get(0));
        assertNotNull(frame);
        assertEquals(CoopTradeSession.ACTION_ABORT, frame.action());
        assertEquals("t-close", frame.tradeId());
        assertEquals("host", frame.playerId());
        assertEquals("dialog-closed", frame.reason());
        assertTrue(closed[0], "the dialog controller must be released");
    }

    @Test
    void closingAnAlreadyCommittedDialogSendsNothing() {
        CoopTradeSession session = new CoopTradeSession("t-done", "host", "guest");
        assertTrue(session.updateOffer("host", 1_000L, List.of(), List.of()));
        assertTrue(session.lock("host"));
        assertTrue(session.lock("guest"));
        CoopTradeSession.Settlement sink = (from, to, offer) -> true;
        assertTrue(session.confirm("host", sink));
        assertTrue(session.confirm("guest", sink));
        assertEquals(CoopTradeSession.State.COMMITTED, session.state());

        List<String> sent = new ArrayList<>();
        boolean[] closed = {false};
        CoopTradeDialogPlugin plugin = plugin(session, sent, closed);

        plugin.close();

        assertTrue(sent.isEmpty(), "a completed trade is not aborted by closing the window");
        assertEquals(CoopTradeSession.State.COMMITTED, session.state());
        assertTrue(closed[0]);
    }
}

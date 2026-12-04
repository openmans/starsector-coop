package coop.combat.live;

/**
 * R8.9: the pure decision behind one question - the guest's link is back, does it return to the
 * battle that is still running, or does it stay in the campaign?
 *
 * <p><b>Why this is a decision and not a handler.</b> The live-combat socket, the reconnect grace
 * and the puppet arena each already know how to rebuild themselves; the only part nobody could
 * state in one place was <em>when</em> they should. Every fact the answer needs is a boolean or an
 * id that the pump can read in one frame (the session role, the arena, the peer's battle, the
 * {@code COMBAT_INIT}), so it is stated here as a pure function and pinned by a unit test instead of
 * being spread across three handlers that each had half of it.
 *
 * <p><b>The rules, and why each one is there.</b>
 * <ul>
 *   <li><b>Not a guest, no reentry.</b> The host runs the battle in its own engine; there is nothing
 *       to rebuild. A role that is not a client never opens an arena, so it never returns to one.</li>
 *   <li><b>An arena already open is left alone.</b> A repeat {@code COMBAT_INIT} (a seat upgrade) is
 *       the normal way an arena learns about a late hull, and re-arming the launch on top of a live
 *       arena is how the client ended up deleting its own streamed ships.</li>
 *   <li><b>A client that is itself fighting is left alone.</b> Opening a second battle over a real
 *       one would throw the player out of the fight they are flying.</li>
 *   <li><b>An INIT naming the battle is the answer.</b> A seat means the plane the pilot had; no seat
 *       but {@code observer=true} means the authority could not give that hull back and the player
 *       watches, which is the honest outcome.</li>
 *   <li><b>Evidence of a battle, no INIT yet: wait.</b> {@code BATTLE_STATUS}/{@code BATTLE_BEGIN}
 *       prove the authority is still fighting and its INIT is on the way. A status that was already
 *       in flight when the socket died is exactly what a premature "stay in the campaign" would
 *       discard.</li>
 *   <li><b>Nothing left to return to: say so.</b> The arena was torn down by the drop and the peer
 *       reports no battle any more - or the wait ran out - so the campaign is the truthful place to
 *       be. The caller renders the feed line; this function only names the outcome.</li>
 * </ul>
 *
 * <p>Deliberately free of engine types, clocks and side effects, so the whole table is one test.
 */
public final class CoopBattleReentry {

    private CoopBattleReentry() {
    }

    /** What the pump should do with the armed reentry this frame. */
    public enum Action {
        /** Nothing to reenter, or already there: drop the armed state silently. */
        NONE,
        /** A battle is still running but its INIT has not landed yet: keep waiting. */
        WAIT_FOR_INIT,
        /** The INIT named a seat: the arena is rebuilt with the pilot's own ship. */
        REJOIN_AS_PILOT,
        /** The INIT named no seat (or an observer seat): the arena is rebuilt as a camera. */
        REJOIN_AS_OBSERVER,
        /** Nothing to return to within the wait: settle in the campaign and say so once. */
        GIVE_UP
    }

    /**
     * The frame's facts. {@code initForBattle} means a {@code COMBAT_INIT} for the battle this side
     * was in has been accepted; {@code initObserver} and {@code initSeatNetId} are that INIT's own
     * answer. {@code arenaLostToDrop} records that a link drop tore a live arena down, so "stay in
     * the campaign" is a loss the player should be told about rather than a quiet no-op.
     */
    public record Evidence(boolean guestRole, boolean arenaOpen, boolean ownBattleActive,
                           boolean peerBattleActive, boolean initForBattle, boolean initObserver,
                           int initSeatNetId, boolean arenaLostToDrop) {
    }

    public static Action decide(Evidence evidence, boolean waitExpired) {
        if (evidence == null || !evidence.guestRole()) {
            return Action.NONE;
        }
        if (evidence.arenaOpen() || evidence.ownBattleActive()) {
            return Action.NONE;
        }
        if (evidence.initForBattle()) {
            if (evidence.initObserver()) {
                return Action.REJOIN_AS_OBSERVER;
            }
            return evidence.initSeatNetId() > 0 ? Action.REJOIN_AS_PILOT : Action.WAIT_FOR_INIT;
        }
        if (evidence.peerBattleActive() || evidence.arenaLostToDrop()) {
            return waitExpired ? Action.GIVE_UP : Action.WAIT_FOR_INIT;
        }
        return Action.NONE;
    }

    /**
     * Whether the bounded wait is over. Pure so the timeout is stated once: an armed stamp of zero
     * is "not armed" rather than "armed at epoch", and a clock that moved backwards never expires a
     * wait early.
     */
    public static boolean waitExpired(long armedAtMillis, long nowMillis, long waitMillis) {
        if (armedAtMillis <= 0L) {
            return false;
        }
        if (nowMillis < armedAtMillis) {
            return false;
        }
        return nowMillis - armedAtMillis >= Math.max(0L, waitMillis);
    }
}

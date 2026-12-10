package coop.combat;

import coop.cell.CoopCellPolicy;
import coop.cell.CoopCellSnapshotCache;
import coop.combat.live.CoopCombatNetCodec;
import coop.net.CoopConnectionRole;
import coop.net.CoopMessages;
import coop.session.CoopPlayerInfo;
import coop.session.CoopSessionState;
import coop.testing.RecordingNetService;
import coop.time.CoopSharedPauseCoordinator;
import coop.util.CoopLog;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P9 for combat: the bridge keeps the identity of a running co-op battle as a byte body in
 * {@link CoopCellSnapshotCache} under {@link CoopCellPolicy.Kind#COMBAT_STATE}, so a player who
 * reconnects into that battle is handed an arena from the cache instead of waiting for a cold
 * {@code COMBAT_INIT} rebuild. The rules this pins:
 *
 * <ul>
 *   <li>the authority's frame writes the cell (first frame, then at most once per interval, and
 *       immediately when the identity changes);</li>
 *   <li>a fresh entry answers a late init by itself and logs
 *       {@code Coop combat cell: served late init from cache battle=…};</li>
 *   <li>an expired entry is the cold path - no init is sent;</li>
 *   <li>battle ids never see each other's state, and a stale room is never served across sessions;</li>
 *   <li>the body survives encode -> cache -> decode unchanged.</li>
 * </ul>
 */
class CoopBattleBridgeCombatCellTest {

    private static final long T0 = 7_000_000L;
    private static final String BATTLE = "session-a-17";
    private static final String OTHER_BATTLE = "session-a-18";
    private static final String GUEST = "guest-player";

    @Test
    void aLateInitIsAnsweredFromTheCachedCombatCell() {
        Fixture f = new Fixture();
        CoopLog.clearRecent();
        f.bridge.noteCombatInitSent(BATTLE, GUEST, true, T0);

        assertTrue(f.bridge.answerLateInitFromCache(BATTLE, GUEST, T0 + 1_000L),
                "a fresh combat cell must answer the late init without the authority");

        CoopMessages.Message message = f.service.lastOfType(CoopMessages.Type.COMBAT_INIT);
        CoopCombatNetCodec.CombatInit init =
                CoopCombatNetCodec.decodeInit(CoopMessages.parseBody(message));
        assertNotNull(init, "the served message must carry a decodable COMBAT_INIT");
        assertEquals(BATTLE, init.battleId());
        assertEquals(GUEST, init.partnerPlayerId(), "the init must be addressed to the player asking");
        assertFalse(init.observer(), "a player that had a seat is not demoted to a camera");
        assertEquals(f.session.sessionId(), message.sessionId(),
                "the frame must ride the live session id, not a remembered one");
        assertEquals(List.of(GUEST), f.service.sendToTargets, "a late init is unicast");
        assertTrue(CoopLog.recentLines(50).stream()
                        .anyMatch(line -> line.contains("Coop combat cell: served late init from cache battle="
                                + BATTLE)),
                "the served-from-cache edge is the line a post-mortem greps");
        assertFalse(f.bridge.answerLateInitFromCache(BATTLE, GUEST, T0 + 2_000L),
                "one head start per battle and client; the retry loop must not spam inits");
    }

    @Test
    void anExpiredCombatCellFallsBackToTheColdPath() {
        Fixture f = new Fixture();
        f.bridge.noteCombatInitSent(BATTLE, GUEST, true, T0);

        assertFalse(f.bridge.answerLateInitFromCache(BATTLE, GUEST,
                        T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L),
                "a battle whose snapshot has been ticking for longer than the TTL must not be served");
        assertTrue(f.service.sent.isEmpty(), "the cold path sends no COMBAT_INIT from the cache");
        assertNull(f.bridge.cachedCombatCell(BATTLE, GUEST,
                        T0 + CoopCellSnapshotCache.TTL_MILLIS + 1L),
                "an expired entry is dropped, not handed back");
    }

    @Test
    void battleIdsDoNotSeeEachOther() {
        Fixture f = new Fixture();
        f.bridge.noteCombatInitSent(BATTLE, GUEST, true, T0);
        f.bridge.noteCombatInitSent(OTHER_BATTLE, "guest-b", false, T0);

        assertEquals(BATTLE, f.bridge.cachedCombatCell(BATTLE, GUEST, T0).battleId());
        assertEquals(OTHER_BATTLE,
                f.bridge.cachedCombatCell(OTHER_BATTLE, "guest-b", T0).battleId());
        assertNull(f.bridge.cachedCombatCell(BATTLE, "guest-b", T0),
                "a guest of another battle is not this battle's late init");

        assertTrue(f.bridge.answerLateInitFromCache(BATTLE, GUEST, T0 + 100L));
        assertTrue(f.bridge.answerLateInitFromCache(OTHER_BATTLE, "guest-b", T0 + 100L));

        List<CoopMessages.Message> inits = f.service.sent.stream()
                .filter(message -> message.type() == CoopMessages.Type.COMBAT_INIT)
                .toList();
        assertEquals(2, inits.size());
        assertEquals(BATTLE,
                CoopCombatNetCodec.decodeInit(CoopMessages.parseBody(inits.get(0))).battleId());
        assertEquals(OTHER_BATTLE,
                CoopCombatNetCodec.decodeInit(CoopMessages.parseBody(inits.get(1))).battleId());
        assertFalse(f.bridge.answerLateInitFromCache(BATTLE, "guest-c", T0 + 200L),
                "a third player has no cached cell in either battle");
    }

    @Test
    void theCombatBodyRoundTripsThroughTheCache() {
        Fixture f = new Fixture();
        CoopCombatCellState state = new CoopCombatCellState(
                BATTLE, f.session.sessionId(), f.session.localPlayerId(), GUEST, true);

        f.cache.putBytes(CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, GUEST, state.encode(), 1, T0);
        byte[] stored = f.cache.getBytes(CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, GUEST, T0);

        assertNotNull(stored);
        assertEquals(state, CoopCombatCellState.decode(stored),
                "the cached bytes must decode back to the same battle identity");
        assertEquals(state, f.bridge.cachedCombatCell(BATTLE, GUEST, T0));
    }

    @Test
    void theAuthorityFrameRefreshesTheCellAndAStateChangeStoresImmediately() {
        Fixture f = new Fixture();

        f.bridge.maybeCacheCombatCell(BATTLE, GUEST, T0);

        CoopCellSnapshotCache.Entry first = f.cache.get(
                CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, GUEST, T0);
        assertNotNull(first, "the first authority frame writes the cell");
        CoopCombatCellState state = CoopCombatCellState.decode(first.bytes());
        assertEquals(BATTLE, state.battleId());
        assertEquals(f.session.sessionId(), state.room());
        assertEquals(f.session.localPlayerId(), state.hostMemberId());
        assertEquals(GUEST, state.guestMemberId());
        assertTrue(state.seat());

        f.bridge.maybeCacheCombatCell(BATTLE, GUEST, T0 + 500L);
        assertEquals(T0, f.cache.get(CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, GUEST,
                        T0 + 500L).atMillis(),
                "inside the interval the cell is not rewritten");

        f.bridge.maybeCacheCombatCell(BATTLE, GUEST, T0 + 1_000L);
        assertEquals(T0 + 1_000L, f.cache.get(CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, GUEST,
                        T0 + 1_000L).atMillis(),
                "the interval keeps the timestamp fresh, so a live battle never expires");

        f.bridge.maybeCacheCombatCell(BATTLE, "guest-b", T0 + 1_100L);
        assertNotNull(f.cache.get(CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, "guest-b", T0 + 1_100L),
                "a new participant is a state change and must be stored immediately");
    }

    @Test
    void aForeignRoomIsNeverServed() {
        Fixture f = new Fixture();
        CoopCombatCellState stale = new CoopCombatCellState(
                BATTLE, "some-old-session", f.session.localPlayerId(), GUEST, true);
        f.cache.putBytes(CoopCellPolicy.Kind.COMBAT_STATE, BATTLE, GUEST, stale.encode(), 1, T0);

        assertFalse(f.bridge.answerLateInitFromCache(BATTLE, GUEST, T0 + 100L),
                "a cell remembered from another session must not open an arena in this one");
        assertTrue(f.service.sent.isEmpty());
    }

    /** The bridge, its service and its cache, in the shape the production pump builds them. */
    private static final class Fixture {
        private final RecordingNetService service = new RecordingNetService(CoopConnectionRole.HOST);
        private final CoopSessionState session;
        private final CoopCellSnapshotCache cache = new CoopCellSnapshotCache();
        private final CoopBattleBridge bridge;

        private Fixture() {
            session = new CoopSessionState(sequencedIds("lobby-a", "host-player", "session-a"));
            session.startHost("Host");
            session.hostAcceptGuest(new CoopPlayerInfo(GUEST, "Guest"));
            session.hostAcceptHandshake();
            session.recordSeedLock(1234L, "seed", "fingerprint");
            bridge = new CoopBattleBridge(service, session, () -> T0,
                    new CoopSharedPauseCoordinator(), cache);
        }

        private static Supplier<String> sequencedIds(String... ids) {
            Iterator<String> iterator = List.of(ids).iterator();
            return () -> iterator.hasNext() ? iterator.next() : "extra-id";
        }
    }
}

package coop.trade;

import coop.campaign.CoopDelimited;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Direct player-to-player atomic trade state machine (Item 5, extended by R3a):
 * {@code OPEN -> LOCKED -> READY -> COMMITTED / CANCELLED}.
 *
 * <p>Supports credits, cargo stacks (commodity id + quantity) and fleet ships. Any modification by
 * either player automatically unlocks both sides so neither player can bait-and-switch an offer after
 * the partner locks.
 *
 * <p><b>Two-phase settlement (R3a).</b> Both clients run their own engine, so a trade used to be
 * confirmed independently on each machine and a local refusal could leave one side committed while
 * the other cancelled. The session therefore never applies anything on {@code CONFIRM} alone:
 *
 * <ol>
 *   <li>{@link #localConfirm}/{@link #onRemote} — phase 1: each side states it wants the locked
 *       offer.</li>
 *   <li>Once both confirmed, each client runs {@link TradeBridge#prepare} against its <em>own</em>
 *       fleet: it proves it owns every ship and has every credit and stack it is giving away, and that
 *       every ship it is about to receive can be rebuilt here. Nothing is mutated. A pass is broadcast
 *       as {@code READY}; a failure is broadcast as {@code ABORT} with a reason, <em>before anything
 *       has been touched</em>.</li>
 *   <li>{@code State#READY} — both sides validated. Each client then applies its own half
 *       ({@link TradeBridge#commit}) and announces {@code COMMITTED}. A commit that fails rolls its
 *       own journal back and broadcasts {@code ABORT}.</li>
 *   <li>{@code State#COMMITTED} — both sides report applied. An {@code ABORT} that arrives after a
 *       local commit rolls that commit back ({@link TradeBridge#rollback}) and cancels.</li>
 * </ol>
 *
 * <p>Because every ship, credit and stack is validated by its owner before either side mutates
 * anything, one bad ship refuses the whole trade on both machines — no partial credit or cargo
 * transfer either.
 *
 * <p><b>A lost frame cannot split the trade (0.4.6).</b> The phase frames ride the session's reliable
 * stream, but the transport drops whole queues on reconnect and its cap can evict a queued message, so
 * a CONFIRM, READY, COMMITTED or ABORT produced in the wrong instant is never written. Two rules make
 * that survivable without any durable storage:
 *
 * <ul>
 *   <li><b>Repeat until acknowledged.</b> {@link #unacknowledgedPhaseFrame} names the one phase this
 *       side still owes the partner; the pump re-sends it on a timer, and the partner's own phase frame
 *       (or the {@link #ACTION_ACK} that answers a COMMITTED) retires it. A {@code COMMITTED} is
 *       answered with an {@code ACK} because the applying side otherwise has no way to learn whether
 *       its half was seen — without that, a dropped COMMITTED leaves the other client applied but
 *       stuck in READY, and the two machines disagree about a finished trade forever.</li>
 *   <li><b>Both sides must hold the same offers.</b> Every phase frame carries an
 *       {@link #offersDigest() digest} of <em>both</em> offers; a client whose copy of the partner's
 *       offer disagrees — the one frame that can go missing while both fleets keep changing —
 *       refuses with {@code offer-mismatch} <em>before</em> anything is applied, instead of shipping
 *       the goods it thinks were promised while the partner ships different ones.</li>
 * </ul>
 *
 * <p>The session is engine-free: {@link TradeBridge} is the only seam that touches a fleet, which is
 * what lets the whole handshake be unit-tested with two sessions wired to each other.
 */
public final class CoopTradeSession {

    /** Upper bound on how many ships one side may put into a single trade. */
    public static final int MAX_TRANSFER_SHIPS = 8;

    /** Wire actions carried in the {@code T|...} header of a {@code TRADE_SYNC} body. */
    public static final String ACTION_OPEN = "OPEN";
    public static final String ACTION_OFFER = "OFFER";
    public static final String ACTION_LOCK = "LOCK";
    public static final String ACTION_UNLOCK = "UNLOCK";
    /** Phase 1: "I confirm the locked offer." */
    public static final String ACTION_CONFIRM = "CONFIRM";
    /** Phase 2a: "my local half validated; nothing applied yet." */
    public static final String ACTION_READY = "READY";
    /** Phase 2b: "I applied my half." */
    public static final String ACTION_COMMITTED = "COMMITTED";
    /** Any phase: "the trade is off" — carries the reason in an {@code R|} line. */
    public static final String ACTION_ABORT = "ABORT";
    /** Pre-R3a name for {@link #ACTION_ABORT}; still accepted on the wire. */
    public static final String ACTION_CANCEL = "CANCEL";
    /**
     * "I applied my half and I have your {@code COMMITTED}." The only frame whose sole job is to stop
     * the partner repeating itself; old peers ignore it like any unknown action.
     */
    public static final String ACTION_ACK = "ACK";

    /**
     * How many times one unacknowledged phase frame may be repeated before this client stops trying.
     * At the pump's cadence this is about half a minute of a partner that is not answering, after
     * which the trade is settled (or cancelled) locally and the wire is quiet again.
     */
    public static final int MAX_PHASE_REPEATS = 20;

    public enum State {
        OPEN,
        LOCKED,
        /** Both sides confirmed and both local validations passed; commits are on the wire. */
        READY,
        COMMITTED,
        CANCELLED
    }

    public record CargoItem(String commodityId, int quantity) {
        public CargoItem {
            commodityId = commodityId == null ? "" : commodityId.trim();
            quantity = Math.max(0, quantity);
        }
    }

    /**
     * One ship leaving one player's fleet.
     *
     * <p>{@code memberId} is the identity its owner uses; the remaining fields are the descriptor the
     * <em>receiver</em> needs, because it has no such member in its own game and must rebuild the hull
     * from its own spec store. {@link #referenceOnly(String)} is the pre-R3a shape (id only), and
     * {@link CoopTradeTransfer} refuses it on the receiving side: a peer that cannot describe a ship
     * cannot hand one over safely.
     */
    public record ShipTransfer(String memberId, String variantId, String hullId,
                               String shipName, float hullFraction, float cr) {

        public ShipTransfer {
            memberId = memberId == null ? "" : memberId.trim();
            variantId = variantId == null ? "" : variantId.trim();
            hullId = hullId == null ? "" : hullId.trim();
            shipName = shipName == null ? "" : shipName.trim();
            hullFraction = clampFraction(hullFraction);
            cr = clampFraction(cr);
        }

        /** An id without a descriptor: enough to name a ship, not enough to rebuild one. */
        public static ShipTransfer referenceOnly(String memberId) {
            return new ShipTransfer(memberId, "", "", "", 1f, 1f);
        }

        /** True when the receiver could rebuild this hull on its own machine. */
        public boolean hasDescriptor() {
            return !variantId.isEmpty() || !hullId.isEmpty();
        }

        private static float clampFraction(float value) {
            if (Float.isNaN(value) || Float.isInfinite(value)) {
                return 1f;
            }
            return Math.max(0f, Math.min(1f, value));
        }
    }

    public record Offer(long credits, List<CargoItem> cargo, List<String> shipMemberIds,
                        List<ShipTransfer> ships, boolean locked, boolean confirmed) {
        public static final Offer EMPTY = new Offer(0L, List.of(), List.of(), false, false);

        public Offer {
            credits = Math.max(0L, credits);
            cargo = cargo == null ? List.of() : List.copyOf(cargo);
            List<String> ids = shipMemberIds == null ? List.of() : List.copyOf(shipMemberIds);
            List<ShipTransfer> detailed = ships == null ? List.of() : List.copyOf(ships);
            if (!detailed.isEmpty()) {
                // A captured ship list is the authority: its ids are what the sender actually means.
                ids = detailed.stream().map(ShipTransfer::memberId).toList();
            } else {
                detailed = ids.stream().map(ShipTransfer::referenceOnly).toList();
            }
            shipMemberIds = ids;
            ships = detailed;
        }

        /** Pre-R3a shape: ships as bare member ids. Descriptors are filled in on the wire. */
        public Offer(long credits, List<CargoItem> cargo, List<String> shipMemberIds,
                     boolean locked, boolean confirmed) {
            this(credits, cargo, shipMemberIds, List.of(), locked, confirmed);
        }

        public Offer unlocked() {
            return new Offer(credits, cargo, shipMemberIds, ships, false, false);
        }

        public Offer withLocked(boolean value) {
            return new Offer(credits, cargo, shipMemberIds, ships, value, value && confirmed);
        }

        public Offer withConfirmed(boolean value) {
            return new Offer(credits, cargo, shipMemberIds, ships, locked || value, value);
        }

        /** True when this side is giving nothing away. */
        public boolean isEmpty() {
            if (credits > 0L || !ships.isEmpty()) {
                return false;
            }
            for (CargoItem item : cargo) {
                if (item.quantity() > 0 && !item.commodityId().isEmpty()) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Single-phase settlement seam, kept for the pre-R3a contract and its unit tests. */
    public interface Settlement {
        boolean transfer(String fromPlayerId, String toPlayerId, Offer offer);
    }

    /**
     * Two-phase engine seam: {@link #prepare} proves the local half can be applied without touching
     * anything, {@link #commit} applies it, {@link #rollback} undoes a commit the partner could not
     * match.
     */
    public interface TradeBridge {
        /** Validate everything this client would change. Must not mutate. */
        boolean prepare(String localPlayerId, String partnerId, Offer outgoing, Offer incoming);

        /** Apply the local half; on failure it must leave nothing behind. */
        boolean commit(String localPlayerId, String partnerId, Offer outgoing, Offer incoming);

        /** Undo the last successful {@link #commit}, best effort. */
        void rollback();

        /** Why the last {@link #prepare}/{@link #commit} refused, for the log and the ABORT frame. */
        String failureReason();
    }

    private final String tradeId;
    private final String initiatorId;
    private final String partnerId;
    private final Map<String, Offer> offers = new LinkedHashMap<>();
    private final Map<String, Boolean> ready = new LinkedHashMap<>();
    private final Map<String, Boolean> applied = new LinkedHashMap<>();
    private State state = State.OPEN;
    private String cancelReason = "";
    private long revision = 1L;
    /** True once this client has run its own {@link TradeBridge#prepare} successfully. */
    private boolean localPrepared;
    /** True while this client's ABORT has not been echoed by the partner. */
    private boolean abortFramePending;
    /** True once the partner answered our COMMITTED with {@link #ACTION_ACK}. */
    private boolean partnerAckedCommit;
    /** Repeats already spent on the frame {@link #unacknowledgedPhaseFrame} is currently naming. */
    private String repeatedPhaseAction = "";
    private int phaseRepeats;

    public CoopTradeSession(String tradeId, String initiatorId, String partnerId) {
        this.tradeId = requireNonBlank(tradeId, "tradeId");
        this.initiatorId = requireNonBlank(initiatorId, "initiatorId");
        this.partnerId = requireNonBlank(partnerId, "partnerId");
        if (this.initiatorId.equals(this.partnerId)) {
            throw new IllegalArgumentException("Cannot trade with self");
        }
        offers.put(this.initiatorId, Offer.EMPTY);
        offers.put(this.partnerId, Offer.EMPTY);
        ready.put(this.initiatorId, false);
        ready.put(this.partnerId, false);
        applied.put(this.initiatorId, false);
        applied.put(this.partnerId, false);
    }

    public String tradeId() {
        return tradeId;
    }

    public String initiatorId() {
        return initiatorId;
    }

    public String partnerId() {
        return partnerId;
    }

    public synchronized State state() {
        return state;
    }

    /** Monotonic change counter incremented on every offer/lock/unlock/confirm/phase update. */
    public synchronized long revision() {
        return revision;
    }

    public synchronized String cancelReason() {
        return cancelReason;
    }

    public synchronized Offer offerOf(String playerId) {
        Offer o = offers.get(playerId);
        return o == null ? Offer.EMPTY : o;
    }

    public String otherPlayerId(String playerId) {
        return otherOf(playerId);
    }

    /** True when at least one side has offered credits, commodities, or ships. */
    public synchronized boolean hasAnythingOffered() {
        return !isOfferEmpty(offers.get(initiatorId)) || !isOfferEmpty(offers.get(partnerId));
    }

    private static boolean isOfferEmpty(Offer o) {
        return o == null || o.isEmpty();
    }

    /** True when this player has already passed validation for its half of the trade. */
    public synchronized boolean isReady(String playerId) {
        return Boolean.TRUE.equals(ready.get(playerId));
    }

    /** True when this player has applied its half of the trade. */
    public synchronized boolean isApplied(String playerId) {
        return Boolean.TRUE.equals(applied.get(playerId));
    }

    /**
     * True once the offers are no longer editable: both sides confirmed, or a side has validated or
     * applied. Editing after a validation would silently invalidate what the partner already proved.
     */
    public synchronized boolean frozen() {
        return bothConfirmed() || anyReady() || anyApplied();
    }

    /** Updates one player's offer and unlocks both sides to prevent bait-and-switch. */
    public synchronized boolean updateOffer(String playerId, long credits,
                                            List<CargoItem> cargo, List<String> shipMemberIds) {
        return updateOfferDetailed(playerId, credits, cargo,
                shipMemberIds == null || shipMemberIds.isEmpty()
                        ? List.of()
                        : shipMemberIds.stream().map(ShipTransfer::referenceOnly).toList());
    }

    /** Updates one player's offer with full ship descriptors (the R3a path). */
    public synchronized boolean updateOfferDetailed(String playerId, long credits,
                                                    List<CargoItem> cargo,
                                                    List<ShipTransfer> ships) {
        if (!isParticipant(playerId) || state == State.COMMITTED || state == State.CANCELLED
                || frozen()) {
            return false;
        }
        List<ShipTransfer> capped = ships == null ? List.of() : List.copyOf(ships);
        offers.put(playerId, new Offer(credits, cargo, List.of(), capped, false, false));
        String other = otherOf(playerId);
        offers.put(other, offers.get(other).unlocked());
        resetPhases();
        state = State.OPEN;
        revision++;
        return true;
    }

    /** Locks a player's current offer; once both lock, state advances to {@link State#LOCKED}. */
    public synchronized boolean lock(String playerId) {
        if (!isParticipant(playerId) || state == State.COMMITTED || state == State.CANCELLED
                || frozen()) {
            return false;
        }
        offers.put(playerId, offers.get(playerId).withLocked(true));
        if (bothLocked()) {
            state = State.LOCKED;
        }
        revision++;
        return true;
    }

    /**
     * Unlocks a player's offer before commit so they can keep editing; also clears any pending
     * confirmations and returns the session to {@link State#OPEN}.
     */
    public synchronized boolean unlock(String playerId) {
        if (!isParticipant(playerId) || state == State.COMMITTED || state == State.CANCELLED
                || frozen()) {
            return false;
        }
        offers.put(playerId, offers.get(playerId).unlocked());
        String other = otherOf(playerId);
        Offer otherOffer = offers.get(other);
        if (otherOffer.confirmed()) {
            offers.put(other, new Offer(otherOffer.credits(), otherOffer.cargo(),
                    otherOffer.shipMemberIds(), otherOffer.ships(), otherOffer.locked(), false));
        }
        resetPhases();
        state = State.OPEN;
        revision++;
        return true;
    }

    // ---- Two-phase protocol (R3a) --------------------------------------------------------------

    /**
     * Local player pressed confirm. Returns the frames to send to the partner: always the
     * {@code CONFIRM}, plus whatever {@link #advance} decides — never an applied trade on its own.
     */
    public synchronized List<String> localConfirm(String playerId, TradeBridge bridge) {
        Objects.requireNonNull(bridge, "bridge");
        if (!isParticipant(playerId) || state != State.LOCKED || frozen()) {
            return List.of();
        }
        if (!offers.get(playerId).confirmed()) {
            offers.put(playerId, offers.get(playerId).withConfirmed(true));
            revision++;
        }
        List<String> out = new ArrayList<>();
        out.add(encodeOffer(tradeId, playerId, ACTION_CONFIRM, offers.get(playerId), offersDigest()));
        out.addAll(advance(playerId, bridge));
        return out;
    }

    /**
     * Handles one inbound frame and returns the frames this client must send back.
     *
     * @param remoteId the partner's player id (callers filter a frame from the local id already)
     * @param reason   the {@code R|} line, only meaningful for {@link #ACTION_ABORT}
     */
    public synchronized List<String> onRemote(String remoteId, String action, String reason,
                                              Offer offer, TradeBridge bridge) {
        return onRemote(remoteId, action, reason, offer, "", bridge);
    }

    /**
     * {@link #onRemote(String, String, String, Offer, TradeBridge)} with the partner's offer digest.
     *
     * <p>A non-empty digest that disagrees with {@link #offersDigest()} means the two clients are
     * looking at different deals — a lost OFFER frame, a dropped cap eviction — and the only safe
     * answer is to refuse: the partner is told {@code offer-mismatch} and neither side applies
     * anything. An empty digest (a pre-0.4.6 peer) skips the check, exactly as an absent {@code R|}
     * line is skipped.
     */
    public synchronized List<String> onRemote(String remoteId, String action, String reason,
                                              Offer offer, String pairDigest, TradeBridge bridge) {
        Objects.requireNonNull(bridge, "bridge");
        if (!isParticipant(remoteId)) {
            return List.of();
        }
        String local = otherOf(remoteId);
        if (ACTION_ABORT.equals(action) || ACTION_CANCEL.equals(action)) {
            return abortFromRemote(remoteId, bridge, reason);
        }
        if (ACTION_ACK.equals(action)) {
            // Acked COMMITTED: the partner has our half and its own. Handled before the state gate
            // below, because the ACK is only ever meaningful on a side that is already COMMITTED.
            partnerAckedCommit = true;
            repeatedPhaseAction = "";
            phaseRepeats = 0;
            return List.of();
        }
        if (state == State.COMMITTED || state == State.CANCELLED) {
            return List.of();
        }
        if (!pairDigest.isEmpty() && requiresMatchingOffers(action)
                && !pairDigest.equals(offersDigest())) {
            return abortLocal(local, "offer-mismatch", "partner-offers-differ");
        }
        Offer inbound = offer == null ? Offer.EMPTY : offer;
        switch (action) {
            case ACTION_OFFER -> updateOfferDetailed(remoteId, inbound.credits(), inbound.cargo(),
                    inbound.ships());
            case ACTION_LOCK -> lock(remoteId);
            case ACTION_UNLOCK -> unlock(remoteId);
            case ACTION_CONFIRM -> {
                if (!offers.get(remoteId).confirmed()) {
                    offers.put(remoteId, offers.get(remoteId).withConfirmed(true));
                    revision++;
                }
                return advance(local, bridge);
            }
            case ACTION_READY -> {
                markReady(remoteId);
                return advance(local, bridge);
            }
            case ACTION_COMMITTED -> {
                markApplied(remoteId);
                // Defensive: if the partner's COMMITTED is the first thing that tells us it applied
                // (a reordered or replayed frame), a side that is ready but not yet applied must still
                // commit rather than sit in READY forever.
                List<String> out = new ArrayList<>(advance(local, bridge));
                if (state == State.COMMITTED) {
                    // Tells the partner its COMMITTED landed, so it can stop repeating it. One ACK
                    // per received COMMITTED is harmless: the repeat loop stops at the first one.
                    out.add(encodeOffer(tradeId, local, ACTION_ACK, offers.get(local)));
                }
                return out;
            }
            case ACTION_OPEN -> {
                // The session already exists; there is nothing else an OPEN carries.
            }
            default -> {
                return List.of();
            }
        }
        return List.of();
    }

    /** True for the actions whose payload must match this client's copy of both offers. */
    private static boolean requiresMatchingOffers(String action) {
        return ACTION_CONFIRM.equals(action) || ACTION_READY.equals(action)
                || ACTION_COMMITTED.equals(action);
    }

    /**
     * Local player closed the dialog / pressed cancel: off the trade, tell the partner.
     *
     * <p>If this client had already applied its half (cancel pressed in the window between its own
     * commit and the partner's acknowledgement), that half is rolled back first — otherwise closing
     * the window would silently keep the goods on one side of a trade that reports as cancelled.
     */
    public synchronized List<String> localAbort(String playerId, TradeBridge bridge, String reason) {
        if (!isParticipant(playerId) || state == State.COMMITTED || state == State.CANCELLED) {
            return List.of();
        }
        if (bridge != null && Boolean.TRUE.equals(applied.get(playerId))) {
            try {
                bridge.rollback();
            } catch (RuntimeException | LinkageError ignored) {
                // Best effort, exactly like the remote abort path.
            }
        }
        abortFramePending = true;
        partnerAckedCommit = false;
        cancel(reason);
        return List.of(encodeAbort(tradeId, playerId, cancelReason()));
    }

    /**
     * The partner aborted. If this client had already applied its half (the partner's commit or its
     * acknowledgement failed), the bridge rolls that half back before the session cancels, so neither
     * side is left holding half a trade.
     *
     * <p>Returns the ABORT this client echoes back: the partner repeats an unacknowledged abort, and
     * its echo is how this side says "seen, stop repeating". An abort that arrives for a trade this
     * client already closed is not echoed again, so the two machines cannot chirp at each other.
     */
    public synchronized List<String> abortFromRemote(String remoteId, TradeBridge bridge, String reason) {
        abortFramePending = false;
        partnerAckedCommit = false;
        if (!isParticipant(remoteId) || state == State.CANCELLED || state == State.COMMITTED) {
            return List.of();
        }
        String local = otherOf(remoteId);
        if (Boolean.TRUE.equals(applied.get(local))) {
            try {
                bridge.rollback();
            } catch (RuntimeException | LinkageError ignored) {
                // Rollback is best effort: the cancel below is what the partner will see either way.
            }
        }
        cancel(reason == null || reason.isBlank() ? "partner-aborted" : reason);
        return List.of(encodeAbort(tradeId, local, cancelReason()));
    }

    /** Marks {@code playerId} ready; flips the session to {@link State#READY} when both are. */
    public synchronized boolean markReady(String playerId) {
        if (!isParticipant(playerId) || Boolean.TRUE.equals(ready.get(playerId))) {
            return false;
        }
        ready.put(playerId, true);
        if (bothReady() && state == State.LOCKED) {
            state = State.READY;
        }
        revision++;
        return true;
    }

    /** Marks {@code playerId} applied; flips the session to {@link State#COMMITTED} when both are. */
    public synchronized boolean markApplied(String playerId) {
        if (!isParticipant(playerId) || Boolean.TRUE.equals(applied.get(playerId))) {
            return false;
        }
        applied.put(playerId, true);
        if (bothApplied()) {
            state = State.COMMITTED;
        }
        revision++;
        return true;
    }

    /**
     * The one phase frame this client still owes the partner, or {@code null} when everything this
     * side has said has been acknowledged.
     *
     * <p>This is the lost-frame half of the two-phase protocol. The phase frames ride the reliable
     * stream, but the stream only carries what is still queued when it writes: a reconnect drops the
     * whole queue, the outbound cap can evict a message, and a frame produced as the link dies is
     * never written at all. Any of those leaves one side waiting for a phase the other never saw. The
     * pump calls this on a timer and re-sends whatever comes back; the partner's own phase frame, its
     * abort echo, or its {@code ACK} retires it.
     *
     * <p>Repeat budget ({@link #MAX_PHASE_REPEATS}) is per frame kind: a trade that moved to the next
     * phase gets a fresh budget, and a partner that has been gone for half a minute does not keep the
     * wire busy.
     */
    public synchronized String unacknowledgedPhaseFrame(String localPlayerId) {
        if (!isParticipant(localPlayerId)) {
            return null;
        }
        String other = otherOf(localPlayerId);
        Offer mine = offers.get(localPlayerId);
        Offer theirs = offers.get(other);
        String frame;
        if (state == State.CANCELLED) {
            frame = abortFramePending ? encodeAbort(tradeId, localPlayerId, cancelReason) : null;
        } else if (state == State.COMMITTED) {
            frame = partnerAckedCommit ? null
                    : encodeOffer(tradeId, localPlayerId, ACTION_COMMITTED, mine, offersDigest());
        } else if (mine.locked() && !theirs.locked()) {
            // A lost LOCK leaves the partner in OPEN: it can neither confirm nor tell this side why.
            frame = encodeOffer(tradeId, localPlayerId, ACTION_LOCK, mine, offersDigest());
        } else if (state == State.LOCKED && mine.confirmed() && !theirs.confirmed()) {
            frame = encodeOffer(tradeId, localPlayerId, ACTION_CONFIRM, mine, offersDigest());
        } else if (mine.locked() && !mine.confirmed()) {
            // Our own LOCK is the last thing the partner needed before it could confirm. Repeating it
            // is the only way a dropped LOCK recovers: the side that is still in OPEN cannot ask for
            // the missing frame, because it does not know one exists.
            frame = encodeOffer(tradeId, localPlayerId, ACTION_LOCK, mine, offersDigest());
        } else if (localPrepared && !Boolean.TRUE.equals(applied.get(other))) {
            // The partner cannot apply until it has seen this side's READY (that is the gate in
            // {@link #advance}), so it is repeated until the partner's own COMMITTED proves it did.
            // Repeating it only until "the partner is ready" would stop one frame too early: the
            // partner can know we are ready and still have missed the frame that says so.
            frame = encodeOffer(tradeId, localPlayerId, ACTION_READY, mine, offersDigest());
        } else if (Boolean.TRUE.equals(applied.get(localPlayerId))
                && !Boolean.TRUE.equals(applied.get(other))) {
            frame = encodeOffer(tradeId, localPlayerId, ACTION_COMMITTED, mine, offersDigest());
        } else {
            frame = null;
        }
        if (frame == null) {
            return null;
        }
        String kind = state == State.CANCELLED ? ACTION_ABORT : actionOf(frame);
        if (!kind.equals(repeatedPhaseAction)) {
            repeatedPhaseAction = kind;
            phaseRepeats = 0;
        }
        if (phaseRepeats >= MAX_PHASE_REPEATS) {
            return null;
        }
        phaseRepeats++;
        return frame;
    }

    /** The action field of a frame this class encoded. */
    private static String actionOf(String wire) {
        String[] lines = wire.split("\n", 2);
        List<String> fields = CoopDelimited.split(lines[0]);
        return fields.size() >= 4 ? fields.get(3) : "";
    }

    /**
     * A stable fingerprint of <em>both</em> offers as this client currently holds them.
     *
     * <p>Each side computes it from its own copies; two clients that agree produce the same string,
     * and any lost OFFER (or a cap-evicted one) makes them disagree before either side applies
     * anything. Cargo is sorted and fractions are quantised, so the digest depends on the deal and
     * not on list order or float formatting.
     */
    public synchronized String offersDigest() {
        StringBuilder sb = new StringBuilder();
        appendOfferDigest(sb, initiatorId, offers.get(initiatorId));
        sb.append('\u0002');
        appendOfferDigest(sb, partnerId, offers.get(partnerId));
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < sb.length(); i++) {
            hash ^= sb.charAt(i);
            hash *= 0x100000001b3L;
        }
        return Long.toHexString(hash);
    }

    private static void appendOfferDigest(StringBuilder sb, String ownerId, Offer offer) {
        Offer o = offer == null ? Offer.EMPTY : offer;
        sb.append(ownerId).append('\u0001').append(o.credits());
        List<CargoItem> cargo = new ArrayList<>();
        for (CargoItem item : o.cargo()) {
            if (item.quantity() > 0 && !item.commodityId().isEmpty()) {
                cargo.add(item);
            }
        }
        cargo.sort(Comparator.comparing(CargoItem::commodityId)
                .thenComparingInt(CargoItem::quantity));
        for (CargoItem item : cargo) {
            sb.append('\u0003').append(item.commodityId()).append('=').append(item.quantity());
        }
        for (ShipTransfer ship : o.ships()) {
            if (ship.memberId().isEmpty()) {
                continue;
            }
            sb.append('\u0004').append(ship.memberId())
                    .append('|').append(ship.variantId())
                    .append('|').append(ship.hullId())
                    .append('|').append(ship.shipName())
                    .append('|').append(Math.round(ship.hullFraction() * 10_000f))
                    .append('|').append(Math.round(ship.cr() * 10_000f));
        }
    }

    /**
     * The phase engine. Runs on every local confirm and on every inbound {@code CONFIRM}/{@code READY}:
     * validate once when both sides confirmed, then commit once when both sides are ready.
     */
    private List<String> advance(String localPlayerId, TradeBridge bridge) {
        List<String> out = new ArrayList<>();
        if (state != State.LOCKED && state != State.READY) {
            return out;
        }
        String other = otherOf(localPlayerId);
        Offer mine = offers.get(localPlayerId);
        Offer theirs = offers.get(other);
        if (!localPrepared && bothConfirmed()) {
            boolean ok;
            try {
                ok = bridge.prepare(localPlayerId, other, mine, theirs);
            } catch (RuntimeException | LinkageError ex) {
                ok = false;
            }
            if (!ok) {
                return abortLocal(localPlayerId, "prepare-failed", bridge.failureReason());
            }
            localPrepared = true;
            ready.put(localPlayerId, true);
            if (bothReady()) {
                state = State.READY;
            }
            revision++;
            out.add(encodeOffer(tradeId, localPlayerId, ACTION_READY, mine, offersDigest()));
        }
        if (bothReady() && !Boolean.TRUE.equals(applied.get(localPlayerId))) {
            boolean ok;
            try {
                ok = bridge.commit(localPlayerId, other, mine, theirs);
            } catch (RuntimeException | LinkageError ex) {
                ok = false;
            }
            if (!ok) {
                try {
                    bridge.rollback();
                } catch (RuntimeException | LinkageError ignored) {
                    // Commit is contractually clean on failure; a second rollback attempt is a no-op.
                }
                return abortLocal(localPlayerId, "commit-failed", bridge.failureReason());
            }
            applied.put(localPlayerId, true);
            if (bothApplied()) {
                state = State.COMMITTED;
            }
            revision++;
            out.add(encodeOffer(tradeId, localPlayerId, ACTION_COMMITTED, mine, offersDigest()));
        }
        return out;
    }

    private List<String> abortLocal(String localPlayerId, String stage, String detail) {
        String reason = detail == null || detail.isBlank() ? stage : stage + ":" + detail;
        abortFramePending = true;
        partnerAckedCommit = false;
        cancel(reason);
        return List.of(encodeAbort(tradeId, localPlayerId, reason));
    }

    // ---- Legacy single-phase confirm ------------------------------------------------------------

    /**
     * Pre-R3a confirm: marks the player confirmed and, once both have, runs {@code settlement} in both
     * directions on this client. Kept as the documented single-phase contract for unit tests and pure
     * state-machine callers; <b>production settlement goes through {@link #localConfirm} +
     * {@link TradeBridge}</b>, because this path cannot coordinate with the partner's engine.
     */
    public synchronized boolean confirm(String playerId, Settlement settlement) {
        Objects.requireNonNull(settlement, "settlement");
        if (!isParticipant(playerId) || state != State.LOCKED) {
            return false;
        }
        offers.put(playerId, offers.get(playerId).withConfirmed(true));
        revision++;
        if (!bothConfirmed()) {
            return true;
        }
        Offer fromInit = offers.get(initiatorId);
        Offer fromPartner = offers.get(partnerId);
        boolean okA = settlement.transfer(initiatorId, partnerId, fromInit);
        if (!okA) {
            cancel("initiator-transfer-failed");
            return false;
        }
        boolean okB = settlement.transfer(partnerId, initiatorId, fromPartner);
        if (!okB) {
            // Roll back initiator's transfer cleanly
            settlement.transfer(partnerId, initiatorId, fromInit);
            cancel("partner-transfer-failed");
            return false;
        }
        state = State.COMMITTED;
        revision++;
        return true;
    }

    public synchronized void cancel(String reason) {
        if (state == State.COMMITTED) {
            return;
        }
        state = State.CANCELLED;
        cancelReason = reason == null ? "cancelled" : reason.trim();
        revision++;
    }

    private void resetPhases() {
        localPrepared = false;
        abortFramePending = false;
        partnerAckedCommit = false;
        repeatedPhaseAction = "";
        phaseRepeats = 0;
        ready.replaceAll((id, ignored) -> false);
        applied.replaceAll((id, ignored) -> false);
    }

    private boolean isParticipant(String playerId) {
        return initiatorId.equals(playerId) || partnerId.equals(playerId);
    }

    private String otherOf(String playerId) {
        return initiatorId.equals(playerId) ? partnerId : initiatorId;
    }

    private boolean bothLocked() {
        return offers.get(initiatorId).locked() && offers.get(partnerId).locked();
    }

    private boolean bothConfirmed() {
        return offers.get(initiatorId).confirmed() && offers.get(partnerId).confirmed();
    }

    private boolean anyReady() {
        return Boolean.TRUE.equals(ready.get(initiatorId))
                || Boolean.TRUE.equals(ready.get(partnerId));
    }

    private boolean bothReady() {
        return Boolean.TRUE.equals(ready.get(initiatorId))
                && Boolean.TRUE.equals(ready.get(partnerId));
    }

    private boolean anyApplied() {
        return Boolean.TRUE.equals(applied.get(initiatorId))
                || Boolean.TRUE.equals(applied.get(partnerId));
    }

    private boolean bothApplied() {
        return Boolean.TRUE.equals(applied.get(initiatorId))
                && Boolean.TRUE.equals(applied.get(partnerId));
    }

    // ---- Wire codec -----------------------------------------------------------------------------

    /** Encodes a single player's offer update for {@code TRADE_SYNC}. */
    public static String encodeOffer(String tradeId, String playerId, String action, Offer offer) {
        return encodeOffer(tradeId, playerId, action, offer, "");
    }

    /**
     * Encodes an offer update with the pair-offer digest in an {@code H|} line.
     *
     * <p>The digest is what lets the receiver prove both clients hold the same two offers before it
     * validates anything (see {@link #offersDigest()}). An empty digest omits the line, which is
     * exactly what a peer without the check reads.
     */
    public static String encodeOffer(String tradeId, String playerId, String action, Offer offer,
                                     String pairDigest) {
        Offer o = offer == null ? Offer.EMPTY : offer;
        StringBuilder sb = new StringBuilder();
        sb.append("T|")
                .append(CoopDelimited.field(tradeId)).append('|')
                .append(CoopDelimited.field(playerId)).append('|')
                .append(CoopDelimited.field(action)).append('|')
                .append(o.credits()).append('|')
                .append(o.locked()).append('|')
                .append(o.confirmed());
        if (pairDigest != null && !pairDigest.isBlank()) {
            sb.append("\nH|").append(CoopDelimited.field(pairDigest));
        }
        for (CargoItem c : o.cargo()) {
            sb.append("\nC|").append(CoopDelimited.field(c.commodityId())).append('|').append(c.quantity());
        }
        for (ShipTransfer s : o.ships()) {
            if (s.hasDescriptor()) {
                sb.append("\nD|").append(CoopDelimited.field(s.memberId())).append('|')
                        .append(CoopDelimited.field(s.variantId())).append('|')
                        .append(CoopDelimited.field(s.hullId())).append('|')
                        .append(CoopDelimited.field(s.shipName())).append('|')
                        .append(s.hullFraction()).append('|')
                        .append(s.cr());
            } else {
                sb.append("\nS|").append(CoopDelimited.field(s.memberId()));
            }
        }
        return sb.toString();
    }

    /** Encodes an abort/cancel with its reason in an {@code R|} line old peers ignore. */
    public static String encodeAbort(String tradeId, String playerId, String reason) {
        return encodeOffer(tradeId, playerId, ACTION_ABORT, Offer.EMPTY)
                + "\nR|" + CoopDelimited.field(reason == null ? "" : reason);
    }

    public record WireFrame(String tradeId, String playerId, String action, Offer offer,
                            String reason, String pairDigest) {
    }

    public static WireFrame decodeOffer(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String tradeId = "";
        String playerId = "";
        String action = "";
        String reason = "";
        String pairDigest = "";
        long credits = 0L;
        boolean locked = false;
        boolean confirmed = false;
        List<CargoItem> cargo = new ArrayList<>();
        List<ShipTransfer> ships = new ArrayList<>();
        boolean headerSeen = false;
        for (String line : body.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            List<String> f = CoopDelimited.split(line);
            if ("T".equals(f.get(0)) && f.size() >= 7) {
                headerSeen = true;
                tradeId = f.get(1);
                playerId = f.get(2);
                action = f.get(3);
                credits = parseLong(f.get(4));
                locked = Boolean.parseBoolean(f.get(5));
                confirmed = Boolean.parseBoolean(f.get(6));
            } else if ("C".equals(f.get(0)) && f.size() >= 3) {
                cargo.add(new CargoItem(f.get(1), (int) parseLong(f.get(2))));
            } else if ("D".equals(f.get(0)) && f.size() >= 7) {
                ships.add(new ShipTransfer(f.get(1), f.get(2), f.get(3), f.get(4),
                        parseFloat(f.get(5)), parseFloat(f.get(6))));
            } else if ("S".equals(f.get(0)) && f.size() >= 2) {
                ships.add(ShipTransfer.referenceOnly(f.get(1)));
            } else if ("H".equals(f.get(0)) && f.size() >= 2) {
                pairDigest = f.get(1);
            } else if ("R".equals(f.get(0)) && f.size() >= 2) {
                reason = f.get(1);
            }
        }
        if (!headerSeen) {
            return null;
        }
        return new WireFrame(tradeId, playerId, action,
                new Offer(credits, List.copyOf(cargo), List.of(), List.copyOf(ships), locked, confirmed),
                reason, pairDigest);
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static float parseFloat(String s) {
        try {
            return Float.parseFloat(s.trim());
        } catch (NumberFormatException ex) {
            return 1f;
        }
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.trim();
    }
}

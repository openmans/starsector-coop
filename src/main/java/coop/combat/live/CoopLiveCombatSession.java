package coop.combat.live;

import coop.combat.live.CoopCombatNetCodec.ArmorDelta;
import coop.combat.live.CoopCombatNetCodec.BeamStateBatch;
import coop.combat.live.CoopCombatNetCodec.CombatEvent;
import coop.combat.live.CoopCombatNetCodec.CombatInit;
import coop.combat.live.CoopCombatNetCodec.MissileStateBatch;
import coop.combat.live.CoopCombatNetCodec.PilotInput;
import coop.combat.live.CoopCombatNetCodec.ProjectileHitBatch;
import coop.combat.live.CoopCombatNetCodec.ProjectileSpawnBatch;
import coop.combat.live.CoopCombatNetCodec.ShipSpawn;
import coop.combat.live.CoopCombatNetCodec.ShipStateBatch;
import coop.pvp.CoopPvpResult;
import coop.pvp.CoopPvpSetup;
import coop.pvp.CoopPvpSides;
import coop.sandbox.CoopSandboxSetup;
import coop.util.CoopLog;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Thread-safe session state and bounded inbound buffers shared between campaign networking
 * ({@code CoopNetPump}) and live combat plugins ({@code CoopLiveCombatAuthority} /
 * {@code CoopLiveCombatClient}).
 *
 * <p>Because {@code COMBAT_INIT} and early {@code COMBAT_SPAWN} frames arrive on the campaign thread
 * right before {@code CampaignUIAPI.startBattle} switches to {@code GameState.COMBAT}, buffering
 * them here guarantees the puppet combat engine receives every initial ship and objective on its
 * very first frame with zero race conditions.
 */
public final class CoopLiveCombatSession {

    public enum Role {
        NONE,
        AUTHORITY,
        CLIENT
    }

    private static final int MAX_BUFFERED_TCP = 512;
    private static final int MAX_BUFFERED_UDP = 64;

    private Role role = Role.NONE;
    private String battleId = "";
    private String partnerPlayerId = "";
    private String partnerDisplayName = "";
    private boolean liveCombatRequestedForNextBattle;

    // Client launch latch: set when COMBAT_INIT arrives on campaign thread; consumed by startBattle
    private CombatInit pendingClientInit;
    private CombatInit activeClientInit;
    private boolean clientArenaLaunchRequested;
    /** When a seat-less INIT first left us waiting for a real pilot seat; 0 when not waiting. */
    private long seatWaitSinceMillis;
    private boolean clientArenaActive;

    // Pilot control state (R5-2 M2: one slot per client; the single 1:1 view is the partner's)
    private int pilotedShipNetId;
    private final Map<String, PilotInput> latestInputByPlayer = new HashMap<>();
    private final Map<String, Long> latestInputAtMillisByPlayer = new HashMap<>();
    private final Map<String, Integer> lastAcceptedInputSeqByPlayer = new HashMap<>();
    /**
     * Hulls that belong to each client, as the authority discovered them. A client may only steer
     * one of its own ships; an input that names somebody else's netId is dropped in
     * {@link #acceptPilotInput(String, PilotInput, long)}.
     */
    private final Map<String, Set<Integer>> ownedShipNetIdsByPlayer = new HashMap<>();
    /**
     * Client-side identity: the id the authority addresses this side by, taken from
     * {@code COMBAT_INIT.partnerPlayerId}. Empty on an authority (it addresses others) and in the
     * pre-R5 1:1 case, where every event is implicitly for the partner.
     */
    private String localPlayerId = "";
    /**
     * Client-side observer mode, from {@code COMBAT_INIT.observer}. The arena still opens and streams
     * the whole battle, but there is no pilot seat to take and no input to send: the player watches.
     */
    private boolean observerClientMode;

    // Pause synchronization
    /** What actually arrived, by message type. Zeroes are as informative as counts: they say
     *  "the stream never landed" instead of leaving it to guesswork. */
    private final java.util.Map<String, Integer> rxCounts = new java.util.LinkedHashMap<>();
    /** Messages the bounded queues had to drop because the player was not consuming them. */
    private int droppedMessages;

    public synchronized void noteRx(String kind) {
        if (kind == null) {
            return;
        }
        rxCounts.merge(kind, 1, Integer::sum);
    }

    public synchronized int droppedMessages() {
        return droppedMessages;
    }

    public synchronized String rxCountsSummary() {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : rxCounts.entrySet()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        if (droppedMessages > 0) {
            sb.append(" dropped=").append(droppedMessages);
        }
        return sb.toString();
    }

    private boolean remotePaused;
    private String pausedByName = "";

    // Client inbound queues (written by pump or combat drain, consumed by CoopLiveCombatClient)
    private final Deque<ShipSpawn> inboundSpawns = new ArrayDeque<>();
    private final Deque<ShipStateBatch> inboundStates = new ArrayDeque<>();
    private final Deque<ArmorDelta> inboundArmorDeltas = new ArrayDeque<>();
    private final Deque<ProjectileSpawnBatch> inboundProjSpawns = new ArrayDeque<>();
    private final Deque<ProjectileHitBatch> inboundProjHits = new ArrayDeque<>();
    private final Deque<MissileStateBatch> inboundMissiles = new ArrayDeque<>();
    private final Deque<BeamStateBatch> inboundBeams = new ArrayDeque<>();
    private final Deque<CombatEvent> inboundEvents = new ArrayDeque<>();

    // Authority inbound events from client (PILOT_SWITCH, PAUSE, etc.)
    private final Deque<CombatEvent> authorityInboundEvents = new ArrayDeque<>();

    /**
     * R5-2 M1: every client this battle serves, in registration order. A 1:1 battle has exactly one
     * entry - the partner - so code that used to read {@link #partnerPlayerId} can read this set
     * instead and stay correct. Nothing in the live-combat path drives more than that entry yet;
     * the N-pilot assignment (per-client ships and inputs) is the next step.
     */
    private final Set<String> clientPlayerIds = new LinkedHashSet<>();

    /**
     * Clients that joined as observers: their fleet fights under the AI on the authority's side, and
     * their arena is a camera, not a cockpit. An observer is never picked for a pilot seat.
     */
    private final Set<String> observerPlayerIds = new LinkedHashSet<>();

    // Per-ship desired pilot assignment map (partnerPlayerId -> netId)
    private final Map<String, Integer> pilotShipByPlayer = new HashMap<>();

    /**
     * R5: the PvP arena this battle is, or null for every ordinary co-op battle. On the authority it
     * is armed before the synthetic battle starts; on the guest it arrives inside {@code COMBAT_INIT}.
     * Holding it here (and not in the pump) is what lets the spawn path and the input gate answer
     * "which side is this hull on" without a second source of truth.
     */
    private CoopPvpSetup pvpSetup;
    /**
     * R11: the sandbox this battle is, or null. A sandbox is a training battle like a PvP duel -
     * no campaign half, no result - but it has no teams a pilot owns and no verdict, so it is a
     * separate record rather than a PvP setup with special fields.
     */
    private CoopSandboxSetup sandboxSetup;
    /**
     * True while this battle is a training duel: a synthetic fight with no campaign stake. Every
     * campaign-effecting path is gated on it, so a PvP arena cannot write a loss, a result or a
     * reputation change into either campaign.
     */
    private boolean trainingBattle;
    /** The authority's verdict for a PvP arena, once it has one. Shown by the result overlay. */
    private CoopPvpResult pvpResult;
    /** True once the local player has dismissed the result and asked to go back to the campaign. */
    private boolean pvpResultAcknowledged;

    public synchronized Role role() {
        return role;
    }

    public synchronized String battleId() {
        return battleId;
    }

    public synchronized String partnerPlayerId() {
        return partnerPlayerId;
    }

    public synchronized String partnerDisplayName() {
        return partnerDisplayName;
    }

    /** Authority-side flag: partner accepted {@code JOIN_LIVE_COMBAT} for the upcoming engagement. */
    public synchronized void armAuthorityForPartner(String partnerId, String partnerName) {
        String previousPartner = this.partnerPlayerId;
        this.partnerPlayerId = partnerId == null ? "" : partnerId.trim();
        this.partnerDisplayName = partnerName == null || partnerName.isBlank() ? "Partner" : partnerName.trim();
        // A re-arm as a pilot overrides an earlier observer arm for the same player.
        observerPlayerIds.remove(this.partnerPlayerId);
        // Keep the client set and the single partner field in step: a re-arm for a different guest
        // must not leave the previous one listed as a live client.
        if (!previousPartner.isEmpty() && !previousPartner.equals(this.partnerPlayerId)) {
            clientPlayerIds.remove(previousPartner);
        }
        if (!this.partnerPlayerId.isEmpty()) {
            clientPlayerIds.add(this.partnerPlayerId);
        }
        this.liveCombatRequestedForNextBattle = true;
    }

    /**
     * R5-2 M2: arms one more client for the upcoming battle without evicting the ones already
     * registered. A 1:1 battle passes through here exactly like {@link #armAuthorityForPartner}
     * (the first client becomes the partner), but a second guest joins the roster instead of
     * replacing the first, which is what lets one authority serve two pilots.
     */
    public synchronized boolean armAuthorityForClient(String playerId, String displayName) {
        String id = playerId == null ? "" : playerId.trim();
        if (id.isEmpty()) {
            return false;
        }
        // A re-arm as a pilot overrides an earlier observer arm for the same player.
        observerPlayerIds.remove(id);
        boolean added = clientPlayerIds.add(id);
        // The 1:1 view must always point at somebody who is actually in this battle: a stale
        // partner id would send every unaddressed frame to a client that already left.
        if (partnerPlayerId.isEmpty() || !clientPlayerIds.contains(partnerPlayerId)) {
            partnerPlayerId = id;
            partnerDisplayName = displayName == null || displayName.isBlank()
                    ? "Partner" : displayName.trim();
        }
        this.liveCombatRequestedForNextBattle = true;
        return added;
    }

    /**
     * Arms one client as an arena observer: its mirror fleet joins the authority's battle as an AI
     * ally, and the client opens the puppet arena with {@code observer=true} and no seat. Registering
     * it through the same roster as a pilot is what makes the existing INIT/stream plumbing reach it;
     * {@link #observerPlayerIds} is the one thing the authority consults so it is never seated.
     */
    public synchronized boolean armObserverForClient(String playerId, String displayName) {
        String id = playerId == null ? "" : playerId.trim();
        if (id.isEmpty()) {
            return false;
        }
        observerPlayerIds.add(id);
        boolean added = clientPlayerIds.add(id);
        if (partnerPlayerId.isEmpty() || !clientPlayerIds.contains(partnerPlayerId)) {
            partnerPlayerId = id;
            partnerDisplayName = displayName == null || displayName.isBlank()
                    ? "Partner" : displayName.trim();
        }
        this.liveCombatRequestedForNextBattle = true;
        return added;
    }

    /**
     * R5: arms this authority for a PvP training duel. The guest is armed as a pilot through the
     * ordinary roster (so every existing INIT/stream/input path reaches it), and the setup is kept
     * here so the spawn pass can stamp the guest's hulls with its team and seat it on one of them.
     *
     * <p>Called <em>before</em> the synthetic battle is started: the first combat frame reads this
     * and nothing later may change the arena's teams.
     *
     * @return false when the setup cannot describe two different players
     */
    public synchronized boolean armAuthorityForPvp(CoopPvpSetup setup) {
        if (setup == null || !setup.isValid()) {
            return false;
        }
        this.pvpSetup = setup;
        this.trainingBattle = true;
        this.pvpResult = null;
        this.pvpResultAcknowledged = false;
        // The guest may already be on the roster (a re-offer in the same session); either way the
        // question is whether this side is now armed for THAT guest, not whether the id was new.
        armAuthorityForClient(setup.guestPlayerId(), "Opponent");
        return isAuthorityArmed() && setup.guestPlayerId().equals(partnerPlayerId);
    }

    /** The PvP arena this battle is, or null. */
    public synchronized CoopPvpSetup pvpSetup() {
        return pvpSetup;
    }

    /**
     * R11: arms this authority for a sandbox arena. Like {@link #armAuthorityForPvp} the session is
     * armed for the guest <em>before</em> the synthetic battle starts, because the first combat frame
     * is what sends the guest its INIT. The training flag is what keeps the campaign half out.
     *
     * @return false when the setup cannot describe two different players
     */
    public synchronized boolean armAuthorityForSandbox(CoopSandboxSetup setup) {
        if (setup == null || !setup.isValid()) {
            return false;
        }
        this.sandboxSetup = setup;
        this.trainingBattle = true;
        this.pvpSetup = null;
        this.pvpResult = null;
        this.pvpResultAcknowledged = false;
        armAuthorityForClient(setup.guestPlayerId(), "Sandbox");
        return isAuthorityArmed() && setup.guestPlayerId().equals(partnerPlayerId);
    }

    /** The sandbox this battle is, or null. */
    public synchronized CoopSandboxSetup sandboxSetup() {
        return sandboxSetup;
    }

    /** True when this battle is an R11 sandbox (either side). */
    public synchronized boolean isSandboxBattle() {
        return sandboxSetup != null;
    }

    /** True when this battle is an R5 PvP arena (either side). */
    public synchronized boolean isPvpBattle() {
        return pvpSetup != null;
    }

    /** True for a training battle: a synthetic duel with no campaign consequence. */
    public synchronized boolean isTrainingBattle() {
        return trainingBattle;
    }

    /**
     * This side's own team in a PvP arena: the guest's team on a client (it is the invited guest by
     * construction), the host's on an authority.
     */
    public synchronized int pvpLocalTeam() {
        if (pvpSetup == null) {
            return CoopPvpSetup.TEAM_UNKNOWN;
        }
        if (role == Role.AUTHORITY) {
            return pvpSetup.hostTeam();
        }
        int team = pvpSetup.teamOf(localPlayerId);
        return team == CoopPvpSetup.TEAM_UNKNOWN ? pvpSetup.guestTeam() : team;
    }

    /** The team a hull on engine side {@code owner} fights for, or {@link CoopPvpSetup#TEAM_UNKNOWN}. */
    public synchronized int pvpTeamOfOwner(int owner) {
        return pvpSetup == null ? CoopPvpSetup.TEAM_UNKNOWN : pvpSetup.teamOfOwner(owner);
    }

    /**
     * The engine side a streamed hull must be built on in this client's arena: 0 for its own hull,
     * 1 for the opponent's. Not PvP (or an authority) keeps the streamed side exactly, which is the
     * pre-R5 behaviour for every ordinary battle.
     */
    public synchronized int localEngineSideFor(int authorityOwner) {
        if (pvpSetup == null || role != Role.CLIENT) {
            return authorityOwner;
        }
        return pvpSetup.localSideFor(authorityOwner, pvpLocalTeam());
    }

    /** The guest's player id in a PvP arena, or {@code ""}. */
    public synchronized String pvpGuestPlayerId() {
        return pvpSetup == null ? "" : pvpSetup.guestPlayerId();
    }

    /** The host's player id in a PvP arena, or {@code ""}. */
    public synchronized String pvpHostPlayerId() {
        return pvpSetup == null ? "" : pvpSetup.hostPlayerId();
    }

    /** Records the authority's verdict once; a second one for the same arena is ignored. */
    public synchronized void setPvpResult(CoopPvpResult result) {
        if (result == null || pvpResult != null) {
            return;
        }
        pvpResult = result;
        pvpResultAcknowledged = false;
    }

    /** The verdict, or null while the arena is still running. */
    public synchronized CoopPvpResult pvpResult() {
        return pvpResult;
    }

    /** The local player has read the result and wants out of the arena. */
    public synchronized void acknowledgePvpResult() {
        if (pvpResult != null) {
            pvpResultAcknowledged = true;
        }
    }

    public synchronized boolean isPvpResultAcknowledged() {
        return pvpResultAcknowledged;
    }

    /**
     * R5: the client seats this arena under. The host's own seat of a PvP battle is the hull its
     * player ship already is; this map is the guest roster ({@code playerId -> netId}) with the team
     * each seat fights for, for the log and the result screen.
     */
    public synchronized java.util.List<CoopPvpSides.Seat> pvpSeats() {
        java.util.List<CoopPvpSides.Seat> seats = new java.util.ArrayList<>();
        if (pvpSetup == null) {
            return seats;
        }
        for (Map.Entry<String, Integer> entry : pilotShipByPlayer.entrySet()) {
            seats.add(new CoopPvpSides.Seat(entry.getValue() == null ? 0 : entry.getValue(),
                    entry.getKey(), pvpSetup.teamOf(entry.getKey())));
        }
        return seats;
    }

    /** Authority-side: whether {@code playerId} joined as an observer and must never be seated. */
    public synchronized boolean isObserverPlayer(String playerId) {
        return observerPlayerIds.contains(playerId == null ? "" : playerId.trim());
    }

    /** Immutable snapshot of the observer roster, in registration order. */
    public synchronized Set<String> observers() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(observerPlayerIds));
    }

    /** Client-side: this arena was opened by an {@code observer=true} INIT. */
    public synchronized boolean isObserverClient() {
        return role == Role.CLIENT && observerClientMode;
    }

    /**
     * R8.9: an observer arena that is handed a real seat becomes a cockpit.
     *
     * <p>Only an arena that the <em>reconnect</em> reopened as a camera can be here: an observer the
     * player asked for never receives a seat-bearing INIT (the authority skips observers when it
     * seats), so a seat arriving at a camera is the authority saying "a hull of yours existed after
     * all". Until this, {@code observerClientMode} was a one-way latch set by every INIT, and the
     * mid-battle seat upgrade was dropped on the floor for exactly the client that needed it.
     */
    public synchronized void takeSeatInObserverArena(int netId) {
        if (role != Role.CLIENT || netId <= 0) {
            return;
        }
        observerClientMode = false;
        setPilotedShipNetId(netId);
    }

    /**
     * Makes {@code playerId} the 1:1 view of this battle without touching the roster or the arming
     * latch. Used when the current partner leaves mid-battle and another client is still flying:
     * the unaddressed frames follow the seat that is actually there.
     */
    public synchronized void promotePartner(String playerId, String displayName) {
        String id = playerId == null ? "" : playerId.trim();
        if (id.isEmpty()) {
            return;
        }
        this.partnerPlayerId = id;
        this.partnerDisplayName = displayName == null || displayName.isBlank()
                ? "Partner" : displayName.trim();
        // Keep the single 1:1 seat truthful too: it now belongs to this pilot.
        Integer seat = pilotShipByPlayer.get(id);
        if (seat != null) {
            this.pilotedShipNetId = seat;
        }
    }

    /**
     * Registers another client for this battle (R5-2 M1). Blank ids are ignored; returns whether the
     * set actually changed, so a repeated {@code JOIN} is not mistaken for a new participant.
     */
    public synchronized boolean addClient(String playerId) {
        String id = playerId == null ? "" : playerId.trim();
        return !id.isEmpty() && clientPlayerIds.add(id);
    }

    /**
     * Forgets a client that left, was kicked, or whose link died, together with everything that
     * belonged to it: its pilot seat, its latest input and its hulls. Another client's state is
     * untouched, which is what lets one pilot leave without interrupting the rest of the battle.
     */
    public synchronized boolean removeClient(String playerId) {
        String id = playerId == null ? "" : playerId.trim();
        if (id.isEmpty()) {
            return false;
        }
        pilotShipByPlayer.remove(id);
        latestInputByPlayer.remove(id);
        latestInputAtMillisByPlayer.remove(id);
        lastAcceptedInputSeqByPlayer.remove(id);
        ownedShipNetIdsByPlayer.remove(id);
        observerPlayerIds.remove(id);
        return clientPlayerIds.remove(id);
    }

    /** Immutable snapshot of the client ids, in registration order. */
    public synchronized Set<String> clients() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(clientPlayerIds));
    }

    /**
     * Immutable snapshot of the desired pilot assignments ({@code playerId -> ship netId}). This is
     * the map a per-client AI will read; {@link #setPilotedShipNetId(int)} still fills the single
     * partner entry exactly as before.
     */
    public synchronized Map<String, Integer> pilots() {
        return Collections.unmodifiableMap(new HashMap<>(pilotShipByPlayer));
    }

    public synchronized boolean isAuthorityArmed() {
        return liveCombatRequestedForNextBattle && !partnerPlayerId.isEmpty();
    }

    public synchronized void beginAuthorityBattle(String battleId) {
        clearQueuesLocked();
        this.role = Role.AUTHORITY;
        this.battleId = battleId == null ? "" : battleId.trim();
        this.liveCombatRequestedForNextBattle = false;
        this.pilotedShipNetId = 0;
        this.latestInputByPlayer.clear();
        this.latestInputAtMillisByPlayer.clear();
        this.lastAcceptedInputSeqByPlayer.clear();
        this.ownedShipNetIdsByPlayer.clear();
        this.remotePaused = false;
        this.pausedByName = "";
        this.pilotShipByPlayer.clear();
        // R5: the PvP setup and its training flag were armed before this battle started and survive
        // the authority's per-battle reset; only the verdict of a *previous* arena is cleared.
        this.pvpResult = null;
        this.pvpResultAcknowledged = false;
    }

    /** Client-side: receives {@code COMBAT_INIT} and arms arena launch on the campaign thread. */
    public synchronized void acceptClientInit(CombatInit init, String authorityPlayerId) {
        if (init == null || init.battleId().isEmpty()) {
            return;
        }
        // The authority sends a second INIT for the same battle when the first one went out before
        // it had a hull of ours: that is a seat upgrade, not a new fight. Everything the client
        // buffered in between - the COMBAT_SPAWN of every ship already in the arena - belongs to the
        // arena about to open, and the authority never repeats a spawn. Clearing the queues here is
        // how 13 of 35 ships (the pilot's own among them) vanished from a battle that looked alive
        // on the other side. Only a genuinely new battle may wipe them.
        boolean sameBattle = role == Role.CLIENT && isSameBattleInit(this.battleId, init.battleId());
        // An arena that is already running must not be re-armed by a repeat INIT: the pump consumes
        // the launch latch every frame and would start a second battle on top of the live one.
        boolean arenaAlreadyRunning = sameBattle && clientArenaActive;
        if (!sameBattle) {
            clearQueuesLocked();
        }
        this.role = Role.CLIENT;
        this.battleId = init.battleId().trim();
        // A client has no clients of its own: the only remote participant is the authority, which
        // stays in partnerPlayerId. Leaving a stale authority-side roster here would make
        // clients() lie after a role flip in the same pump.
        this.clientPlayerIds.clear();
        this.partnerPlayerId = authorityPlayerId == null ? "" : authorityPlayerId.trim();
        this.partnerDisplayName = init.authorityName().isEmpty() ? "Partner" : init.authorityName();
        // The INIT names the pilot it is for; that is this side's own id, and it is what tells a
        // foreign PILOT_SWITCH apart from our own. An authority that sent no id leaves it empty,
        // and every event is then implicitly ours - the pre-R5 behaviour.
        this.localPlayerId = init.partnerPlayerId();
        this.activeClientInit = init;
        // A repeat INIT that carries no seat (a retry of the seat-less first frame) must not take
        // back the seat we already fly: only a real seat moves the seat.
        int incomingSeat = init.initialPilotNetId();
        if (incomingSeat > 0 || !sameBattle) {
            this.pilotedShipNetId = incomingSeat;
        }
        this.observerClientMode = init.observer();
        // R5: a PvP INIT defines the arena's two teams for this side. A repeat INIT for the same
        // battle carries the same group, so re-applying it is harmless; a *new* battle without one
        // clears the previous duel, exactly as it clears every other per-battle fact.
        if (init.pvp() != null) {
            this.pvpSetup = init.pvp();
            this.sandboxSetup = null;
            this.trainingBattle = true;
        } else if (init.sandbox() != null) {
            // R11: a sandbox is training too - same campaign half switched off, no verdict.
            this.sandboxSetup = init.sandbox();
            this.pvpSetup = null;
            this.trainingBattle = true;
        } else if (!sameBattle) {
            this.pvpSetup = null;
            this.sandboxSetup = null;
            this.trainingBattle = false;
        }
        if (!sameBattle) {
            this.pvpResult = null;
            this.pvpResultAcknowledged = false;
        }
        if (!arenaAlreadyRunning) {
            this.pendingClientInit = init;
            // A seat of zero means the authority has no hull of ours in its engine. Opening the arena
            // anyway hands the player a dummy flagship that is not combat-ready and refuses to be
            // flown - the 2026-11-29 "ship is not ready for battle, and it will not let me steer"
            // report. Wait for the late INIT that names a real seat instead; the authority sends one
            // as soon as it can seat us, and if it never does the wait expires with a feed line
            // rather than a broken battle.
            //
            // An OBSERVER is the one expected seat-less arena: there is no ship of ours to steer on
            // purpose, and the whole point is watching the fight from a camera.
            if (init.observer() || this.pilotedShipNetId > 0) {
                this.clientArenaLaunchRequested = true;
                this.seatWaitSinceMillis = 0L;
            } else {
                this.clientArenaLaunchRequested = false;
                if (this.seatWaitSinceMillis == 0L) {
                    this.seatWaitSinceMillis = System.currentTimeMillis();
                }
            }
            this.clientArenaActive = false;
        }
        if (!sameBattle) {
            this.remotePaused = false;
            this.pausedByName = "";
        }
        // The seat number is the first thing to read in a log where the guest stayed an observer:
        // 0 means the authority had no hull of ours in its engine when it opened the arena.
        CoopLog.info(CoopLiveCombatSession.class, "COMBAT_INIT initialPilotNetId="
                + init.initialPilotNetId() + " battle=" + init.battleId()
                + " localPlayerId=" + (this.localPlayerId.isEmpty() ? "<unnamed>" : this.localPlayerId)
                + " authority=" + (this.partnerPlayerId.isEmpty() ? "<unnamed>" : this.partnerPlayerId)
                + (sameBattle ? " (seat upgrade: kept " + inboundSpawns.size() + " buffered spawn(s), "
                        + inboundStates.size() + " state batch(es), seat=" + this.pilotedShipNetId + ")"
                        : "")
                + (init.observer() ? " (observer: the arena opens with no seat)"
                : this.pilotedShipNetId > 0 ? "" : " (no seat: the arena will open as an observer)"));
    }

    /**
     * True only when {@code incoming} names the battle this session is already in. A repeated INIT
     * for that battle is a seat upgrade (the authority found a hull of ours after the seat-less
     * first frame), and it must leave the buffered spawns and events alone: they are the ships of
     * the arena it is about to open. An unknown current battle, an empty id, or a different id is
     * a new battle and may clear them.
     */
    static boolean isSameBattleInit(String current, String incoming) {
        if (current == null || incoming == null) {
            return false;
        }
        String a = current.trim();
        String b = incoming.trim();
        return !a.isEmpty() && a.equals(b);
    }

    public synchronized CombatInit consumePendingClientLaunch() {
        if (!clientArenaLaunchRequested || pendingClientInit == null) {
            return null;
        }
        clientArenaLaunchRequested = false;
        clientArenaActive = true;
        return pendingClientInit;
    }

    /**
     * True while a seat-less {@code COMBAT_INIT} is waiting for the authority to name a real pilot
     * ship; {@code timeoutMillis} bounds the wait so a guest never sits in the campaign forever.
     */
    public synchronized boolean seatWaitExpired(long nowMillis, long timeoutMillis) {
        return seatWaitSinceMillis > 0L && nowMillis - seatWaitSinceMillis >= timeoutMillis;
    }

    public synchronized boolean isWaitingForSeat() {
        return seatWaitSinceMillis > 0L;
    }

    public synchronized void clearSeatWait() {
        seatWaitSinceMillis = 0L;
    }

    public synchronized boolean isClientArenaActive() {
        return role == Role.CLIENT && (clientArenaActive || clientArenaLaunchRequested);
    }

    /**
     * R8.9: the arena is not merely armed, it opened. A reentry decision that treats a pending
     * launch as "already there" would never say "we are back" on the frame the INIT lands.
     */
    public synchronized boolean isClientArenaOpen() {
        return role == Role.CLIENT && clientArenaActive;
    }

    public synchronized CombatInit activeClientInit() {
        return activeClientInit;
    }

    /**
     * Seats the currently driven ship on the partner's seat and mirrors it into {@link #pilots()}.
     * The single {@code pilotedShipNetId} is what the 1:1 client reads; the map is the per-client
     * view. Both are written here so neither can drift from the other.
     */
    public synchronized void setPilotedShipNetId(int netId) {
        this.pilotedShipNetId = netId;
        if (!partnerPlayerId.isEmpty() && netId > 0) {
            pilotShipByPlayer.put(partnerPlayerId, netId);
        }
    }

    public synchronized int pilotedShipNetId() {
        return pilotedShipNetId;
    }

    /** R5-2 M2: seats one particular client's ship, leaving every other client's seat alone. */
    public synchronized void setPilotShip(String playerId, int netId) {
        String id = playerId == null ? "" : playerId.trim();
        if (id.isEmpty()) {
            return;
        }
        if (netId > 0) {
            pilotShipByPlayer.put(id, netId);
        } else {
            pilotShipByPlayer.remove(id);
        }
    }

    /** R5-2 M2: forgets one client's seat without touching anybody else's. */
    public synchronized void clearPilotShip(String playerId) {
        String id = playerId == null ? "" : playerId.trim();
        if (!id.isEmpty()) {
            pilotShipByPlayer.remove(id);
        }
    }

    /** R5-2 M2: records one hull as a client's, as a spawn frame is discovered. */
    public synchronized void addOwnedShipNetId(String playerId, int netId) {
        String id = playerId == null ? "" : playerId.trim();
        if (id.isEmpty() || netId <= 0) {
            return;
        }
        ownedShipNetIdsByPlayer.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(netId);
    }

    /** R5-2 M2: a hull left the engine, so nobody owns it any more. */
    public synchronized void removeOwnedShipNetId(int netId) {
        for (Set<Integer> owned : ownedShipNetIdsByPlayer.values()) {
            owned.remove(netId);
        }
    }

    /**
     * Whether {@code playerId} may steer {@code shipNetId}. Unknown ownership (nothing discovered
     * for that player yet, or a caller that never registered hulls) is not a reason to drop input:
     * only a known set that does not contain the ship is a foreign ship.
     */
    public synchronized boolean ownsShip(String playerId, int shipNetId) {
        if (shipNetId <= 0) {
            return true;
        }
        String id = playerId == null ? "" : playerId.trim();
        Set<Integer> owned = ownedShipNetIdsByPlayer.get(id);
        return owned == null || owned.isEmpty() || owned.contains(shipNetId);
    }

    /** Immutable snapshot of one client's hulls; empty when nothing is registered for it. */
    public synchronized Set<Integer> ownedShipNetIds(String playerId) {
        Set<Integer> owned = ownedShipNetIdsByPlayer.get(playerId == null ? "" : playerId.trim());
        return owned == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(owned));
    }

    /**
     * Accepts one input packet from one named client. This is the authority's gate: a packet from a
     * client that is not in this battle, or that names a ship somebody else owns, is dropped here
     * and never reaches an AI. Sequence numbers and liveness are per player, so one pilot's stall
     * (or stale packet) cannot move, refresh or time out another's ship.
     */
    public synchronized void acceptPilotInput(String senderId, PilotInput input, long nowMillis) {
        if (input == null || role != Role.AUTHORITY) {
            return;
        }
        if (!battleId.isEmpty() && !input.battleId().isEmpty() && !battleId.equals(input.battleId())) {
            return;
        }
        String playerId = pilotSlotFor(senderId);
        if (playerId == null) {
            return;
        }
        // An observer's fleet is flown by the authority's AI: nothing it sends may move a hull.
        if (observerPlayerIds.contains(playerId)) {
            return;
        }
        if (!ownsShip(playerId, input.shipNetId())) {
            return;
        }
        // Accept strictly newer sequence numbers per player (with wraparound tolerance)
        int lastSeq = lastAcceptedInputSeqByPlayer.getOrDefault(playerId, -1);
        if (lastSeq >= 0 && input.seq() <= lastSeq && (lastSeq - input.seq()) < 10000) {
            return;
        }
        lastAcceptedInputSeqByPlayer.put(playerId, input.seq());
        latestInputByPlayer.put(playerId, input);
        latestInputAtMillisByPlayer.put(playerId, nowMillis);
    }

    /**
     * The pre-R5 call: no sender means the partner. A 1:1 battle therefore keeps its exact old
     * behaviour, including the old tests that never knew a sender id.
     */
    public synchronized void acceptPilotInput(PilotInput input, long nowMillis) {
        acceptPilotInput(partnerPlayerId, input, nowMillis);
    }

    /**
     * Maps a wire sender to the pilot slot it feeds, or null when it is not a client of this
     * battle. With one client (or none) every packet is that client's: the id may arrive as a
     * sender token rather than the full player id, and 1:1 must not depend on that spelling. With
     * several, only a registered id is accepted - that is what stops one client steering another's
     * seat by claiming a different sender.
     */
    private String pilotSlotFor(String senderId) {
        String id = senderId == null ? "" : senderId.trim();
        if (clientPlayerIds.isEmpty()) {
            return id.isEmpty() ? partnerPlayerId.trim() : id;
        }
        if (id.isEmpty()) {
            // No sender information: unambiguous with one client (or none), unattributable with
            // several - and guessing "the partner" would let an unsigned packet steer them.
            return clientPlayerIds.size() == 1 ? clientPlayerIds.iterator().next() : null;
        }
        if (clientPlayerIds.contains(id)) {
            return id;
        }
        return clientPlayerIds.size() == 1 ? clientPlayerIds.iterator().next() : null;
    }

    /** The latest input accepted from one client, or null while that client has not sent any. */
    public synchronized PilotInput latestPilotInput(String playerId) {
        return latestInputByPlayer.get(playerId == null ? "" : playerId.trim());
    }

    public synchronized long latestPilotInputAtMillis(String playerId) {
        Long at = latestInputAtMillisByPlayer.get(playerId == null ? "" : playerId.trim());
        return at == null ? 0L : at;
    }

    /**
     * The 1:1 view of the input stream: the partner's latest packet. When no partner is known
     * (headless tests that drive the authority directly) the anonymous slot is that view, which
     * is exactly what the pre-R5 single slot meant.
     */
    public synchronized PilotInput latestPilotInput() {
        PilotInput partnerInput = latestInputByPlayer.get(partnerPlayerId.trim());
        return partnerInput != null ? partnerInput : latestInputByPlayer.get("");
    }

    public synchronized long latestPilotInputAtMillis() {
        Long partnerAt = latestInputAtMillisByPlayer.get(partnerPlayerId.trim());
        if (partnerAt != null) {
            return partnerAt;
        }
        Long anonymous = latestInputAtMillisByPlayer.get("");
        return anonymous == null ? 0L : anonymous;
    }

    /** R5-2 M2: the id the authority addresses this client by; empty on an authority. */
    public synchronized String localPlayerId() {
        return localPlayerId;
    }

    /**
     * Whether an event's {@code playerId} is this side's business. An unaddressed event (pre-R5,
     * and every 1:1 frame) is for whoever is here; a client that does not know its own id yet also
     * accepts, because guessing "not mine" would freeze its arena.
     */
    public synchronized boolean targetsLocalPlayer(String eventPlayerId) {
        String target = eventPlayerId == null ? "" : eventPlayerId.trim();
        if (target.isEmpty()) {
            return true;
        }
        String own = localPlayerId == null ? "" : localPlayerId.trim();
        return own.isEmpty() || own.equals(target);
    }

    public synchronized void setRemotePaused(boolean paused, String byName) {
        this.remotePaused = paused;
        this.pausedByName = byName == null ? "" : byName.trim();
    }

    public synchronized boolean isRemotePaused() {
        return remotePaused;
    }

    public synchronized String pausedByName() {
        return pausedByName;
    }

    // ---- Inbound buffering ----

    public synchronized void enqueueSpawn(ShipSpawn spawn) {
        if (spawn != null && matchesActiveBattle(spawn.battleId())) {
            offerBounded(inboundSpawns, spawn, MAX_BUFFERED_TCP);
        }
    }

    public synchronized ShipSpawn pollSpawn() {
        return inboundSpawns.pollFirst();
    }

    public synchronized void enqueueState(ShipStateBatch batch) {
        if (batch != null && matchesActiveBattle(batch.battleId())) {
            offerBounded(inboundStates, batch, MAX_BUFFERED_UDP);
        }
    }

    public synchronized ShipStateBatch pollState() {
        return inboundStates.pollFirst();
    }

    public synchronized void enqueueArmorDelta(ArmorDelta delta) {
        if (delta != null && matchesActiveBattle(delta.battleId())) {
            offerBounded(inboundArmorDeltas, delta, MAX_BUFFERED_TCP);
        }
    }

    public synchronized ArmorDelta pollArmorDelta() {
        return inboundArmorDeltas.pollFirst();
    }

    public synchronized void enqueueProjSpawns(ProjectileSpawnBatch batch) {
        if (batch != null && matchesActiveBattle(batch.battleId())) {
            offerBounded(inboundProjSpawns, batch, MAX_BUFFERED_TCP);
        }
    }

    public synchronized ProjectileSpawnBatch pollProjSpawns() {
        return inboundProjSpawns.pollFirst();
    }

    public synchronized void enqueueProjHits(ProjectileHitBatch batch) {
        if (batch != null && matchesActiveBattle(batch.battleId())) {
            offerBounded(inboundProjHits, batch, MAX_BUFFERED_TCP);
        }
    }

    public synchronized ProjectileHitBatch pollProjHits() {
        return inboundProjHits.pollFirst();
    }

    public synchronized void enqueueMissiles(MissileStateBatch batch) {
        if (batch != null && matchesActiveBattle(batch.battleId())) {
            offerBounded(inboundMissiles, batch, MAX_BUFFERED_UDP);
        }
    }

    public synchronized MissileStateBatch pollMissiles() {
        return inboundMissiles.pollFirst();
    }

    public synchronized void enqueueBeams(BeamStateBatch batch) {
        if (batch != null && matchesActiveBattle(batch.battleId())) {
            offerBounded(inboundBeams, batch, MAX_BUFFERED_UDP);
        }
    }

    public synchronized BeamStateBatch pollBeams() {
        return inboundBeams.pollFirst();
    }

    public synchronized void enqueueEvent(CombatEvent event) {
        enqueueEvent(event, "");
    }

    /**
     * R5-2 M2: stores an event together with the client that sent it. On an authority that serves
     * more than one client the sender becomes the event's {@code playerId}, so a pilot-switch
     * request moves that client's seat and nobody else's. A 1:1 battle is left exactly as it was:
     * the frame carries no player, and the authority reads the partner.
     */
    public synchronized void enqueueEvent(CombatEvent event, String senderId) {
        if (event == null || !matchesActiveBattle(event.battleId())) {
            return;
        }
        if (role == Role.AUTHORITY && !event.playerId().isEmpty()) {
            // Already addressed (authority-to-client traffic replayed here): keep it as it is.
            offerBounded(authorityInboundEvents, event, MAX_BUFFERED_TCP);
            return;
        }
        if (role == Role.AUTHORITY && clientPlayerIds.size() > 1) {
            String sender = senderId == null ? "" : senderId.trim();
            if (!sender.isEmpty()) {
                if (clientPlayerIds.contains(sender)) {
                    offerBounded(authorityInboundEvents, event.withPlayerId(sender), MAX_BUFFERED_TCP);
                    return;
                }
                // Somebody who is not flying in this battle has no seat to move. A pause from a
                // connected non-pilot is still honoured; a pilot switch from one is not.
                if (CoopCombatNetCodec.EVT_PILOT_SWITCH.equals(event.kind())) {
                    return;
                }
            }
        }
        if (role == Role.AUTHORITY) {
            offerBounded(authorityInboundEvents, event, MAX_BUFFERED_TCP);
        } else if (role == Role.CLIENT) {
            offerBounded(inboundEvents, event, MAX_BUFFERED_TCP);
        }
    }

    public synchronized CombatEvent pollClientEvent() {
        return inboundEvents.pollFirst();
    }

    public synchronized CombatEvent pollAuthorityEvent() {
        return authorityInboundEvents.pollFirst();
    }

    public synchronized void endBattle() {
        role = Role.NONE;
        battleId = "";
        liveCombatRequestedForNextBattle = false;
        pendingClientInit = null;
        activeClientInit = null;
        clientArenaLaunchRequested = false;
        clientArenaActive = false;
        pilotedShipNetId = 0;
        latestInputByPlayer.clear();
        latestInputAtMillisByPlayer.clear();
        lastAcceptedInputSeqByPlayer.clear();
        ownedShipNetIdsByPlayer.clear();
        remotePaused = false;
        pausedByName = "";
        pilotShipByPlayer.clear();
        clientPlayerIds.clear();
        observerPlayerIds.clear();
        observerClientMode = false;
        localPlayerId = "";
        pvpSetup = null;
        sandboxSetup = null;
        trainingBattle = false;
        pvpResult = null;
        pvpResultAcknowledged = false;
        clearQueuesLocked();
        this.seatWaitSinceMillis = 0L;
    }

    public synchronized void reset() {
        endBattle();
        partnerPlayerId = "";
        partnerDisplayName = "";
        this.seatWaitSinceMillis = 0L;
    }

    private boolean matchesActiveBattle(String incomingBattleId) {
        if (role == Role.NONE) {
            return false;
        }
        if (battleId.isEmpty() || incomingBattleId == null || incomingBattleId.isEmpty()) {
            return true;
        }
        return battleId.equals(incomingBattleId);
    }

    private void clearQueuesLocked() {
        inboundSpawns.clear();
        inboundStates.clear();
        inboundArmorDeltas.clear();
        inboundProjSpawns.clear();
        inboundProjHits.clear();
        inboundMissiles.clear();
        inboundBeams.clear();
        inboundEvents.clear();
        authorityInboundEvents.clear();
    }

    private <T> void offerBounded(Deque<T> q, T item, int cap) {
        while (q.size() >= cap) {
            q.pollFirst();
            droppedMessages++;
        }
        q.addLast(item);
    }
}

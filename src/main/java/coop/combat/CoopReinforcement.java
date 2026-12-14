package coop.combat;

import coop.campaign.CoopDelimited;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A living battle's reinforcement: the one hull a player asks the authority to add after the battle
 * has already started.
 *
 * <p><b>Why it has to be a network operation.</b> An ally who joins "with the flagship only" hands
 * the authority exactly one fleet member to deploy; every other hull of their mirror roster is
 * deliberately latched away for that battle ({@code CoopBattleBridge.deployPartnerMirrorIfMissing}
 * calls {@code CoopMirrorDeployGuard.noteSkipped}). The guest's own screen is a puppet arena whose
 * hulls all come from the authority's stream, so a hull spawned in the guest's engine is simulated
 * there and nowhere else - on the authority it does not exist, it is never streamed, and the two
 * players are fighting two different battles.
 *
 * <p>So a reinforcement is a request in one direction ("please put hull X of my mirror into this
 * battle") and a verdict in the other. This class owns the whole decision, with no engine class,
 * no clock and no I/O:
 *
 * <ul>
 *   <li>{@link #next} - which hull of a player's own roster a press may offer: deployable, alive,
 *       not already in this fight and not already in flight.</li>
 *   <li>{@link #resolve} - which hull of the <em>authority's</em> mirror a request names. A fleet
 *       member id is the identity; a mirror {@code rebuildRoster} hands the same hulls new ids, so
 *       the hull id is the fallback when the id is not in this roster.</li>
 *   <li>{@link #admit} - the authority's verdict, with the per-battle cap and the duplicate latch.</li>
 * </ul>
 *
 * <p>The request/reply body is one delimited line,
 * {@code R1|state|reason|member|hull|battle}, whose fields are escaped through
 * {@link CoopDelimited}; an unknown state or a short body decodes to {@code null} rather than to a
 * half-understood request.
 */
public final class CoopReinforcement {

    /**
     * How many hulls one player may add to one battle this way. The same ten the deploy loop puts
     * in per call ({@code CoopBattleBridge.MAX_MIRROR_DEPLOY_PER_CALL}): a mirror is a fleet, not a
     * fleet engagement, and a runaway roster must not turn into a hundred ships.
     */
    public static final int MAX_PER_BATTLE = CoopBattleBridge.MAX_MIRROR_DEPLOY_PER_CALL;

    /** The wire prefix of the body; a frame from another build that does not carry it is ignored. */
    static final String WIRE_TAG = "R1";

    /** What a request/reply is. Fixed vocabulary: it is logged and shown in the feed. */
    public enum State {
        /** The client's press: "put this hull of my mirror into the battle". */
        REQUESTED("requested"),
        /** The authority spawned it (or is about to - discovery announces it in the same frame). */
        GRANTED("granted"),
        /** The authority said no; {@link Reason} carries why. */
        REFUSED("refused"),
        /** This hull is already in the fight, so there is nothing to add. */
        ALREADY_PRESENT("already-present");

        private final String logName;

        State(String logName) {
            this.logName = logName;
        }

        public String logName() {
            return logName;
        }

        static State of(String raw) {
            String value = raw == null ? "" : raw.trim();
            for (State state : values()) {
                if (state.logName.equalsIgnoreCase(value) || state.name().equalsIgnoreCase(value)) {
                    return state;
                }
            }
            return null;
        }
    }

    /** Why a reinforcement was refused. {@link #NONE} means "granted". */
    public enum Reason {
        NONE("none"),
        /** There is no live battle here (or the request names another one). */
        NO_BATTLE("no-battle"),
        /** The requester is not a client of this battle. */
        NOT_A_CLIENT("not-a-client"),
        /** This player's mirror has nothing left that may be sent. */
        NOTHING_TO_SEND("nothing-to-send"),
        /** The named fleet member does not exist in the authority's mirror at all. */
        UNKNOWN_MEMBER("unknown-member"),
        /** The mirror exists but holds no hull this request can be matched to. */
        NOT_IN_MIRROR("not-in-mirror"),
        /** A ship of this member is already live in the battle. */
        ALREADY_PRESENT("already-present"),
        /** This request (or an identical one) was already granted in this battle. */
        ALREADY_REQUESTED("already-requested"),
        /** The hull is destroyed or hulked in the campaign mirror. */
        HULL_DEAD("hull-dead"),
        /** A mothballed hull is not a ship in service and never deploys. */
        MOTHBALLED("mothballed"),
        /** A civilian hull stays in the campaign unless {@code coop.allyDeployShips=all}. */
        CIVILIAN("civilian"),
        /** {@link #MAX_PER_BATTLE} hulls have already been added; this battle takes no more. */
        LIMIT_REACHED("limit-reached"),
        /** The engine refused the spawn (null ship or a throw); the grant is forgotten. */
        SPAWN_FAILED("spawn-failed");

        private final String logName;

        Reason(String logName) {
            this.logName = logName;
        }

        public String logName() {
            return logName;
        }

        static Reason of(String raw) {
            String value = raw == null ? "" : raw.trim();
            for (Reason reason : values()) {
                if (reason.logName.equalsIgnoreCase(value) || reason.name().equalsIgnoreCase(value)) {
                    return reason;
                }
            }
            return NONE;
        }
    }

    /**
     * One hull of a roster, as the rule sees it. Engine-free on purpose: the caller reads
     * {@code FleetMemberAPI} and passes flags in, so every branch here is unit-testable.
     */
    public record Candidate(String memberId, String hullId, boolean flagship, boolean mothballed,
                            boolean civilian, boolean live, boolean dead) {
        public Candidate {
            memberId = memberId == null ? "" : memberId.trim();
            hullId = hullId == null ? "" : hullId.trim();
        }

        /** A candidate for a test or a roster with no engine behind it. */
        public Candidate(String memberId, String hullId, boolean mothballed, boolean civilian) {
            this(memberId, hullId, false, mothballed, civilian, false, false);
        }

        Candidate asLive() {
            return new Candidate(memberId, hullId, flagship, mothballed, civilian, true, dead);
        }
    }

    /**
     * One hull that is live in the client's arena, as the authority's spawn stream named it. The
     * stream speaks in authority mirror ids, not in this player's campaign fleet ids; the hull id
     * and ship name are what let the client recognise one of its own campaign hulls in it.
     */
    public record LiveHull(String memberId, String hullId, String shipName) {
        public LiveHull {
            memberId = memberId == null ? "" : memberId.trim();
            hullId = hullId == null ? "" : hullId.trim();
            shipName = shipName == null ? "" : shipName.trim();
        }
    }

    /** One request or verdict on the wire. */
    public record Request(String battleId, String memberId, String hullId, State state, Reason reason) {
        public Request {
            battleId = clean(battleId);
            memberId = clean(memberId);
            hullId = clean(hullId);
            state = state == null ? State.REQUESTED : state;
            reason = reason == null ? Reason.NONE : reason;
        }

        /** A client's press, before any verdict exists. */
        public static Request requested(String battleId, String memberId, String hullId) {
            return new Request(battleId, memberId, hullId, State.REQUESTED, Reason.NONE);
        }

        public String encode() {
            return WIRE_TAG + "|" + state.logName() + "|" + reason.logName() + "|"
                    + CoopDelimited.field(memberId) + "|" + CoopDelimited.field(hullId) + "|"
                    + CoopDelimited.field(battleId);
        }

        /** The body, or {@code null} when it is not this build's reinforcement frame. */
        public static Request decode(String body) {
            if (body == null || body.isBlank()) {
                return null;
            }
            List<String> fields = CoopDelimited.split(body.trim());
            if (fields.size() < 6 || !WIRE_TAG.equals(fields.get(0).trim())) {
                return null;
            }
            State state = State.of(fields.get(1));
            if (state == null) {
                // A newer build's vocabulary is not a reason to act on a half-read request.
                return null;
            }
            return new Request(fields.get(5), fields.get(3), fields.get(4), state,
                    Reason.of(fields.get(2)));
        }
    }

    /** The authority's verdict: what happened, and the hull it actually names. */
    public record Result(State state, Reason reason, String memberId, String hullId) {
        public Result {
            state = state == null ? State.REFUSED : state;
            reason = reason == null ? Reason.NONE : reason;
            memberId = clean(memberId);
            hullId = clean(hullId);
        }

        public boolean granted() {
            return state == State.GRANTED;
        }

        public static Result refused(Reason reason, String memberId, String hullId) {
            return new Result(reason == Reason.ALREADY_PRESENT ? State.ALREADY_PRESENT
                    : State.REFUSED, reason, memberId, hullId);
        }

        /** The verdict as the reply frame. */
        public Request toRequest(String battleId) {
            return new Request(battleId, memberId, hullId, state, reason);
        }
    }

    private CoopReinforcement() {
    }

    /**
     * The hull a client's next press should offer: the first deployable member that is not already
     * live, not dead, not in flight (a request whose verdict has not arrived) and allowed by the
     * civilian policy. {@code null} when the roster has nothing left to send.
     */
    public static Candidate next(List<Candidate> roster, CoopAllyDeployFilter.Mode mode,
                                 Set<String> inFlight) {
        if (roster == null || roster.isEmpty()) {
            return null;
        }
        CoopAllyDeployFilter.Mode effectiveMode =
                mode == null ? CoopAllyDeployFilter.Mode.COMBAT : mode;
        Set<String> pending = inFlight == null ? Set.of() : inFlight;
        for (Candidate candidate : roster) {
            if (candidate == null || candidate.memberId().isEmpty()
                    || candidate.live() || candidate.dead() || candidate.mothballed()
                    || candidate.civilian() && CoopAllyDeployFilter.keepsCivilianHulls(effectiveMode)
                    || pending.contains(candidate.memberId())) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    /**
     * The hull of {@code roster} a request names. The member id is the identity and wins; a hull id
     * is the fallback for a mirror roster that was rebuilt (every rebuild re-creates its members
     * under fresh ids), which is the only way a request written before the rebuild still lands.
     */
    public static Candidate resolve(String memberId, String hullId, List<Candidate> roster) {
        if (roster == null || roster.isEmpty()) {
            return null;
        }
        String member = clean(memberId);
        String hull = clean(hullId);
        if (!member.isEmpty()) {
            for (Candidate candidate : roster) {
                if (candidate != null && member.equals(candidate.memberId())) {
                    return candidate;
                }
            }
        }
        if (!hull.isEmpty()) {
            Candidate first = null;
            for (Candidate candidate : roster) {
                if (candidate == null || !hull.equals(candidate.hullId())) {
                    continue;
                }
                if (first == null) {
                    first = candidate;
                }
                // Several ships of one class: prefer one that is still deployable over the first
                // row, or a request for the second Hammerhead resolves to the live first one and
                // the authority answers ALREADY_PRESENT for a hull the player does not have in
                // the fight.
                if (!candidate.live() && !candidate.dead() && !candidate.mothballed()) {
                    return candidate;
                }
            }
            return first;
        }
        return null;
    }

    /**
     * The hull a local deployment in the client's arena should ask the authority for.
     *
     * <p>The arena's own hulls are projected fleet members made by the engine ({@code
     * CoopLiveCombatClient.buildSyncedMember}) or the arena's marker; their fleet member ids are
     * not this player's campaign fleet ids, so matching only the member id missed every one of
     * them and the hull stayed on the caller's screen only. The order here is:
     *
     * <ol>
     *   <li>the member id, when the ids happen to be the same (an older peer or a hull spawned from
     *       the campaign fleet);</li>
     *   <li>the hull id, picking a hull of that class that is not already live, dead, mothballed
     *       or in flight;</li>
     *   <li>the next deployable hull of the fleet, so a locally deployed arena marker/dummy still
     *       turns into a real reinforcement both players can see instead of a silent local ship.</li>
     * </ol>
     */
    public static Candidate resolveLocalDeploy(String localMemberId, String localHullId,
                                               List<Candidate> roster,
                                               CoopAllyDeployFilter.Mode mode,
                                               Set<String> inFlight) {
        if (roster == null || roster.isEmpty()) {
            return null;
        }
        String member = clean(localMemberId);
        if (!member.isEmpty()) {
            for (Candidate candidate : roster) {
                if (candidate != null && member.equals(candidate.memberId())) {
                    return candidate;
                }
            }
        }
        String hull = clean(localHullId);
        if (!hull.isEmpty()) {
            String chosenByHull = null;
            for (Candidate candidate : roster) {
                if (candidate == null || candidate.memberId().isEmpty()
                        || !hull.equals(candidate.hullId())) {
                    continue;
                }
                chosenByHull = candidate.memberId();
                if (offerable(candidate, mode, inFlight)) {
                    return candidate;
                }
            }
            if (chosenByHull != null) {
                // The class exists in the fleet, but every hull of it is live/dead/etc.: hand the
                // caller the first one so it can name the reason instead of silently skipping.
                return resolve("", hull, roster);
            }
        }
        return next(roster, mode, inFlight);
    }

    /**
     * Whether a campaign fleet hull is already represented in the fight.
     *
     * <p>The spawn stream names authority mirror member ids, which are freshly created engine ids
     * and never equal to this player's campaign fleet ids. Recognising a live hull therefore also
     * matches the streamed ship name (and a streamed member id when one does match). A hull that
     * was granted/settled through a verdict is matched by its campaign id, which is the id the
     * request carried.
     */
    public static boolean isCampaignHullLive(String memberId, String hullId, String shipName,
                                             List<LiveHull> live, Set<String> settled) {
        String member = clean(memberId);
        String name = clean(shipName);
        if (member.isEmpty()) {
            return false;
        }
        if (settled != null && settled.contains(member)) {
            return true;
        }
        if (live == null) {
            return false;
        }
        for (LiveHull hull : live) {
            if (hull == null) {
                continue;
            }
            if (member.equals(hull.memberId())) {
                return true;
            }
            if (!name.isEmpty() && name.equals(hull.shipName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean offerable(Candidate candidate, CoopAllyDeployFilter.Mode mode,
                                     Set<String> inFlight) {
        CoopAllyDeployFilter.Mode effectiveMode =
                mode == null ? CoopAllyDeployFilter.Mode.COMBAT : mode;
        if (candidate.memberId().isEmpty() || candidate.live() || candidate.dead()
                || candidate.mothballed()) {
            return false;
        }
        if (candidate.civilian() && CoopAllyDeployFilter.keepsCivilianHulls(effectiveMode)) {
            return false;
        }
        return inFlight == null || !inFlight.contains(candidate.memberId());
    }

    /**
     * The authority's decision for one request, and the latch that makes it idempotent: a granted
     * member is remembered per battle and per owner, `MAX_PER_BATTLE` caps one player's additions,
     * and a hull already live (or already granted) never gets a second ship.
     */
    public static final class Latch {

        /** {@code battle\0owner} -> the member ids this player has already added. */
        private final Map<String, Set<String>> grantedByBattleOwner = new LinkedHashMap<>();

        /**
         * Decides one request. Never mutates the roster; mutates only the ledger of grants, and only
         * on {@link State#GRANTED}.
         */
        public Result admit(String battleId, String ownerId, String memberId, String hullId,
                            List<Candidate> roster, CoopAllyDeployFilter.Mode mode) {
            String battle = clean(battleId);
            if (battle.isEmpty()) {
                return Result.refused(Reason.NO_BATTLE, memberId, hullId);
            }
            if (roster == null || roster.isEmpty()) {
                return Result.refused(Reason.NOT_IN_MIRROR, memberId, hullId);
            }
            Candidate chosen = resolve(memberId, hullId, roster);
            if (chosen == null) {
                return Result.refused(hasMember(roster, memberId)
                        ? Reason.NOT_IN_MIRROR : Reason.UNKNOWN_MEMBER, memberId, hullId);
            }
            CoopAllyDeployFilter.Mode effectiveMode =
                    mode == null ? CoopAllyDeployFilter.Mode.COMBAT : mode;
            // A hull the request cannot match is reported by the candidate it did match, so the
            // caller's log names the same member the verdict will carry.
            if (chosen.live()) {
                return new Result(State.ALREADY_PRESENT, Reason.ALREADY_PRESENT,
                        chosen.memberId(), chosen.hullId());
            }
            if (chosen.dead()) {
                return Result.refused(Reason.HULL_DEAD, chosen.memberId(), chosen.hullId());
            }
            if (chosen.mothballed()) {
                return Result.refused(Reason.MOTHBALLED, chosen.memberId(), chosen.hullId());
            }
            if (!CoopAllyDeployFilter.shouldDeploy(chosen.mothballed(), chosen.civilian(),
                    effectiveMode)) {
                return Result.refused(Reason.CIVILIAN, chosen.memberId(), chosen.hullId());
            }
            String ledgerKey = ledgerKey(battle, ownerId);
            Set<String> granted = grantedByBattleOwner.get(ledgerKey);
            if (granted != null && granted.contains(chosen.memberId())) {
                // A reliable resend, or a press repeated while the spawn was in flight: the hull is
                // this battle's already, and a second ship of it is exactly the phantom fleet.
                return new Result(State.ALREADY_PRESENT, Reason.ALREADY_REQUESTED,
                        chosen.memberId(), chosen.hullId());
            }
            int count = granted == null ? 0 : granted.size();
            if (count >= MAX_PER_BATTLE) {
                return Result.refused(Reason.LIMIT_REACHED, chosen.memberId(), chosen.hullId());
            }
            grantedByBattleOwner.computeIfAbsent(ledgerKey, ignored -> new LinkedHashSet<>())
                    .add(chosen.memberId());
            return new Result(State.GRANTED, Reason.NONE, chosen.memberId(), chosen.hullId());
        }

        /** Forgets a grant the engine could not honour, so the player's next press can retry. */
        public void forget(String battleId, String ownerId, String memberId) {
            Set<String> granted = grantedByBattleOwner.get(ledgerKey(battleId, ownerId));
            if (granted != null) {
                granted.remove(clean(memberId));
            }
        }

        /** Whether this player already added this member to this battle. */
        public boolean wasGranted(String battleId, String ownerId, String memberId) {
            Set<String> granted = grantedByBattleOwner.get(ledgerKey(battleId, ownerId));
            return granted != null && granted.contains(clean(memberId));
        }

        /** How many hulls this player has added to this battle. */
        public int grantedCount(String battleId, String ownerId) {
            Set<String> granted = grantedByBattleOwner.get(ledgerKey(battleId, ownerId));
            return granted == null ? 0 : granted.size();
        }

        /** Every member this player has added, for the reply/log path and for the tests. */
        public Set<String> grantedMembers(String battleId, String ownerId) {
            Set<String> granted = grantedByBattleOwner.get(ledgerKey(battleId, ownerId));
            return granted == null ? Set.of() : Set.copyOf(granted);
        }

        /** A battle (or a whole session) is over: no grant of it means anything. */
        public void reset() {
            grantedByBattleOwner.clear();
        }

        private static String ledgerKey(String battleId, String ownerId) {
            return clean(battleId) + "\u0000" + clean(ownerId);
        }

        private static boolean hasMember(List<Candidate> roster, String memberId) {
            String member = clean(memberId);
            if (member.isEmpty()) {
                return false;
            }
            for (Candidate candidate : roster) {
                if (candidate != null && member.equals(candidate.memberId())) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * The one line both sides log per request/verdict, in its fixed grep shape:
     * {@code Coop reinforcement: client requests member=… hull=… battle=… state=… reason=…}.
     * {@code <unknown>} stands in for an empty id so the line always has the same field count.
     */
    public static String diagnosticLine(String memberId, String hullId, String battleId,
                                        State state, Reason reason) {
        return "Coop reinforcement: client requests member=" + orUnknown(memberId)
                + " hull=" + orUnknown(hullId)
                + " battle=" + orUnknown(battleId)
                + " state=" + (state == null ? State.REQUESTED : state).logName()
                + " reason=" + (reason == null ? Reason.NONE : reason).logName();
    }

    private static String orUnknown(String value) {
        String text = clean(value);
        return text.isEmpty() ? "<unknown>" : text;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }
}

package coop.combat;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The spawn gate on the <em>authority</em> side of a live battle: one hull, one ship, one
 * {@code netId} - whichever code path put that hull into the engine.
 *
 * <p><b>Why a second latch was needed.</b> 0.5.2 taught the deploy loop to be idempotent
 * ({@link CoopMirrorDeployGuard}), and the player still reported the extra fleet. The deploy guard
 * has two holes that no amount of care inside it can close:
 *
 * <ol>
 *   <li>It is <em>per owner key</em>. {@code CoopBattleBridge.mirrorDeployTargets} falls back to the
 *       anonymous {@code ""} slot while the invitation path and the once-a-second retry both pass
 *       the real player id, and the two write independent per-hull counts; a hull deployed under one
 *       key is "wanted" under the other. It also keeps a global member-id set, so the same member id
 *       can never be re-spawned - but only while the guard lives.</li>
 *   <li>It is <em>resettable mid-battle</em>: {@code clearPartnerMirrorFleet()} (a battle-end edge,
 *       including a spurious one) and {@code beginLocalBattle} (a new begin edge) both call
 *       {@code deployGuard.reset()}. After a reset the guard has forgotten the fleet while the
 *       engine still holds it, so the whole mirror is spawned a second time - the same fleet members,
 *       hence the same {@code getFleetMemberId()}, hence a second {@code COMBAT_SPAWN} under a fresh
 *       {@code netId} for a hull the client already has.</li>
 * </ol>
 *
 * <p>This gate is fed by the engine's own truth instead: {@code CoopLiveCombatAuthority} asks it
 * before it hands a ship a {@code netId}, so it knows every hull that is <em>really</em> in this
 * simulation regardless of which path spawned it, which owner key that path used, or how many
 * latches were reset in between. A deploy path additionally asks it before it spawns, so the spawn
 * itself can be refused instead of merely hidden from the wire.
 *
 * <p><b>One table per battle (R13).</b> Pauses are becoming per-cell and two battles may run at once
 * on the same machine - one player in an arena, another in a simulation in another system - so the
 * state is no longer a single set of maps on the instance. Every battle id owns a
 * {@link BattleGateState}: its own live hulls, its own netId index, its own hints, its own counters.
 * A second battle therefore never sees the first battle's admissions or refusals, and because a
 * {@code netId} is minted per authority it is only unique <em>inside</em> a battle - the same netId
 * in two battles is two different hulls, and the per-battle {@code memberByNetId} keeps them apart.
 * The single-battle behaviour is unchanged: with one battle id in play every method reads the table
 * that id owns, and the no-battleId overloads read the battle last named by
 * {@link #beginBattle(String)}, which in a one-battle machine is always that battle.
 *
 * <p>The identity of a hull here is its <b>fleet member id</b>. The owner and hull id travel in the
 * record and in the log line, but they are deliberately not part of the key: the owner stamp of one
 * hull changes mid-battle (an unarmed client's hulls are stamped {@code ""}, then with the player id
 * once the client arms), and a key that includes the owner would let exactly that transition through
 * as a "different" hull - which is the reported phantom. A hull of the same type but a different
 * member is admitted; that is a second ship of a class, not a second copy of a ship.
 *
 * <p>Exempt, by design: fighters and station modules, whose member id is the parent's, and a hull
 * with no member id at all (a test proxy, a mod's unbound hull) - there is nothing stable to key on,
 * and refusing those would break spawning outright.
 *
 * <p><b>Every authority-side path goes through it</b>, because discovery is the only door to the
 * wire: an ordinary joint battle, a PvP duel (the guest's side-1 hulls), an observer's fleet and the
 * sandbox range all get their netIds there. The sandbox is covered by the same rule and needs no
 * exception: {@code CoopSandboxAuthority} mints a fresh {@code sbx_N} member id for every hull it
 * spawns (a clone and a rebuild included), so a second live ship of one member cannot occur there -
 * and if it ever did, the refusal line with {@code source=sandbox} is exactly the report wanted.
 *
 * <p>What it deliberately does <em>not</em> do is police how many hulls of a <em>class</em> the
 * battle has: a rebuilt mirror roster hands the same ships new member ids, and only
 * {@link CoopMirrorDeployGuard}'s per-(owner, hull) count can see that. The two are complementary -
 * the guard stops a re-deploy, this gate stops a second announcement.
 *
 * <p>No engine class, no clock of its own, no I/O: the whole rule is unit-testable. See
 * {@code CoopAuthoritySpawnGateTest}.
 */
public final class CoopAuthoritySpawnGate {

    /**
     * Which authority-side path produced a hull. Fixed vocabulary: it is printed in the refusal line
     * and in the periodic audit, so a log reader can tell a first-battle deploy from the per-second
     * retry, a resync-triggered spawn from a sandbox one.
     */
    public enum Source {
        /** {@code CoopBattleBridge.deployPartnerMirrorIfMissing} on the invitation's begin edge. */
        DEPLOY("deploy"),
        /** The once-a-second drop-in retry while a mirror hull is missing or no client is seated. */
        HOTDEPLOY("hotdeploy"),
        /** Discovered in the engine with no coop path claiming it (vanilla's own deploy, a join). */
        SESSION("session"),
        /** A hull that appeared on the frame following a spawn-replay request. */
        RESYNC("resync"),
        /**
         * A hull a guest asked for mid-battle ({@code CoopBattleBridge.reinforcePartnerMirrorMember}):
         * the deliberate exception to a one-ship join, and its own audit bucket so the log says
         * whether the extra hull came from a request or from a deploy pass.
         */
        REINFORCE("reinforce"),
        /** {@code CoopSandboxAuthority}: spawning there is a feature, not a duplicate. */
        SANDBOX("sandbox");

        private final String logName;

        Source(String logName) {
            this.logName = logName;
        }

        /** The token this source is logged under; stable, greppable, never translated. */
        public String logName() {
            return logName;
        }
    }

    /** Verdict on one hull. {@link Reason#NONE} means "give it a netId / spawn it". */
    public enum Reason {
        /** Admitted: this member is not live in this battle. */
        NONE("none"),
        /** Another ship of this same fleet member is already live under a different netId. */
        DUPLICATE_MEMBER("duplicate-member"),
        /** Fighters, station modules and unnamed hulls are never keyed. */
        EXEMPT("exempt");

        private final String logName;

        Reason(String logName) {
            this.logName = logName;
        }

        public String logName() {
            return logName;
        }
    }

    /** The verdict, and everything the caller needs to log it. */
    public record Admission(boolean admitted, Reason reason, String memberId, String hullId,
                            int owner, int netId, int liveNetId, Source source,
                            boolean firstReport) {

        public Admission {
            memberId = memberId == null ? "" : memberId.trim();
            hullId = hullId == null ? "" : hullId.trim();
            reason = reason == null ? Reason.NONE : reason;
            source = source == null ? Source.SESSION : source;
        }

        /**
         * The one INFO line for a refused duplicate deployment, in its fixed grep shape:
         * {@code Coop spawn refused duplicate member=… hull=… owner=… source=… netId=…}.
         * {@code netId} is the netId the hull is <em>already</em> streamed under - the twin this
         * frame would have duplicated, which is what makes the line actionable.
         */
        public String refusalLine() {
            return "Coop spawn refused duplicate member=" + (memberId.isEmpty() ? "<unknown>" : memberId)
                    + " hull=" + (hullId.isEmpty() ? "<unknown>" : hullId)
                    + " owner=" + (owner <= 0 ? "1:1" : String.valueOf(owner))
                    + " source=" + source.logName()
                    + " netId=" + liveNetId;
        }
    }

    /** One hull that is live in the authority's engine right now. */
    private record Live(int netId, String hullId, int owner, Source source) {
    }

    /**
     * Everything one battle knows: the hulls it streamed, the hints its deploy paths left, and the
     * counters the audit line prints. Nothing in here is shared with another battle - that is the
     * whole point of the split, since a netId and a fleet member id only mean something inside the
     * battle that minted them.
     */
    private static final class BattleGateState {
        /** Member id -> the hull that owns it in this battle. */
        final Map<String, Live> liveByMember = new LinkedHashMap<>();
        /** NetId -> member id, so a removal can clear the right record. */
        final Map<Integer, String> memberByNetId = new LinkedHashMap<>();
        /** Member id -> the path that is about to spawn it (a hint, consumed on admission). */
        final Map<String, Source> expectedSource = new LinkedHashMap<>();
        /** Member ids already admitted once in this battle. */
        final Set<String> seenMembers = new LinkedHashSet<>();
        /** Refusals already reported, keyed for grep-friendly once-only logging. */
        final Set<String> reported = new LinkedHashSet<>();

        final Map<Source, Integer> admittedBySource = new LinkedHashMap<>();
        final Map<Source, Integer> refusedBySource = new LinkedHashMap<>();

        int admitted;
        int refused;
        long resyncWindowEndMillis;

        void clear() {
            liveByMember.clear();
            memberByNetId.clear();
            expectedSource.clear();
            seenMembers.clear();
            reported.clear();
            admittedBySource.clear();
            refusedBySource.clear();
            admitted = 0;
            refused = 0;
            resyncWindowEndMillis = 0L;
        }
    }

    private static final CoopAuthoritySpawnGate INSTANCE = new CoopAuthoritySpawnGate();

    /**
     * The authority's gate, one instance per machine and one table per battle. Two battles may run
     * on this machine at the same time (R13), so nothing here is global: a battle's hulls and
     * counters live under its own id and are released with {@link #close(String)}.
     */
    public static CoopAuthoritySpawnGate instance() {
        return INSTANCE;
    }

    /** Battle id -> that battle's own hull table and counters. Bounded by {@link #close(String)}. */
    private final Map<String, BattleGateState> statesByBattle = new LinkedHashMap<>();

    /**
     * The battle the overloads without an explicit id speak about: the last one named by
     * {@link #beginBattle(String)}. In a one-battle machine that is the only battle there is; with
     * two battles in flight, code that knows its battle id passes it instead of relying on this.
     */
    private String currentBattleId = "";

    private static String key(String battleId) {
        return battleId == null ? "" : battleId.trim();
    }

    /** This battle's table, created empty on first touch. */
    private BattleGateState state(String battleId) {
        return statesByBattle.computeIfAbsent(key(battleId), ignored -> new BattleGateState());
    }

    /** This battle's table, or {@code null} when the battle has nothing recorded - never creates. */
    private BattleGateState stateOrNull(String battleId) {
        return statesByBattle.get(key(battleId));
    }

    /** The battle the no-battleId overloads read and write. */
    private BattleGateState current() {
        return state(currentBattleId);
    }

    /** The battle the no-battleId overloads speak about; empty when no battle is open. */
    public String currentBattleId() {
        return currentBattleId;
    }

    /**
     * Answers whether {@code netId} may be announced for this hull in the current battle.
     *
     * @param memberId the fleet member id - the identity of the hull
     * @param owner    the engine owner the frame will carry, for the log and the record
     * @param hullId   the hull class, for the log and the record
     * @param netId    the netId the caller intends to hand out
     * @param source   which authority-side path this is
     * @param fighter  fighters share their parent's member id and are exempt
     * @param module   station modules share their parent's member id and are exempt
     */
    public Admission admit(String memberId, int owner, String hullId, int netId, Source source,
                           boolean fighter, boolean module) {
        return admit(currentBattleId, memberId, owner, hullId, netId, source, fighter, module);
    }

    /**
     * {@link #admit(String, int, String, int, Source, boolean, boolean)} for one named battle: the
     * verdict is decided against that battle's hulls only, so the same fleet member may be live in
     * two battles at once and the same netId in two battles is two different ships.
     */
    public Admission admit(String battleId, String memberId, int owner, String hullId, int netId,
                           Source source, boolean fighter, boolean module) {
        BattleGateState st = state(battleId);
        String member = memberId == null ? "" : memberId.trim();
        String hull = hullId == null ? "" : hullId.trim();
        Source from = source == null ? Source.SESSION : source;
        if (from == Source.SESSION) {
            // The caller's default is "nothing claimed this hull"; a deploy path's hint is the more
            // specific answer and wins, so the audit attributes the spawn to the path that made it.
            Source hinted = member.isEmpty() ? null : st.expectedSource.get(member);
            if (hinted != null) {
                from = hinted;
            }
        }
        if (fighter || module || member.isEmpty()) {
            return new Admission(true, Reason.EXEMPT, member, hull, owner, netId, netId, from, false);
        }
        Live live = st.liveByMember.get(member);
        if (live != null) {
            return refuse(st, member, hull, owner, live, from);
        }
        st.liveByMember.put(member, new Live(netId, hull, owner, from));
        st.memberByNetId.put(netId, member);
        st.seenMembers.add(member);
        st.admitted++;
        st.admittedBySource.merge(from, 1, Integer::sum);
        // A hint is one-shot: it describes the spawn that produced this hull and nothing after it.
        st.expectedSource.remove(member);
        return new Admission(true, Reason.NONE, member, hull, owner, netId, netId, from, false);
    }

    /**
     * Asks, without admitting anything, whether a hull a deploy path is about to spawn is already
     * live in the current battle. Returns {@code null} when it is not, i.e. "go ahead".
     */
    public Admission refusalFor(String memberId, int owner, String hullId, Source source) {
        return refusalFor(currentBattleId, memberId, owner, hullId, source);
    }

    /** {@link #refusalFor(String, int, String, Source)} against one named battle. */
    public Admission refusalFor(String battleId, String memberId, int owner, String hullId,
                                Source source) {
        String member = memberId == null ? "" : memberId.trim();
        if (member.isEmpty()) {
            return null;
        }
        BattleGateState st = stateOrNull(battleId);
        if (st == null) {
            return null;
        }
        Live live = st.liveByMember.get(member);
        if (live == null) {
            return null;
        }
        return refuse(st, member, hullId, owner, live, source == null ? Source.DEPLOY : source);
    }

    private Admission refuse(BattleGateState st, String member, String hull, int owner, Live live,
                             Source source) {
        st.refused++;
        st.refusedBySource.merge(source, 1, Integer::sum);
        String key = member + "|" + live.netId() + "|" + source.logName();
        boolean first = st.reported.add(key);
        return new Admission(false, Reason.DUPLICATE_MEMBER, member, hull, owner,
                live.netId(), live.netId(), source, first);
    }

    /** The hull left the engine (died, hulked, retreated, swept): its member may be spawned again. */
    public void noteRemoved(int netId) {
        noteRemoved(currentBattleId, netId);
    }

    /**
     * {@link #noteRemoved(int)} in one named battle. A netId is only unique inside its own battle,
     * so a removal must be booked against the battle that streamed that hull - otherwise the same
     * netId in a second battle would clear the wrong member.
     */
    public void noteRemoved(String battleId, int netId) {
        BattleGateState st = stateOrNull(battleId);
        if (st == null) {
            return;
        }
        String member = st.memberByNetId.remove(netId);
        if (member == null) {
            return;
        }
        Live live = st.liveByMember.get(member);
        if (live != null && live.netId() == netId) {
            st.liveByMember.remove(member);
        }
    }

    /** Whether this fleet member already has a live ship in the current battle. */
    public boolean isLive(String memberId) {
        return isLive(currentBattleId, memberId);
    }

    /** {@link #isLive(String)} in one named battle. */
    public boolean isLive(String battleId, String memberId) {
        String member = memberId == null ? "" : memberId.trim();
        if (member.isEmpty()) {
            return false;
        }
        BattleGateState st = stateOrNull(battleId);
        return st != null && st.liveByMember.containsKey(member);
    }

    /** The netId a live member is streamed under in the current battle, or 0 when it has none. */
    public int liveNetId(String memberId) {
        return liveNetId(currentBattleId, memberId);
    }

    /** {@link #liveNetId(String)} in one named battle. */
    public int liveNetId(String battleId, String memberId) {
        String member = memberId == null ? "" : memberId.trim();
        if (member.isEmpty()) {
            return 0;
        }
        BattleGateState st = stateOrNull(battleId);
        Live live = st == null ? null : st.liveByMember.get(member);
        return live == null ? 0 : live.netId();
    }

    /**
     * Records which path is about to spawn this member in the current battle, so the discovery that
     * follows can attribute the spawn to it. Purely diagnostic: a missing hint reads as
     * {@link Source#SESSION}.
     */
    public void expect(String memberId, Source source) {
        expect(currentBattleId, memberId, source);
    }

    /** {@link #expect(String, Source)} in one named battle. */
    public void expect(String battleId, String memberId, Source source) {
        String member = memberId == null ? "" : memberId.trim();
        if (member.isEmpty() || source == null) {
            return;
        }
        state(battleId).expectedSource.put(member, source);
    }

    /**
     * Marks the next few seconds of the current battle as "anything that appears now came out of a
     * spawn replay". A replay never creates a new netId by itself; a hull that does appear in that
     * window is a re-deploy triggered by the resync, and the audit should say so.
     */
    public void noteResyncWindow(long nowMillis, long durationMillis) {
        noteResyncWindow(currentBattleId, nowMillis, durationMillis);
    }

    /** {@link #noteResyncWindow(long, long)} in one named battle. */
    public void noteResyncWindow(String battleId, long nowMillis, long durationMillis) {
        state(battleId).resyncWindowEndMillis = nowMillis + Math.max(0L, durationMillis);
    }

    /** The path a hull belongs to: an explicit hint, the resync window, else the plain session. */
    public Source sourceFor(String memberId, long nowMillis) {
        return sourceFor(currentBattleId, memberId, nowMillis);
    }

    /** {@link #sourceFor(String, long)} in one named battle. */
    public Source sourceFor(String battleId, String memberId, long nowMillis) {
        String member = memberId == null ? "" : memberId.trim();
        BattleGateState st = stateOrNull(battleId);
        if (st == null) {
            return Source.SESSION;
        }
        Source hinted = member.isEmpty() ? null : st.expectedSource.get(member);
        if (hinted != null) {
            return hinted;
        }
        return nowMillis < st.resyncWindowEndMillis ? Source.RESYNC : Source.SESSION;
    }

    /**
     * Names the battle the no-battleId overloads describe. A battle that has never been seen starts
     * with an empty table; a battle that is already open keeps it, which is what keeps an arena that
     * is re-armed under the same id (a re-entry) from being mistaken for a new one.
     *
     * <p>Calling this with a <em>different</em> id no longer wipes the previous battle (R13: two
     * battles can be live at once) - it only moves the "current battle" pointer. A battle is
     * forgotten when it ends: {@link #close(String)}.
     */
    public void beginBattle(String battleId) {
        String id = key(battleId);
        if (id.equals(currentBattleId)) {
            return;
        }
        state(id);
        currentBattleId = id;
    }

    /**
     * Resets the <b>current</b> battle (the one last named by {@link #beginBattle(String)}) to a
     * clean table: no hulls, no hints, no counters, no resync window. Other battles in flight are
     * untouched - use {@link #reset(String)} to name one.
     *
     * <p>With <b>no</b> current battle ({@code currentBattleId} empty, i.e. nothing was ever begun
     * or the last battle was closed) it clears <b>every</b> table, which is the old pre-R13 meaning
     * of "reset the gate" and what a test or a shutdown path wants.
     */
    public void reset() {
        if (currentBattleId.isEmpty()) {
            statesByBattle.clear();
            return;
        }
        BattleGateState st = statesByBattle.get(currentBattleId);
        if (st != null) {
            st.clear();
        }
    }

    /** Resets one named battle and nothing else; an unknown id is already clean and stays absent. */
    public void reset(String battleId) {
        BattleGateState st = statesByBattle.get(key(battleId));
        if (st != null) {
            st.clear();
        }
    }

    /**
     * Forgets a battle entirely: its hull table, its counters and its place in the map. Called when
     * a battle ends, so a long session with many battles does not accumulate dead tables. Admitting
     * into a closed battle starts a fresh one, exactly as a new battle would.
     */
    public void close(String battleId) {
        String id = key(battleId);
        statesByBattle.remove(id);
        if (id.equals(currentBattleId)) {
            currentBattleId = "";
        }
    }

    /** How many battle tables are open; a diagnostic for "did the closed battle get released". */
    public int battleCount() {
        return statesByBattle.size();
    }

    /** The ids of the open battle tables, in the order they were first seen. */
    public Set<String> battleIds() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(statesByBattle.keySet()));
    }

    public int admittedCount() {
        return admittedCount(currentBattleId);
    }

    public int admittedCount(String battleId) {
        BattleGateState st = stateOrNull(battleId);
        return st == null ? 0 : st.admitted;
    }

    public int refusedCount() {
        return refusedCount(currentBattleId);
    }

    public int refusedCount(String battleId) {
        BattleGateState st = stateOrNull(battleId);
        return st == null ? 0 : st.refused;
    }

    public int uniqueMemberCount() {
        return uniqueMemberCount(currentBattleId);
    }

    public int uniqueMemberCount(String battleId) {
        BattleGateState st = stateOrNull(battleId);
        return st == null ? 0 : st.seenMembers.size();
    }

    public int liveCount() {
        return liveCount(currentBattleId);
    }

    public int liveCount(String battleId) {
        BattleGateState st = stateOrNull(battleId);
        return st == null ? 0 : st.liveByMember.size();
    }

    /**
     * One line every few seconds on the authority: how many hulls it announced, how many distinct
     * fleet members that is, which path produced them, and how many second copies were refused. A
     * {@code spawned} count well above {@code uniqueMembers} is normal (fighters and replacements);
     * any non-zero {@code refused} is the phantom this gate exists for. The trailing
     * {@code battle=…} names the table the numbers came from, so two battles' audits cannot be mixed
     * up in one log.
     */
    public String auditLine() {
        return auditLine(currentBattleId);
    }

    /** {@link #auditLine()} for one named battle. */
    public String auditLine(String battleId) {
        String id = key(battleId);
        BattleGateState st = stateOrNull(id);
        int admitted = st == null ? 0 : st.admitted;
        int refused = st == null ? 0 : st.refused;
        int unique = st == null ? 0 : st.seenMembers.size();
        int live = st == null ? 0 : st.liveByMember.size();
        Map<Source, Integer> admittedBySource = st == null ? Map.of() : st.admittedBySource;
        Map<Source, Integer> refusedBySource = st == null ? Map.of() : st.refusedBySource;
        return "Coop authority spawn audit: spawned=" + admitted
                + " uniqueMembers=" + unique
                + " live=" + live
                + " bySource=" + sourceLine(admittedBySource)
                + " refused=" + refused
                + " refusedBySource=" + sourceLine(refusedBySource)
                + " battle=" + (id.isEmpty() ? "<none>" : id);
    }

    private static String sourceLine(Map<Source, Integer> counts) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Source source : Source.values()) {
            if (!first) {
                sb.append(' ');
            }
            first = false;
            Integer value = counts.get(source);
            sb.append(source.logName()).append('=').append(value == null ? 0 : value);
        }
        return sb.append('}').toString();
    }
}

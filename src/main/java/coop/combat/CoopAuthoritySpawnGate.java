package coop.combat;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The one spawn gate on the <em>authority</em> side of a live battle: one hull, one ship, one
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

    private static final CoopAuthoritySpawnGate INSTANCE = new CoopAuthoritySpawnGate();

    /** The authority's gate; only one battle runs per machine, and {@link #reset()} starts it fresh. */
    public static CoopAuthoritySpawnGate instance() {
        return INSTANCE;
    }

    /** Member id -> the hull that owns it in this battle. */
    private final Map<String, Live> liveByMember = new LinkedHashMap<>();
    /** NetId -> member id, so a removal can clear the right record. */
    private final Map<Integer, String> memberByNetId = new LinkedHashMap<>();
    /** Member id -> the path that is about to spawn it (a hint, consumed on admission). */
    private final Map<String, Source> expectedSource = new LinkedHashMap<>();
    /** Member ids already admitted once in this battle. */
    private final Set<String> seenMembers = new LinkedHashSet<>();
    /** Refusals already reported, keyed for grep-friendly once-only logging. */
    private final Set<String> reported = new LinkedHashSet<>();

    private final Map<Source, Integer> admittedBySource = new LinkedHashMap<>();
    private final Map<Source, Integer> refusedBySource = new LinkedHashMap<>();

    private String battleId = "";
    private int admitted;
    private int refused;
    private long resyncWindowEndMillis;

    /**
     * Answers whether {@code netId} may be announced for this hull.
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
        String member = memberId == null ? "" : memberId.trim();
        String hull = hullId == null ? "" : hullId.trim();
        Source from = source == null ? Source.SESSION : source;
        if (from == Source.SESSION) {
            // The caller's default is "nothing claimed this hull"; a deploy path's hint is the more
            // specific answer and wins, so the audit attributes the spawn to the path that made it.
            Source hinted = member.isEmpty() ? null : expectedSource.get(member);
            if (hinted != null) {
                from = hinted;
            }
        }
        if (fighter || module || member.isEmpty()) {
            return new Admission(true, Reason.EXEMPT, member, hull, owner, netId, netId, from, false);
        }
        Live live = liveByMember.get(member);
        if (live != null) {
            return refuse(member, hull, owner, live, from);
        }
        liveByMember.put(member, new Live(netId, hull, owner, from));
        memberByNetId.put(netId, member);
        seenMembers.add(member);
        admitted++;
        admittedBySource.merge(from, 1, Integer::sum);
        // A hint is one-shot: it describes the spawn that produced this hull and nothing after it.
        expectedSource.remove(member);
        return new Admission(true, Reason.NONE, member, hull, owner, netId, netId, from, false);
    }

    /**
     * Asks, without admitting anything, whether a hull a deploy path is about to spawn is already
     * live. Returns {@code null} when it is not, i.e. "go ahead".
     */
    public Admission refusalFor(String memberId, int owner, String hullId, Source source) {
        String member = memberId == null ? "" : memberId.trim();
        if (member.isEmpty()) {
            return null;
        }
        Live live = liveByMember.get(member);
        if (live == null) {
            return null;
        }
        return refuse(member, hullId, owner, live, source == null ? Source.DEPLOY : source);
    }

    private Admission refuse(String member, String hull, int owner, Live live, Source source) {
        refused++;
        refusedBySource.merge(source, 1, Integer::sum);
        String key = member + "|" + live.netId() + "|" + source.logName();
        boolean first = reported.add(key);
        return new Admission(false, Reason.DUPLICATE_MEMBER, member, hull, owner,
                live.netId(), live.netId(), source, first);
    }

    /** The hull left the engine (died, hulked, retreated, swept): its member may be spawned again. */
    public void noteRemoved(int netId) {
        String member = memberByNetId.remove(netId);
        if (member == null) {
            return;
        }
        Live live = liveByMember.get(member);
        if (live != null && live.netId() == netId) {
            liveByMember.remove(member);
        }
    }

    /** Whether this fleet member already has a live ship in this battle. */
    public boolean isLive(String memberId) {
        String member = memberId == null ? "" : memberId.trim();
        return !member.isEmpty() && liveByMember.containsKey(member);
    }

    /** The netId a live member is streamed under, or 0 when it has none. */
    public int liveNetId(String memberId) {
        String member = memberId == null ? "" : memberId.trim();
        Live live = member.isEmpty() ? null : liveByMember.get(member);
        return live == null ? 0 : live.netId();
    }

    /**
     * Records which path is about to spawn this member, so the discovery that follows can attribute
     * the spawn to it. Purely diagnostic: a missing hint reads as {@link Source#SESSION}.
     */
    public void expect(String memberId, Source source) {
        String member = memberId == null ? "" : memberId.trim();
        if (member.isEmpty() || source == null) {
            return;
        }
        expectedSource.put(member, source);
    }

    /**
     * Marks the next few seconds as "anything that appears now came out of a spawn replay". A replay
     * never creates a new netId by itself; a hull that does appear in that window is a re-deploy
     * triggered by the resync, and the audit should say so.
     */
    public void noteResyncWindow(long nowMillis, long durationMillis) {
        resyncWindowEndMillis = nowMillis + Math.max(0L, durationMillis);
    }

    /** The path a hull belongs to: an explicit hint, the resync window, else the plain session. */
    public Source sourceFor(String memberId, long nowMillis) {
        String member = memberId == null ? "" : memberId.trim();
        Source hinted = member.isEmpty() ? null : expectedSource.get(member);
        if (hinted != null) {
            return hinted;
        }
        return nowMillis < resyncWindowEndMillis ? Source.RESYNC : Source.SESSION;
    }

    /**
     * Names the battle this gate is describing. A different id starts a fresh gate: the hulls and
     * netIds of the previous arena mean nothing here. Called by discovery before it walks the ship
     * list, which is what makes the gate safe to hold statically across battles - and what keeps an
     * arena that is re-armed under the same id (a re-entry) from being mistaken for a new one.
     */
    public void beginBattle(String battleId) {
        String id = battleId == null ? "" : battleId.trim();
        if (id.equals(this.battleId)) {
            return;
        }
        reset();
        this.battleId = id;
    }

    /** A new battle (or a rebuilt one) starts with no hulls and no history. */
    public void reset() {
        battleId = "";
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

    public int admittedCount() {
        return admitted;
    }

    public int refusedCount() {
        return refused;
    }

    public int uniqueMemberCount() {
        return seenMembers.size();
    }

    public int liveCount() {
        return liveByMember.size();
    }

    /**
     * One line every few seconds on the authority: how many hulls it announced, how many distinct
     * fleet members that is, which path produced them, and how many second copies were refused. A
     * {@code spawned} count well above {@code uniqueMembers} is normal (fighters and replacements);
     * any non-zero {@code refused} is the phantom this gate exists for.
     */
    public String auditLine() {
        return "Coop authority spawn audit: spawned=" + admitted
                + " uniqueMembers=" + seenMembers.size()
                + " live=" + liveByMember.size()
                + " bySource=" + sourceLine(admittedBySource)
                + " refused=" + refused
                + " refusedBySource=" + sourceLine(refusedBySource);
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

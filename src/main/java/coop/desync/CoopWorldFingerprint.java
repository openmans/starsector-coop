package coop.desync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * R4-2: the deterministic digest of the campaign state both players are supposed to share.
 *
 * <p><b>What it is for.</b> Every existing desync detector in this mod fires on a reject boundary -
 * the lobby, the handshake, the seed lock, a resume. A world that quietly drifted after those
 * boundaries (one colony founded on one engine only, a reputation table that never caught up, an
 * NPC population the mirror lost) is invisible until somebody notices a missing station. This class
 * turns the shared half of the campaign into one SHA-256 that both sides can compare every 30 s.
 *
 * <p><b>What is in it, and what is deliberately not.</b> The rule is: only facts that both engines
 * are <em>supposed to have identical</em>, and nothing a player does locally. In:
 * <ul>
 *   <li>the campaign date and hour - the clock is host-authoritative and reconciled at 5 Hz;</li>
 *   <li>every player-owned colony, as {@code name|size|sorted industry ids};</li>
 *   <li>the player faction's standing with every other faction, rounded to hundredths;</li>
 *   <li>the count of NPC fleets by faction in the local player's current location.</li>
 * </ul>
 * Out: credits, cargo, the player's own fleet, market stock, open screens. Those differ by design
 * between the two players, and including any of them would turn the detector into a false-alarm
 * generator on every trade.
 *
 * <p><b>Deterministic by construction.</b> Every list is sorted (colonies by their canonical line,
 * industries by id, factions by id, NPC counts by faction id) and every value is rendered as an
 * integer or an already-normalized string. No map iteration order, no float formatting, no
 * timestamps with milliseconds. Two engines holding the same world produce the same string on any
 * JVM, in either language, on any day - the string is ASCII and locale-free.
 *
 * <p><b>Pure.</b> No engine calls and no logging: {@link WorldState} is captured by
 * {@code CoopWorldSnapshot} on the campaign thread and everything here is a value transformation.
 * That is what lets the whole comparison be tested without a running game.
 */
public final class CoopWorldFingerprint {

    /** Bumped if the canonical form ever changes; it is part of every hash, so a mismatch is loud. */
    public static final String VERSION = "coop-world-v1";

    /** The component names the monitor and the doctor marker print. Stable, lowercase, on the wire. */
    public static final String COMPONENT_DAY = "day";
    public static final String COMPONENT_COLONIES = "colonies";
    public static final String COMPONENT_REPUTATION = "rep";
    public static final String COMPONENT_NPC = "npc";

    /**
     * True when {@code component} is one of the four names above. R8.8's repair request carries a
     * component token from a peer, and the host must not answer an arbitrary string with a walk of
     * its economy.
     */
    public static boolean isComponent(String component) {
        return COMPONENT_DAY.equals(component)
                || COMPONENT_COLONIES.equals(component)
                || COMPONENT_REPUTATION.equals(component)
                || COMPONENT_NPC.equals(component);
    }

    /** One player-owned colony. {@code industryIds} is sorted before it reaches the hash. */
    public record Colony(String name, int size, List<String> industryIds) {
        public Colony {
            name = clean(name);
            industryIds = List.copyOf(industryIds == null ? List.of() : industryIds);
        }

        String canonicalLine() {
            List<String> ids = new ArrayList<>(industryIds.size());
            for (String id : industryIds) {
                ids.add(clean(id));
            }
            ids.sort(Comparator.naturalOrder());
            return name + '|' + size + '|' + String.join(",", ids);
        }
    }

    /** One faction's standing with the player faction, in hundredths (-10000..10000). */
    public record Reputation(String factionId, int hundredths) {
        public Reputation {
            factionId = clean(factionId);
        }
    }

    /** How many NPC fleets of one faction are in the local player's current location. */
    public record NpcFleetCount(String factionId, int count) {
        public NpcFleetCount {
            factionId = clean(factionId);
        }
    }

    /**
     * The raw capture. Lists may arrive in any order and with duplicates; {@link #normalize} is what
     * makes the value deterministic, and every public entry point runs it.
     */
    public record WorldState(String timeKey, List<Colony> colonies, List<Reputation> reputation,
                             List<NpcFleetCount> npcFleets) {
        public WorldState {
            timeKey = timeKey == null ? "" : timeKey;
            colonies = List.copyOf(colonies == null ? List.of() : colonies);
            reputation = List.copyOf(reputation == null ? List.of() : reputation);
            npcFleets = List.copyOf(npcFleets == null ? List.of() : npcFleets);
        }

        public static WorldState empty() {
            return new WorldState("", List.of(), List.of(), List.of());
        }
    }

    /**
     * The wire form. {@code hash} is the headline digest of the whole canonical string; the four
     * component digests exist so a mismatch can be attributed to a field without shipping the whole
     * canonical string. All values are 64 lowercase hex characters.
     */
    public record Fingerprint(String hash, String day, String colonies, String reputation, String npc) {
        public Fingerprint {
            hash = cleanHash(hash);
            day = cleanHash(day);
            colonies = cleanHash(colonies);
            reputation = cleanHash(reputation);
            npc = cleanHash(npc);
        }
    }

    private CoopWorldFingerprint() {
    }

    /**
     * Sorts every unordered list. Duplicate faction ids in the reputation/NPC lists are merged (last
     * value wins for reputation, counts are summed), so a capture that accidentally appends twice
     * still yields the same fingerprint as a clean one. Colonies are deliberately <em>not</em>
     * de-duplicated: two settlements can legitimately share a name, size and industry set, and
     * collapsing them would hide one of them from the hash.
     */
    public static WorldState normalize(WorldState raw) {
        Objects.requireNonNull(raw, "raw");
        List<Colony> colonies = new ArrayList<>();
        for (Colony colony : raw.colonies()) {
            if (colony != null) {
                colonies.add(new Colony(colony.name(), colony.size(), colony.industryIds()));
            }
        }
        colonies.sort(Comparator.comparing(Colony::canonicalLine));

        Map<String, Integer> reps = new TreeMap<>();
        for (Reputation rep : raw.reputation()) {
            if (rep != null) {
                reps.put(rep.factionId(), rep.hundredths());
            }
        }
        List<Reputation> reputation = new ArrayList<>(reps.size());
        for (Map.Entry<String, Integer> entry : reps.entrySet()) {
            reputation.add(new Reputation(entry.getKey(), entry.getValue()));
        }

        Map<String, Integer> counts = new TreeMap<>();
        for (NpcFleetCount count : raw.npcFleets()) {
            if (count != null) {
                counts.merge(count.factionId(), count.count(), Integer::sum);
            }
        }
        List<NpcFleetCount> npc = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            npc.add(new NpcFleetCount(entry.getKey(), entry.getValue()));
        }

        return new WorldState(raw.timeKey(), colonies, reputation, npc);
    }

    /** The exact bytes that are hashed: one ASCII line per fact, newline-terminated, no locale. */
    public static String canonicalString(WorldState raw) {
        WorldState state = normalize(raw);
        StringBuilder out = new StringBuilder(256);
        out.append(VERSION).append('\n');
        out.append("time=").append(clean(state.timeKey())).append('\n');
        for (Colony colony : state.colonies()) {
            out.append("colony=").append(colony.canonicalLine()).append('\n');
        }
        for (Reputation rep : state.reputation()) {
            out.append("rep=").append(rep.factionId()).append('|').append(rep.hundredths()).append('\n');
        }
        for (NpcFleetCount count : state.npcFleets()) {
            out.append("npc=").append(count.factionId()).append('|').append(count.count()).append('\n');
        }
        return out.toString();
    }

    /** The full digest and the four per-component digests, all computed from the same normalized state. */
    public static Fingerprint of(WorldState raw) {
        WorldState state = normalize(raw);
        String daySection = VERSION + "\ntime=" + clean(state.timeKey()) + '\n';
        StringBuilder colonies = new StringBuilder(VERSION).append('\n');
        for (Colony colony : state.colonies()) {
            colonies.append("colony=").append(colony.canonicalLine()).append('\n');
        }
        StringBuilder reputation = new StringBuilder(VERSION).append('\n');
        for (Reputation rep : state.reputation()) {
            reputation.append("rep=").append(rep.factionId()).append('|')
                    .append(rep.hundredths()).append('\n');
        }
        StringBuilder npc = new StringBuilder(VERSION).append('\n');
        for (NpcFleetCount count : state.npcFleets()) {
            npc.append("npc=").append(count.factionId()).append('|').append(count.count()).append('\n');
        }
        return new Fingerprint(
                sha256(canonicalString(state)),
                sha256(daySection),
                sha256(colonies.toString()),
                sha256(reputation.toString()),
                sha256(npc.toString()));
    }

    /**
     * The first component, in the order the fingerprint lists them, whose digests differ. Returns
     * {@code null} when the comparable world is identical.
     *
     * <p>{@code compareNpc} is false when the two players are in different locations: NPC fleets are
     * local to the system the observer is in, so two players flying in different systems legitimately
     * count different fleets and comparing them would report every normal split-up as a desync.
     */
    public static String firstDifference(Fingerprint local, Fingerprint remote, boolean compareNpc) {
        if (local == null || remote == null) {
            return null;
        }
        if (!local.day().equals(remote.day())) {
            return COMPONENT_DAY;
        }
        if (!local.colonies().equals(remote.colonies())) {
            return COMPONENT_COLONIES;
        }
        if (!local.reputation().equals(remote.reputation())) {
            return COMPONENT_REPUTATION;
        }
        if (compareNpc && !local.npc().equals(remote.npc())) {
            return COMPONENT_NPC;
        }
        return null;
    }

    /**
     * Reputation rounded to hundredths. The engine stores standings as floats and reconciles them
     * through a 0.0001 epsilon, so a raw float in the hash would differ after every snapshot replay;
     * hundredths is finer than any displayed standing and coarse enough to survive that epsilon.
     */
    public static int roundReputation(float relationship) {
        if (Float.isNaN(relationship) || Float.isInfinite(relationship)) {
            return 0;
        }
        return Math.round(relationship * 100f);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >>> 4) & 0x0f, 16));
                out.append(Character.forDigit(b & 0x0f, 16));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 is mandatory for every Java platform; a missing one is not a runtime condition
            // this diagnostic can paper over.
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /** Keeps the canonical form one line per fact even if a player typed a newline into a name. */
    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\n', ' ').replace('\r', ' ');
    }

    private static String cleanHash(String value) {
        return value == null ? "" : value;
    }
}

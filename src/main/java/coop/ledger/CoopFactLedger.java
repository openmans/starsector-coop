package coop.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * R13 global fact journal: append-only, idempotent by id, ordered by the host's sequence.
 *
 * <p><b>Why a journal at all.</b> The world runs without a shared pause, so the only shared truth
 * about things that cannot be recomputed locally (who captured the planet, who finished the fleet,
 * which mission closed) is the order in which the host accepted them. Wall-clock time is not that
 * order: two players can act inside the same millisecond, and a disconnected player sends nothing
 * at all. {@code hostSeq} is the host's acceptance counter, exactly like {@code hostSeq} on
 * {@code CoopInteractionGate} and {@code senderId#seq} on {@code MARKET_TXN}; this class is the
 * pure model of the journal the wiring layer will fill.
 *
 * <p><b>Ordering.</b> Every read returns facts sorted by {@code (hostSeq, id)}. Arrival order never
 * leaks into a result — the same set of facts appended in any order yields the same {@link #since},
 * {@link #applyUntil} and {@link #hash}. The id tie-break only exists so that a host bug that
 * assigns one sequence to two facts cannot corrupt the ordering; it is not a second clock.
 *
 * <p><b>Offline catch-up.</b> {@link #applyUntil(long)} walks facts whose {@code atHostMillis} is at
 * or before the boundary and marks them applied, and only those. Repeating the call returns an
 * empty list, so a reconnect loop cannot replay a conquest twice. A fact that arrives late but is
 * still inside the already-applied window is picked up by the next call — the applied set, not the
 * timestamp alone, is what makes it idempotent.
 *
 * <p><b>Memory cap and compaction.</b> A session journal is not allowed to grow without bound.
 * {@link #MAX_FACTS} caps the retained window and an append past the cap is <em>refused</em>
 * ({@link AppendResult#FULL}) rather than silently evicting the oldest fact: eviction would drop a
 * fact the peer may still need for anti-entropy, and it would change the hash without anyone asking.
 * The explicit way to free memory is {@link #compact(long)}, which prunes a contiguous prefix the
 * caller declares dead and folds it into the hash anchor, so {@link #hash} and
 * {@link #watermarkMillis()} keep describing the same journal.
 *
 * <p><b>Not thread-safe.</b> The journal is a session model driven by one pump; callers that need
 * cross-thread access must serialize it themselves, as with every other ledger in the mod.
 */
public final class CoopFactLedger {

    /** Retained-fact cap; a larger journal must be compacted, not grown. */
    public static final int MAX_FACTS = 4096;

    /** Result of {@link #append}. */
    public enum AppendResult {
        /** The fact was new and is now part of the journal. */
        APPENDED,
        /** The id (or a sequence already folded into the compacted prefix) was seen before; nothing changed. */
        DUPLICATE,
        /** The retained window is full; nothing changed. The caller must compact or skip the fact. */
        FULL
    }

    /** Sort key: host sequence first, id only to keep an equal-seq pair deterministic. */
    private record SeqId(long hostSeq, String id) implements Comparable<SeqId> {
        @Override
        public int compareTo(SeqId other) {
            int bySeq = Long.compare(hostSeq, other.hostSeq);
            return bySeq != 0 ? bySeq : id.compareTo(other.id);
        }
    }

    private static final String SEED = "coop-fact-ledger-v1";

    private final TreeMap<SeqId, CoopFact> facts = new TreeMap<>();
    /** Ids of retained facts only; a compacted id is recognized by its sequence instead. */
    private final Set<String> ids = new HashSet<>();
    /** Ids already handed out by {@link #applyUntil}; retained ids keep a repeat call empty. */
    private final Set<String> appliedIds = new HashSet<>();

    /**
     * Hash-chain state after the compacted prefix. {@code hash()} is the chain continued over the
     * retained facts, which is why pruning does not change it.
     */
    private byte[] anchor = seedDigest();

    private long lastHostSeq;
    private long watermark;
    /** Highest sequence folded into {@link #anchor}; a fact at or below it is already accounted for. */
    private long compactedThroughSeq;

    private String hashHex;
    private boolean hashDirty = true;

    /**
     * Records one fact.
     *
     * @return {@link AppendResult#APPENDED} when it joined the journal, {@link AppendResult#DUPLICATE}
     *         when the id was already present (or the sequence was already compacted), or
     *         {@link AppendResult#FULL} when {@link #MAX_FACTS} is reached — in both non-append cases
     *         the journal is untouched
     */
    public AppendResult append(CoopFact fact) {
        if (fact == null) {
            throw new IllegalArgumentException("fact is required");
        }
        if (ids.contains(fact.id()) || fact.hostSeq() <= compactedThroughSeq) {
            return AppendResult.DUPLICATE;
        }
        if (facts.size() >= MAX_FACTS) {
            return AppendResult.FULL;
        }
        facts.put(new SeqId(fact.hostSeq(), fact.id()), fact);
        ids.add(fact.id());
        if (fact.hostSeq() > lastHostSeq) {
            lastHostSeq = fact.hostSeq();
        }
        hashDirty = true;
        return AppendResult.APPENDED;
    }

    /**
     * Facts strictly after {@code hostSeqExclusive}, in host order.
     *
     * <p>After a compaction this is the retained window only: pruned facts are gone, by contract.
     */
    public List<CoopFact> since(long hostSeqExclusive) {
        List<CoopFact> found = new ArrayList<>();
        for (CoopFact fact : facts.values()) {
            if (fact.hostSeq() > hostSeqExclusive) {
                found.add(fact);
            }
        }
        return List.copyOf(found);
    }

    /**
     * Facts whose {@code atHostMillis} is at or before {@code hostMillis}, in host order, each
     * returned once. The boundary is inclusive; the second identical call returns an empty list.
     *
     * @return the newly applied facts, empty when there is nothing new (or the boundary is negative)
     */
    public List<CoopFact> applyUntil(long hostMillis) {
        if (hostMillis < 0L) {
            return List.of();
        }
        List<CoopFact> applied = new ArrayList<>();
        for (CoopFact fact : facts.values()) {
            if (fact.atHostMillis() <= hostMillis && appliedIds.add(fact.id())) {
                applied.add(fact);
            }
        }
        watermark = Math.max(watermark, hostMillis);
        return List.copyOf(applied);
    }

    /** True when a retained fact with this id is in the journal. A compacted fact is not. */
    public boolean contains(String id) {
        return id != null && ids.contains(id.trim());
    }

    /** Highest host sequence ever appended; survives compaction and resets only on {@link #reset}. */
    public long lastHostSeq() {
        return lastHostSeq;
    }

    /**
     * Highest sequence folded into the compacted prefix; {@code 0} when nothing was pruned.
     *
     * <p>A peer whose watermark is below this value missed facts that no longer exist, which is the
     * one loss {@link CoopFactCatchUp#hasGap(long)} exists to name.
     */
    public long compactedThroughSeq() {
        return compactedThroughSeq;
    }

    /** Highest host time {@link #applyUntil} has been called with; never moves backwards. */
    public long watermarkMillis() {
        return watermark;
    }

    /** Retained fact count. */
    public int size() {
        return facts.size();
    }

    /**
     * Stable SHA-256 of the journal's canonical serialization, independent of arrival order.
     *
     * <p>Canonical form is one line per fact, {@code id|kind|seq|at|cell|payload}, fields escaped so
     * a payload cannot forge a separator, lines terminated by {@code '\n'} and encoded UTF-8. The
     * digest is chained ({@code h0 = SHA-256(seed)}, {@code hi = SHA-256(h(i-1) || line)}), not a
     * flat hash of the concatenation: chaining lets {@link #compact} prune a prefix while keeping the
     * final value identical, which a flat digest cannot do without retaining every byte.
     */
    public String hash() {
        if (hashDirty || hashHex == null) {
            hashHex = computeHash();
            hashDirty = false;
        }
        return hashHex;
    }

    /** Missing host sequences above the compacted prefix, in ascending order (anti-entropy feed). */
    public List<Long> gaps() {
        List<Long> gaps = new ArrayList<>();
        long next = Math.max(1L, compactedThroughSeq + 1L);
        for (CoopFact fact : facts.values()) {
            long seq = fact.hostSeq();
            while (next < seq) {
                gaps.add(next);
                next++;
            }
            if (seq >= next) {
                next = seq + 1L;
            }
        }
        while (next <= lastHostSeq) {
            gaps.add(next);
            next++;
        }
        return List.copyOf(gaps);
    }

    /**
     * Drops every retained fact with {@code hostSeq < keepFromHostSeq} and folds it into the hash
     * anchor. The watermark and {@link #lastHostSeq()} do not move, retained facts are untouched and
     * a re-delivery of a pruned fact is refused as {@link AppendResult#DUPLICATE}.
     *
     * <p>Call this only for a prefix that is final: a gap below {@code keepFromHostSeq} is pruned
     * with the rest and can no longer arrive.
     */
    public void compact(long keepFromHostSeq) {
        SortedMap<SeqId, CoopFact> removed =
                facts.headMap(new SeqId(keepFromHostSeq, ""));
        if (removed.isEmpty()) {
            return;
        }
        MessageDigest digest = sha256();
        byte[] state = anchor;
        long maxRemoved = compactedThroughSeq;
        for (CoopFact fact : removed.values()) {
            state = chain(digest, state, fact);
            maxRemoved = Math.max(maxRemoved, fact.hostSeq());
            ids.remove(fact.id());
            appliedIds.remove(fact.id());
        }
        anchor = state;
        compactedThroughSeq = maxRemoved;
        removed.clear();
        hashDirty = true;
    }

    /** Clears the journal completely: facts, dedupe ids, applied set, watermark and hash anchor. */
    public void reset() {
        facts.clear();
        ids.clear();
        appliedIds.clear();
        anchor = seedDigest();
        lastHostSeq = 0L;
        watermark = 0L;
        compactedThroughSeq = 0L;
        hashHex = null;
        hashDirty = true;
    }

    private String computeHash() {
        MessageDigest digest = sha256();
        byte[] state = anchor;
        for (CoopFact fact : facts.values()) {
            state = chain(digest, state, fact);
        }
        return hex(state);
    }

    private static byte[] chain(MessageDigest digest, byte[] previous, CoopFact fact) {
        digest.reset();
        digest.update(previous);
        digest.update(canonicalLine(fact).getBytes(StandardCharsets.UTF_8));
        return digest.digest();
    }

    private static String canonicalLine(CoopFact fact) {
        return escape(fact.id())
                + '|' + fact.kind().name()
                + '|' + fact.hostSeq()
                + '|' + fact.atHostMillis()
                + '|' + escape(fact.cellKey())
                + '|' + escape(fact.payload())
                + '\n';
    }

    /** Escapes the field separators so a payload cannot forge a field or a line boundary. */
    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '|' -> out.append("\\|");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static byte[] seedDigest() {
        return sha256().digest(SEED.getBytes(StandardCharsets.UTF_8));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16));
            out.append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }
}

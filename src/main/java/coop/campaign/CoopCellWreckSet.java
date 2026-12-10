package coop.campaign;

import coop.cell.CellVersion;
import coop.cell.CoopCellKey;
import coop.handshake.CoopChecksum;
import coop.interest.CoopCell;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * P3 transport, part B: the host's wreck/salvage population as <em>versioned cells</em>, the same
 * treatment fleets got when {@code NPC_FLEET_SET} became cell-scoped. Pure model: no engine types,
 * no I/O, no threads. It is deliberately not wired into the pump yet - this class and its tests are
 * the contract the wiring step will consume.
 *
 * <p><b>Why cells.</b> A guest only needs the wrecks of the cell it is in, and a frame must be
 * authoritative for that cell alone: omitting another cell's wrecks from a snapshot must never be
 * read as "those wrecks are gone". The set therefore stores wrecks grouped by cell and
 * {@link #snapshot(String, long, CellVersion) snapshots} one cell at a time.
 *
 * <p><b>Ordering.</b> Cells are kept in natural key order ({@code TreeMap}) and the wrecks inside a
 * cell in natural id order ({@code TreeSet}), so {@link #cells()} and every snapshot list are
 * deterministic: two engines holding the same wrecks produce byte-identical canonical text and
 * therefore the same hash, no matter in which order the wrecks were captured or added.
 *
 * <p><b>One wreck, one cell.</b> An id belongs to exactly one cell. Re-adding it to the same cell is
 * a no-op; adding it to a different cell is a programming error and is refused. Removing it does not
 * move it - a wreck entity does not change location while it is being replicated.
 *
 * <p><b>Monotone tombstones.</b> {@link #remove(String)} and {@link #tombstone(String)} record a
 * tombstone, and a tombstoned id can never be added again. That is what makes "a removed wreck never
 * reappears" true even when a snapshot captured before the removal arrives after it: the stale add is
 * refused instead of resurrecting a salvaged wreck. A removed wreck never appears in a later
 * snapshot, because tombstoning also takes it out of the live population.
 *
 * <p><b>Bounded memory.</b> The live set is capped at {@link #MAX_WRECKS} (the authority's own host
 * limit) and the cap is enforced by <em>refusing</em> the add, never by silently evicting a live
 * wreck: dropping a live id would tell a guest to dispose a wreck the host still has. Tombstones are
 * the structure that would otherwise grow without bound, so they are capped at
 * {@link #MAX_TOMBSTONES} and evicted <b>oldest first (FIFO)</b>: the tombstone of the oldest removal
 * is dropped when a new one would overflow the cap. Monotonicity is therefore guaranteed for every
 * <em>retained</em> tombstone, and the cap always covers the most recent {@link #MAX_TOMBSTONES}
 * removals. Lapsing the guard of the very oldest id cannot resurrect a real wreck: canonical wreck
 * ids embed a fresh {@code UUID} and are never re-minted, and the authority's durable consume ledger
 * ({@code CoopWreckAuthority}) is the cross-session guard. Only an extreme replay of an id whose
 * removal predates {@code MAX_TOMBSTONES} later removals could slip through, which is exactly the
 * stale case the cap trades away.
 *
 * <p><b>Versioned snapshots.</b> Each cell remembers the highest sequence number it has been
 * snapshotted at. {@link #snapshot(String, long, CellVersion)} refuses to move that number
 * backwards; an equal number is an idempotent re-snapshot (the same content hashed again), which is
 * what a retrying pump needs. {@code base} is the version the caller's snapshot builds on and is
 * carried through untouched; when present it must predate the snapshot's {@code seq}, mirroring
 * {@code CellStore}'s forward-only rule without inventing a writer id the model does not own.
 *
 * <p><b>Hash.</b> Each snapshot carries a stable SHA-256 content hash over the cell key and its
 * ordered ids, with every field length-prefixed so no two different contents can produce the same
 * canonical text. The hash deliberately excludes {@code seq}/{@code base}: content that did not move
 * between two versions hashes identically, which is what lets a receiver skip an unchanged cell even
 * though its version advanced. The cell key is folded in so equal id sets in two different cells do
 * not collide.
 *
 * <p><b>Placement.</b> {@link #add(String)} puts the wreck in {@link #HYPERSPACE_CELL}. That is the
 * production case today: every replicated wreck is a basic hyperspace derelict
 * ({@code CoopWreckWorld.isBasicHyperspaceWreck} requires hyperspace). The two-argument
 * {@link #add(String, String)} exists for system wrecks and for tests; it is the only way to target
 * another cell, so a caller can never accidentally scatter one population across two cells by
 * relying on a hidden default.
 *
 * <p><b>Lifecycle.</b> {@link #reset()} forgets live wrecks, cells, tombstones and version numbers;
 * it is a new-session boundary, not a reconnect. Cross-session monotonicity stays the durable consume
 * ledger's job (see the authority), because this model holds no save state.
 *
 * <p>Not thread-safe: driven from the one tick that owns the wreck stream.
 */
public final class CoopCellWreckSet {

    /** The cell every {@link #add(String)} lands in: wrecks are hyperspace derelicts. */
    public static final String HYPERSPACE_CELL = CoopCellKey.of(CoopCell.hyper());

    /**
     * Live wreck cap, shared with {@code CoopWreckRecord.MAX_WRECKS} because the manifest already
     * treats more host wrecks than this as an error. Reaching it refuses the next add; it never
     * evicts a live wreck.
     */
    public static final int MAX_WRECKS = CoopWreckRecord.MAX_WRECKS;

    /**
     * Tombstone cap. When a new tombstone would overflow it, the oldest tombstone is evicted (FIFO),
     * so the retained window is always the most recent {@code MAX_TOMBSTONES} removals.
     */
    public static final int MAX_TOMBSTONES = 4096;

    private static final NavigableSet<String> NO_IDS = Collections.emptyNavigableSet();

    /**
     * One immutable, per-cell view of the wreck population.
     *
     * @param cellKey the cell this snapshot is authoritative for
     * @param seq     the caller's sequence number for this cell's snapshot stream
     * @param base    the version the snapshot builds on, or null for a first/unrooted snapshot
     * @param ids     the cell's live wreck ids, in natural order
     * @param hash    stable SHA-256 content hash over {@code cellKey} and {@code ids}
     */
    public record Snapshot(String cellKey, long seq, CellVersion base, List<String> ids,
                           String hash) {

        public Snapshot {
            Objects.requireNonNull(cellKey, "cellKey");
            if (cellKey.isBlank()) {
                throw new IllegalArgumentException("cellKey must not be blank");
            }
            if (seq < 0L) {
                throw new IllegalArgumentException("seq must not be negative: " + seq);
            }
            Objects.requireNonNull(ids, "ids");
            Objects.requireNonNull(hash, "hash");
            if (hash.isEmpty()) {
                throw new IllegalArgumentException("hash must not be blank");
            }
            ids = List.copyOf(ids);
        }

        /** Whether the cell held no live wrecks when this snapshot was taken. */
        public boolean isEmpty() {
            return ids.isEmpty();
        }

        /** How many live wrecks the snapshot carries. */
        public int size() {
            return ids.size();
        }
    }

    /** Live wrecks per cell; every id in here has exactly one entry in {@link #cellById}. */
    private final NavigableMap<String, NavigableSet<String>> cells = new TreeMap<>();
    /** Reverse index so {@link #contains}, {@link #remove} and the one-cell rule are O(1). */
    private final Map<String, String> cellById = new HashMap<>();
    /** Insertion-ordered so the cap evicts the oldest tombstone first. */
    private final LinkedHashSet<String> tombstones = new LinkedHashSet<>();
    /** Highest sequence number each cell has been snapshotted at. */
    private final Map<String, Long> lastSeqByCell = new HashMap<>();

    public CoopCellWreckSet() {
    }

    // ---- Membership ---------------------------------------------------------------------------

    /**
     * Adds a wreck to the hyperspace cell; see {@link #add(String, String)} for the rules.
     *
     * @param id the canonical wreck id
     * @return true when the id became live in this call
     */
    public boolean add(String id) {
        return add(HYPERSPACE_CELL, id);
    }

    /**
     * Adds a wreck to one cell.
     *
     * <p>Refused (returns false) when the id is tombstoned - that is the monotone guarantee, and it
     * holds for every tombstone the cap still retains. Re-adding an id that is already live in the
     * same cell is a no-op. Adding a live id to a different cell is a programming error and throws:
     * one wreck belongs to one cell.
     *
     * @param cellKey the cell to place the wreck in
     * @param id      the canonical wreck id
     * @return true when the id became live in this call
     * @throws IllegalArgumentException if either argument is blank, or the id is live elsewhere
     * @throws IllegalStateException    if the live set is already at {@link #MAX_WRECKS}
     */
    public boolean add(String cellKey, String id) {
        String cell = requireCell(cellKey);
        String wreck = requireId(id);
        if (tombstones.contains(wreck)) {
            return false;
        }
        String existingCell = cellById.get(wreck);
        if (existingCell != null) {
            if (!existingCell.equals(cell)) {
                throw new IllegalArgumentException(
                        "Wreck " + wreck + " already belongs to cell " + existingCell);
            }
            return false;
        }
        if (cellById.size() >= MAX_WRECKS) {
            throw new IllegalStateException(
                    "Live wreck set is full (" + MAX_WRECKS + "); refusing " + wreck);
        }
        cells.computeIfAbsent(cell, ignored -> new TreeSet<>()).add(wreck);
        cellById.put(wreck, cell);
        return true;
    }

    /**
     * Removes a wreck if it is live and records its tombstone.
     *
     * <p>The tombstone is recorded even when the id was not live, because the caller's intent ("this
     * id must not be live") is the same and a replay of an earlier add must be refused. This is the
     * host observing expiry/salvage; a guest-side salvage report arrives through the same method.
     *
     * @param id the canonical wreck id
     * @return true when the id was live and has now been removed
     */
    public boolean remove(String id) {
        String wreck = requireId(id);
        String cell = cellById.remove(wreck);
        boolean live = cell != null;
        if (live) {
            cells.get(cell).remove(wreck);
        }
        rememberTombstone(wreck);
        return live;
    }

    /**
     * Records that a wreck must never be live again, removing it if it currently is.
     *
     * @param id the canonical wreck id
     * @return true when this call recorded a new tombstone (false when one already existed)
     */
    public boolean tombstone(String id) {
        String wreck = requireId(id);
        if (tombstones.contains(wreck)) {
            return false;
        }
        String cell = cellById.remove(wreck);
        if (cell != null) {
            cells.get(cell).remove(wreck);
        }
        rememberTombstone(wreck);
        return true;
    }

    /** Whether the id is live somewhere. A tombstoned id is never live. */
    public boolean contains(String id) {
        return cellById.containsKey(requireId(id));
    }

    /** Whether this id carries a tombstone the cap still retains. */
    public boolean isTombstoned(String id) {
        return tombstones.contains(requireId(id));
    }

    /** How many live wrecks the set holds, across every cell. */
    public int size() {
        return cellById.size();
    }

    /** How many tombstones are retained right now (never more than {@link #MAX_TOMBSTONES}). */
    public int tombstoneCount() {
        return tombstones.size();
    }

    /**
     * Every cell the set has ever placed a wreck in, in natural key order. A cell stays listed after
     * its last wreck is removed, so an emptied cell can still be snapshotted (that snapshot is how a
     * receiver learns the cell is now empty).
     */
    public List<String> cells() {
        return List.copyOf(cells.keySet());
    }

    /**
     * The cell's live wreck ids in natural order, without touching the cell's snapshot version.
     *
     * <p>This is the read a reconciler needs: it has to see which ids the model still holds in order
     * to remove the ones the engine no longer reports, and doing that through
     * {@link #snapshot(String, long, CellVersion)} would consume a version number per poll for a
     * question the wire never asks. The wire is still served by {@code snapshot} alone.
     *
     * @param cellKey the cell to read
     * @return the live ids, sorted; empty for a cell that holds none
     */
    public List<String> liveIds(String cellKey) {
        return List.copyOf(cells.getOrDefault(requireCell(cellKey), NO_IDS));
    }

    /**
     * Builds the versioned snapshot of one cell.
     *
     * <p>The cell's version must not move backwards: a {@code seq} below the highest one already
     * used for this cell throws. An equal {@code seq} is an idempotent re-snapshot and returns an
     * equal {@link Snapshot}, so a retrying pump never has to special-case its own repeat. A cell
     * that has never been snapshotted accepts any non-negative {@code seq}.
     *
     * <p>{@code base} is the version this snapshot builds on and is carried through untouched. When
     * it is non-null it must predate {@code seq}, the same forward-only rule {@code CellStore}
     * applies to cell writes. A null base is accepted for any snapshot: the model does not own a
     * writer id, so it cannot mint or compare versions itself; its job is the content and the hash.
     *
     * @param cellKey the cell to snapshot
     * @param seq     the caller's sequence number for this cell's snapshot stream; non-negative
     * @param base    the version the snapshot builds on, or null for a first/unrooted snapshot
     * @return the immutable snapshot, with ids sorted and a stable content hash
     * @throws IllegalArgumentException if an argument is invalid or {@code base} does not predate
     *                                  {@code seq}
     * @throws IllegalStateException    if {@code seq} is below the cell's last snapshot version
     */
    public Snapshot snapshot(String cellKey, long seq, CellVersion base) {
        String cell = requireCell(cellKey);
        if (seq < 0L) {
            throw new IllegalArgumentException("seq must not be negative: " + seq);
        }
        if (base != null && base.seq() >= seq) {
            throw new IllegalArgumentException("Snapshot base " + base.seq()
                    + " must predate its sequence number " + seq);
        }
        Long last = lastSeqByCell.get(cell);
        if (last != null && seq < last) {
            throw new IllegalStateException("Snapshot seq " + seq
                    + " moves cell " + cell + " backwards from " + last);
        }
        List<String> ids = new ArrayList<>(cells.getOrDefault(cell, NO_IDS));
        String hash = contentHash(cell, ids);
        lastSeqByCell.put(cell, seq);
        return new Snapshot(cell, seq, base, ids, hash);
    }

    /** Forgets live wrecks, cells, tombstones and version numbers; a new-session boundary. */
    public void reset() {
        cells.clear();
        cellById.clear();
        tombstones.clear();
        lastSeqByCell.clear();
    }

    // ---- Internals ----------------------------------------------------------------------------

    /** Records a tombstone, evicting the oldest one when the cap is exceeded (documented policy). */
    private void rememberTombstone(String id) {
        if (!tombstones.add(id)) {
            return;
        }
        while (tombstones.size() > MAX_TOMBSTONES) {
            Iterator<String> oldest = tombstones.iterator();
            oldest.next();
            oldest.remove();
        }
    }

    /**
     * Stable SHA-256 over the cell key and the ordered ids. Every field is length-prefixed so a
     * newline or a delimiter inside an id cannot make two different contents produce the same
     * canonical text.
     */
    private static String contentHash(String cellKey, List<String> ids) {
        StringBuilder canonical = new StringBuilder(64 + ids.size() * 32);
        canonical.append(cellKey.length()).append(':').append(cellKey).append('\n');
        canonical.append(ids.size()).append('\n');
        for (String id : ids) {
            canonical.append(id.length()).append(':').append(id).append('\n');
        }
        return CoopChecksum.sha256Text(canonical.toString());
    }

    private static String requireId(String id) {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        return id;
    }

    private static String requireCell(String cellKey) {
        Objects.requireNonNull(cellKey, "cellKey");
        String cell = cellKey.trim();
        if (cell.isEmpty()) {
            throw new IllegalArgumentException("cellKey must not be blank");
        }
        return cell;
    }
}

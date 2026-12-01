package coop.save;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure "which stored snapshot belongs to this player" decision, shared by both restore paths.
 *
 * <p><b>Why it exists.</b> A guest's fleet snapshot is stored keyed by a player id, and until 0.4.1
 * a player's id lived in the campaign save's persistent data ({@code coop.localPlayerId}). A guest
 * without a personal save loads the <em>host's</em> save, so that key was the host's id: every lookup
 * keyed on it missed, and both restore call sites fell through to "take the first snapshot in the
 * map" / "take the latest one". With one guest that hid the bug; with a second guest, or with a
 * snapshot left over from a previous partner, the guest was handed <b>somebody else's fleet</b>.
 * Since 0.4.1 the id is per install ({@link coop.session.CoopPlayerIdentity}), so the id is right
 * again for new records — but old saves still carry records keyed by the pre-0.4.1 id.
 *
 * <p>So identity is matched on two keys, in this order, and never by elimination:
 * <ol>
 *   <li>the install's player id — the map key, then the snapshot's own {@code playerId} field (a key
 *       that drifted is still our record);</li>
 *   <li>the player's display name — this is what finds a pre-0.4.1 record whose key is an id this
 *       install no longer uses, and the caller then <em>migrates</em> it by re-keying it under the
 *       current id.</li>
 * </ol>
 * No candidate means no restore, with a reason string for the log and the feed. A foreign snapshot
 * is never returned: applying another player's ships and credits is worse than applying none.
 */
public final class CoopGuestSnapshotResolver {

    /** How the record was found; {@link #NAME} on a different key is the migration case. */
    public enum MatchedBy {
        ID,
        NAME,
        NONE
    }

    /**
     * @param snapshot  the record that belongs to this player, or {@code null}
     * @param matchedBy which key matched
     * @param key       the map key the record was stored under (empty for the single-snapshot slot)
     * @param legacyKey true when {@code key} is not this player's current id, i.e. the record should
     *                  be re-keyed under it
     * @param reason    a short greppable explanation, always set when {@code snapshot} is null
     */
    public record Match(CoopGuestSnapshot snapshot, MatchedBy matchedBy, String key,
                        boolean legacyKey, String reason) {

        public Match {
            matchedBy = matchedBy == null ? MatchedBy.NONE : matchedBy;
            key = key == null ? "" : key;
            reason = reason == null ? "" : reason;
        }

        public boolean found() {
            return snapshot != null;
        }

        public static Match none(String reason) {
            return new Match(null, MatchedBy.NONE, "", false, reason);
        }
    }

    private CoopGuestSnapshotResolver() {
    }

    /**
     * Reads the two keys a host save carries — {@link CoopGuestSnapshotStore#PERSISTENT_MAP_KEY}
     * (per guest id) and {@link CoopGuestSnapshotStore#PERSISTENT_KEY} (the last one written) — and
     * resolves the record for {@code playerId} / {@code playerName}. Tolerates any shape the
     * persistent-data map holds after an XStream round trip.
     */
    public static Match resolve(Map<String, Object> persistentData, String playerId, String playerName,
                                String campaignId) {
        if (persistentData == null) {
            return Match.none("no-persistent-data");
        }
        Map<String, CoopGuestSnapshot> byPlayer = new LinkedHashMap<>();
        Object mapObj = persistentData.get(CoopGuestSnapshotStore.PERSISTENT_MAP_KEY);
        if (mapObj instanceof Map<?, ?> raw) {
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                if (entry.getValue() instanceof CoopGuestSnapshot snapshot) {
                    byPlayer.put(entry.getKey() == null ? "" : String.valueOf(entry.getKey()), snapshot);
                }
            }
        }
        CoopGuestSnapshot single = persistentData.get(CoopGuestSnapshotStore.PERSISTENT_KEY)
                instanceof CoopGuestSnapshot snapshot ? snapshot : null;
        return resolve(byPlayer, single, playerId, playerName, campaignId);
    }

    /**
     * The decision itself, free of any engine or persistent-data type so it can be unit-tested.
     *
     * @param campaignId the campaign the snapshot is about to be applied to; a record carrying a
     *                   different non-empty campaign id is refused rather than restored
     */
    public static Match resolve(Map<String, CoopGuestSnapshot> byPlayer, CoopGuestSnapshot single,
                                String playerId, String playerName, String campaignId) {
        String id = normalizeId(playerId);
        // A placeholder ("User", "guest") identifies nobody: two players who never set a name would
        // otherwise match each other's records.
        String name = identifyingName(playerName);
        if (id.isEmpty() && name.isEmpty()) {
            return Match.none("no-identity: neither a player id nor a player name is known on this"
                    + " install yet, so no stored fleet can be attributed to it");
        }
        String foreignCampaign = "";
        if (byPlayer != null) {
            // 1. The install id as the stored key (post-0.4.1 records).
            if (!id.isEmpty()) {
                CoopGuestSnapshot exact = byPlayer.get(id);
                if (exact != null) {
                    Match accepted = accept(exact, MatchedBy.ID, id, false, campaignId);
                    if (accepted != null) {
                        return accepted;
                    }
                    foreignCampaign = mismatch(exact, campaignId);
                }
            }
            // 2. The install id inside the record, with a key that drifted.
            if (!id.isEmpty()) {
                for (Map.Entry<String, CoopGuestSnapshot> entry : byPlayer.entrySet()) {
                    CoopGuestSnapshot candidate = entry.getValue();
                    if (candidate == null || !id.equals(normalizeId(candidate.getPlayerId()))) {
                        continue;
                    }
                    boolean legacy = entry.getKey() == null || !id.equals(entry.getKey().trim());
                    Match accepted = accept(candidate, MatchedBy.ID, entry.getKey(), legacy, campaignId);
                    if (accepted != null) {
                        return accepted;
                    }
                    if (foreignCampaign.isEmpty()) {
                        foreignCampaign = mismatch(candidate, campaignId);
                    }
                }
            }
            // 3. The display name — a pre-0.4.1 record whose key was a per-save id this install no
            //    longer presents, which is the migration case. More than one record can carry the
            //    same name (one person, two installs), so the newest capture wins rather than
            //    whichever entry happens to come first.
            if (!name.isEmpty()) {
                Map.Entry<String, CoopGuestSnapshot> best = null;
                for (Map.Entry<String, CoopGuestSnapshot> entry : byPlayer.entrySet()) {
                    CoopGuestSnapshot candidate = entry.getValue();
                    if (candidate == null
                            || !nameEquals(name, candidate.getPlayerName())
                            || !campaignMatches(candidate, campaignId)) {
                        continue;
                    }
                    if (best == null || candidate.getCapturedAtMillis()
                            > best.getValue().getCapturedAtMillis()) {
                        best = entry;
                    }
                }
                if (best != null) {
                    boolean legacy = id.isEmpty() || best.getKey() == null
                            || !id.equals(best.getKey().trim());
                    return new Match(best.getValue(), MatchedBy.NAME, best.getKey(), legacy, "");
                }
                for (Map.Entry<String, CoopGuestSnapshot> entry : byPlayer.entrySet()) {
                    CoopGuestSnapshot candidate = entry.getValue();
                    if (candidate != null && foreignCampaign.isEmpty()
                            && nameEquals(name, candidate.getPlayerName())) {
                        foreignCampaign = mismatch(candidate, campaignId);
                    }
                }
            }
        }
        // 4. The legacy single-snapshot slot, under the same identity tests and no others. v1 stored
        //    exactly one guest, so a match here is legitimate; a miss is not an invitation to use it.
        if (single != null) {
            boolean idMatch = !id.isEmpty() && id.equals(normalizeId(single.getPlayerId()));
            boolean nameMatch = !name.isEmpty() && nameEquals(name, single.getPlayerName());
            if (idMatch || nameMatch) {
                Match accepted = accept(single, idMatch ? MatchedBy.ID : MatchedBy.NAME, "",
                        !id.isEmpty(), campaignId);
                if (accepted != null) {
                    return accepted;
                }
                if (foreignCampaign.isEmpty()) {
                    foreignCampaign = mismatch(single, campaignId);
                }
            }
        }
        if (!foreignCampaign.isEmpty()) {
            return Match.none(foreignCampaign);
        }
        int stored = byPlayer == null ? 0 : byPlayer.size() + (single == null ? 0 : 1);
        return Match.none("no-record-for-player: id=" + id + " name=" + name
                + "; the save holds " + stored + " snapshot(s) and none of them is this player's");
    }

    private static Match accept(CoopGuestSnapshot snapshot, MatchedBy matchedBy, String key,
                                boolean legacyKey, String campaignId) {
        if (snapshot == null || !campaignMatches(snapshot, campaignId)) {
            return null;
        }
        return new Match(snapshot, matchedBy, key, legacyKey, "");
    }

    private static String mismatch(CoopGuestSnapshot snapshot, String campaignId) {
        String expected = normalizeId(campaignId);
        String stored = snapshot == null ? "" : normalizeId(snapshot.getCampaignId());
        return "campaign-mismatch: snapshot is from campaign='" + stored
                + "', this save is campaign='" + expected + "'";
    }

    /**
     * An empty id on either side means "unknown", and unknown must not refuse a record: older
     * snapshots predate the campaign id entirely.
     */
    private static boolean campaignMatches(CoopGuestSnapshot snapshot, String campaignId) {
        String expected = normalizeId(campaignId);
        String stored = normalizeId(snapshot.getCampaignId());
        return expected.isEmpty() || stored.isEmpty() || expected.equals(stored);
    }

    /** Trimmed, whitespace-free ids only; anything else cannot be a key and must not match one. */
    public static String normalizeId(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        return value.isEmpty() || value.length() > 64 ? "" : value;
    }

    /** Trimmed display name, case-insensitive comparisons are the caller's. */
    public static String normalizeName(String raw) {
        return raw == null ? "" : raw.trim();
    }

    /**
     * Names match when they are equal ignoring case <em>after</em> dropping the co-op HUD's
     * {@code partner } label prefix on either side. The host sees the guest as {@code partner Banan}
     * on the map, and a player may well set that label as their name; a snapshot captured under
     * {@code Banan} must still resolve for them (and vice versa). An empty name never matches.
     */
    static boolean nameEquals(String a, String b) {
        String left = identifyingName(a);
        String right = identifyingName(b);
        if (left.isEmpty() || right.isEmpty()) {
            return false;
        }
        return left.equalsIgnoreCase(right)
                || coop.ambient.CoopGuestVaultIndex.stripPartnerPrefix(left)
                        .equalsIgnoreCase(coop.ambient.CoopGuestVaultIndex.stripPartnerPrefix(right));
    }

    /**
     * Names that identify nobody. The lobby falls back to "User" when a player set no
     * {@code coop.playerName} and has no character name yet, and an unset name is exactly what two
     * players can share; matching on it would hand one of them the other's fleet, which is the bug
     * this resolver exists to stop.
     */
    private static final java.util.Set<String> PLACEHOLDER_NAMES = java.util.Set.of(
            "user", "guest", "player", "remote player", "игрок", "гость");

    /** A name that may be used as a key, or {@code ""} when it identifies nobody. */
    public static String identifyingName(String raw) {
        String name = normalizeName(raw);
        if (name.isEmpty() || PLACEHOLDER_NAMES.contains(name.toLowerCase(java.util.Locale.ROOT))) {
            return "";
        }
        return name;
    }
}

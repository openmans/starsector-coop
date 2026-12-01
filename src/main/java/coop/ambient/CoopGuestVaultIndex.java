package coop.ambient;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure "which ZIP in the host's Player Vault belongs to this guest" decision.
 *
 * <p><b>Why it exists.</b> The vault is keyed by the name the guest announced, and a player has more
 * than one name: the nickname typed into the title screen, the character name the save carries, the
 * label the co-op HUD shows ({@code partner Banan}), and the per-install id this build uses on the
 * wire. A single exact lookup therefore misses records that are plainly there — the 2026-12-01
 * report had {@code coop_vault/banan.zip} on the host while the guest announced a different nickname,
 * so the host served its own save, and the guest spent that session flying the host's fleet.
 *
 * <p>So resolution is by a <em>candidate list</em>, in a fixed order, and never by elimination:
 * <ol>
 *   <li>each announced name exactly, case-insensitively;</li>
 *   <li>the same names with a {@code partner } label prefix removed;</li>
 *   <li>the sanitized vault key of each ({@link #sanitizeKey}).</li>
 * </ol>
 * A candidate that matches more than one vault file is ambiguous and is refused rather than guessed:
 * handing a guest somebody else's save is worse than sending the host's with an explicit starter
 * fleet. The pick carries the candidate list and a reason so the host's log can name what it tried.
 */
public final class CoopGuestVaultIndex {

    /** One name the host tried, with the key it maps to and where the name came from. */
    public record Candidate(String name, String key, String source) {
    }

    /**
     * @param key         the vault file base name to load, or empty when nothing matched
     * @param matchedName the candidate name that matched, or empty
     * @param matchedBy   {@code exact-name}, {@code stripped-name} or {@code vault-key}
     * @param candidates  every candidate tried, in order (for the log)
     * @param reason      short greppable explanation, always set when {@code key} is empty
     */
    public record Pick(String key, String matchedName, String matchedBy, List<Candidate> candidates,
                       String reason) {

        public Pick {
            key = key == null ? "" : key;
            matchedName = matchedName == null ? "" : matchedName;
            matchedBy = matchedBy == null ? "" : matchedBy;
            candidates = candidates == null ? List.of() : List.copyOf(candidates);
            reason = reason == null ? "" : reason;
        }

        public boolean found() {
            return !key.isEmpty();
        }

        public String candidateSummary() {
            StringBuilder out = new StringBuilder();
            for (Candidate c : candidates) {
                if (out.length() > 0) {
                    out.append(',');
                }
                out.append(c.source()).append(':').append(c.name())
                        .append("->").append(c.key());
            }
            return out.toString();
        }

        public static Pick none(List<Candidate> candidates, String reason) {
            return new Pick("", "", "", candidates, reason);
        }
    }

    /** Label prefix the co-op HUD puts in front of a partner's name. */
    public static final String PARTNER_PREFIX = "partner ";

    private CoopGuestVaultIndex() {
    }

    /**
     * Sanitizes a player name into a safe vault file key the same way every writer of the vault
     * already does (Latin and Cyrillic letters kept, everything else folded to {@code _}). Kept here
     * rather than in the ambient launcher class so this rule has one implementation and one test.
     */
    public static String sanitizeKey(String playerName) {
        String raw = playerName == null ? "" : playerName.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        boolean prevUnderscore = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-') {
                sb.append(c);
                prevUnderscore = false;
            } else if (!prevUnderscore && sb.length() > 0) {
                sb.append('_');
                prevUnderscore = true;
            }
        }
        String key = sb.toString();
        while (key.startsWith("_")) {
            key = key.substring(1);
        }
        while (key.endsWith("_")) {
            key = key.substring(0, key.length() - 1);
        }
        if (key.length() > 48) {
            key = key.substring(0, 48);
            while (key.endsWith("_")) {
                key = key.substring(0, key.length() - 1);
            }
        }
        return key.isEmpty() ? "guest" : key;
    }

    /** {@code partner Banan} &rarr; {@code Banan}; any other text is returned trimmed and unchanged. */
    public static String stripPartnerPrefix(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.toLowerCase(Locale.ROOT).startsWith(PARTNER_PREFIX)) {
            return name.substring(PARTNER_PREFIX.length()).trim();
        }
        return name;
    }

    /**
     * The ordered candidate list. {@code sources} are supplied in priority order (lobby name first,
     * then the display name, then the install id); each source contributes its exact form, its
     * partner-stripped form and its sanitized key, and the passes run in that order across all
     * sources so an exact name from a later source still beats a sanitized guess from an earlier one.
     */
    public static List<Candidate> candidates(String... names) {
        List<Candidate> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (names == null) {
            return out;
        }
        // Pass 1: exact names, in source order.
        for (String raw : names) {
            add(out, seen, raw, raw, "name");
        }
        // Pass 2: the same names with the HUD label prefix removed.
        for (String raw : names) {
            String stripped = stripPartnerPrefix(raw);
            if (!stripped.isEmpty() && !stripped.equals(raw == null ? "" : raw.trim())) {
                add(out, seen, stripped, stripped, "stripped");
            }
        }
        // Pass 3: sanitized keys (spaces, punctuation and case folded exactly as the vault writer did).
        for (String raw : names) {
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            add(out, seen, raw.trim(), sanitizeKey(raw), "key");
        }
        return out;
    }

    private static void add(List<Candidate> out, Set<String> seen, String raw, String value, String source) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty()) {
            return;
        }
        String id = source + "|" + v.toLowerCase(Locale.ROOT);
        if (seen.add(id)) {
            out.add(new Candidate(v, sanitizeKey(v), source));
        }
    }

    /**
     * Resolves the vault file for {@code names} among {@code vaultKeys} (base names without
     * {@code .zip}).
     */
    public static Pick resolve(Collection<String> vaultKeys, String... names) {
        List<Candidate> candidates = candidates(names);
        if (candidates.isEmpty()) {
            return Pick.none(candidates, "no-identity: no player name reached this side, so no vault"
                    + " record can be attributed to this guest");
        }
        if (vaultKeys == null || vaultKeys.isEmpty()) {
            return Pick.none(candidates, "vault-empty: the host's Player Vault holds no save ZIPs");
        }
        List<String> keys = new ArrayList<>();
        for (String key : vaultKeys) {
            if (key != null && !key.trim().isEmpty()) {
                keys.add(key.trim());
            }
        }
        if (keys.isEmpty()) {
            return Pick.none(candidates, "vault-empty: the host's Player Vault holds no save ZIPs");
        }
        // 1. Exact name, case-insensitive.
        for (Candidate c : candidates) {
            if (!"name".equals(c.source()) && !"stripped".equals(c.source())) {
                continue;
            }
            List<String> matches = new ArrayList<>();
            for (String key : keys) {
                if (key.equalsIgnoreCase(c.name())) {
                    matches.add(key);
                }
            }
            Pick pick = unique(matches, c, c.name(), c.source().equals("stripped")
                    ? "stripped-name" : "exact-name", candidates);
            if (pick != null) {
                return pick;
            }
        }
        // 2. Vault key (the sanitized form every writer uses).
        for (Candidate c : candidates) {
            List<String> matches = new ArrayList<>();
            for (String key : keys) {
                if (sanitizeKey(key).equalsIgnoreCase(c.key())) {
                    matches.add(key);
                }
            }
            Pick pick = unique(matches, c, c.name(), "vault-key", candidates);
            if (pick != null) {
                return pick;
            }
        }
        return Pick.none(candidates, "no-vault-record-for-candidates: tried [" + summary(candidates)
                + "] against " + keys.size() + " vault file(s)");
    }

    private static Pick unique(List<String> matches, Candidate c, String matchedName, String matchedBy,
                               List<Candidate> candidates) {
        if (matches.size() == 1) {
            return new Pick(matches.get(0), matchedName, matchedBy, candidates, "");
        }
        if (matches.size() > 1) {
            return Pick.none(candidates, "ambiguous-vault-name: candidate '" + matchedName
                    + "' matches " + matches.size() + " vault files " + matches
                    + "; refusing to guess");
        }
        return null;
    }

    private static String summary(List<Candidate> candidates) {
        StringBuilder out = new StringBuilder();
        for (Candidate c : candidates) {
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(c.source()).append(':').append(c.name());
        }
        return out.toString();
    }
}

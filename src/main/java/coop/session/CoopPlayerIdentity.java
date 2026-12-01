package coop.session;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import coop.util.CoopLog;

/**
 * This <b>install's</b> stable co-op player id: the key every per-player fact rides — chat author,
 * stats column, mirror owner, pilot seat, ally fleet owner.
 *
 * <p><b>Why it is not the save's id (0.4.1).</b> The id used to live in the campaign's persistent
 * data ({@code coop.localPlayerId}), which is fine for one player and for two players who each minted
 * their own. It stops being fine the moment a save is <em>handed to somebody else</em>, and that is a
 * first-class path in this mod: a guest who has no personal save receives the host's save from the
 * title screen ({@code ownSave=false}) and loads it, persistent data and all. The guest then presents
 * the host's own id, the host's lobby accepts a "guest" that is itself, every per-player lookup lands
 * on the wrong person, and the session reads as "the partner is me". The 2026-12-01 report of "the
 * friend cannot connect to me" was that: a live session with {@code hostPlayerId} and
 * {@code guestPlayerId} identical.
 *
 * <p>So the id is minted and kept <b>per install</b>, in {@code saves/common/coop_player_id.data} —
 * the one directory that survives a mod update and is never shared between two game folders. A save's
 * stored id is deliberately <b>not</b> adopted: on a guest it is the host's, and "which save id is
 * really mine" cannot be answered at load time. The copy in the save keeps being written (older
 * builds and the reconnect bookkeeping read it), it just no longer decides who this install is. The
 * one-time cost is that a campaign started before this build keeps its old stats column and starts a
 * new one; a duplicate cosmetic column is cheaper than two players wearing one identity.
 *
 * <p><b>Sandbox.</b> No {@code java.io}: both calls go through {@code SettingsAPI}'s
 * {@code ...FromCommon}/{@code ...ToCommon}, which the engine implements against
 * {@code <saves>/common/<name>.data} ({@code SettingsAPI} appends {@code .data} itself, confirmed in
 * the 0.98a implementation). Everything is guarded and never throws: identity is load-bearing, so a
 * file that cannot be read degrades to "no stored id" and the caller mints one.
 */
public final class CoopPlayerIdentity {

    /** Handed to {@code SettingsAPI}; the file is {@code saves/common/coop_player_id.data}. */
    public static final String COMMON_NAME = "coop_player_id";

    /**
     * A UUID is 36 characters; anything wildly longer is a corrupt file rather than an id, and
     * anything with whitespace in it would break the wire's field-delimited bodies.
     */
    static final int MAX_LENGTH = 64;

    private CoopPlayerIdentity() {
    }

    /**
     * The id this install stored, or {@code ""}. Trimmed, bounded, and rejected if it contains
     * whitespace (an id is one field on the wire).
     */
    public static String readStored() {
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings == null || !settings.fileExistsInCommon(COMMON_NAME)) {
                return "";
            }
            String raw = settings.readTextFileFromCommon(COMMON_NAME);
            return sanitize(raw);
        } catch (Exception | LinkageError ex) {
            CoopLog.warn(CoopPlayerIdentity.class,
                    "Coop could not read this install's player id; a fresh one is minted", ex);
            return "";
        }
    }

    /** Stores {@code id} as this install's identity. Silently ignores a blank id. */
    public static void store(String id) {
        String normalized = sanitize(id);
        if (normalized.isEmpty()) {
            return;
        }
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) {
                return;
            }
            settings.writeTextFileToCommon(COMMON_NAME, normalized);
            CoopLog.info(CoopPlayerIdentity.class,
                    "Coop install player id stored playerId=" + normalized);
        } catch (Exception | LinkageError ex) {
            CoopLog.warn(CoopPlayerIdentity.class,
                    "Coop could not store this install's player id; this launch keeps the minted one", ex);
        }
    }

    /**
     * Trimmed, whitespace-free, bounded — or {@code ""} when the input cannot be an id. Public
     * because the pump asks the same question about the value a save carries.
     */
    public static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        if (value.isEmpty() || value.length() > MAX_LENGTH) {
            return "";
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '|' || c == '\n' || c == '\r') {
                return "";
            }
        }
        return value;
    }
}

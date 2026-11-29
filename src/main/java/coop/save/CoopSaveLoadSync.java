package coop.save;

import com.fs.starfarer.api.Global;
import coop.ui.CoopFeed;
import coop.ui.CoopHudNotice;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;

import java.util.List;
import java.util.function.Supplier;

/**
 * Follows the host's save load (Item: "one player loads, everyone loads").
 *
 * <p><b>The mod cannot press Load for the player.</b> Starsector exposes no programmatic save load:
 * {@code CampaignUIAPI.cmdLoad()} only opens the picker, {@code LoadGameDialog} and the engine's
 * own loader are fully obfuscated, and the mod runs under a script classloader that refuses both
 * {@code java.io} and {@code java.lang.reflect}, so the engine entry point is not merely unsupported
 * but unreachable (this mod has recorded that engine fact since Phase 14). What <em>is</em> possible
 * is everything around the click: the host tells the partner which campaign it just loaded before
 * the transport goes down, this side resolves the matching local save by campaign id, and the load
 * screen is opened for the player with the reason on screen.
 *
 * <p>The save is resolved from the <b>local</b> index by campaign id, never by the host's folder
 * name - the two installs name their folders differently by design.
 */
public final class CoopSaveLoadSync {

    /**
     * Where the local rows come from. A field rather than a direct call so a test can exercise the
     * lookup, the "no save" line and {@link #openLoadFor} without the engine's common file -
     * everything else in the class is engine access and a feed post.
     */
    private static volatile Supplier<List<CoopSaveIndexSchema.Row>> rowSource = CoopSaveIndex::readRows;

    /**
     * Test seam: replaces the row source; {@code null} restores {@link CoopSaveIndex#readRows()}.
     * Public because the pump's own tests live in {@code coop.net} and drive a {@code SESSION_LOAD}
     * through this lookup; production never calls it.
     */
    public static void setRowSourceForTests(Supplier<List<CoopSaveIndexSchema.Row>> source) {
        rowSource = source == null ? CoopSaveIndex::readRows : source;
    }

    private CoopSaveLoadSync() {
    }

    /** The newest local save belonging to {@code campaignId}, or null when this install has none. */
    public static CoopSaveIndexSchema.Row findLocalSave(String campaignId) {
        if (campaignId == null || campaignId.isBlank()) {
            return null;
        }
        try {
            List<CoopSaveIndexSchema.Row> rows = rowSource.get();
            CoopSaveIndexSchema.Row row = CoopSaveIndex.newestForCampaign(rows, campaignId.trim());
            if (row == null || row.saveDirName().isBlank()) {
                return null;
            }
            return row;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSaveLoadSync.class,
                    "Coop could not read the save index for campaign " + campaignId, ex);
            return null;
        }
    }

    /** True when this install holds a save of {@code campaignId}. */
    public static boolean hasLocalSave(String campaignId) {
        return findLocalSave(campaignId) != null;
    }

    /**
     * The name a player would recognise their save by: the character in it, falling back to the
     * folder name (the launcher's own label for a save whose descriptor had no character), and to a
     * neutral phrase when the row carries neither.
     */
    public static String saveLabel(CoopSaveIndexSchema.Row row) {
        if (row == null) {
            return "";
        }
        if (!row.characterName().isBlank()) {
            return row.characterName().trim();
        }
        if (!row.saveDirName().isBlank()) {
            return row.saveDirName().trim();
        }
        return "";
    }

    /**
     * Brings up the vanilla load screen for a campaign the partner has just loaded, with a notice
     * naming what to pick. Returns false when this install has no save of that campaign - there is
     * nothing to open, and the partner needs to know that instead of a picker full of wrong saves.
     */
    public static boolean openLoadFor(String campaignId, String characterName) {
        return openLoadFor(findLocalSave(campaignId), campaignId, characterName);
    }

    /**
     * The resolved-row form of {@link #openLoadFor(String, String)}. A caller that already read the
     * row - the pump, which needs it to arm its nudge as well - passes it in so the index is not read
     * twice; a null row means "this install has no save of the campaign" and posts the one line that
     * case deserves.
     */
    public static boolean openLoadFor(CoopSaveIndexSchema.Row row, String campaignId,
                                      String characterName) {
        if (row == null) {
            post(noLocalSaveText());
            CoopLog.warn(CoopSaveLoadSync.class, "Co-op load follow: no local save for campaign "
                    + campaignId);
            return false;
        }
        post(loadNoticeText(campaignId, row));
        // The local row's character is what the player will see in their own picker; the host's name
        // is the fallback fact for a row whose descriptor carried none.
        CoopLog.info(CoopSaveLoadSync.class, "Co-op load follow: campaign=" + campaignId
                + " localSave=" + row.saveDirName() + " character="
                + (row.characterName().isBlank() ? characterName : row.characterName()));
        try {
            if (Global.getSector() != null && Global.getSector().getCampaignUI() != null) {
                Global.getSector().getCampaignUI().cmdLoad();
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSaveLoadSync.class, "Coop could not open the load screen", ex);
            return false;
        }
        return true;
    }

    /**
     * The line shown while the load screen opens: which campaign the partner loaded and which of
     * this install's saves belongs to it.
     */
    public static String loadNoticeText(String campaignId, CoopSaveIndexSchema.Row row) {
        String id = shortCampaignId(campaignId);
        String who = row == null ? "" : row.characterName();
        return CoopUiLang.tr(
                "Co-op: your partner loaded campaign " + id + ". Load your save "
                        + (who.isBlank() ? "" : "\"" + who + "\" ") + "from the list to follow them.",
                "Кооп: напарник загрузил кампанию " + id + ". Загрузите свой сейв "
                        + (who.isBlank() ? "" : "«" + who + "» ") + "из списка, чтобы продолжить вместе.");
    }

    /**
     * The once-only line for a campaign this install has no save of. Nothing can be loaded, so it
     * says what the player can do about it instead of pointing at a picker that would be wrong.
     */
    public static String noLocalSaveText() {
        return CoopUiLang.tr(
                "Co-op: your partner loaded a campaign you have no save of. Ask them to send"
                        + " you the save, or start the campaign from their seed.",
                "Кооп: напарник загрузил кампанию, сейва которой у вас нет. Попросите у него сейв"
                        + " или начните кампанию с его сида.");
    }

    /**
     * The fallback line for a guest that was told to load and did not: which campaign is waiting for
     * it, and which of its own saves to load. Posted by {@link CoopSessionLoadReminder}.
     */
    public static String reminderText(String campaignId, String saveLabel) {
        String id = shortCampaignId(campaignId);
        String save = saveLabel == null || saveLabel.isBlank() ? "" : saveLabel.trim();
        String named = save.isEmpty() ? "" : "\"" + save + "\" ";
        String namedRu = save.isEmpty() ? "" : "«" + save + "» ";
        return CoopUiLang.tr(
                "Co-op: your partner loaded campaign " + id + "; load your save " + named
                        + "to continue together.",
                "Кооп: напарник загрузил кампанию " + id + "; загрузите свой сейв " + namedRu
                        + "чтобы продолжить вместе.");
    }

    /** The first eight characters of a campaign id; a whole UUID in a feed line wraps and says less. */
    private static String shortCampaignId(String campaignId) {
        String id = campaignId == null ? "" : campaignId.trim();
        return id.substring(0, Math.min(8, id.length()));
    }

    private static void post(String line) {
        try {
            CoopHudNotice.show(line);
        } catch (RuntimeException | LinkageError ignored) {
            // A missing HUD is not a reason to lose the load follow-up.
        }
        try {
            CoopFeed.post(line, null, CoopFeed.Severity.IMPORTANT);
        } catch (RuntimeException | LinkageError ignored) {
            // Same.
        }
    }
}

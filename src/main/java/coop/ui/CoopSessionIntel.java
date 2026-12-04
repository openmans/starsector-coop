package coop.ui;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.IntelUIAPI;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import coop.colony.CoopColonyBoard;
import coop.colony.CoopColonyLedger;
import coop.colony.CoopColonyLog;
import coop.colony.CoopColonyVote;
import coop.net.CoopConnectionRole;
import coop.util.CoopLog;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Phase 20.6 / Phase 21: the "Coop Session" intel entry - a page in the intel screen showing who is
 * connected, what the link is doing, how it has behaved over the last few minutes, and (on the host)
 * whether this machine is reachable at all.
 *
 * <p><b>Why an intel entry rather than another HUD widget.</b> {@link CoopLinkHud} is a live readout
 * you have to be looking at, and it has room for one line. The questions a player actually asks when
 * a session feels bad - "has it been like this the whole time", "does my partner see the same
 * numbers", "is my router mapping the port" - need a page, and the intel screen is the only
 * API-sanctioned page surface in the campaign ({@code IntelInfoPlugin.hasLargeDescription()} +
 * {@code createLargeDescription(CustomPanelAPI, w, h)}, verified against the 0.98a API sources).
 *
 * <p><b>Transient, not persisted (Phase 21).</b> This class used to be registered once and left in
 * the save forever, on the theory that {@link #isHidden()} would cover solo play. It doesn't cover
 * everything a save can do to it: XStream runs neither constructors nor field initialisers on load,
 * so a saved instance is whatever bytecode the build that wrote the save happened to have, and a
 * later build's {@code render} method can be handed an object that never ran its own constructor.
 * The actual fix is to never let an instance reach the save at all. {@link CoopModPlugin} removes the
 * entry in {@code beforeGameSave} and re-adds a brand-new one in {@code afterGameSave} and in
 * {@code onGameLoad}. A save written under this policy carries zero instances of this class, so there
 * is nothing to go stale. The class name itself cannot change - XStream still has to resolve
 * instances left by saves from before this phase landed - which is why {@link #ensureRegistered}
 * additionally sweeps and discards every existing instance before adding its one fresh one: an old
 * save's instance is not "the" entry to reuse, it's exactly the stale object this phase exists to
 * get rid of.
 *
 * <p><b>No instance fields, kept anyway.</b> Everything on the page is read live from
 * {@link CoopSessionIntelFeed}. That was originally the plan's defence against a saved instance
 * having nothing to migrate; it is no longer load-bearing since a saved instance should not exist at
 * all, but it costs nothing to keep and it is one less thing to reconsider if the remove/re-add hooks
 * are ever skipped by a bug.
 *
 * <p><b>Lifecycle flags stay false, for a different reason now.</b> {@link #isEnded()},
 * {@link #isEnding()}, and {@link #shouldRemoveIntel()} all still return values that tell the intel
 * manager's own sweep to leave the entry alone - but the entry's lifecycle is no longer "the manager
 * never removes it", it's "the mod removes and re-adds it explicitly, twice per save, and the manager
 * sweep is not one of the two places that happens." Letting the manager's own end/ending logic remove
 * the entry mid-session would race the mod's own remove/re-add calls for no benefit.
 *
 * <p><b>Rendering cannot crash the intel screen.</b> Every engine-facing method here is wrapped. A
 * throwable inside the page degrades to a single "unavailable" line and one log warning per session,
 * because an exception out of {@code createLargeDescription} takes the whole intel tab with it.
 *
 * <h2>Wiring the coordinator must add (this worker was not allowed to touch {@code CoopNetPump} or
 * {@code CoopModPlugin})</h2>
 * <pre>{@code
 * // --- CoopNetPump: field, next to the other UI-facing state ---
 * private final CoopSessionIntelFeed intelFeed = new CoopSessionIntelFeed();
 *
 * // --- CoopNetPump constructor (or installer), once the pump exists ---
 * CoopSessionIntelFeed.install(intelFeed);
 *
 * // --- CoopModPlugin.onGameLoad, after the pump is installed ---
 * CoopSessionIntel.ensureRegistered(Global.getSector());
 *
 * // --- CoopModPlugin.beforeGameSave, before the engine writes the file ---
 * CoopSessionIntel.remove(Global.getSector());
 *
 * // --- CoopModPlugin.afterGameSave, once the file is written ---
 * CoopSessionIntel.ensureRegistered(Global.getSector());
 *
 * // --- CoopNetPump, in the LINK_STATUS send path (once per interval, NOT per frame) ---
 * intelFeed.publishSession(role(), hudState(false).status(), partnerDisplayName());
 * intelFeed.publishLink(linkQuality.snapshot(nowMillis), transportToken);
 * // host only, whenever the port mapper produces a fresh result:
 * intelFeed.noteReachability(portMapper.result());
 *
 * // --- CoopNetPump, where an inbound LINK_STATUS is dispatched ---
 * intelFeed.notePeerLink(CoopMessages.parseLinkStatus(message));
 *
 * // --- CoopNetPump, at each link transition that already logs / posts to CoopFeed ---
 * intelFeed.noteEvent("UDP blocked - state stream moved to TCP");
 * intelFeed.noteEvent("UDP recovered - state stream back on UDP");
 * intelFeed.noteEvent("Link degraded - " + rtt + " ms, " + loss + "% loss");
 * intelFeed.noteEvent("Link recovered");
 * intelFeed.noteEvent("Peer disconnected - holding for reconnect");
 * intelFeed.noteEvent("Peer reconnected");
 * intelFeed.noteEvent("Reconnect grace expired");
 *
 * // --- CoopNetPump.dispose / session teardown ---
 * intelFeed.endSession();      // keeps the event log, drops every live reading
 * CoopSessionIntelFeed.uninstall();
 * }</pre>
 */
public class CoopSessionIntel extends BaseIntelPlugin {

    /** The entry's title, and its sort string. */
    public static final String NAME = "Coop Session";

    /**
     * The mod's own intel category. The intel screen builds its filter list out of the tags the
     * registered entries carry, so a tag nothing else uses becomes a "Coop" bucket of its own.
     *
     * <p><b>Note for the coordinator:</b> Phase 24's {@code CoopExpeditionWarningIntel} does not
     * carry this tag today (it tags {@code INTEL_MILITARY} + {@code INTEL_COLONIES} + the faction
     * id). Adding {@code CoopSessionIntel.TAG_COOP} to its {@code getIntelTags} is the one-line
     * change that makes both coop entries sit in the same bucket; it is not made here because that
     * file belongs to another worker in this phase.
     */
    public static final String TAG_COOP = "Coop";

    /** Rendered instead of the page when anything at all goes wrong building it. */
    static final String UNAVAILABLE_LINE = "Coop session details are unavailable.";

    /** Reopens the partner-dialog spectator window after it was dismissed. */
    static final String BUTTON_REJOIN_DIALOG = "coop_rejoin_dialog";
    static final String BUTTON_OPEN_CHAT = "coop_open_chat";
    static final String BUTTON_OPEN_TRADE = "coop_open_trade";
    /** R5: host-only entry point into a PvP training arena. */
    static final String BUTTON_OPEN_PVP = "coop_open_pvp";
    /** R11: host-only entry point into the sandbox range. */
    static final String BUTTON_OPEN_SANDBOX = "coop_open_sandbox";
    static final String BUTTON_TOGGLE_LANG = "coop_toggle_lang";
    /** R4: opens and closes the short in-game reference; see {@link CoopSessionHelp}. */
    static final String BUTTON_HELP = "coop_session_help";
    /**
     * Phase 31: the manual escape hatch for a shared pause the OTHER side is holding. Drawn only
     * while that is true, right under the Players section where the Kick rows live.
     */
    static final String BUTTON_RELEASE_PAUSE = "coop_release_partner_pause";
    /** R6.4: the native fleet-info cards for the partner's mirror; disabled when it is elsewhere. */
    static final String BUTTON_PARTNER_FLEET = "coop_partner_fleet";
    /** R8.4: copies the support report to the system clipboard, or shows it when there is none. */
    static final String BUTTON_COPY_REPORT = "coop_copy_report";
    /** R8.4 fallback: writes the same report into {@code starsector.log} between the report markers. */
    static final String BUTTON_LOG_REPORT = "coop_log_report";
    /** R8.4: collapses the on-page report without rebuilding it. */
    static final String BUTTON_HIDE_REPORT = "coop_hide_report";
    /** R8.7: jumps from the read-only rights list to the editor that owns those values. */
    static final String BUTTON_OPEN_OPTIONS = "coop_open_options";
    /** R8.8: re-sends the canonical state of the component the world fingerprint named. */
    static final String BUTTON_RESEND_CANONICAL = "coop_resend_canonical";

    /**
     * R2: button id for one guest's Kick row.
     *
     * <p>A value rather than a {@code "coop_kick:" + id} string because the intel framework hands the
     * id object straight back to {@link #buttonPressConfirmed} and to
     * {@link #doesButtonHaveConfirmDialog}, and a record compares by its player id - so no parsing,
     * and two guests can never collide on a prefix. It carries the <b>player id</b> and never the
     * display name: two guests may pick the same name, and the transport routes on the id.
     */
    public record KickButton(String playerId) {
        public KickButton {
            playerId = playerId == null ? "" : playerId.trim();
        }
    }

    /**
     * R10: one button of the Colonies section.
     *
     * <p>A record for the same reason {@link KickButton} is one: the intel framework returns the id
     * object verbatim, so the pair travels without string parsing or prefix collisions. The action
     * is one of the constants on {@link CoopSessionIntelFeed} consumers (the pump's dispatcher).
     */
    public record ColonyButton(String marketId, String action) {
        public ColonyButton {
            marketId = marketId == null ? "" : marketId.trim();
            action = action == null ? "" : action.trim();
        }
    }

    /** Log-once guard for a broken render. Static: one warning per process, not one per open. */
    private static boolean renderFailureLogged;

    /**
     * R4: whether the short reference is expanded. Instance state rather than a static, because it is
     * the page's own disclosure state and must not survive into another game (this entry is removed
     * before every save and rebuilt on load, so a fresh instance always starts collapsed, which is
     * the reading that hides nothing but also pushes nothing off the screen).
     */
    private boolean helpOpen;

    /** R4: whether the help list is currently expanded; for tests and for the button label. */
    public boolean isHelpOpen() {
        return helpOpen;
    }

    /**
     * R8.4: the last report built on this page, held so the fallback block can be re-rendered and
     * logged without rebuilding it (a rebuild would walk the mod list again and could quote a
     * different log tail than the one the player is looking at). Empty until the button is pressed.
     */
    private String reportText = "";

    /** R8.4: whether the last press actually reached the clipboard; the fallback block depends on it. */
    private boolean reportCopied;

    /** R8.4: one line under the copy button — copied / unavailable and what to do instead. */
    private String reportStatus = "";

    /** R8.8: one line under the re-send button — sent / failed, cleared with the next render. */
    private String desyncStatus = "";

    /** For tests: the report text the page is holding, or {@code ""}. */
    public String reportTextForTest() {
        return reportText;
    }

    // ---- registration ----------------------------------------------------------------------------

    /**
     * Sweeps out every existing instance (see the class Javadoc: an existing instance is either
     * left over from a save written before Phase 21, or a leftover from a remove/re-add pair that
     * did not complete), adds exactly one fresh instance, and returns it.
     *
     * <p>Safe to call from both {@code onGameLoad} and {@code afterGameSave} without checking
     * anything first - it always ends with exactly one entry registered, never zero, never two.
     *
     * <p>Registered with {@code addIntel(plugin, true)} rather than {@code queueIntel}, because
     * queueing is comm-relay gated and a diagnostics page must be readable from anywhere - including
     * from deep space with a dead link, which is exactly when a player wants it.
     *
     * @return the newly registered entry, or null when there is no sector or the manager refused
     */
    public static CoopSessionIntel ensureRegistered(SectorAPI sector) {
        try {
            if (sector == null) {
                return null;
            }
            IntelManagerAPI manager = sector.getIntelManager();
            if (manager == null) {
                return null;
            }
            int swept = removeAll(manager);
            if (swept > 0) {
                CoopLog.info(CoopSessionIntel.class,
                        "Swept " + swept + " stale coop session intel entr" + (swept == 1 ? "y" : "ies")
                                + " (left over from an older save or an incomplete remove/re-add)");
            }
            CoopSessionIntel intel = new CoopSessionIntel();
            // forceNoMessage: registration happens on every load and after every save, and a
            // "new intel" toast every time would be noise for an entry the player already knows about.
            manager.addIntel(intel, true);
            // No line for the ordinary case, for the same reason there is no toast: this runs twice
            // per save. The sweep above logs when it actually found something, and that is the only
            // registration event a log reader has any use for.
            return intel;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSessionIntel.class, "Could not register the coop session intel entry", ex);
            return null;
        }
    }

    /**
     * Drops the entry from the intel manager. Called from {@code CoopModPlugin.beforeGameSave} so
     * no instance of this class reaches XStream; safe to call when there is nothing registered.
     *
     * @return true when an entry was actually removed
     */
    public static boolean remove(SectorAPI sector) {
        try {
            if (sector == null) {
                return false;
            }
            IntelManagerAPI manager = sector.getIntelManager();
            if (manager == null) {
                return false;
            }
            CoopSessionIntel existing = findExisting(manager);
            if (existing == null) {
                return false;
            }
            manager.removeIntel(existing);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSessionIntel.class, "Could not remove the coop session intel entry", ex);
            return false;
        }
    }

    private static CoopSessionIntel findExisting(IntelManagerAPI manager) {
        List<IntelInfoPlugin> found = manager.getIntel(CoopSessionIntel.class);
        if (found == null) {
            return null;
        }
        for (IntelInfoPlugin plugin : found) {
            if (plugin instanceof CoopSessionIntel intel) {
                return intel;
            }
        }
        return null;
    }

    /**
     * Removes every registered instance of this class, not just the first. Iterates a defensive
     * copy of {@code manager.getIntel(...)} so removing entries mid-loop does not disturb the list
     * being walked.
     *
     * @return how many instances were removed
     */
    private static int removeAll(IntelManagerAPI manager) {
        List<IntelInfoPlugin> found = manager.getIntel(CoopSessionIntel.class);
        if (found == null || found.isEmpty()) {
            return 0;
        }
        List<IntelInfoPlugin> copy = new ArrayList<>(found);
        int removed = 0;
        for (IntelInfoPlugin plugin : copy) {
            if (plugin instanceof CoopSessionIntel) {
                manager.removeIntel(plugin);
                removed++;
            }
        }
        return removed;
    }

    // ---- lifecycle -------------------------------------------------------------------------------

    /**
     * False, but not because the entry is permanent. The mod controls this entry's lifecycle
     * explicitly through {@link #remove} and {@link #ensureRegistered}; letting the intel manager's
     * own sweep remove it on top of that would race those calls for no benefit.
     */
    @Override
    public boolean isEnded() {
        return false;
    }

    @Override
    public boolean isEnding() {
        return false;
    }

    @Override
    public boolean shouldRemoveIntel() {
        return false;
    }

    /**
     * Hidden unless a coop role is live. This is the second line of defence, not the first: after
     * Phase 21 the entry should not be in a solo save at all, because it is removed before every save
     * and only re-added on load. {@link #isHidden} exists for the case where an instance is present
     * anyway - a save from a build before this phase, or a save taken while the remove hook failed to
     * run - so a dead diagnostics page still does not show up as clutter in solo play.
     */
    @Override
    public boolean isHidden() {
        try {
            return !CoopSessionIntelFeed.roleActive();
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    /** Not a notification. The message feed already carries link transitions (see {@link CoopFeed}). */
    @Override
    public boolean autoAddCampaignMessage() {
        return false;
    }

    @Override
    public String getCommMessageSound() {
        return null;
    }

    /** No star: this is a permanent utility page, not something the player pins. */
    @Override
    public boolean hasImportantButton() {
        return false;
    }

    @Override
    public boolean isImportant() {
        return false;
    }

    /**
     * Never "new". A permanent diagnostics page is not news, and vanilla's {@code isNew()} would
     * report it as such for five days after every registration - including the one that runs on
     * every game load. Overriding it also keeps {@link #getIntelTags} free of the campaign clock
     * {@code BaseIntelPlugin.isNew()} reads, which is what makes the tag set unit-testable.
     */
    @Override
    public boolean isNew() {
        return false;
    }

    /** First in its bucket - it is the only entry a player opens this tab deliberately to read. */
    @Override
    public IntelSortTier getSortTier() {
        return IntelSortTier.TIER_0;
    }

    @Override
    public String getSortString() {
        return NAME;
    }

    /** Widened from {@code protected} for the same reason Phase 24's entry widened it: it is data. */
    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(TAG_COOP);
        return tags;
    }

    @Override
    public String getIcon() {
        return null;
    }

    // ---- list row --------------------------------------------------------------------------------

    /** One line under the title: what the session is doing, and the round trip. */
    @Override
    public void createIntelInfo(TooltipMakerAPI info, ListInfoMode mode) {
        try {
            info.addPara(NAME, getTitleColor(mode), 0f);
            info.addPara(CoopSessionIntelModel.listLine(CoopSessionIntelFeed.currentModel()),
                    getBulletColorForMode(mode), 0f);
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
        }
    }

    // ---- page ------------------------------------------------------------------------------------

    @Override
    public boolean hasSmallDescription() {
        return false;
    }

    @Override
    public boolean hasLargeDescription() {
        return true;
    }

    @Override
    public void createLargeDescription(CustomPanelAPI panel, float width, float height) {
        CoopIntelPages.markVisible(System.currentTimeMillis());
        TooltipMakerAPI info;
        try {
            info = panel.createUIElement(width, height, true);
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
            return;
        }
        try {
            render(info, CoopSessionIntelFeed.currentModel(), width);
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
            addUnavailableLine(info);
        }
        try {
            panel.addUIElement(info).inTL(0f, 0f);
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
        }
    }

    /**
     * The page itself. Text and rows only - no OpenGL, no custom panel plugin - because the intel
     * page is re-rendered on open and on nothing else, and a drawing surface here would have no way
     * to refresh itself.
     */
    void render(TooltipMakerAPI info, CoopSessionIntelModel model, float width) {
        CoopSessionIntelModel value = model == null ? CoopSessionIntelModel.empty() : model;
        Color highlight = highlightColor();
        Color gray = grayColor();

        info.addPara(CoopUiLang.tr("Role: %s", "Роль: %s"), 10f, highlight,
                CoopSessionIntelModel.roleText(value.localRole()));
        info.addPara(CoopUiLang.tr("Session: %s", "Сессия: %s"), 3f, highlight,
                value.sessionState().isEmpty()
                        ? CoopUiLang.tr("no session", "нет сессии")
                        : value.sessionState());
        info.addPara(CoopUiLang.tr("Partner: %s", "Напарник: %s"), 3f, highlight,
                value.partnerName().isEmpty() ? CoopSessionIntelModel.UNKNOWN : value.partnerName());

        info.addButton(CoopUiLang.toggleButtonLabel(), BUTTON_TOGGLE_LANG, 260f, 24f, 8f);
        info.addButton(CoopSessionHelp.buttonLabel(helpOpen), BUTTON_HELP, 260f, 24f, 6f);

        if (helpOpen) {
            renderHelp(info, gray);
        }

        if (CoopSessionIntelFeed.isDialogSpectatorRejoinAvailable()) {
            String activeLabel = CoopSessionIntelFeed.dialogSpectatorRejoinLabel();
            String btnText = CoopUiLang.tr("Rejoin Partner's Dialog", "Вернуться в диалог напарника");
            if (!activeLabel.isEmpty()) {
                btnText += " (" + activeLabel + ")";
            }
            info.addButton(btnText, BUTTON_REJOIN_DIALOG, 300f, 26f, 8f);
        }
        if (CoopSessionIntelFeed.isChatAvailable()) {
            info.addButton(CoopUiLang.tr("Open Co-op Chat", "Открыть чат коопа"),
                    BUTTON_OPEN_CHAT, 240f, 26f, 6f);
        }
        if (CoopSessionIntelFeed.isTradeAvailable()) {
            info.addButton(CoopUiLang.tr("Trade with Partner", "Обмен с напарником"),
                    BUTTON_OPEN_TRADE, 220f, 26f, 6f);
        }
        if (CoopSessionIntelFeed.isPvpAvailable()) {
            // R5: the host's way into a duel. Deliberately next to Trade rather than buried under the
            // diagnostics: it is a thing two players do, not a report.
            info.addButton(CoopUiLang.tr("PvP duel (training arena)", "PvP-бой (тренировочная арена)"),
                    BUTTON_OPEN_PVP, 300f, 26f, 6f);
        }
        if (CoopSessionIntelFeed.isSandboxAvailable()) {
            // R11: the gun range. Next to the duel because it is the same kind of thing - a battle
            // both players choose - but it never starts one without the guest's yes.
            info.addButton(CoopUiLang.tr("Sandbox (create and fit ships)",
                            "Песочница (создавать и фитить корабли)"),
                    BUTTON_OPEN_SANDBOX, 300f, 26f, 6f);
        }
        if (CoopSessionIntelFeed.isReportAvailable()) {
            // R8.4: the support button, next to the other page-level actions rather than buried in
            // the report block, because the report is exactly what a player is told to send.
            info.addButton(CoopUiLang.tr("Copy Report", "Скопировать отчёт"),
                    BUTTON_COPY_REPORT, 260f, 24f, 8f);
            if (!reportStatus.isEmpty()) {
                info.addPara(reportStatus, 3f, reportCopied ? highlight : gray);
            }
        }

        renderPlayers(info, value, highlight, gray);
        renderDesyncRepair(info, value, highlight, gray);
        renderPartnerRights(info, highlight, gray);
        renderPauseRelease(info, highlight, gray);
        renderPartnerFleet(info, gray);
        renderColonies(info, highlight, gray);
        renderLink(info, value, highlight, gray);
        renderPeer(info, value, gray);
        renderReachability(info, value, highlight);
        renderEvents(info, value, gray);
        renderHistory(info, value, highlight, gray);
        renderReport(info, highlight, gray);
    }

    /**
     * R4: the short reference behind the Help button — ten single-line bullets, drawn above the live
     * sections because it is what explains them. Collapsed by default: a permanent block would push
     * the Players and Link sections off the bottom of the page, and the player who needs it knows the
     * button's name in advance.
     *
     * <p>Text only, and every line comes from {@link CoopSessionHelp}, so the wording stays testable
     * and the page keeps no copy of it.
     */
    private void renderHelp(TooltipMakerAPI info, Color gray) {
        info.addSectionHeading(CoopSessionHelp.heading(), Alignment.MID, 12f);
        info.addPara(CoopSessionHelp.intro(), gray, 6f);
        float pad = 3f;
        for (String item : CoopSessionHelp.items()) {
            info.addPara(BULLET + item, pad);
            pad = 2f;
        }
    }

    /**
     * R2: who is connected, and the host's Kick control.
     *
     * <p>Host only, by construction - the list is the host's guest table, and a guest has no table to
     * show (its "Partner" line above already names the other end). Drawing an empty section on the
     * guest would suggest it could have one.
     *
     * <p>One line per guest: name and a short player id. The id is what makes two guests with the
     * same name distinguishable, and the full id - not the short one - is what the button carries.
     */
    private void renderPlayers(TooltipMakerAPI info, CoopSessionIntelModel model, Color highlight,
                               Color gray) {
        if (model.localRole() != CoopConnectionRole.HOST) {
            return;
        }
        info.addSectionHeading(CoopUiLang.tr("Players", "Игроки"), Alignment.MID, 12f);
        List<CoopSessionIntelFeed.PlayerRow> players = CoopSessionIntelFeed.players();
        if (players.isEmpty()) {
            info.addPara(CoopUiLang.tr("No guests are connected.", "Гости не подключены."), gray, 6f);
            return;
        }
        boolean kickable = CoopSessionIntelFeed.isKickAvailable();
        float pad = 6f;
        for (CoopSessionIntelFeed.PlayerRow player : players) {
            info.addPara(player.name() + "  (" + shortPlayerId(player.playerId()) + ")", pad, highlight);
            pad = 2f;
            if (!kickable) {
                continue;
            }
            info.addButton(CoopUiLang.tr("Kick " + player.name(), "Выгнать " + player.name()),
                    new KickButton(player.playerId()), 200f, 22f, 6f);
        }
    }

    /** The first eight characters of a player id: enough to tell two guests apart on one line. */
    static String shortPlayerId(String playerId) {
        String id = playerId == null ? "" : playerId.trim();
        return id.length() <= 8 ? id : id.substring(0, 8);
    }

    /**
     * R8.8: the repair control a {@code COOP-DESYNC} line points at.
     *
     * <p>Drawn only while a reported divergence has not been healed by a matching sample, and it
     * names the component the detector blamed - a generic "resync" button would make the player
     * guess which half of the world is wrong. The host re-sends directly; a guest sends a request,
     * because only the host holds the canonical copy. Neither role gets a button that pretends to
     * merge two divergent worlds: this asks the authority to say its state again, which is the only
     * repair the transport can honestly perform.
     */
    private void renderDesyncRepair(TooltipMakerAPI info, CoopSessionIntelModel model,
                                    Color highlight, Color gray) {
        if (!CoopSessionIntelFeed.isDesyncRepairAvailable()) {
            desyncStatus = "";
            return;
        }
        String component = CoopSessionIntelFeed.desyncComponent();
        boolean host = model.localRole() == CoopConnectionRole.HOST;
        info.addSectionHeading(CoopUiLang.tr("Desync", "Десинк"), Alignment.MID, 12f);
        info.addPara(CoopUiLang.tr(
                        "The world fingerprints differ: %s.",
                        "Отпечатки мира различаются: %s."),
                4f, highlight,
                coop.desync.CoopWorldFingerprintReport.label(CoopUiLang.isRussian(), component));
        info.addButton(host
                        ? CoopUiLang.tr("Re-send canonical state", "Переслать каноническое состояние")
                        : CoopUiLang.tr("Ask host to re-send", "Попросить хоста переслать"),
                BUTTON_RESEND_CANONICAL, 340f, 24f, 6f);
        info.addPara(host
                        ? CoopUiLang.tr(
                                "Sends this engine's copy of that component to the guest. Nothing is"
                                        + " merged; the host's copy is what the guest applies.",
                                "Отправляет гостю копию этого компонента с этого движка. Слияния нет:"
                                        + " гость применяет копию хоста.")
                        : CoopUiLang.tr(
                                "The host owns the canonical world. It re-sends that component; your"
                                        + " copy follows the host's where the two differ.",
                                "Канонический мир у хоста. Он перешлёт этот компонент; ваша копия"
                                        + " следует за копией хоста там, где они расходятся."),
                3f, gray);
        if (!desyncStatus.isEmpty()) {
            info.addPara(desyncStatus, 3f, highlight);
        }
    }

    /**
     * R8.7: the one-screen answer to "what may my partner do", read-only.
     *
     * <p>The lines come from {@link CoopPartnerRights}, which derives each answer from the live
     * policy or from the mechanism that actually enforces it. The only control here is the jump to
     * Coop Options: duplicating the editors on this page would make two places that can change the
     * same rule, and the roadmap asked for one screen of truth, not a second settings page.
     */
    private void renderPartnerRights(TooltipMakerAPI info, Color highlight, Color gray) {
        if (!CoopSessionIntelFeed.roleActive()) {
            return;
        }
        info.addSectionHeading(CoopPartnerRights.heading(), Alignment.MID, 12f);
        info.addPara(CoopPartnerRights.intro(), 4f, gray);
        float pad = 4f;
        for (CoopPartnerRights.Right right : CoopPartnerRights.liveRights()) {
            String suffix = right.configurable() ? "  (" + right.optionKey() + ")" : "";
            info.addPara(BULLET + right.title() + ": " + right.state() + suffix, pad, highlight);
            pad = 2f;
        }
        info.addButton(CoopPartnerRights.openOptionsLabel(), BUTTON_OPEN_OPTIONS, 260f, 24f, 8f);
    }

    /**
     * Phase 31: the manual way out of a pause the other side is holding.
     *
     * <p>Drawn directly under the Players section — where a host already goes to deal with a guest —
     * and only while the pause is somebody else's, because a button that is always there and usually
     * does nothing is a button that teaches the player to ignore the one moment it matters. Both roles
     * get it: the host drops a guest's screen pause, and a guest asks the host to let the world run.
     */
    private void renderPauseRelease(TooltipMakerAPI info, Color highlight, Color gray) {
        if (!CoopSessionIntelFeed.isPauseReleaseAvailable()) {
            return;
        }
        info.addPara(CoopUiLang.tr(
                        "The shared pause is being held by your partner.",
                        "Общую паузу держит напарник."),
                8f, highlight);
        info.addButton(CoopUiLang.tr("Release Partner's Pause", "Снять паузу напарника"),
                BUTTON_RELEASE_PAUSE, 280f, 24f, 4f);
        info.addPara(CoopUiLang.tr(
                        "Use it when the other player is gone or stuck on a screen and the world will not run.",
                        "Нажмите, если напарник пропал или завис на экране, а мир не идёт."),
                3f, gray);
    }

    /**
     * R6.4: the native fleet-info cards for the partner's mirror, next to the pause and Kick controls
     * because that is the block a player already goes to for "something about the other side".
     *
     * <p>Drawn whenever a session is live and disabled when the mirror is not in this system: a row
     * that vanishes on a system jump reads as a bug, while a greyed row plus the same line the hotkey
     * posts is an answer. The card itself is the engine's own fleet view
     * ({@code VisualPanelAPI.showFleetInfo}), so it cannot start a battle.
     */
    private void renderPartnerFleet(TooltipMakerAPI info, Color gray) {
        if (!CoopSessionIntelFeed.isPartnerFleetButtonShown()) {
            return;
        }
        boolean available = CoopSessionIntelFeed.isPartnerFleetInfoAvailable();
        try {
            com.fs.starfarer.api.ui.ButtonAPI button = info.addButton(
                    CoopUiLang.tr("Partner's Fleet", "Флот напарника"), BUTTON_PARTNER_FLEET,
                    240f, 24f, 6f);
            if (button != null) {
                button.setEnabled(available);
            }
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
            return;
        }
        if (!available) {
            info.addPara(CoopPartnerFleetCards.noFleetLine(), 3f, gray);
            return;
        }
        info.addPara(CoopUiLang.tr(
                        "Native cards: hull, weapons, hullmods and CR. Nothing is bought and no battle"
                                + " starts.",
                        "Нативные карточки: корпус, оружие, моды и CR. Ничего не покупается, бой не"
                                + " начинается."),
                3f, gray);
    }

    /**
     * R10.4: the Colonies section.
     *
     * <p>One block per colony, everything on it a live read (see {@code CoopColonyBoard}): the
     * governor and whether this player may edit, the monthly net, the queue with its days, the
     * defence assets, who of the two players is in the system, the system claim and the two
     * contributions. The two consent banners sit above the list because they are the only rows that
     * need an answer, and the recent colony events come last — they are context, not controls.
     *
     * <p>The whole section is skipped when no session has published colony hooks: a solo save has no
     * partner to agree with, and the entry is hidden in solo anyway.
     */
    private void renderColonies(TooltipMakerAPI info, Color highlight, Color gray) {
        if (!CoopSessionIntelFeed.isColoniesAvailable()) {
            return;
        }
        try {
            info.addSectionHeading(CoopUiLang.tr("Colonies", "Колонии"), Alignment.MID, 12f);
            List<CoopColonyBoard.Row> rows = CoopSessionIntelFeed.colonies();
            CoopColonyVote.Proposal incoming = CoopSessionIntelFeed.incomingColonyVote();
            CoopColonyVote.Proposal outgoing = CoopSessionIntelFeed.outgoingColonyVote();
            long now = System.currentTimeMillis();

            if (incoming != null) {
                info.addPara(CoopUiLang.tr(
                                "Your partner asks: " + incoming.subject() + " (" + incoming.marketId()
                                        + "). " + incoming.remainingSeconds(now) + " s left.",
                                "Напарник просит: " + incoming.subject() + " ("
                                        + incoming.marketId() + "). Осталось "
                                        + incoming.remainingSeconds(now) + " с."),
                        6f, highlight);
                info.addButton(CoopUiLang.tr("Approve", "Разрешить"),
                        new ColonyButton(incoming.marketId(), "vote-yes"), 180f, 24f, 4f);
                info.addButton(CoopUiLang.tr("Refuse", "Отклонить"),
                        new ColonyButton(incoming.marketId(), "vote-no"), 180f, 24f, 4f);
            }
            if (outgoing != null) {
                info.addPara(CoopUiLang.tr(
                                "Waiting for your partner: " + outgoing.subject() + " ("
                                        + outgoing.remainingSeconds(now) + " s left).",
                                "Ждём ответа напарника: " + outgoing.subject() + " (осталось "
                                        + outgoing.remainingSeconds(now) + " с)."),
                        6f, gray);
            }
            if (rows.isEmpty()) {
                info.addPara(CoopUiLang.tr("No colonies yet.", "Колоний пока нет."), 6f, gray);
                renderColonyEvents(info, gray);
                return;
            }
            for (CoopColonyBoard.Row row : rows) {
                renderColonyRow(info, row, highlight, gray);
            }
            renderColonyEvents(info, gray);
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
        }
    }

    private void renderColonyRow(TooltipMakerAPI info, CoopColonyBoard.Row row, Color highlight,
                                 Color gray) {
        info.addPara(row.name() + (row.systemName().isEmpty() ? "" : "  (" + row.systemName() + ")"),
                8f, highlight);
        String governor = row.hasGovernor()
                ? row.governor() + (row.localGovernor() ? CoopUiLang.tr(" (you)", " (вы)") : "")
                : CoopUiLang.tr("unassigned", "не назначен");
        String access = row.shared() ? CoopUiLang.tr("shared edits", "правки совместные")
                : CoopUiLang.tr("governor only", "только губернатор");
        info.addPara(CoopUiLang.tr("Governor: ", "Губернатор: ") + governor + "  ·  " + access,
                2f, gray);
        info.addPara(CoopUiLang.tr("Income: ", "Доход: ")
                        + CoopColonyBoard.incomeText(row.incomePerMonth()),
                2f, row.incomePerMonth() < 0 ? Misc.getNegativeHighlightColor() : gray);
        info.addPara(CoopUiLang.tr("Build queue: ", "Очередь: ")
                + (row.hasQueue() ? row.queueText() : CoopUiLang.tr("empty", "пусто")), 2f, gray);
        info.addPara(CoopUiLang.tr("Defence: ", "Оборона: ") + row.defenceText(), 2f, gray);
        info.addPara(CoopUiLang.tr("In system: ", "В системе: ")
                        + (row.playersHere().isEmpty()
                                ? CoopUiLang.tr("nobody", "никого") : row.playersHere()),
                2f, gray);
        if (!row.claimOwner().isEmpty()) {
            info.addPara(CoopUiLang.tr("System claimed by: ", "Система закреплена за: ")
                    + row.claimOwner(), 2f, highlight);
        }
        info.addPara(CoopUiLang.tr("Invested: ", "Вложено: ")
                        + CoopColonyLedger.format(row.ledgerLocal()) + " / "
                        + CoopColonyLedger.format(row.ledgerPartner()),
                2f, gray);
        if (row.hasEditRequest()) {
            info.addPara(CoopUiLang.tr(row.editRequest() + " asks for edit rights.",
                            row.editRequest() + " просит права на правки."), 2f, highlight);
        }
        if (row.hasDefenceClaim()) {
            info.addPara(CoopUiLang.tr(row.defenceClaim() + " is on the way to defend.",
                            row.defenceClaim() + " идёт защищать."), 2f,
                    CoopColors.positiveHighlight());
        }
        if (row.hasVote()) {
            info.addPara(CoopUiLang.tr("Waiting for confirmation: ", "Ждёт подтверждения: ")
                    + row.votePending(), 2f, highlight);
        }
        if (!row.localGovernor() && !row.shared()) {
            if (!row.hasGovernor()) {
                info.addButton(CoopUiLang.tr("Become governor", "Стать губернатором"),
                        new ColonyButton(row.marketId(), "take-governor"), 220f, 22f, 4f);
            }
            info.addButton(CoopUiLang.tr("Ask for edit rights", "Попросить правки"),
                    new ColonyButton(row.marketId(), "request-edit"), 220f, 22f, 4f);
        }
        if (row.localGovernor()) {
            info.addButton(row.shared()
                            ? CoopUiLang.tr("Revoke edit rights", "Отозвать правки")
                            : CoopUiLang.tr("Grant edit rights", "Выдать правки"),
                    new ColonyButton(row.marketId(), row.shared() ? "revoke-edit" : "grant-edit"),
                    220f, 22f, 4f);
            info.addButton(CoopUiLang.tr("Pass governorship", "Передать губернаторство"),
                    new ColonyButton(row.marketId(), "pass-governor"), 220f, 22f, 4f);
        }
        info.addButton(CoopUiLang.tr("I am going to defend", "Я иду защищать"),
                new ColonyButton(row.marketId(), "defend"), 220f, 22f, 4f);
        if (row.localClaim()) {
            info.addButton(CoopUiLang.tr("Release system claim", "Снять закрепление"),
                    new ColonyButton(row.marketId(), "release-system"), 220f, 22f, 4f);
        } else if (row.claimOwner().isEmpty()) {
            info.addButton(CoopUiLang.tr("Claim this system", "Закрепить систему за мной"),
                    new ColonyButton(row.marketId(), "claim-system"), 220f, 22f, 4f);
        }
        if (row.ledgerPartner() > 0L) {
            info.addButton(CoopUiLang.tr("Return half of partner's investment",
                            "Вернуть половину вклада напарника"),
                    new ColonyButton(row.marketId(), "refund-half"), 280f, 22f, 4f);
        }
    }

    /** The last few colony events, newest first, each with its own clock time and author. */
    private void renderColonyEvents(TooltipMakerAPI info, Color gray) {
        List<CoopColonyLog.Entry> events = CoopColonyLog.recentNewestFirst(8);
        if (events.isEmpty()) {
            return;
        }
        info.addPara(CoopUiLang.tr("Recent colony events", "Последние события колоний"),
                8f, gray);
        for (CoopColonyLog.Entry entry : events) {
            info.addPara(BULLET + entry.clockText() + "  " + entry.line(), 2f);
        }
    }

    private void renderLink(TooltipMakerAPI info, CoopSessionIntelModel model, Color highlight,
                            Color gray) {
        info.addSectionHeading("Link", Alignment.MID, 12f);
        CoopSessionIntelModel.LinkSample link = model.localLink();
        if (link == null) {
            info.addPara("No link measurements yet.", gray, 6f);
            return;
        }
        info.addPara("Round trip: %s     95th percentile: %s", 6f, linkColor(link),
                CoopSessionIntelModel.formatRtt(link.rttMillis()),
                CoopSessionIntelModel.formatRtt(link.p95RttMillis()));
        info.addPara("Datagram loss: %s", 3f, linkColor(link),
                CoopSessionIntelModel.formatLoss(link.lossPercent()));
        info.addPara("State stream: %s     Path: %s", 3f, transportColor(link),
                CoopSessionIntelModel.describeStateStream(link.transport(), link.cadenceHz()),
                CoopSessionIntelModel.describeUdpPath(link.udpInboundOk()));
        info.addPara("TCP quiet for %s", 3f, highlight,
                CoopSessionIntelModel.formatDuration(link.tcpSilenceMillis()));
    }

    private void renderPeer(TooltipMakerAPI info, CoopSessionIntelModel model, Color gray) {
        info.addSectionHeading("Peer sees", Alignment.MID, 12f);
        CoopSessionIntelModel.LinkSample peer = model.peerLink();
        if (peer == null) {
            info.addPara("Your partner has not reported a link status yet.", gray, 6f);
            return;
        }
        Long age = model.peerLinkAgeMillis();
        info.addPara("Reported %s", 6f, gray,
                age == null ? CoopSessionIntelModel.UNKNOWN : CoopSessionIntelModel.formatAge(age));
        info.addPara("Round trip: %s     Datagram loss: %s", 3f, linkColor(peer),
                CoopSessionIntelModel.formatRtt(peer.rttMillis()),
                CoopSessionIntelModel.formatLoss(peer.lossPercent()));
        info.addPara("State stream: %s     Path: %s", 3f, transportColor(peer),
                CoopSessionIntelModel.describeStateStream(peer.transport(), peer.cadenceHz()),
                CoopSessionIntelModel.describeUdpPath(peer.udpInboundOk()));
    }

    private void renderReachability(TooltipMakerAPI info, CoopSessionIntelModel model,
                                    Color highlight) {
        CoopSessionIntelModel.Reachability reach = model.reachability();
        if (reach == null) {
            return;
        }
        info.addSectionHeading("Reachability", Alignment.MID, 12f);
        info.addPara("Port mapping: %s", 6f, highlight, reach.tierText());
        info.addPara("External endpoint: %s", 3f, highlight, reach.externalEndpoint());
        info.addPara("Carrier-grade NAT: %s", 3f, highlight, reach.cgnatVerdict());
    }

    private void renderEvents(TooltipMakerAPI info, CoopSessionIntelModel model, Color gray) {
        info.addSectionHeading("Recent events", Alignment.MID, 12f);
        List<CoopSessionIntelModel.Event> events = model.events();
        if (events.isEmpty()) {
            info.addPara("Nothing has gone wrong yet.", gray, 6f);
            return;
        }
        float pad = 6f;
        for (CoopSessionIntelModel.Event event : events) {
            info.addPara(BULLET + event.line() + "  (" + event.ageText() + ")", pad);
            pad = 2f;
        }
    }

    private void renderHistory(TooltipMakerAPI info, CoopSessionIntelModel model, Color highlight,
                               Color gray) {
        info.addSectionHeading("History", Alignment.MID, 12f);
        CoopSessionIntelModel.HistoryStats stats = model.stats();
        if (stats.samples() == 0) {
            info.addPara("No samples yet. One is taken every few seconds while a session is live.",
                    gray, 6f);
            return;
        }
        info.addPara("Last %s samples, oldest first, about five seconds apart.", 6f, highlight,
                String.valueOf(stats.samples()));
        info.addPara("RTT", gray, 6f);
        info.addPara(CoopSessionIntelModel.sparkline(model.rttHistory()), highlight, 2f);
        info.addPara("min %s / median %s / max %s", 2f, highlight,
                CoopSessionIntelModel.formatRtt(stats.minRttMillis()),
                CoopSessionIntelModel.formatRtt(stats.medianRttMillis()),
                CoopSessionIntelModel.formatRtt(stats.maxRttMillis()));
        info.addPara("Loss", gray, 6f);
        info.addPara(CoopSessionIntelModel.sparkline(model.lossHistory()), highlight, 2f);
        info.addPara("min %s / median %s / max %s", 2f, highlight,
                CoopSessionIntelModel.formatLoss(stats.minLossPercent()),
                CoopSessionIntelModel.formatLoss(stats.medianLossPercent()),
                CoopSessionIntelModel.formatLoss(stats.maxLossPercent()));
    }

    @Override
    public void buttonPressConfirmed(Object buttonId, IntelUIAPI ui) {
        if (BUTTON_TOGGLE_LANG.equals(buttonId)) {
            CoopUiLang.toggle();
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (BUTTON_HELP.equals(buttonId)) {
            // A disclosure, not a dialog: the page is re-rendered in place, so the list opens where
            // the player is already reading instead of over it.
            helpOpen = !helpOpen;
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (BUTTON_REJOIN_DIALOG.equals(buttonId)) {
            CoopSessionIntelFeed.requestReopenDialogSpectator();
        } else if (BUTTON_OPEN_CHAT.equals(buttonId)) {
            CoopSessionIntelFeed.requestOpenChat();
        } else if (BUTTON_OPEN_TRADE.equals(buttonId)) {
            CoopSessionIntelFeed.requestOpenTrade();
        } else if (BUTTON_OPEN_PVP.equals(buttonId)) {
            // The pump opens the hull picker; the page itself does not change yet (the invitation is
            // sent from the dialog, not from here), so no re-render is requested.
            CoopSessionIntelFeed.requestOpenPvp();
        } else if (BUTTON_OPEN_SANDBOX.equals(buttonId)) {
            // R11: one press sends the invitation; the arena opens only after the guest accepts.
            CoopSessionIntelFeed.requestOpenSandbox();
        } else if (BUTTON_RELEASE_PAUSE.equals(buttonId)) {
            // No confirm step: this undoes a pause, and the worst case is that the partner's live
            // screen re-asserts it a second later. A confirmation here would be a second frozen
            // screen between the player and a running world.
            CoopSessionIntelFeed.requestReleasePartnerPause();
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (BUTTON_PARTNER_FLEET.equals(buttonId)) {
            // R6.4: the pump opens the engine's fleet cards and posts the feed line when the mirror is
            // not here; the page itself is unchanged either way, so no re-render is needed.
            CoopSessionIntelFeed.requestShowPartnerFleetInfo();
        } else if (BUTTON_COPY_REPORT.equals(buttonId)) {
            // R8.4: one press, one report. Works without a clipboard by holding the text on this
            // page; the second button in that block writes the same text into starsector.log.
            copyReportOrShowIt();
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (BUTTON_LOG_REPORT.equals(buttonId)) {
            writeReportToLog();
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (BUTTON_HIDE_REPORT.equals(buttonId)) {
            reportText = "";
            reportStatus = "";
            reportCopied = false;
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (BUTTON_OPEN_OPTIONS.equals(buttonId)) {
            openOptionsPage(ui);
        } else if (BUTTON_RESEND_CANONICAL.equals(buttonId)) {
            boolean sent = CoopSessionIntelFeed.requestDesyncRepair();
            String component = CoopSessionIntelFeed.desyncComponent();
            String label = coop.desync.CoopWorldFingerprintReport.label(
                    CoopUiLang.isRussian(), component);
            if (sent) {
                desyncStatus = CoopUiLang.tr(
                        "Asked for the canonical " + label + "; waiting for the next sample.",
                        "Запрошено каноническое состояние: " + label + "; ждём следующий замер.");
            } else {
                desyncStatus = CoopUiLang.tr(
                        "The request could not be sent: the session is not ready.",
                        "Запрос не отправлен: сессия не готова.");
            }
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (buttonId instanceof KickButton kick) {
            // The pump answers whether the guest was actually dropped. Either way the page is
            // re-rendered: on a success the row is gone, and on a refusal the row is still there,
            // which is the honest way to say "not now" for a guest whose link had already died.
            CoopSessionIntelFeed.requestKick(kick.playerId());
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        } else if (buttonId instanceof ColonyButton colony) {
            // R10: one press, one action. The page re-renders either way: a granted permission adds
            // a button and removes another, an accepted defence claim adds a line, and a refused
            // action must not leave the page looking as if it had gone through.
            CoopSessionIntelFeed.requestColonyAction(colony.marketId(), colony.action());
            if (ui != null) {
                ui.updateUIForItem(this);
            }
        }
    }

    // ---- R8.7: jump to the editor ---------------------------------------------------------------

    /**
     * Selects the Coop Options entry in the same intel screen. {@code ensureRegistered} returns the
     * existing entry rather than adding a second one, and the page is normally already registered for
     * the whole campaign - this is navigation, not creation.
     */
    private static void openOptionsPage(IntelUIAPI ui) {
        if (ui == null) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            CoopOptionsPage page = sector == null ? null : CoopOptionsPage.ensureRegistered(sector);
            if (page != null) {
                ui.selectItem(page);
            }
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
        }
    }

    // ---- R8.4: the support report ------------------------------------------------------------------

    /**
     * Builds the report once, tries the clipboard, and keeps the text either way.
     *
     * <p><b>The fallback is the page, not a second dialog.</b> The intel page's large description is
     * already a scrolling surface the player knows how to open, so when the clipboard refuses the
     * report is drawn here in full plus a button that writes it into {@code starsector.log} between
     * {@code COOP-REPORT-BEGIN} / {@code COOP-REPORT-END} — the file the player is being asked to send
     * anyway. Two destinations, one text: whatever a player can copy, they can also attach.
     *
     * <p>Wrapped in {@code Throwable} around the clipboard call specifically: a refused
     * {@code java.awt} class load surfaces as an {@code Error} at first use (see
     * {@link CoopClipboard}), and a support button must degrade to the on-page copy rather than take
     * the intel tab down with it.
     */
    private void copyReportOrShowIt() {
        String report;
        try {
            report = CoopSessionIntelFeed.requestSessionReport();
        } catch (RuntimeException | LinkageError ex) {
            report = "";
        }
        if (report == null || report.isEmpty()) {
            reportText = "";
            reportCopied = false;
            reportStatus = CoopUiLang.tr(
                    "The report is not available in this session.",
                    "Отчёт в этой сессии недоступен.");
            return;
        }
        reportText = report;
        int lines = CoopReport.lineCount(report);
        CoopClipboard.Result result;
        try {
            result = CoopClipboard.copy(report);
        } catch (Throwable ex) {
            CoopLog.warn(CoopSessionIntel.class,
                    "The clipboard refused the coop report; showing it on the page instead", ex);
            result = new CoopClipboard.Result(false, "clipboard unavailable");
        }
        reportCopied = result.copied();
        if (reportCopied) {
            reportStatus = CoopUiLang.tr(
                    "Copied to the clipboard: " + lines + " lines.",
                    "Скопировано в буфер обмена: " + lines + " строк.");
            return;
        }
        reportStatus = CoopUiLang.tr(
                "The clipboard is unavailable (" + result.reason() + "). The report is below:"
                        + " press \"Write report to log\" and send starsector.log.",
                "Буфер обмена недоступен (" + result.reason() + "). Отчёт ниже: нажмите"
                        + " «Записать отчёт в лог» и пришлите starsector.log.");
    }

    /**
     * Writes the report into the game log, one line at a time, through
     * {@link CoopLog#logReportLine} so the log line cannot push the very tail it is quoting out of
     * the ring. The {@code BEGIN}/{@code END} markers are already inside the text.
     */
    private void writeReportToLog() {
        String text = reportText;
        if (text == null || text.isEmpty()) {
            try {
                text = CoopSessionIntelFeed.requestSessionReport();
            } catch (RuntimeException | LinkageError ex) {
                text = "";
            }
        }
        if (text == null || text.isEmpty()) {
            reportStatus = CoopUiLang.tr(
                    "There is nothing to write: build the report first.",
                    "Записывать нечего: сначала сформируйте отчёт.");
            return;
        }
        reportText = text;
        try {
            for (String line : CoopReport.lines(text)) {
                CoopLog.logReportLine(CoopSessionIntel.class, line);
            }
            reportStatus = CoopUiLang.tr(
                    "Written to starsector.log between " + CoopReport.BEGIN + " and "
                            + CoopReport.END + ".",
                    "Записано в starsector.log между " + CoopReport.BEGIN + " и "
                            + CoopReport.END + ".");
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopSessionIntel.class, "Could not write the coop report to the log", ex);
            reportStatus = CoopUiLang.tr(
                    "The report could not be written to the log.",
                    "Отчёт не удалось записать в лог.");
        }
    }

    /**
     * The on-page report, drawn last so it cannot push the live sections off the top of the page.
     * Only present after a press, and only in full when the clipboard failed — a successful copy needs
     * one status line, not a hundred rows of text over the diagnostics the player came for.
     */
    private void renderReport(TooltipMakerAPI info, Color highlight, Color gray) {
        if (reportText == null || reportText.isEmpty()) {
            return;
        }
        info.addSectionHeading(CoopUiLang.tr("Support report", "Отчёт для поддержки"),
                Alignment.MID, 12f);
        info.addPara(CoopUiLang.tr(
                        "One text: the clipboard, this page, and starsector.log. It carries no passwords"
                                + " or keys.",
                        "Один текст: буфер обмена, эта страница и starsector.log. Паролей и ключей в нём нет."),
                4f, gray);
        if (reportCopied) {
            info.addPara(CoopUiLang.tr("Already on the clipboard - " + CoopReport.lineCount(reportText)
                            + " lines.", "Уже в буфере обмена - " + CoopReport.lineCount(reportText)
                            + " строк."), 4f, highlight);
            return;
        }
        info.addButton(CoopUiLang.tr("Write Report to Log", "Записать отчёт в лог"),
                BUTTON_LOG_REPORT, 260f, 24f, 6f);
        info.addButton(CoopUiLang.tr("Hide Report", "Скрыть отчёт"),
                BUTTON_HIDE_REPORT, 200f, 24f, 6f);
        float pad = 2f;
        for (String line : CoopReport.lines(reportText)) {
            info.addPara(line, pad);
            pad = 0f;
        }
    }

    // ---- confirmation ----------------------------------------------------------------------------

    /**
     * R2: a kick is irreversible from the host's side - there is no "let them back in" that does not
     * go through the whole lobby again - so it takes the engine's confirm step, exactly like the
     * options page's destructive rows. One stray click on a list of three names must not end somebody
     * else's evening.
     */
    @Override
    public boolean doesButtonHaveConfirmDialog(Object buttonId) {
        try {
            return buttonId instanceof KickButton kick && !kick.playerId().isEmpty();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** Wider than the base 550: the prompt is three short paragraphs, so they do not wrap into a column. */
    @Override
    public float getConfirmationPromptWidth(Object buttonId) {
        return 620f;
    }

    @Override
    public void createConfirmationPrompt(Object buttonId, TooltipMakerAPI prompt) {
        if (!(buttonId instanceof KickButton kick)) {
            return;
        }
        try {
            String name = nameForPlayer(kick.playerId());
            String text = CoopUiLang.tr(
                    "Kick " + name + " from this co-op session?\n"
                            + "Their connection is closed immediately and they are told the host removed them.\n"
                            + "Everybody else stays connected.",
                    "Выгнать " + name + " из сессии коопа?\n"
                            + "Соединение будет разорвано сразу, игрок увидит, что его исключил хост.\n"
                            + "Остальные игроки останутся в сессии.");
            prompt.addPara(text, textColor(), 0f);
        } catch (RuntimeException | LinkageError ex) {
            logRenderFailureOnce(ex);
        }
    }

    /** The live display name for a player id, falling back to a short id the host can still match. */
    private static String nameForPlayer(String playerId) {
        for (CoopSessionIntelFeed.PlayerRow player : CoopSessionIntelFeed.players()) {
            if (player.playerId().equals(playerId)) {
                return player.name();
            }
        }
        String shortId = shortPlayerId(playerId);
        return shortId.isEmpty() ? CoopUiLang.tr("this guest", "этого гостя") : shortId;
    }

    // ---- colours ---------------------------------------------------------------------------------

    /**
     * The engine palette, with a plain fallback when there is no running game.
     *
     * <p>{@code Misc} reads every one of these out of {@code Global.getSettings()}, which is null
     * under unit test - so an unguarded colour lookup turns the whole page into the "unavailable"
     * line in exactly the environment the page's layout is tested in. In a real session these return
     * the vanilla values unchanged.
     */
    static Color highlightColor() {
        try {
            return Misc.getHighlightColor();
        } catch (RuntimeException | LinkageError ex) {
            return Color.WHITE;
        }
    }

    static Color grayColor() {
        try {
            return Misc.getGrayColor();
        } catch (RuntimeException | LinkageError ex) {
            return Color.GRAY;
        }
    }

    static Color textColor() {
        try {
            return Misc.getTextColor();
        } catch (RuntimeException | LinkageError ex) {
            return Color.WHITE;
        }
    }

    /** Green while the numbers are fine, yellow once they are in the doctor's degraded range. */
    private static Color linkColor(CoopSessionIntelModel.LinkSample sample) {
        return CoopSessionIntelModel.degraded(sample)
                ? Misc.getHighlightColor() : Misc.getPositiveHighlightColor();
    }

    /** Yellow on the TCP fallback: the session still works, it just works worse. */
    private static Color transportColor(CoopSessionIntelModel.LinkSample sample) {
        return sample != null && sample.onFallback()
                ? Misc.getHighlightColor() : Misc.getPositiveHighlightColor();
    }

    // ---- failure handling ------------------------------------------------------------------------

    private static void addUnavailableLine(TooltipMakerAPI info) {
        try {
            info.addPara(UNAVAILABLE_LINE, Misc.getNegativeHighlightColor(), 10f);
        } catch (RuntimeException | LinkageError ignored) {
            // The tooltip itself is broken; there is nothing left to degrade to.
        }
    }

    private static void logRenderFailureOnce(Throwable ex) {
        if (renderFailureLogged) {
            return;
        }
        renderFailureLogged = true;
        CoopLog.warn(CoopSessionIntel.class, "Coop session intel page failed to render", ex);
    }
}

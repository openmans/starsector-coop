package coop.ui;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.listeners.CampaignInputListener;
import com.fs.starfarer.api.campaign.listeners.CampaignUIRenderingListener;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.util.Misc;
import coop.config.CoopOptionsRegistry;
import coop.config.CoopOptionsStore;
import coop.net.CoopNetPump;
import coop.net.CoopNetStartupConfig;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;

import java.awt.Color;
import java.util.List;

/**
 * Phase 20.6 milestone 0: a one-line, always-on campaign HUD saying which side of the link you are,
 * what the session is doing, who is holding the shared pause, and — on the guest — how far its
 * campaign clock has drifted from the host's.
 *
 * <p>Drawn in the {@code aboveUIBelowTooltips} pass so it sits over the campaign map but never over
 * a tooltip. Anchored by default under the vanilla fps/version overlay in the top-right corner;
 * {@code -Dcoop.hudCorner=TL|TR|BL|BR} moves it to any corner (see {@link CoopHudCorner}).
 *
 * <p><b>R4: two rows, not one.</b> The first row is the role/status line above — who you are, what
 * the session is doing, who holds the pause. The second is {@link CoopSessionStatus}: ping, jitter
 * and a one-word verdict, which expands with loss, TCP fallback, dropped combat messages and the
 * party size only while something is wrong. It is drawn from {@code CoopNetPump.sessionStatus()} on
 * the same 100 ms tick, so the row costs no traffic and no per-frame measurement.
 *
 * <p><b>Failure policy.</b> This is cosmetic; nothing it does may ever cost a frame. Every engine
 * touch runs under {@code catch (Throwable)}, and the first failure disables the instance for good
 * after exactly one log line — a HUD that stops drawing is a nuisance, a HUD that throws sixty times
 * a second in the render pass is a crash. {@code coop.hud.disable=true}, on the command line, in
 * {@code saves/common/coop_options.json.data} or on the options page, hides the line; the corner and that
 * flag are both re-read on the refresh tick, so a change from the page applies without a relaunch.
 */
public final class CoopLinkHud implements CampaignUIRenderingListener, CampaignInputListener {

    /** Hotkey to reopen a minimized/closed partner dialog spectator window. */
    public static final int REJOIN_DIALOG_KEY = Keyboard.KEY_F6;

    /**
     * R8.1: mark a spot for the partner. Chosen because it is the only free function key left on a
     * stock install - F6 is the spectator rejoin above, F7 host/join, F8 chat, F9 the partner's
     * fleet cards and F11 the log marker - and it is asserted in {@code CoopSessionHelp} so a
     * future key cannot be claimed twice.
     */
    public static final int MAP_MARK_KEY = Keyboard.KEY_F10;

    /** Bounding box of the clickable top-center "Rejoin dialog" HUD pill in UI coordinates. */
    public record PillRect(float x, float y, float w, float h) {
        public boolean contains(float mx, float my) {
            return mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    /** Currently rendered clickable rejoin pill (null whenever hidden or a dialog/menu is open). */
    private static volatile PillRect activeRejoinPillRect;

    /**
     * R13: the standing "Бой · партнёр · место [Вступить]" pill. Its own rect, because it is a
     * different decision from the rejoin pill and both may be on screen at once - the click must
     * land on the one under the cursor.
     */
    private static volatile PillRect activeBattleJoinPillRect;

    public static boolean hasActiveRejoinPill() {
        return activeRejoinPillRect != null;
    }

    public static boolean isPointInRejoinPill(float x, float y) {
        PillRect rect = activeRejoinPillRect;
        return rect != null && rect.contains(x, y);
    }

    public static boolean hasActiveBattleJoinPill() {
        return activeBattleJoinPillRect != null;
    }

    public static boolean isPointInBattleJoinPill(float x, float y) {
        PillRect rect = activeBattleJoinPillRect;
        return rect != null && rect.contains(x, y);
    }

    public static void setActiveBattleJoinPillForTest(PillRect rect) {
        activeBattleJoinPillRect = rect;
    }

    public static void setActiveRejoinPillForTest(PillRect rect) {
        activeRejoinPillRect = rect;
    }

    /**
     * Client preference: when true the line is not drawn. Registered in
     * {@link CoopOptionsRegistry#HUD_DISABLE} and therefore settable from
     * {@code saves/common/coop_options.json.data} as well as {@code -D}, which is why it is read through
     * {@link CoopOptionsStore} rather than off {@code System.getProperty} - a player who turns the
     * HUD off in their settings file expects it to stay off.
     */
    public static final String DISABLE_PROPERTY = CoopOptionsRegistry.HUD_DISABLE;

    /** Gap from the left/right screen edge, in UI-coordinate pixels. Tune after a visual check. */
    static final float SIDE_MARGIN = 10f;
    /** Drop from the top screen edge to the line's top, clearing the vanilla fps/version overlay. */
    static final float TOP_OFFSET = 60f;
    /** Gap from the bottom screen edge to the line's bottom, clearing the vanilla bottom bar. */
    static final float BOTTOM_OFFSET = 60f;

    /** The vanilla UI font. */
    static final String FONT_PATH = "graphics/fonts/insignia15LTaa.fnt";

    /** Padding inside the ally economy box, in UI-coordinate pixels. */
    static final float PANEL_PAD_X = 8f;
    static final float PANEL_PAD_Y = 6f;
    /** Gap between the last HUD row and the panel's nearest edge. */
    static final float PANEL_GAP = 6f;
    /** Fill alpha of the panel; the engine's panel colour at full opacity hides the map under it. */
    static final float PANEL_FILL_ALPHA = 0.88f;
    /** Border alpha: the engine's highlight used as a hairline, not as a frame. */
    static final float PANEL_EDGE_ALPHA = 0.35f;

    /**
     * Fallbacks for {@code Misc.getPanelBGColor()} / {@code Misc.getHighlightColor()}. Only reached
     * when the settings object is absent or the lookup throws — see {@link CoopColors} for why the
     * vanilla class is never touched without a game.
     */
    static final Color PANEL_BG_FALLBACK = new Color(8, 12, 18);
    static final Color HIGHLIGHT_FALLBACK = new Color(120, 190, 255);

    /** Wall-clock throttle: the link state is re-read at most this often, not once per frame. */
    private static final long REFRESH_INTERVAL_MILLIS = 100L;

    private static final Color TEXT_COLOR = new Color(200, 200, 200);
    private static final Color PAUSED_COLOR = new Color(255, 215, 120);
    /**
     * The {@code netfault} countdown line. Deliberately a harder orange than {@link #PAUSED_COLOR}:
     * a paused world is normal and this is not, and the two lines are adjacent, so the same amber for
     * both would let a tester read the warning as a pause and miss the outage they scheduled. Matches
     * the feed's "bad" colour, which is what carries the same two events into the intel log.
     */
    private static final Color NET_FAULT_COLOR = new Color(255, 170, 90);

    /**
     * The transient {@link CoopHudNotice} row. A cool blue, deliberately neither of the two warning
     * colours above: "your partner pressed the marker key" is an acknowledgement, not a problem, and
     * it appears next to a line that is amber when the world is paused.
     */
    private static final Color NOTICE_COLOR = new Color(150, 200, 255);
    private static final Color VOTE_BANNER_COLOR = new Color(120, 255, 175);
    /**
     * R4: the session-health row while everything is fine. Deliberately dimmer than the role line —
     * a healthy link is not news, and this row exists to be ignored until it says otherwise.
     */
    private static final Color STATUS_OK_COLOR = new Color(150, 180, 150);

    /**
     * R8.2: the "where is my partner" row. A calm blue-white, brighter than the dim status row
     * because it is the line a player scans for when deciding which way to jump, and distinct from
     * the notice blue above it so the two are not read as one sentence.
     */
    private static final Color PARTNER_WHERE_COLOR = new Color(170, 210, 235);

    /**
     * R8.1: the partner's mark. The same warm amber the feed line uses for it, so the row and the
     * feed entry are recognisably the same event - and not the pause amber, which sits two rows up.
     */
    private static final Color MAP_MARK_COLOR = new Color(255, 210, 140);

    /**
     * R8.3: the "both saved" row. The feed's good green, because it is the one line on this HUD that
     * answers "may I close the game now" - and it fades after five minutes, so it is never mistaken
     * for a permanent state.
     */
    private static final Color SAVE_ROW_COLOR = new Color(150, 230, 150);

    private final CoopNetPump pump;
    /**
     * Phase 28 milestone 3: no longer fixed at install. {@code coop.hudCorner} and
     * {@code coop.hud.disable} both apply IMMEDIATE, so both are re-read on the 100 ms refresh tick
     * below - a change made on the options page moves the line without a relaunch. Re-reading is a
     * map lookup against the store's cached layers, which is why it can afford to be on a tick at
     * all; it is deliberately not on the render path, which runs at 60 Hz.
     */
    private CoopHudCorner corner;
    /** Re-read with the corner: true hides the line without unregistering the listener. */
    private boolean hiddenByOption;

    private CoopBitmapFont font;
    private String separator = CoopHudState.SEPARATOR_PIPE;
    private boolean fontLoadAttempted;

    /** Sticky: set by the first Throwable out of anything below. Never cleared. */
    private boolean disabled;

    /**
     * R4: log-once guard for a broken {@code sessionStatus()} read. The status row is cosmetic and
     * must degrade to "not drawn" rather than take the whole HUD down through the render catch.
     * Static so a fresh instance after a game load does not repeat the warning.
     */
    private static boolean statusFailureLogged;

    private long nextRefreshAtMillis;
    private String cachedBadge = CoopHudState.BADGE_COOP;
    private String cachedLine = "";
    private boolean cachedPaused;
    /** R4: the session-health row and the record its colour is chosen from, set together. */
    private String cachedStatusLine = "";
    private CoopSessionStatus cachedStatus;
    /** The 0.1.1 netfault countdown, or {@code ""} when no fault is armed or running. */
    private String cachedNetFaultLine = "";
    /** The transient notice, or {@code ""}; read on the refresh tick like everything else here. */
    private String cachedNoticeLine = "";
    /**
     * Phase 31: the pause banner naming the holder and what they are doing, or {@code ""} when the
     * world is running. Its own row because the role line's {@code paused by …} segment is the link
     * vocabulary ("guest's screen"), and this is the sentence a player actually needs.
     */
    private String cachedPauseBanner = "";
    /** Live BG3-style partner dialog vote banner shown top-center over the speaker's open dialog. */
    private String cachedVoteBanner = "";
    /** Clickable top-center prompt shown when the player closed the spectator window while partner is still in a dialog. */
    private String cachedRejoinBanner = "";
    /**
     * R13: {@code Бой · Артур · Corvus}, or {@code ""} with no partner battle in this system. Read on
     * the refresh tick from {@code CoopNetPump.battleJoinBanner()}; the flag is what the pill's
     * colour and its click both consult, so "looks disabled" and "does nothing" cannot disagree.
     */
    private String cachedBattleJoinBanner = "";
    private boolean cachedBattleJoinEnabled;
    /**
     * The ally economy box, already laid out line by line by {@link CoopAllyEconomy#format}. Empty
     * when there is no partner or the HUD is hidden, which is what keeps the box off a solo screen.
     */
    private java.util.List<String> cachedEconomyLines = java.util.List.of();
    /** Log-once guard for a broken economy read, like {@link #statusFailureLogged}. */
    private static boolean economyFailureLogged;

    /**
     * R8.2: {@code Артур · Al Gebbar · 1 240 su}, or {@code ""} with no session. Its own row under
     * the status line, filled from {@code CoopNetPump.partnerWhere()} - which reads the partner's
     * mirror fleet, already in this engine, and caches its answer for a second.
     */
    private String cachedPartnerWhereLine = "";
    /** R8.1: the partner's latest mark, arrow and distance included; {@code ""} when none is live. */
    private String cachedMapMarkLine = "";
    /** R8.3: the save row — "both saved", or which side is still missing; {@code ""} when idle. */
    private String cachedSaveLine = "";
    /**
     * R8.4: the ping-mode reminder, {@code ПИНГ: ЛКМ — метка, ПКМ — выход}, or {@code ""} while the
     * mode is off. Read from {@link CoopPingMode} on the refresh tick like every other row.
     */
    private String cachedPingLine = "";
    /**
     * R8.4: whether the PING button is drawn at all. Cached per tick rather than asked at 60 Hz,
     * because the answer is four session reads; a solo player gets no button, and therefore no
     * mode, because there is nobody to ping.
     */
    private boolean cachedPingAvailable;
    /**
     * R8.4: how many refresh ticks in a row the session has said "cannot send". The mode is disarmed
     * on the second, not the first: one 100 ms tick of a stale status read must not turn the mode
     * off under the player's cursor, which reads exactly like "the button does not work".
     */
    private int pingUnavailableStrikes;
    /** Log-once guards for the R8 rows, like the ones above. */
    private static boolean partnerWhereFailureLogged;
    private static boolean mapMarkFailureLogged;
    private static boolean saveRowFailureLogged;
    private static boolean pingRowFailureLogged;

    private CoopLinkHud(CoopNetPump pump, CoopHudCorner corner) {
        this.pump = pump;
        this.corner = corner == null ? CoopHudCorner.DEFAULT : corner;
    }

    /**
     * Registers a fresh HUD on {@code sector}, replacing any previous one (a game load installs a new
     * pump, and the listener must point at it). Transient: the listener holds a live pump reference
     * and must never be walked into a save.
     */
    public static void install(SectorAPI sector, CoopNetPump pump) {
        activeRejoinPillRect = null;
        activeBattleJoinPillRect = null;
        // R8.4: a mode left armed across a game load would swallow the first map click of the new
        // session, so both the mode and its button rect start clear.
        CoopPingMode.setActive(false);
        CoopPingButton.clear();
        // R9: the chat window's click rectangles belong to the previous frame; a stale one would
        // swallow the first map click of the new session.
        CoopChatWindow.clearActive();
        if (sector == null || pump == null) {
            return;
        }
        if (disabledByOption()) {
            // Registered anyway, and drawing nothing: since Phase 28 milestone 3 this option is
            // IMMEDIATE, and a listener that was never installed could not be turned back on from
            // the options page without a game load.
            CoopLog.info(CoopLinkHud.class,
                    "Coop link HUD hidden via " + DISABLE_PROPERTY + "=true");
        }
        try {
            CoopHudCorner corner = CoopNetStartupConfig.hudCornerFromSystemProperties();
            sector.getListenerManager().removeListenerOfClass(CoopLinkHud.class);
            sector.getListenerManager().addListener(new CoopLinkHud(pump, corner), true);
        } catch (Throwable ex) {
            CoopLog.warn(CoopLinkHud.class, "Coop link HUD could not be installed; continuing without it", ex);
        }
    }

    /**
     * The full option stack, not just {@code -D}: command line, then
     * {@code saves/common/coop_options.json.data}, then the shipped defaults. A value that is neither
     * true nor false is warned about once by the store and read as the default (false).
     */
    static boolean disabledByOption() {
        return disabledByOption(CoopOptionsStore.system());
    }

    /** Same question against an explicit store, which is how the file layer is tested. */
    static boolean disabledByOption(CoopOptionsStore store) {
        try {
            return store.bool(DISABLE_PROPERTY);
        } catch (Exception | LinkageError ex) {
            // Cosmetic feature, config-shaped failure: install the HUD rather than lose it.
            CoopLog.warn(CoopLinkHud.class, "Could not read " + DISABLE_PROPERTY
                    + "; installing the link HUD anyway", ex);
            return false;
        }
    }

    @Override
    public void renderInUICoordsBelowUI(ViewportAPI viewport) {
        // Nothing here: the line belongs above the UI.
    }

    @Override
    public void renderInUICoordsAboveUIAndTooltips(ViewportAPI viewport) {
        // Nothing here: never over a tooltip.
    }

    @Override
    public void renderInUICoordsAboveUIBelowTooltips(ViewportAPI viewport) {
        if (disabled) {
            return;
        }
        try {
            render();
        } catch (Throwable ex) {
            disabled = true;
            CoopLog.warn(CoopLinkHud.class, "Coop link HUD failed and is now off for this session", ex);
        }
    }

    private void render() {
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            activeRejoinPillRect = null;
            activeBattleJoinPillRect = null;
            return;
        }
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.isHideUI()) {
            activeRejoinPillRect = null;
            activeBattleJoinPillRect = null;
            return;
        }
        if (!ensureFont()) {
            activeRejoinPillRect = null;
            activeBattleJoinPillRect = null;
            return;
        }

        refreshIfDue(sector);
        float screenWidth = Global.getSettings().getScreenWidth();
        float screenHeight = Global.getSettings().getScreenHeight();
        float lineHeight = font.lineHeight();

        // Speaker-side BG3 option vote pill renders top-center even over an open interaction dialog.
        if (!cachedVoteBanner.isEmpty()) {
            float textW = font.width(cachedVoteBanner);
            float padX = 16f;
            float padY = 6f;
            float boxW = textW + padX * 2f;
            float boxH = lineHeight + padY * 2f;
            float bx = (screenWidth - boxW) * 0.5f;
            float by = screenHeight - boxH - 18f;
            CoopTitleScreenOverlay.drawRect(bx, by, boxW, boxH, 0.05f, 0.20f, 0.13f, 0.92f);
            CoopTitleScreenOverlay.drawBorder(bx, by, boxW, boxH, 0.38f, 0.95f, 0.60f, 0.95f);
            font.draw(cachedVoteBanner, bx + padX, by + boxH - padY, VOTE_BANNER_COLOR);
        }

        // Clickable top-center "Rejoin partner's dialog" pill when player minimized the spectator window.
        boolean showRejoinPill = !cachedRejoinBanner.isEmpty()
                && !ui.isShowingDialog()
                && !ui.isShowingMenu();
        if (showRejoinPill) {
            float textW = font.width(cachedRejoinBanner);
            float padX = 18f;
            float padY = 8f;
            float boxW = textW + padX * 2f;
            float boxH = lineHeight + padY * 2f;
            float bx = (screenWidth - boxW) * 0.5f;
            float by = screenHeight - boxH - 18f;
            if (!cachedVoteBanner.isEmpty()) {
                by -= (lineHeight + 22f);
            }
            PillRect rect = new PillRect(bx, by, boxW, boxH);
            activeRejoinPillRect = rect;
            boolean hovered = isMouseInside(rect);
            if (hovered) {
                CoopTitleScreenOverlay.drawRect(bx, by, boxW, boxH, 0.10f, 0.36f, 0.22f, 0.96f);
                CoopTitleScreenOverlay.drawBorder(bx, by, boxW, boxH, 0.55f, 1.0f, 0.72f, 1.0f);
            } else {
                CoopTitleScreenOverlay.drawRect(bx, by, boxW, boxH, 0.05f, 0.22f, 0.15f, 0.93f);
                CoopTitleScreenOverlay.drawBorder(bx, by, boxW, boxH, 0.38f, 0.95f, 0.60f, 0.95f);
            }
            font.draw(cachedRejoinBanner, bx + padX, by + boxH - padY,
                    hovered ? Color.WHITE : VOTE_BANNER_COLOR);
        } else {
            activeRejoinPillRect = null;
        }

        // R13: the standing battle-join pill, directly under the rejoin one. It is drawn while the
        // fight lasts - not just while a dialog is open - because the whole point of a world without
        // a shared pause is that the battle outlives the prompt that announced it.
        boolean showBattleJoinPill = !cachedBattleJoinBanner.isEmpty()
                && !ui.isShowingDialog()
                && !ui.isShowingMenu();
        if (showBattleJoinPill) {
            float textW = font.width(cachedBattleJoinBanner);
            float padX = 18f;
            float padY = 8f;
            float boxW = textW + padX * 2f;
            float boxH = lineHeight + padY * 2f;
            float bx = (screenWidth - boxW) * 0.5f;
            float by = screenHeight - boxH - 18f;
            if (!cachedVoteBanner.isEmpty()) {
                by -= (lineHeight + 22f);
            }
            if (showRejoinPill) {
                by -= (lineHeight + 30f);
            }
            PillRect rect = new PillRect(bx, by, boxW, boxH);
            activeBattleJoinPillRect = rect;
            boolean hovered = cachedBattleJoinEnabled && isMouseInside(rect);
            if (!cachedBattleJoinEnabled) {
                // A disabled pill says so with its colour rather than by pretending to be a button:
                // the label already carries the reason ([Подлети ближе]).
                CoopTitleScreenOverlay.drawRect(bx, by, boxW, boxH, 0.14f, 0.14f, 0.16f, 0.90f);
                CoopTitleScreenOverlay.drawBorder(bx, by, boxW, boxH, 0.42f, 0.42f, 0.46f, 0.90f);
                font.draw(cachedBattleJoinBanner, bx + padX, by + boxH - padY,
                        Color.LIGHT_GRAY);
            } else if (hovered) {
                CoopTitleScreenOverlay.drawRect(bx, by, boxW, boxH, 0.26f, 0.20f, 0.05f, 0.96f);
                CoopTitleScreenOverlay.drawBorder(bx, by, boxW, boxH, 1.0f, 0.86f, 0.45f, 1.0f);
                font.draw(cachedBattleJoinBanner, bx + padX, by + boxH - padY, Color.WHITE);
            } else {
                CoopTitleScreenOverlay.drawRect(bx, by, boxW, boxH, 0.20f, 0.15f, 0.04f, 0.93f);
                CoopTitleScreenOverlay.drawBorder(bx, by, boxW, boxH, 0.95f, 0.76f, 0.35f, 0.95f);
                font.draw(cachedBattleJoinBanner, bx + padX, by + boxH - padY, VOTE_BANNER_COLOR);
            }
        } else {
            activeBattleJoinPillRect = null;
        }

        // R8.4: the PING button, bottom-right. Drawn before the "no rows" early return below,
        // because the button is the mode's only entry point and a quiet HUD must not hide it.
        // A dialog or menu owns the mouse when one is open, and the button would be a click trap
        // behind the dialog's own furniture, so it goes away with them.
        if (hiddenByOption || !cachedPingAvailable || ui.isShowingDialog() || ui.isShowingMenu()) {
            CoopPingButton.clear();
        } else {
            CoopPingButton.draw(font, screenWidth, lineHeight);
        }

        // R9: the chat window, bottom-left over the map. Drawn before the rows are placed, because
        // the rows are lifted clear of it (see chatLift below) rather than drawn under an opaque
        // panel. A dialog or menu owns the screen and its own keys, so the window goes away with
        // them - it is non-modal, not screen-grabbing.
        if (ui.isShowingDialog() || ui.isShowingMenu()) {
            CoopChatWindow.clearActive();
        } else {
            CoopChatWindow.draw(font, screenWidth, screenHeight, lineHeight);
        }
        float chatLift = CoopChatWindow.isVisible()
                ? CoopChatWindow.hudRowLift(corner, CoopChatWindow.activeRect(), screenWidth,
                widestRowWidth(), lineHeight)
                : 0f;

        if (hiddenByOption
                || (cachedLine.isEmpty() && cachedStatusLine.isEmpty()
                        && cachedNetFaultLine.isEmpty() && cachedNoticeLine.isEmpty()
                        && cachedPartnerWhereLine.isEmpty() && cachedMapMarkLine.isEmpty()
                        && cachedSaveLine.isEmpty() && cachedPingLine.isEmpty()
                        && cachedEconomyLines.isEmpty())) {
            return;
        }
        // The first row's top edge, independent of any particular line's width: every stacked row
        // below is placed relative to it, and so is the ally panel under the last one. The chat
        // window's lift (R9) is folded in here so one number moves the whole column together.
        float firstRowY = anchor(corner, screenWidth, screenHeight, 0f, lineHeight).y() + chatLift;
        if (!cachedLine.isEmpty()) {
            float badgeWidth = font.width(cachedBadge);
            float totalWidth = font.width(cachedLine);
            HudAnchor anchor = anchor(corner, screenWidth, screenHeight, totalWidth, lineHeight);
            float x = anchor.x();
            float y = anchor.y();

            // Two draws so the badge keeps the player colour while the rest carries the pause state.
            // formatLine always leads with the badge, so this split is exact.
            String remainder = cachedLine.substring(Math.min(cachedBadge.length(), cachedLine.length()));
            font.draw(cachedBadge, x, y, badgeColor());
            font.draw(remainder, x + badgeWidth, y, cachedPaused ? PAUSED_COLOR : TEXT_COLOR);
        }

        int row = cachedLine.isEmpty() ? 0 : 1;
        if (!cachedPauseBanner.isEmpty()) {
            // Directly under the role line, because it explains the amber that line is already drawn
            // in: "paused by guest's screen" over "Пауза · клиент Артур · бой с «Пиратский крейсер»".
            float bannerWidth = font.width(cachedPauseBanner);
            HudAnchor bannerAnchor = anchor(corner, screenWidth, screenHeight, bannerWidth, lineHeight);
            font.draw(cachedPauseBanner, bannerAnchor.x(),
                    rowY(corner, bannerAnchor.y() + chatLift, lineHeight, row), PAUSED_COLOR);
            row++;
        }
        if (!cachedStatusLine.isEmpty()) {
            // R4: directly under the role line, because the two together are the session readout;
            // the netfault countdown and the marker notice stack below them.
            float statusWidth = font.width(cachedStatusLine);
            HudAnchor statusAnchor = anchor(corner, screenWidth, screenHeight, statusWidth, lineHeight);
            font.draw(cachedStatusLine, statusAnchor.x(),
                    rowY(corner, statusAnchor.y() + chatLift, lineHeight, row), statusColor());
            row++;
        }

        if (!cachedSaveLine.isEmpty()) {
            // R8.3: the save row, directly under the session readout because it is the same kind of
            // fact ("what state is the session in") and it is the row a player looks for before
            // closing the game. It blanks itself: the model drops it on the next save and the
            // formatter stops drawing "оба сохранились" five minutes after the pair completed.
            float saveWidth = font.width(cachedSaveLine);
            HudAnchor saveAnchor = anchor(corner, screenWidth, screenHeight, saveWidth, lineHeight);
            font.draw(cachedSaveLine, saveAnchor.x(),
                    rowY(corner, saveAnchor.y() + chatLift, lineHeight, row), SAVE_ROW_COLOR);
            row++;
        }

        if (!cachedPartnerWhereLine.isEmpty()) {
            // R8.2: where the partner is, one line, read from their mirror fleet. Directly under the
            // link readout because it answers the question the COOP row raises ("is he there?" ->
            // "there, that far away") and it changes slowly enough to be a permanent row.
            float whereWidth = font.width(cachedPartnerWhereLine);
            HudAnchor whereAnchor = anchor(corner, screenWidth, screenHeight, whereWidth, lineHeight);
            font.draw(cachedPartnerWhereLine, whereAnchor.x(),
                    rowY(corner, whereAnchor.y() + chatLift, lineHeight, row), PARTNER_WHERE_COLOR);
            row++;
        }

        if (!cachedMapMarkLine.isEmpty()) {
            // R8.1: the partner's mark, with the compass arrow and the distance, for as long as it
            // lives. Below the "where" row: a mark is a transient event, a position is a state.
            float markWidth = font.width(cachedMapMarkLine);
            HudAnchor markAnchor = anchor(corner, screenWidth, screenHeight, markWidth, lineHeight);
            font.draw(cachedMapMarkLine, markAnchor.x(),
                    rowY(corner, markAnchor.y() + chatLift, lineHeight, row), MAP_MARK_COLOR);
            row++;
        }

        if (!cachedNetFaultLine.isEmpty()) {
            // Its own row, never the link line's: the whole reason it exists is to be read at a
            // glance, and a warning drawn over the readout it is warning about is worse than none.
            float faultWidth = font.width(cachedNetFaultLine);
            HudAnchor faultAnchor = anchor(corner, screenWidth, screenHeight, faultWidth, lineHeight);
            font.draw(cachedNetFaultLine, faultAnchor.x(),
                    rowY(corner, faultAnchor.y() + chatLift, lineHeight, row), NET_FAULT_COLOR);
            row++;
        }

        if (!cachedNoticeLine.isEmpty()) {
            float noticeWidth = font.width(cachedNoticeLine);
            HudAnchor noticeAnchor = anchor(corner, screenWidth, screenHeight, noticeWidth, lineHeight);
            font.draw(cachedNoticeLine, noticeAnchor.x(),
                    rowY(corner, noticeAnchor.y() + chatLift, lineHeight, row), NOTICE_COLOR);
            row++;
        }

        if (!cachedPingLine.isEmpty()) {
            // R8.4: only while the mode is on, and in the highlight colour the button is lit with,
            // so the row and the button read as one state rather than two unrelated decorations.
            float pingWidth = font.width(cachedPingLine);
            HudAnchor pingAnchor = anchor(corner, screenWidth, screenHeight, pingWidth, lineHeight);
            font.draw(cachedPingLine, pingAnchor.x(),
                    rowY(corner, pingAnchor.y() + chatLift, lineHeight, row), highlightColor());
            row++;
        }

        if (!cachedEconomyLines.isEmpty()) {
            drawEconomyPanel(screenWidth, firstRowY, lineHeight, row);
        }
    }

    /**
     * The ally economy box: the engine's panel colour under the engine's highlight hairline, the
     * partner's name in the highlight colour, the readings in the ordinary text colour.
     *
     * <p>Geometry is {@link #panelBox} — pure, so the four corners are unit-testable without GL. The
     * colours are the vanilla UI's own, guarded through {@link CoopColors#settingsPresent()} for the
     * same reason every other engine colour in this mod is: touching {@code Misc} with no settings
     * poisons the class for the rest of the JVM.
     */
    private void drawEconomyPanel(float screenWidth, float firstRowY, float lineHeight, int firstRow) {
        float textWidth = 0f;
        for (String line : cachedEconomyLines) {
            textWidth = Math.max(textWidth, font.width(line));
        }
        PanelBox box = panelBox(corner, screenWidth, firstRowY, lineHeight, firstRow, textWidth,
                cachedEconomyLines.size(), PANEL_PAD_X, PANEL_PAD_Y, PANEL_GAP);
        Color panelBg = panelBackgroundColor();
        Color edge = highlightColor();
        CoopTitleScreenOverlay.drawRect(box.x(), box.y(), box.w(), box.h(),
                panelBg.getRed() / 255f, panelBg.getGreen() / 255f, panelBg.getBlue() / 255f,
                PANEL_FILL_ALPHA);
        CoopTitleScreenOverlay.drawBorder(box.x(), box.y(), box.w(), box.h(),
                edge.getRed() / 255f, edge.getGreen() / 255f, edge.getBlue() / 255f,
                PANEL_EDGE_ALPHA);
        float textTop = box.y() + box.h() - PANEL_PAD_Y;
        for (int i = 0; i < cachedEconomyLines.size(); i++) {
            font.draw(cachedEconomyLines.get(i), box.x() + PANEL_PAD_X,
                    textTop - i * lineHeight, i == 0 ? edge : TEXT_COLOR);
        }
    }

    /** The box's bottom-left corner and size in UI coordinates, for {@link CoopLinkHud#panelBox}. */
    record PanelBox(float x, float y, float w, float h) {
    }

    /**
     * Places the ally panel one {@code gap} away from the last HUD row, growing away from the screen
     * edge exactly like the rows themselves: downward from a top corner, upward from a bottom one.
     *
     * <p>Pure and GL-free, like {@link #anchor} and {@link #rowY}, so the four placements are
     * unit-testable.
     *
     * @param firstRow     index of the panel's first text row, in the same stacking {@link #rowY}
     *                     uses for the HUD's own lines
     * @param textWidth    the widest line in the box
     * @param lineCount    how many lines the box holds
     * @return the rectangle passed to the engine's quad draw (origin bottom-left, y up)
     */
    static PanelBox panelBox(CoopHudCorner corner, float screenWidth, float firstRowY,
                             float lineHeight, int firstRow, float textWidth, int lineCount,
                             float padX, float padY, float gap) {
        CoopHudCorner effective = corner == null ? CoopHudCorner.DEFAULT : corner;
        boolean top = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.TOP_RIGHT;
        boolean left = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.BOTTOM_LEFT;
        float w = textWidth + padX * 2f;
        float h = Math.max(0, lineCount) * lineHeight + padY * 2f;
        float rowTop = rowY(effective, firstRowY, lineHeight, firstRow);
        float y = top ? rowTop - gap - h : rowTop + gap;
        float x = left ? SIDE_MARGIN : screenWidth - SIDE_MARGIN - w;
        return new PanelBox(x, y, w, h);
    }

    /**
     * The panel's fill. This API build exposes no {@code Misc.getPanelBGColor()} (checked with
     * {@code javap} against {@code starfarer.api.jar}), so the engine's panel shade is spelled out —
     * the same dark navy the mod's own dialogs use, which is what the vanilla panels read as at this
     * opacity. {@code Misc.renderQuad} would take a colour, not make one.
     */
    private static Color panelBackgroundColor() {
        return PANEL_BG_FALLBACK;
    }

    /** {@code Misc.getHighlightColor()} behind the same guard; the panel's heading and hairline. */
    private static Color highlightColor() {
        if (!CoopColors.settingsPresent()) {
            return HIGHLIGHT_FALLBACK;
        }
        try {
            Color color = Misc.getHighlightColor();
            return color == null ? HIGHLIGHT_FALLBACK : color;
        } catch (RuntimeException | LinkageError ex) {
            return HIGHLIGHT_FALLBACK;
        }
    }

    /**
     * Where the second line's top edge goes, given the first line's. Top corners stack downward and
     * bottom corners stack upward, so the second row grows away from the screen edge in both cases
     * and neither line ever lands on the other.
     *
     * <p>Pure and GL-free, like {@link #anchor}, so the stacking is unit-testable.
     */
    static float secondRowY(CoopHudCorner corner, float firstRowY, float lineHeight) {
        return rowY(corner, firstRowY, lineHeight, 1);
    }

    /**
     * Generalised {@link #secondRowY}: row 0 is the anchor row, and each row after it grows away
     * from the screen edge. Three lines can be on screen at once since the marker notice arrived
     * (link, netfault countdown, notice), and stacking by index is what keeps any two of them from
     * landing on each other whichever ones are present.
     */
    static float rowY(CoopHudCorner corner, float firstRowY, float lineHeight, int row) {
        CoopHudCorner effective = corner == null ? CoopHudCorner.DEFAULT : corner;
        boolean top = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.TOP_RIGHT;
        float offset = lineHeight * Math.max(0, row);
        return top ? firstRowY - offset : firstRowY + offset;
    }

    /**
     * The line's top-left in UI coordinates (origin bottom-left, y up — see
     * {@link CoopBitmapFont#draw}), for the requested corner.
     *
     * <p>Pure and GL-free so the four placements are unit-testable without a live renderer.
     * {@code textHeight} is the font's line height, not this particular line's rendered height (the
     * bitmap font has no per-string height, only a per-font one) — it is only used to lift the line
     * clear of the bottom offset for the two bottom corners; the top corners anchor from the line's
     * top and never need it.
     *
     * @param corner      which corner to anchor to
     * @param screenWidth  UI-coordinate screen width
     * @param screenHeight UI-coordinate screen height
     * @param textWidth    the rendered line's width, from {@link CoopBitmapFont#width}
     * @param textHeight   the font's line height, from {@link CoopBitmapFont#lineHeight()}
     */
    static HudAnchor anchor(CoopHudCorner corner, float screenWidth, float screenHeight,
                             float textWidth, float textHeight) {
        CoopHudCorner effective = corner == null ? CoopHudCorner.DEFAULT : corner;
        boolean left = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.BOTTOM_LEFT;
        boolean top = effective == CoopHudCorner.TOP_LEFT || effective == CoopHudCorner.TOP_RIGHT;
        float x = left ? SIDE_MARGIN : screenWidth - SIDE_MARGIN - textWidth;
        float y = top ? screenHeight - TOP_OFFSET : BOTTOM_OFFSET + textHeight;
        return new HudAnchor(x, y);
    }

    /** The line's top-left anchor point, in UI coordinates; see {@link #anchor}. */
    record HudAnchor(float x, float y) {
    }

    private void refreshIfDue(SectorAPI sector) {
        long now = System.currentTimeMillis();
        if (now < nextRefreshAtMillis) {
            return;
        }
        nextRefreshAtMillis = now + REFRESH_INTERVAL_MILLIS;
        refreshOptions();
        CoopHudState state = pump.hudState(sector.isPaused());
        cachedBadge = state.roleBadge();
        cachedPaused = state.paused();
        cachedLine = CoopHudState.formatLine(state, separator);
        // Own row, own try: a banner that cannot be read must cost the banner, not the role line.
        try {
            cachedPauseBanner = pump.pauseBannerLine();
        } catch (Throwable ex) {
            cachedPauseBanner = "";
        }
        refreshStatusRow();
        // 100 ms is well inside a one-second countdown step, so the armed line never skips a number.
        cachedNetFaultLine = CoopHudState.formatNetFaultLine(state);
        // The notice expires on its own clock; the tick only decides how often the HUD asks.
        cachedNoticeLine = CoopHudNotice.current(now);
        cachedVoteBanner = pump.dialogVoteBanner(now);
        cachedRejoinBanner = pump.dialogSpectatorRejoinBanner();
        // R13: its own try, for the same reason as the pause banner - a broken read must cost the
        // pill, not the whole HUD. Both values are read together so they cannot disagree.
        try {
            cachedBattleJoinBanner = pump.battleJoinBanner();
            cachedBattleJoinEnabled = pump.isBattleJoinActionEnabled();
        } catch (Throwable ex) {
            cachedBattleJoinBanner = "";
            cachedBattleJoinEnabled = false;
        }
        refreshSaveRow(now);
        refreshPartnerRows(now);
        refreshPingRow();
        refreshEconomyPanel(now);
    }

    /**
     * R8.4: the ping button's availability and the mode's reminder row. Its own {@code catch} like
     * the other optional rows: a broken session read must blank one row and hide one button, never
     * trip the render catch that turns the whole HUD off for the session.
     *
     * <p>The mode is dropped here when it can no longer send (partner left, link down): an armed
     * mode that silently swallows map clicks with nobody to send them to would be a mouse that does
     * not work, which is worse than a mode that turned itself off. But dropping it on the <em>first</em>
     * "cannot send" answer is too eager — this tick is 100 ms, and the answer is a pile of session
     * reads that can blip while the link is fine. Two in a row is the rule; see
     * {@link #pingUnavailableStrikes}.
     */
    private void refreshPingRow() {
        try {
            cachedPingAvailable = pump.canSendMapMark();
            pingUnavailableStrikes = pingUnavailableStrikes(cachedPingAvailable, pingUnavailableStrikes);
            if (shouldDisarmPing(pingUnavailableStrikes)) {
                CoopPingMode.setActive(false);
            }
            cachedPingLine = CoopPingMode.isActive() ? CoopPingMode.hintLine() : "";
        } catch (Throwable ex) {
            cachedPingAvailable = false;
            cachedPingLine = "";
            pingUnavailableStrikes = 0;
            CoopPingMode.setActive(false);
            if (!pingRowFailureLogged) {
                pingRowFailureLogged = true;
                CoopLog.warn(CoopLinkHud.class,
                        "Coop ping row could not be read; drawing the HUD without it", ex);
            }
        }
    }

    /**
     * The strike counter behind {@link #refreshPingRow}: zero while the session can send, one more
     * per unusable tick, capped at the disarm threshold. Pure, so "one blip does not disarm" is a
     * unit test rather than a guess about the tick rate.
     */
    static int pingUnavailableStrikes(boolean canSend, int previousStrikes) {
        if (canSend) {
            return 0;
        }
        return Math.min(2, Math.max(0, previousStrikes) + 1);
    }

    /** Two consecutive unusable ticks is a session that cannot send, not a blip. */
    static boolean shouldDisarmPing(int strikes) {
        return strikes >= 2;
    }

    /**
     * R8.3: the save row. Its own {@code catch} like the other optional rows: a broken read must blank
     * one line, never trip the render catch that turns the whole HUD off for the session.
     *
     * <p>The five-minute fade is decided by {@link coop.net.CoopSaveStatus#hudLine} against the same
     * clock this tick just read, so the row disappears on the tick after the window closes rather than
     * on the next save.
     */
    private void refreshSaveRow(long now) {
        try {
            coop.net.CoopSaveStatus.View view = pump.saveStatus();
            cachedSaveLine = coop.net.CoopSaveStatus.hudLine(view, now, separator);
        } catch (Throwable ex) {
            cachedSaveLine = "";
            if (!saveRowFailureLogged) {
                saveRowFailureLogged = true;
                CoopLog.warn(CoopLinkHud.class,
                        "Coop save row could not be read; drawing the HUD without it", ex);
            }
        }
    }

    /**
     * R8.1 + R8.2: the "where is my partner" row and the partner's live mark. One {@code catch} each
     * and one log line each, for the same reason as the status row: a broken read must blank a row,
     * not trip the render catch that turns the whole HUD off for the session.
     *
     * <p>Both come from the pump as data, never as pre-formatted strings, so the separator and the
     * language stay properties of this HUD tick like every other row's.
     */
    private void refreshPartnerRows(long now) {
        try {
            cachedPartnerWhereLine = CoopPartnerWhere.format(pump.partnerWhere(), separator);
        } catch (Throwable ex) {
            cachedPartnerWhereLine = "";
            if (!partnerWhereFailureLogged) {
                partnerWhereFailureLogged = true;
                CoopLog.warn(CoopLinkHud.class,
                        "Coop partner-where row could not be read; drawing the HUD without it", ex);
            }
        }
        try {
            cachedMapMarkLine = CoopMapMarkText.hudLine(pump.partnerMapMark(now), separator);
        } catch (Throwable ex) {
            cachedMapMarkLine = "";
            if (!mapMarkFailureLogged) {
                mapMarkFailureLogged = true;
                CoopLog.warn(CoopLinkHud.class,
                        "Coop map mark row could not be read; drawing the HUD without it", ex);
            }
        }
    }

    /**
     * The ally economy box. Its own {@code catch}, like the status row: a broken economy read must
     * blank one box rather than trip the render catch that turns the whole HUD off for the session.
     * The panel's own staleness rule ("no data" after five seconds) is applied inside
     * {@link CoopAllyEconomy#format}, against the same clock the tick just read.
     */
    private void refreshEconomyPanel(long now) {
        try {
            cachedEconomyLines = CoopAllyEconomy.format(pump.allyEconomy(), now, separator);
        } catch (Throwable ex) {
            cachedEconomyLines = java.util.List.of();
            if (!economyFailureLogged) {
                economyFailureLogged = true;
                CoopLog.warn(CoopLinkHud.class,
                        "Coop ally economy panel could not be read; drawing the HUD without it", ex);
            }
        }
    }

    /**
     * R4: re-reads the session-health row. Its own {@code catch} and its own one-shot log, because a
     * failure here must blank one cosmetic row rather than trip the render catch that turns the whole
     * HUD off for the session — the role line is the part a player needs to keep.
     */
    private void refreshStatusRow() {
        try {
            CoopSessionStatus status = pump.sessionStatus();
            cachedStatus = status;
            cachedStatusLine = CoopSessionStatus.format(status, separator);
        } catch (Throwable ex) {
            cachedStatus = null;
            cachedStatusLine = "";
            if (!statusFailureLogged) {
                statusFailureLogged = true;
                CoopLog.warn(CoopLinkHud.class,
                        "Coop session status row could not be read; drawing the HUD without it", ex);
            }
        }
    }

    /** True while the cursor is over a HUD rect. */
    static boolean isMouseInside(PillRect rect) {
        // Delegated so the hover highlight and the click decision are one function: the engine
        // already reports the mouse in UI units (StarfarerSettings.getMouseX divides by the screen
        // scale mult), and CoopPingButton.isPointerIn owns the whole scale story.
        return CoopPingButton.isPointerIn(rect);
    }

    @Override
    public int getListenerInputPriority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public void processCampaignInputPreCore(List<InputEventAPI> events) {
        if (events == null || pump == null) {
            return;
        }
        try {
            // R9 first: the chat window is drawn over everything the HUD owns, so a click that
            // lands on it - or on a coordinate tail - must never become a fleet order or a ping.
            if (handleChatWindowInput(events)) {
                return;
            }
            // R8.1 first, and before the dialog/menu guard below: the target of an open
            // interaction dialog is one of the two things a mark can be put on, so a dialog must
            // not make F10 dead. The key is consumed either way - vanilla has no use for F10 and a
            // key that also toggled something would be a surprise at the wrong moment.
            if (consumeMapMarkKey(events)) {
                return;
            }
            // R8.4: ping mode, same place in the order and for the same reason - the click that
            // marks a spot is the click vanilla would turn into a move order, so it is consumed
            // here, before anything below can swallow or use it.
            if (handlePingInput(events)) {
                return;
            }
            if (disabled) {
                return;
            }
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui == null || ui.isShowingDialog() || ui.isShowingMenu()) {
                return;
            }
            for (InputEventAPI ev : events) {
                if (ev == null || ev.isConsumed()) {
                    continue;
                }
                if (ev.isMouseDownEvent() && ev.getEventValue() == 0
                        && isPointInRejoinPill(ev.getX(), ev.getY())) {
                    ev.consume();
                    activeRejoinPillRect = null;
                    cachedRejoinBanner = "";
                    pump.requestReopenDialogSpectator();
                    return;
                }
                if (ev.isKeyDownEvent() && !ev.isRepeat() && ev.getEventValue() == REJOIN_DIALOG_KEY
                        && pump.isDialogSpectatorRejoinAvailable()) {
                    ev.consume();
                    activeRejoinPillRect = null;
                    cachedRejoinBanner = "";
                    pump.requestReopenDialogSpectator();
                    return;
                }
                // R13: the standing battle-join pill. The click is consumed either way - the pill is
                // drawn over the map, and a press that did nothing AND flew the fleet under it would
                // be the worst of both. A disabled press is answered by the pump with its reason.
                if (ev.isMouseDownEvent() && ev.getEventValue() == 0
                        && isPointInBattleJoinPill(ev.getX(), ev.getY())) {
                    ev.consume();
                    pump.requestBattleJoin();
                    return;
                }
            }
        } catch (Throwable ignored) {
            // Never disrupt campaign input processing.
        }
    }

    @Override
    public void processCampaignInputPreFleetControl(List<InputEventAPI> events) {
    }

    /**
     * R9: clicks on the chat window. The window is a panel drawn over the map, so a left click inside
     * it is consumed - otherwise clicking a chat line would fly the fleet to the spot under the
     * panel. On a coordinate tail the click does the tail's job: a course for the entity, or the
     * coordinates on the clipboard with a line in the feed saying so.
     *
     * <p>Only the expanded window is ever drawn (the collapsed one is invisible), so the click test
     * runs against the expanded panel only; the chat key is what opens and closes it.
     *
     * <p>The hit test uses the same UI-scaled mouse position the hover highlighting does, which is
     * what makes "what was clicked" agree with "what was drawn".
     *
     * @return true when the frame's click belonged to the window
     */
    private boolean handleChatWindowInput(List<InputEventAPI> events) {
        if (!CoopChatWindow.isVisible()) {
            return false;
        }
        for (InputEventAPI ev : events) {
            if (ev == null || ev.isConsumed()) {
                continue;
            }
            try {
                if (!ev.isMouseDownEvent()) {
                    continue;
                }
                float[] point = CoopUiScale.toUi(CoopUiScale.surface(), ev.getX(), ev.getY());
                float mx = point[0];
                float my = point[1];
                if (!CoopChatWindow.isPointInside(mx, my)) {
                    continue;
                }
                ev.consume();
                coop.chat.CoopChatSpot spot = CoopChatWindow.tailAt(mx, my);
                if (spot != null) {
                    CoopChatWindow.activateSpot(spot, engineSpotTarget());
                }
                return true;
            } catch (RuntimeException | LinkageError ignored) {
                // A click that cannot be placed is not worth a frame, let alone a crash.
            }
        }
        return false;
    }

    /** The engine half of a coordinate-tail click: campaign UI, clipboard, feed. */
    private static CoopChatWindow.SpotTarget engineSpotTarget() {
        return new CoopChatWindow.SpotTarget() {
            @Override
            public boolean layInCourse(String entityId) {
                SectorAPI sector = Global.getSector();
                return CoopChatWindow.layCourse(sector == null ? null : sector.getCampaignUI(),
                        sector, entityId);
            }

            @Override
            public boolean copy(String text) {
                return CoopClipboard.copy(text).copied();
            }

            @Override
            public void feed(String line) {
                CoopFeed.post(line, null, CoopFeed.Severity.IMPORTANT);
            }
        };
    }

    /**
     * The widest string the HUD's own rows can hold this frame, or {@code 0} when there are none.
     * Used to decide whether the chat window is under the rows at all: a right-anchored HUD on a
     * wide screen is nowhere near the bottom-left panel and must not be moved for it.
     */
    private float widestRowWidth() {
        if (font == null) {
            return 0f;
        }
        float widest = 0f;
        for (String line : new String[]{cachedLine, cachedPauseBanner, cachedStatusLine,
                cachedSaveLine, cachedPartnerWhereLine, cachedMapMarkLine, cachedNetFaultLine,
                cachedNoticeLine, cachedPingLine}) {
            if (line != null && !line.isEmpty()) {
                widest = Math.max(widest, font.width(line));
            }
        }
        return widest;
    }

    /**
     * R8.4: ping mode's input edge. One click on the PING button arms the mode; while armed a left
     * click marks the spot under the cursor, a right click or Esc disarms it, and each of those
     * events is consumed so vanilla never reads the same click as a fleet order.
     *
     * <p>The button test is <b>per event</b>, not per frame: {@link CoopPingButton#isEventInButton}
     * is asked with the click's own position, and it accepts both the settings' mouse reading and
     * the event's, in every scale the engine could report them in. That is what makes the click land
     * on the drawn rectangle at any {@code screenScaleMult} — the old code compared a
     * twice-divided mouse position against the rect, so at a UI scale above 1 the click on the
     * button was simply not recognised. The map coordinates come from the same event, in the same
     * units the engine itself feeds to {@code ViewportAPI.convertScreenXToWorldX} (it passes
     * {@code getMouseX()}, which is the same conversion the event's {@code getX()} used).
     *
     * <p>A dialog or menu owns the mouse while it is open: the mode is dropped rather than left
     * armed behind the screen, where it would eat the first click meant for the dialog.
     *
     * @return true when this listener consumed at least one event and the caller should stop
     */
    private boolean handlePingInput(List<InputEventAPI> events) {
        SectorAPI sector = Global.getSector();
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui == null || ui.isShowingDialog() || ui.isShowingMenu()) {
            CoopPingMode.setActive(false);
            return false;
        }
        if (disabled) {
            // The HUD is off for the session, so the button is never drawn; an armed mode would be
            // a click eater with no visible cause.
            CoopPingMode.setActive(false);
            return false;
        }
        if (!CoopPingMode.isActive() && CoopPingButton.activeRect() == null) {
            // No button this frame and no mode to feed: nothing here can own a click.
            return false;
        }
        return CoopPingMode.handleInput(events, System.currentTimeMillis(),
                CoopPingButton::isEventInButton, enginePingTarget(), this::sendPingAt);
    }

    /**
     * The engine half of {@link CoopPingMode.PingTarget}: the campaign viewport for the conversion and
     * the entity under the cursor for the caption. Every read is wrapped - this runs while the player
     * is clicking on the map, not in a test.
     */
    private static CoopPingMode.PingTarget enginePingTarget() {
        return new CoopPingMode.PingTarget() {
            @Override
            public float[] worldPointAt(int screenX, int screenY) {
                try {
                    SectorAPI sector = Global.getSector();
                    return CoopPingMode.worldPointAt(sector == null ? null : sector.getViewport(),
                            screenX, screenY);
                } catch (RuntimeException | LinkageError ex) {
                    return null;
                }
            }

            @Override
            public String nameUnderCursor() {
                try {
                    SectorAPI sector = Global.getSector();
                    com.fs.starfarer.api.campaign.SectorEntityToken over =
                            sector == null ? null : sector.getMousedOverEntity();
                    return CoopPingMode.entityNameOrEmpty(over == null ? null : over.getName());
                } catch (RuntimeException | LinkageError ex) {
                    return "";
                }
            }
        };
    }

    /** The send half of a ping: the same {@code MAP_MARK} the F10 key uses, at explicit coordinates. */
    private boolean sendPingAt(float x, float y, String label) {
        return pump != null && pump.requestMapMarkAt(x, y, label);
    }

    /**
     * R8.1: the F10 edge. One press, one mark; consumed whether or not the pump can act on it, so
     * the key never falls through to whatever the player has bound to F10 in this install.
     *
     * <p>Deliberately outside the dialog/menu guard: a press costs the pump one wrapped read of the
     * dialog target or the course, and a mark is most wanted exactly when a dialog is open.
     *
     * @return true when the key was seen and consumed
     */
    private boolean consumeMapMarkKey(List<InputEventAPI> events) {
        for (InputEventAPI ev : events) {
            if (ev == null || ev.isConsumed()) {
                continue;
            }
            try {
                if (ev.isKeyDownEvent() && !ev.isRepeat() && ev.getEventValue() == MAP_MARK_KEY) {
                    ev.consume();
                    pump.requestPartnerMapMark();
                    return true;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // An event that cannot describe itself is not this key; keep looking.
            }
        }
        return false;
    }

    @Override
    public void processCampaignInputPostCore(List<InputEventAPI> events) {
    }

    /**
     * Re-reads the two IMMEDIATE client options. Wrapped rather than trusted: a settings read that
     * throws must cost the line's position, not the line.
     *
     * <p>{@link #hiddenByOption} hides rather than uninstalls, because an install-time removal is
     * the one thing that could not be undone without a game load - and a player who turns the HUD
     * back on expects it back now.
     */
    private void refreshOptions() {
        try {
            corner = CoopNetStartupConfig.hudCornerFromSystemProperties();
        } catch (Throwable ex) {
            corner = CoopHudCorner.DEFAULT;
        }
        hiddenByOption = disabledByOption();
    }

    private Color badgeColor() {
        Color color = Global.getSettings().getBasePlayerColor();
        return color == null ? TEXT_COLOR : color;
    }

    /**
     * R4: the session-health row's colour, from the record the row was formatted from — never from
     * the string, so the row and its verdict can never disagree. Degraded borrows the netfault orange
     * (both mean "this is not the normal state"), a warning borrows the pause amber, and a healthy
     * row is the dim green that is meant to be ignored.
     */
    private Color statusColor() {
        CoopSessionStatus status = cachedStatus;
        if (status == null) {
            return TEXT_COLOR;
        }
        if (status.degraded()) {
            return NET_FAULT_COLOR;
        }
        return status.warn() ? PAUSED_COLOR : STATUS_OK_COLOR;
    }

    /** Loads the font once. A failed load is not retried — one warn, then the HUD stays dark. */
    private boolean ensureFont() {
        if (font != null) {
            return true;
        }
        if (fontLoadAttempted) {
            return false;
        }
        fontLoadAttempted = true;
        try {
            CoopBitmapFont loaded = CoopBitmapFont.load(FONT_PATH);
            separator = loaded.hasGlyph(CoopHudState.SEPARATOR_DOT_CODE_POINT)
                    ? CoopHudState.SEPARATOR_DOT
                    : CoopHudState.SEPARATOR_PIPE;
            font = loaded;
            return true;
        } catch (Throwable ex) {
            disabled = true;
            CoopLog.warn(CoopLinkHud.class,
                    "Coop link HUD could not load " + FONT_PATH + "; HUD is off for this session", ex);
            return false;
        }
    }
}

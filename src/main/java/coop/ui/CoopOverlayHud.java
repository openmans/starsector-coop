package coop.ui;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.listeners.CampaignInputListener;
import com.fs.starfarer.api.campaign.listeners.CampaignUIRenderingListener;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;

import java.awt.Color;
import java.util.List;

/**
 * R13: the translucent co-op panel — a HUD layer over the live campaign map, not a dialog.
 *
 * <p><b>Why a HUD and not a modal.</b> R13 removes the shared pause: a screen may not stop the world,
 * neither for the player who opened it nor for the partner. A vanilla interaction dialog would pause
 * the campaign here, so the panel is drawn by a {@link CampaignUIRenderingListener} in the
 * {@code aboveUIBelowTooltips} pass — the same pass {@link CoopLinkHud} uses — over a world that keeps
 * ticking. There is no full-screen dim: the world under the panel stays visible and is meant to. The
 * panel's own fill alpha is {@link #BACKDROP_ALPHA}, the middle of the R13 band (0.35-0.45).
 *
 * <p><b>Non-modal input.</b> While open, exactly the events the model claims are consumed —
 * {@link CoopOverlayModel#handleKey(int)} decides which keys ({@code Esc} always closes), and a left
 * click is consumed only when it lands on the panel ({@link CoopOverlayModel#hitTest}). A click on the
 * map beside the panel still flies the fleet: the panel is beside the game, not in front of it. When
 * the panel is closed, this listener consumes nothing but its own toggle key.
 *
 * <p><b>Hit testing.</b> Clicks are mapped from the event's raw reading to UI units with
 * {@link CoopUiScale#toUi} and then handed to the model, which compares them against the rectangles it
 * just laid out — the same units the panel is drawn in. Never dividing the pointer by
 * {@code getScreenScaleMult()} twice is the whole lesson from the PING button's dead click (see
 * {@link CoopUiScale}); there is exactly one conversion on this path and it lives there.
 *
 * <p><b>Failure policy.</b> Identical to {@link CoopLinkHud}: cosmetic, so nothing here may cost a
 * frame. Every engine touch is wrapped, and the first {@code Throwable} out of the render pass turns
 * the panel off for the session after one log line. Input is wrapped separately and silently —
 * a key that cannot be classified is not worth a crash mid-click.
 *
 * <p><b>What this class does not do.</b> It does not act. A fired action id goes to the
 * {@link ActionSink} the parent installed; with no sink it says so in the notice line instead of
 * pretending the button worked. The panel also does not read the session: rows are fed into
 * {@link CoopOverlayModel#setRows} by whoever owns the data.
 */
public final class CoopOverlayHud implements CampaignUIRenderingListener, CampaignInputListener {

    /**
     * The key that opens and closes the panel.
     *
     * <p>{@code F4} because it is the only function key a stock install leaves free on the campaign
     * map: F5 belongs to live combat, F6 is the spectator rejoin, F7 host/join, F8 chat, F9 the
     * partner's fleet cards, F10 the partner mark, F11 the log marker. Claiming a used key here would
     * silently break one of those.
     */
    public static final int TOGGLE_KEY = Keyboard.KEY_F4;

    /**
     * Fill alpha of the panel's backdrop.
     *
     * <p>0.40 — the middle of R13's 0.35-0.45 band: enough for the text to read over a bright nebula,
     * light enough that the fleet under the panel is still recognisably moving. It is deliberately
     * <em>not</em> a {@link CoopUiTheme#DIM_ALPHA} full-screen dim, because a dimmed screen reads as a
     * modal and this panel may not be one.
     */
    public static final float BACKDROP_ALPHA = 0.40f;

    /** Border alpha of the panel's hairline: it frames the layer without closing it. */
    public static final float EDGE_ALPHA = 0.55f;

    /** The vanilla UI font, shared with the link HUD so the two never disagree on metrics. */
    static final String FONT_PATH = CoopLinkHud.FONT_PATH;

    /** Row label inset from the row's left edge, on top of the model's own padding. */
    static final float ROW_TEXT_PAD = CoopOverlayModel.ROW_PAD_X;
    /** A row's selected/hover fill; the accent at this alpha reads as a highlight, not a button. */
    static final float SELECTED_FILL_ALPHA = 0.16f;
    /** Accent bar down the left edge of the selected row. */
    static final float SELECTED_BAR_W = 2f;
    /** The primary button's fill when the pointer is over it. */
    static final float PRIMARY_FILL_ALPHA = 0.92f;
    /** The primary button's fill at rest: still obviously the one orange control. */
    static final float PRIMARY_REST_ALPHA = 0.82f;

    private static final Color PANEL_FILL = CoopUiTheme.FIELD;
    private static final Color PANEL_EDGE = CoopUiTheme.CARD_EDGE;
    private static final Color TEXT_COLOR = CoopUiTheme.TEXT;
    private static final Color MUTED_COLOR = CoopUiTheme.MUTED;
    private static final Color ACCENT_COLOR = CoopUiTheme.ACCENT;
    private static final Color ON_ACCENT_COLOR = CoopUiTheme.ON_ACCENT;
    /** Disabled rows: dimmer than {@link CoopUiTheme#MUTED}, and never the accent. */
    private static final Color DISABLED_COLOR = new Color(0x5a, 0x6a, 0x78);

    /** The one model both halves of the listener read. Static: input and render must agree. */
    private static final CoopOverlayModel MODEL = new CoopOverlayModel();

    /** Where a fired action goes. Installed by the parent; null until then. */
    private static volatile ActionSink sink;

    /**
     * What a fired action id means to the game. One method, because the panel's job ends at "the
     * player chose {@code mark.partner}": the parent owns the session, the pump and the feed.
     */
    public interface ActionSink {
        /** @param actionId one of {@link CoopOverlayModel.Row#id()}, never blank */
        void onCoopOverlayAction(String actionId);
    }

    private CoopBitmapFont font;
    private boolean fontLoadAttempted;
    /** Sticky: the first Throwable out of the render pass turns the panel off for the session. */
    private boolean disabled;

    private CoopOverlayHud() {
    }

    /** The model, so the parent can feed rows and read/close the panel. Never null. */
    public static CoopOverlayModel model() {
        return MODEL;
    }

    /**
     * Registers the panel with no action handler: an action shows a "not wired yet" line. This is the
     * call to use while the parent has nothing to switch on, and the call the pump replaces with
     * {@link #install(SectorAPI, ActionSink)} once it does.
     */
    public static void install(SectorAPI sector) {
        install(sector, null);
    }

    /**
     * Registers a fresh panel on {@code sector}, replacing any previous one (a game load installs a
     * new pump, and the listener must point at it). Transient: it holds a live reference to the sink
     * and must never be walked into a save.
     *
     * <p>The panel is closed on install: a game load must not resume behind an overlay left open in
     * the previous campaign.
     */
    public static void install(SectorAPI sector, ActionSink actionSink) {
        sink = actionSink;
        MODEL.close();
        if (sector == null) {
            return;
        }
        try {
            sector.getListenerManager().removeListenerOfClass(CoopOverlayHud.class);
            sector.getListenerManager().addListener(new CoopOverlayHud(), true);
        } catch (Throwable ex) {
            CoopLog.warn(CoopOverlayHud.class,
                    "Coop overlay panel could not be installed; continuing without it", ex);
        }
    }

    /** True while the panel is up. The input path, tests and the pump all ask this. */
    public static boolean isOpen() {
        return MODEL.isOpen();
    }

    /**
     * {@link #BACKDROP_ALPHA} read through a method, so a unit test sees the value the renderer uses
     * rather than a constant the compiler inlined into both.
     */
    public static float backdropAlpha() {
        return BACKDROP_ALPHA;
    }

    /**
     * True when this event is the panel's, and the guest's input blocker must therefore decline it.
     *
     * <p>The blocker consumes every keyboard and mouse event while a partner holds the interaction
     * claim, at the same listener priority as this listener — so without this answer a locked-out
     * guest could not open the panel at all. It is one predicate for the same reason
     * {@code CoopPingButton.isEventInButton} is: the blocker and the listener can never disagree
     * about which keys and clicks are ours.
     *
     * <p>While the panel is closed it owns nothing but its toggle key: a blocked guest's world
     * clicks are still the world's (and still blocked), and the panel must not become a hole in
     * that block.
     */
    public static boolean isOverlayInput(InputEventAPI event) {
        if (event == null) {
            return false;
        }
        try {
            if (event.isKeyboardEvent()) {
                int keyCode = event.getEventValue();
                return keyCode == TOGGLE_KEY || MODEL.claimsKey(keyCode);
            }
            if (!event.isMouseEvent() || !MODEL.isOpen()) {
                return false;
            }
            float[] point = CoopUiScale.toUi(CoopUiScale.surface(), event.getX(), event.getY());
            return MODEL.isPointOnPanel(point[0], point[1]);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ---- rendering -----------------------------------------------------------------------------

    @Override
    public void renderInUICoordsBelowUI(ViewportAPI viewport) {
        // Nothing here: the panel belongs above the UI.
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
            CoopLog.warn(CoopOverlayHud.class,
                    "Coop overlay panel failed and is now off for this session", ex);
        }
    }

    private void render() {
        if (!MODEL.isOpen()) {
            return;
        }
        SectorAPI sector = Global.getSector();
        if (sector == null) {
            return;
        }
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.isHideUI() || ui.isShowingDialog() || ui.isShowingMenu()) {
            // A vanilla dialog or the escape menu owns the screen; the panel steps aside rather than
            // drawing its rows over the dialog's furniture.
            return;
        }
        if (!ensureFont()) {
            return;
        }
        MODEL.layout(Global.getSettings().getScreenWidth(), Global.getSettings().getScreenHeight());

        CoopOverlayModel.Layout layout = MODEL.layout();
        boolean russian = CoopUiLang.isRussianPlayerUi();
        int lineHeight = font.lineHeight();
        // One pointer read for the whole frame: the hover state of nine controls is one number.
        float[] pointer = pointerUi();

        // 1. The layer itself: dark fill at BACKDROP_ALPHA plus a hairline. No full-screen dim, so the
        //    world stays visible and reads as live.
        CoopTitleScreenOverlay.drawRect(layout.panel().x(), layout.panel().y(),
                layout.panel().w(), layout.panel().h(), PANEL_FILL, BACKDROP_ALPHA);
        CoopTitleScreenOverlay.drawBorder(layout.panel().x(), layout.panel().y(),
                layout.panel().w(), layout.panel().h(), PANEL_EDGE, EDGE_ALPHA);

        // 2. Header: title on the left, the close box on the right.
        font.draw(CoopUiLang.trPlayerUi("CO-OP PANEL", "КООП-ПАНЕЛЬ"),
                layout.title().x(), textTop(layout.title(), lineHeight), TEXT_COLOR);
        font.draw("X", layout.close().x() + (layout.close().w() - font.width("X")) * 0.5f,
                textTop(layout.close(), lineHeight),
                over(pointer, layout.close()) ? ACCENT_COLOR : MUTED_COLOR);

        // 3. Tabs: number + label, the active one in the accent with an underline. The active tab is
        //    the only accent besides the primary button, which is what makes "where am I" free.
        for (int i = 0; i < layout.tabs().size(); i++) {
            CoopOverlayModel.Tab tab = CoopOverlayModel.Tab.values()[i];
            CoopOverlayModel.Rect rect = layout.tabs().get(i);
            boolean active = tab == MODEL.activeTab();
            String label = tab.number() + " " + tab.label(russian);
            float labelWidth = font.width(label);
            font.draw(label, rect.x() + (rect.w() - labelWidth) * 0.5f,
                    textTop(rect, lineHeight), active ? ACCENT_COLOR : MUTED_COLOR);
            if (active) {
                CoopTitleScreenOverlay.drawRect(rect.x() + CoopOverlayModel.GRID, rect.y(),
                        Math.max(0f, rect.w() - CoopOverlayModel.GRID * 2f), SELECTED_BAR_W,
                        ACCENT_COLOR, 0.95f);
            }
        }

        // 4. Rows: the tab's neutral list, top-down, then the single primary button in the footer.
        List<CoopOverlayModel.Row> rows = MODEL.visibleListRows(MODEL.activeTab());
        CoopOverlayModel.Row selected = MODEL.selectedRow();
        for (int i = 0; i < rows.size(); i++) {
            CoopOverlayModel.Rect slot = layout.slot(i);
            if (slot == null) {
                break;
            }
            drawRow(rows.get(i), slot, selected, pointer, lineHeight, russian);
        }
        CoopOverlayModel.Row primary = MODEL.primaryRow(MODEL.activeTab());
        if (primary != null) {
            drawPrimary(primary, layout.primary(), selected, pointer, lineHeight, russian);
        }
        String hint = CoopUiLang.trPlayerUi(
                "Up/Down - select, Enter - action, Esc - close",
                "Вверх/Вниз - выбор, Enter - действие, Esc - закрыть");
        if (font.width(hint) <= layout.hint().w()) {
            font.draw(hint, layout.hint().x(), textTop(layout.hint(), lineHeight), MUTED_COLOR);
        }
    }

    /** One neutral row: label left, hint right, dimmed when disabled, tinted when selected. */
    private void drawRow(CoopOverlayModel.Row row, CoopOverlayModel.Rect rect,
                         CoopOverlayModel.Row selected, float[] pointer, int lineHeight,
                         boolean russian) {
        boolean isSelected = selected != null && selected.id().equals(row.id());
        boolean lit = row.enabled() && (isSelected || over(pointer, rect));
        if (lit) {
            CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(),
                    ACCENT_COLOR, SELECTED_FILL_ALPHA);
        }
        if (isSelected && row.enabled()) {
            CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), SELECTED_BAR_W, rect.h(),
                    ACCENT_COLOR, 0.95f);
        }
        Color color = !row.enabled() ? DISABLED_COLOR : (lit ? ACCENT_COLOR : TEXT_COLOR);
        font.draw(row.label(russian), rect.x() + ROW_TEXT_PAD, textTop(rect, lineHeight), color);
        if (!row.hint().isEmpty()) {
            float hintWidth = font.width(row.hint());
            font.draw(row.hint(), rect.right() - ROW_TEXT_PAD - hintWidth,
                    textTop(rect, lineHeight), row.enabled() ? MUTED_COLOR : DISABLED_COLOR);
        }
    }

    /** The tab's one orange control, centred in its footer box. */
    private void drawPrimary(CoopOverlayModel.Row row, CoopOverlayModel.Rect rect,
                             CoopOverlayModel.Row selected, float[] pointer, int lineHeight,
                             boolean russian) {
        boolean isSelected = selected != null && selected.id().equals(row.id());
        boolean lit = row.enabled() && (isSelected || over(pointer, rect));
        float alpha = lit ? PRIMARY_FILL_ALPHA : PRIMARY_REST_ALPHA;
        CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(),
                row.enabled() ? ACCENT_COLOR : MUTED_COLOR, row.enabled() ? alpha : 0.30f);
        CoopTitleScreenOverlay.drawBorder(rect.x(), rect.y(), rect.w(), rect.h(),
                row.enabled() ? ACCENT_COLOR : MUTED_COLOR, lit ? 1.0f : EDGE_ALPHA);
        String label = row.label(russian);
        float labelWidth = font.width(label);
        font.draw(label, rect.x() + (rect.w() - labelWidth) * 0.5f, textTop(rect, lineHeight),
                row.enabled() ? ON_ACCENT_COLOR : DISABLED_COLOR);
    }

    /** The top edge for a line of text centred in {@code rect}, in the font's y-down-from-top units. */
    private static float textTop(CoopOverlayModel.Rect rect, int lineHeight) {
        return rect.y() + (rect.h() + lineHeight) * 0.5f;
    }

    /**
     * The pointer in UI units, or null when there is no game or no settings to ask. One read per
     * frame, through the same {@link CoopUiScale#toUi} the click path uses — never a second division
     * by the screen scale (see {@link CoopUiScale}).
     */
    static float[] pointerUi() {
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) {
                return null;
            }
            return CoopUiScale.toUi(CoopUiScale.surface(), settings.getMouseX(), settings.getMouseY());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** True when the pointer (already in UI units) is over {@code rect}. Pure. */
    static boolean over(float[] pointer, CoopOverlayModel.Rect rect) {
        return pointer != null && rect != null && rect.contains(pointer[0], pointer[1]);
    }

    /** Loads the font once. A failed load is not retried — one warn, then the panel stays dark. */
    private boolean ensureFont() {
        if (font != null) {
            return true;
        }
        if (fontLoadAttempted) {
            return false;
        }
        fontLoadAttempted = true;
        try {
            font = CoopBitmapFont.load(FONT_PATH);
            return true;
        } catch (Throwable ex) {
            disabled = true;
            CoopLog.warn(CoopOverlayHud.class,
                    "Coop overlay panel could not load " + FONT_PATH + "; panel is off for this session",
                    ex);
            return false;
        }
    }

    // ---- input ---------------------------------------------------------------------------------

    @Override
    public int getListenerInputPriority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public void processCampaignInputPreCore(List<InputEventAPI> events) {
        if (events == null) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null && ui.isHideUI()) {
                return;
            }
            boolean screenBusy = ui == null || ui.isShowingDialog() || ui.isShowingMenu();
            if (!MODEL.isOpen()) {
                if (!screenBusy) {
                    consumeToggle(events);
                }
                return;
            }
            if (screenBusy) {
                // A vanilla dialog or the escape menu took the screen; the panel goes away rather
                // than typing keys into a screen it does not own.
                MODEL.close();
                return;
            }
            handleOpenInput(events);
        } catch (Throwable ignored) {
            // Never disrupt campaign input processing.
        }
    }

    /** The toggle key, consumed whether or not the press opens or closes: it is always ours. */
    private void consumeToggle(List<InputEventAPI> events) {
        for (InputEventAPI ev : events) {
            if (ev == null || ev.isConsumed()) {
                continue;
            }
            try {
                if (ev.isKeyDownEvent() && !ev.isRepeat() && ev.getEventValue() == TOGGLE_KEY) {
                    ev.consume();
                    MODEL.open();
                    layoutForInput();
                    return;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // An event that cannot describe itself is not this key; keep looking.
            }
        }
    }

    /**
     * While open: keys and clicks the model claims are consumed, everything else is left alone.
     *
     * <p>Esc, arrows, Tab, digits and Enter come from {@link CoopOverlayModel#handleKey}; a left click
     * comes from {@link CoopOverlayModel#clickAt} through exactly {@link CoopUiScale#toUi}. A click
     * beside the panel returns {@code false} and is <em>not</em> consumed — that is the non-modal
     * promise, and it is why the panel cannot use the world's input as its own.
     */
    private void handleOpenInput(List<InputEventAPI> events) {
        layoutForInput();
        for (InputEventAPI ev : events) {
            if (ev == null || ev.isConsumed()) {
                continue;
            }
            try {
                if (ev.isKeyDownEvent()) {
                    consumeKey(ev);
                    continue;
                }
                if (ev.isMouseDownEvent() && ev.getEventValue() == CoopPingMode.MOUSE_LEFT) {
                    consumeClick(ev);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // An event that cannot describe itself is not ours; the next one gets a chance.
            }
        }
    }

    private void consumeKey(InputEventAPI ev) {
        int keyCode = ev.getEventValue();
        if (keyCode == TOGGLE_KEY && !ev.isRepeat()) {
            ev.consume();
            MODEL.close();
            return;
        }
        // Any key the model does not claim is the game's and is left alone, unconsumed.
        if (!MODEL.handleKey(keyCode)) {
            return;
        }
        ev.consume();
        String action = MODEL.pollAction();
        if (action != null) {
            deliver(action);
        }
    }

    private void consumeClick(InputEventAPI ev) {
        float[] point = CoopUiScale.toUi(CoopUiScale.surface(), ev.getX(), ev.getY());
        if (!MODEL.isPointOnPanel(point[0], point[1])) {
            // Beside the panel: the map keeps the click, which is the point of a non-modal layer.
            return;
        }
        ev.consume();
        if (!MODEL.clickAt(point[0], point[1])) {
            return;
        }
        String action = MODEL.pollAction();
        if (action != null) {
            deliver(action);
        }
    }

    /** Keeps the model's rectangles in step with the live screen, for the input pass. */
    private static void layoutForInput() {
        CoopUiScale.Surface surface = CoopUiScale.surface();
        if (surface != null) {
            MODEL.layout(surface.width(), surface.height());
        }
    }

    /** One fired action, to the parent's sink; with none, one log line and one notice say so. */
    private static void deliver(String actionId) {
        ActionSink target = sink;
        if (target != null) {
            try {
                target.onCoopOverlayAction(actionId);
                return;
            } catch (RuntimeException | LinkageError ex) {
                CoopLog.warn(CoopOverlayHud.class,
                        "Coop overlay action " + actionId + " failed; continuing", ex);
                return;
            }
        }
        CoopLog.info(CoopOverlayHud.class,
                "Coop overlay action " + actionId + " has no handler yet (HUD scaffold)");
        CoopHudNotice.show(CoopUiLang.trPlayerUi(
                "Not wired yet: " + actionId, "Пока не подключено: " + actionId));
    }

    @Override
    public void processCampaignInputPreFleetControl(List<InputEventAPI> events) {
    }

    @Override
    public void processCampaignInputPostCore(List<InputEventAPI> events) {
    }

}

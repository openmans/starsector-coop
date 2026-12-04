package coop.ui;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.ViewportAPI;
import coop.sandbox.CoopSandboxPanel;
import coop.util.CoopLog;
import org.lwjgl.opengl.GL11;

import java.awt.Color;

/**
 * R11: the sandbox panel and its entry button, drawn over the combat HUD.
 *
 * <p>Vanilla has no in-combat dialog, so the picker/fit/roster UI is a custom overlay. The state -
 * tabs, selection, rows and what a key means - lives in {@link CoopSandboxPanel}; this class only
 * paints what the panel laid out and reports the one clickable rectangle that opens it.
 *
 * <p>Rows are drawn from {@link CoopSandboxPanel#rows()}, which the pump refreshes every frame. Text
 * is clipped to the panel width rather than allowed to run off it; a long hull name must not paint
 * over the pilot's HUD.
 *
 * <p>Never throws: a font that fails to load or a GL call that refuses leaves the panel blank but
 * the arena running, because a cosmetic overlay must not be able to strand a battle.
 */
public final class CoopSandboxOverlay {

    private static final String BODY_FONT = "graphics/fonts/arial12.fnt";
    private static final String TITLE_FONT = "graphics/fonts/arial16bold.fnt";

    private static final Color PANEL_BG = new Color(6, 12, 20, 235);
    private static final Color PANEL_EDGE = new Color(80, 150, 190, 220);
    private static final Color TITLE = new Color(255, 214, 140, 255);
    private static final Color TAB_ACTIVE = new Color(120, 225, 255, 255);
    private static final Color TAB_IDLE = new Color(150, 180, 200, 255);
    private static final Color HEADER_TEXT = new Color(235, 200, 120, 255);
    private static final Color ROW_TEXT = new Color(220, 235, 245, 255);
    private static final Color ROW_DISABLED = new Color(120, 135, 150, 255);
    private static final Color ROW_TOGGLE_ON = new Color(130, 240, 160, 255);
    private static final Color FOOTER = new Color(150, 175, 195, 255);
    private static final Color BUTTON_FILL = new Color(10, 26, 38, 235);
    private static final Color BUTTON_EDGE = new Color(90, 190, 220, 230);
    private static final Color BUTTON_TEXT = new Color(190, 235, 255, 255);

    private static final float BUTTON_W = 168f;
    private static final float BUTTON_H = 26f;
    private static final float BUTTON_MARGIN = 14f;

    private CoopSandboxPanel panel;
    private boolean active;
    private boolean visible;
    private CoopBitmapFont bodyFont;
    private CoopBitmapFont titleFont;
    private boolean fontsLoaded;
    private boolean fontFailureLogged;

    private CoopSandboxPanel.Rect buttonRect;

    /** The pump calls this once per combat frame before input, with the panel it owns. */
    public void update(CoopSandboxPanel panel, boolean active) {
        this.panel = panel;
        this.active = active;
        this.visible = active;
    }

    /** The small entry button's rectangle as last drawn, or null while the panel is open/hidden. */
    public CoopSandboxPanel.Rect buttonRect() {
        return buttonRect;
    }

    public boolean isActive() {
        return active;
    }

    /** Lays out the entry button for the current screen; the click path reads the result. */
    public void layoutButton(float screenWidth, float screenHeight) {
        if (!active || panel == null || panel.isOpen()) {
            buttonRect = null;
            return;
        }
        float x = BUTTON_MARGIN;
        float y = Math.max(40f, screenHeight - BUTTON_MARGIN - BUTTON_H);
        buttonRect = new CoopSandboxPanel.Rect(x, y, BUTTON_W, BUTTON_H);
    }

    /** Draws the panel (or the entry button) in UI coordinates. Never throws. */
    public void render(ViewportAPI viewport) {
        if (!active || panel == null) {
            return;
        }
        try {
            float width = viewport == null ? 0f : viewport.getVisibleWidth();
            float height = viewport == null ? 0f : viewport.getVisibleHeight();
            if (width <= 0f || height <= 0f) {
                return;
            }
            CoopBitmapFont body = bodyFont();
            CoopBitmapFont title = titleFont();
            if (!panel.isOpen()) {
                if (buttonRect == null) {
                    layoutButton(width, height);
                }
                renderButton(body);
                return;
            }
            CoopSandboxPanel.Rect rect = panel.panelRect();
            if (rect.w() <= 0f || rect.h() <= 0f) {
                return;
            }
            CoopTitleScreenOverlay.drawRect(0f, 0f, width, height, 0f, 0f, 0f, 0.30f);
            CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(), PANEL_BG,
                    PANEL_BG.getAlpha() / 255f);
            CoopTitleScreenOverlay.drawBorder(rect.x(), rect.y(), rect.w(), rect.h(), PANEL_EDGE,
                    PANEL_EDGE.getAlpha() / 255f);

            float top = rect.y() + rect.h();
            if (title != null) {
                title.draw("SANDBOX", rect.x() + 14f, top - 22f, TITLE);
            }
            drawTabs(body, rect, top);
            for (CoopSandboxPanel.Row row : panel.rows()) {
                CoopSandboxPanel.Rect r = row.rect();
                Color fill = CoopSandboxPanel.rowFill(row);
                CoopTitleScreenOverlay.drawRect(r.x(), r.y(), r.w(), r.h(), fill,
                        fill.getAlpha() / 255f);
                if (row.selected()) {
                    CoopTitleScreenOverlay.drawBorder(r.x(), r.y(), r.w(), r.h(),
                            new Color(120, 220, 255, 230), 0.9f);
                }
                if (body == null) {
                    continue;
                }
                Color text = row.header() ? HEADER_TEXT
                        : !row.enabled() ? ROW_DISABLED
                        : row.toggleOn() ? ROW_TOGGLE_ON : ROW_TEXT;
                body.draw(clip(body, row.label(), r.w() - 12f), r.x() + 6f, r.y() + r.h() - 4f,
                        text);
            }
            if (body != null) {
                String footer = footerText();
                body.draw(clip(body, footer, rect.w() - 20f), rect.x() + 10f, rect.y() + 10f,
                        FOOTER);
            }
        } catch (RuntimeException | LinkageError ex) {
            if (!fontFailureLogged) {
                fontFailureLogged = true;
                CoopLog.warn(CoopSandboxOverlay.class,
                        "Coop sandbox: the panel could not be drawn; the arena continues", ex);
            }
        }
    }

    private void drawTabs(CoopBitmapFont font, CoopSandboxPanel.Rect rect, float top) {
        if (font == null) {
            return;
        }
        CoopSandboxPanel.Tab[] tabs = CoopSandboxPanel.Tab.values();
        float x = rect.x() + 150f;
        for (int i = 0; i < tabs.length; i++) {
            boolean on = panel.tab() == tabs[i];
            String label = tabLabel(i + 1, tabs[i]);
            font.draw(label, x, top - 21f, on ? TAB_ACTIVE : TAB_IDLE);
            x += font.width(label) + 18f;
        }
    }

    /**
     * R11.2: the tab strip is built from the tab enum, so a new tab gets a label instead of an
     * ArrayIndexOutOfBounds at the first draw. The numbering is the panel's own reading order.
     */
    static String tabLabel(int number, CoopSandboxPanel.Tab tab) {
        String name = switch (tab) {
            case SPAWN -> "Spawn";
            case SHIPS -> "Ships";
            case FIT -> "Fit";
            case SCENE -> "Scene";
        };
        return "[" + number + "] " + name;
    }

    private void renderButton(CoopBitmapFont font) {
        CoopSandboxPanel.Rect rect = buttonRect;
        if (rect == null) {
            return;
        }
        CoopTitleScreenOverlay.drawRect(rect.x(), rect.y(), rect.w(), rect.h(), BUTTON_FILL,
                BUTTON_FILL.getAlpha() / 255f);
        CoopTitleScreenOverlay.drawBorder(rect.x(), rect.y(), rect.w(), rect.h(), BUTTON_EDGE,
                BUTTON_EDGE.getAlpha() / 255f);
        if (font != null) {
            font.draw("SANDBOX  [F10]", rect.x() + 10f, rect.y() + rect.h() - 7f, BUTTON_TEXT);
        }
    }

    private String footerText() {
        if (panel.screen() == CoopSandboxPanel.Screen.WEAPONS) {
            return "Up/Down select  Enter fit  Esc back  Mouse click";
        }
        return "Tab page  Up/Down select  Enter act  Left/Right adjust  Esc close  F10 toggle";
    }

    /** Cuts {@code text} until it fits {@code maxWidth}, marking the cut with a tilde. */
    static String clip(CoopBitmapFont font, String text, float maxWidth) {
        String value = text == null ? "" : text;
        if (font == null || maxWidth <= 0f || font.width(value) <= maxWidth) {
            return value;
        }
        String ellipsis = "~";
        float limit = Math.max(0f, maxWidth - font.width(ellipsis));
        int end = value.length();
        while (end > 0 && font.width(value.substring(0, end)) > limit) {
            end--;
        }
        return value.substring(0, end) + ellipsis;
    }

    private CoopBitmapFont bodyFont() {
        ensureFonts();
        return bodyFont;
    }

    private CoopBitmapFont titleFont() {
        ensureFonts();
        return titleFont;
    }

    private void ensureFonts() {
        if (fontsLoaded) {
            return;
        }
        fontsLoaded = true;
        try {
            bodyFont = CoopBitmapFont.load(BODY_FONT);
            titleFont = CoopBitmapFont.load(TITLE_FONT);
        } catch (Throwable ex) {
            if (!fontFailureLogged) {
                fontFailureLogged = true;
                CoopLog.warn(CoopSandboxOverlay.class,
                        "Coop sandbox: could not load the panel font", ex);
            }
        }
    }

    /** Exposed for the pump test: the colours, so a renderer regression is one assertion away. */
    static Color panelBackground() {
        return PANEL_BG;
    }

    /** GL state is owned by the panel's draw helpers, which restore it; this is only a marker. */
    static void noteRenderComplete() {
        GL11.glColor4f(1f, 1f, 1f, 1f);
    }

    /** True when a settings screen exists; used only to avoid a font read in a headless test. */
    static boolean hasScreen() {
        try {
            return Global.getSettings() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }
}

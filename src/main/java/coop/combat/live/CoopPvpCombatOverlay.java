package coop.combat.live;

import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.pvp.CoopPvpOutcome;
import coop.pvp.CoopPvpResult;
import coop.pvp.CoopPvpResultText;
import coop.pvp.CoopPvpSetup;
import coop.ui.CoopBitmapFont;
import coop.ui.CoopUiLang;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.util.List;

/**
 * R5: the result screen of a PvP training arena, drawn by the combat state that is already running.
 *
 * <p>Vanilla has no in-combat dialog, and the campaign dialog cannot open while the player is in
 * combat, so the verdict is drawn over the arena: one word ({@code ПОБЕДА / ПОРАЖЕНИЕ / НИЧЬЯ}), one
 * line saying why the fight ended, and one line saying exactly how to leave. Enter or a click ends
 * the battle; {@link #AUTO_EXIT_MILLIS} is the safety valve for a player who walked away.
 *
 * <p>The overlay is deliberately dumb: {@code show} is called once per side when the verdict arrives,
 * {@code noteInput} looks at this frame's events, and {@code consumeAcknowledged} is the one decision
 * the pump acts on. All the wording lives in {@link CoopPvpResultText}, which is unit-tested.
 *
 * <p>Never throws: a render or font failure leaves the arena running (and the auto-exit still works),
 * because a cosmetic overlay must not be able to strand two players in a finished battle.
 */
public final class CoopPvpCombatOverlay {

    /** How long the verdict stays up before the arena leaves on its own. */
    public static final long AUTO_EXIT_MILLIS = 60_000L;
    /** Ignore an acknowledgement this soon after the verdict appears (a shot already in flight). */
    public static final long MIN_VISIBLE_MILLIS = 800L;

    private static final String HEADLINE_FONT = "graphics/fonts/insignia42LTaa.fnt";
    private static final String BODY_FONT = "graphics/fonts/insignia21LTaa.fnt";

    private CoopPvpResult result;
    private int localTeam = CoopPvpSetup.TEAM_UNKNOWN;
    private long shownAtMillis;
    private boolean acknowledged;
    /**
     * True once this verdict has been read and the arena was left. Kept separately from
     * {@link #result} because the result survives on the session (the stream may still name it) and
     * the overlay would otherwise re-show the very verdict the player just dismissed.
     */
    private boolean exited;

    private CoopBitmapFont headlineFont;
    private CoopBitmapFont bodyFont;
    private boolean fontsLoaded;
    private boolean fontFailureLogged;

    /** Arms the overlay for a new arena: forgets the previous verdict and its exit latch. */
    public void prepareForBattle() {
        result = null;
        localTeam = CoopPvpSetup.TEAM_UNKNOWN;
        shownAtMillis = 0L;
        acknowledged = false;
        exited = false;
    }

    /** Shows the verdict for {@code localTeam}; a second call for the same arena is a no-op. */
    public void show(CoopPvpResult result, int localTeam, long nowMillis) {
        if (result == null || this.result != null || exited) {
            return;
        }
        this.result = result;
        this.localTeam = localTeam;
        this.shownAtMillis = nowMillis;
        this.acknowledged = false;
    }

    public boolean isVisible() {
        return result != null;
    }

    public CoopPvpResult result() {
        return result;
    }

    /** This frame's input: Enter or a left click asks to leave. Returns true when one was consumed. */
    public boolean noteInput(List<InputEventAPI> events, long nowMillis) {
        if (result == null || events == null || events.isEmpty()) {
            return false;
        }
        if (nowMillis - shownAtMillis < MIN_VISIBLE_MILLIS) {
            return false;
        }
        for (InputEventAPI event : events) {
            if (event == null || event.isConsumed()) {
                continue;
            }
            try {
                boolean key = event.isKeyDownEvent() && event.getEventValue() == Keyboard.KEY_RETURN;
                boolean click = event.isLMBDownEvent();
                if (key || click) {
                    event.consume();
                    acknowledged = true;
                    return true;
                }
            } catch (RuntimeException | LinkageError ignored) {
                // An event that cannot be read is not an acknowledgement.
            }
        }
        return false;
    }

    /**
     * True exactly once: the player asked to leave, or the overlay has been up for
     * {@link #AUTO_EXIT_MILLIS}. The caller ends the battle and calls {@link #reset()}.
     */
    public boolean consumeAcknowledged(long nowMillis) {
        if (result == null) {
            return false;
        }
        if (acknowledged || nowMillis - shownAtMillis >= AUTO_EXIT_MILLIS) {
            acknowledged = true;
            return true;
        }
        return false;
    }

    /**
     * Dismisses the verdict for good. Called when the player leaves (or the auto-exit fires) and on
     * battle cleanup; the next arena calls {@link #prepareForBattle()}.
     */
    public void reset() {
        result = null;
        localTeam = CoopPvpSetup.TEAM_UNKNOWN;
        shownAtMillis = 0L;
        acknowledged = false;
        exited = true;
    }

    /** Draws the verdict in UI coordinates. Never throws. */
    public void render(ViewportAPI viewport) {
        if (result == null || viewport == null) {
            return;
        }
        try {
            float width = viewport.getVisibleWidth();
            float height = viewport.getVisibleHeight();
            if (width <= 0f || height <= 0f) {
                return;
            }
            CoopPvpOutcome outcome = result.outcomeFor(localTeam);
            boolean russian = CoopUiLang.isRussian();
            Color headlineColor = switch (outcome) {
                case VICTORY -> new Color(120, 235, 140, 255);
                case DEFEAT -> new Color(240, 120, 110, 255);
                case DRAW -> new Color(235, 215, 140, 255);
            };
            String headline = CoopPvpResultText.headline(outcome, russian);
            String reason = CoopPvpResultText.reasonLine(result.reason(), russian);
            String elapsed = CoopPvpResultText.elapsed(result.elapsedSeconds(), russian);
            String hint = CoopPvpResultText.exitHint(russian);

            CoopBitmapFont big = headlineFont();
            CoopBitmapFont body = bodyFont();
            float bandTop = height * 0.68f;
            float bandHeight = height * 0.22f;
            drawBand(0f, bandTop - bandHeight, width, bandHeight, new Color(0, 0, 0, 180));
            if (big != null) {
                float textWidth = big.width(headline);
                big.draw(headline, (width - textWidth) * 0.5f, bandTop - 12f, headlineColor);
            }
            float lineY = bandTop - (big == null ? 30f : big.lineHeight() + 30f);
            if (body != null) {
                body.draw(reason, (width - body.width(reason)) * 0.5f, lineY,
                        new Color(235, 235, 235, 255));
                lineY -= body.lineHeight() + 6f;
                body.draw(elapsed, (width - body.width(elapsed)) * 0.5f, lineY,
                        new Color(180, 180, 180, 255));
                lineY -= body.lineHeight() + 18f;
                body.draw(hint, (width - body.width(hint)) * 0.5f, lineY,
                        new Color(200, 220, 255, 255));
            }
        } catch (RuntimeException | LinkageError ex) {
            if (!fontFailureLogged) {
                fontFailureLogged = true;
                CoopLog.warn(CoopPvpCombatOverlay.class,
                        "Coop PvP: the result screen could not be drawn; the arena still exits on its"
                                + " own", ex);
            }
        }
    }

    /** One translucent dark band behind the text, GL state restored on the way out. */
    private static void drawBand(float x, float y, float width, float height, Color color) {
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(color.getRed() / 255f, color.getGreen() / 255f,
                    color.getBlue() / 255f, color.getAlpha() / 255f);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x, y);
            GL11.glVertex2f(x + width, y);
            GL11.glVertex2f(x + width, y + height);
            GL11.glVertex2f(x, y + height);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }

    private CoopBitmapFont headlineFont() {
        ensureFonts();
        return headlineFont;
    }

    private CoopBitmapFont bodyFont() {
        ensureFonts();
        return bodyFont;
    }

    /**
     * Loads both fonts once per process. The engine does the file reads ({@code SettingsAPI}), which
     * is the only legal reader here; a failure is logged once and simply leaves the bands without
     * text - the exit path does not depend on them.
     */
    private void ensureFonts() {
        if (fontsLoaded) {
            return;
        }
        fontsLoaded = true;
        try {
            headlineFont = CoopBitmapFont.load(HEADLINE_FONT);
            bodyFont = CoopBitmapFont.load(BODY_FONT);
        } catch (Throwable ex) {
            if (!fontFailureLogged) {
                fontFailureLogged = true;
                CoopLog.warn(CoopPvpCombatOverlay.class,
                        "Coop PvP: could not load the result-screen font", ex);
            }
        }
    }
}

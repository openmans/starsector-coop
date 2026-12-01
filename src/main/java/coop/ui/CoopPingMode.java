package coop.ui;

import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import org.lwjgl.input.Keyboard;

import java.util.List;

/**
 * R8.4: <b>ping mode</b> — point at the map with the mouse and the partner gets the mark.
 *
 * <p>F10 ({@link CoopLinkHud#MAP_MARK_KEY}) already marks "the thing under the cursor" out of what the
 * engine exposes without a raycast: the open dialog's target, the course target, else your own fleet.
 * That reads well for a station, but it cannot say "there, under the mouse" on empty space. Ping mode
 * is the input that can: the player clicks the PING button in the bottom-right corner of the map,
 * then every left click is converted from screen to world coordinates with the viewport
 * ({@link ViewportAPI#convertScreenXToWorldX}) and sent through the same {@code MAP_MARK} message as
 * F10, so the host relay, the TTL, the feed line and the HUD row are unchanged.
 *
 * <p><b>Why all state is static.</b> Three separate places need the same answer: this class (the
 * click), {@link CoopLinkHud} (the highlight and the hint row) and {@code CoopCampaignInputBlocker}
 * (which must decline the click so a guest locked out of world input can still ping). A per-instance
 * mode object would have to be threaded through the blocker, and the blocker is installed on a
 * different listener with no reference to the HUD.
 *
 * <p><b>Rate limit.</b> A held mouse button, a lag spike replaying events, or a double-click all
 * arrive as a burst, and every ping is a reliable message to one or more peers. One ping per
 * {@link #MIN_INTERVAL_MILLIS} is the whole bucket: 30 a second by construction, the surplus
 * <em>silently</em> dropped (a player dragging the mouse across the map does not want a toast per
 * sample). {@link #tryAcquirePing} is the pure state transition, so the rate is testable without an
 * event stream.
 */
public final class CoopPingMode {

    /** Pings allowed per second, in any one-second window. */
    public static final int PINGS_PER_SECOND = 30;

    /**
     * Shortest gap between two pings, in milliseconds: {@code ceil(1000 / 30)} = 34. Rounded up
     * rather than down so the rate can never exceed 30/s, which is the number the limit promises;
     * 30 pings still fit in a second (0, 34, … 986).
     */
    public static final long MIN_INTERVAL_MILLIS =
            (1000L + PINGS_PER_SECOND - 1) / PINGS_PER_SECOND;

    /** {@code InputEventAPI.getEventValue()} on a mouse-down event: left button. */
    public static final int MOUSE_LEFT = 0;
    /** {@code InputEventAPI.getEventValue()} on a mouse-down event: right button. */
    public static final int MOUSE_RIGHT = 1;

    /** The one-line reminder drawn while the mode is on (English; the Russian lives below). */
    public static final String HINT_EN = "PING: LMB marks, RMB exits";
    /** See {@link #HINT_EN}. */
    public static final String HINT_RU = "ПИНГ: ЛКМ — метка, ПКМ — выход";

    /** What a single input event did to the mode. */
    public enum ClickResult {
        /** Not our click: the event is left alone for vanilla. */
        IGNORED,
        /** The button was clicked; the mode is now the other way round. */
        TOGGLED,
        /** A left click on the map while the mode is on: mark the spot. */
        PINGED,
        /** A right click (or Esc) while the mode is on: the mode is now off. */
        EXITED
    }

    /**
     * Everything the mode needs from the game to turn a screen point into a mark. An interface, not
     * a direct engine read, so the whole click path is testable with a proxy viewport and a fake
     * name lookup.
     */
    public interface PingTarget {
        /** World coordinates of a screen point, or null when the viewport cannot answer. */
        float[] worldPointAt(int screenX, int screenY);

        /** The name of the entity under the cursor, or "" when there is none. */
        String nameUnderCursor();
    }

    /** The one side effect of a ping: send it. Returns whatever the pump's send returned. */
    public interface PingSender {
        boolean send(float x, float y, String label);
    }

    /**
     * "Is this point on the PING button?" — asked per mouse-down, with the click's own position.
     *
     * <p>A function rather than a boolean because the button's hit test needs the event: a click can
     * arrive on a frame where the settings' mouse read is a frame stale, and the click that toggles
     * the mode has to be the click the player actually made. {@link CoopPingButton#isEventInButton}
     * is the live implementation; a test passes a fixed rectangle.
     */
    public interface ButtonHit {
        boolean isOnButton(float x, float y);
    }

    /** True while the mode is armed. Read by the HUD (highlight, hint row) and the blocker. */
    private static volatile boolean active;

    /** Token-bucket state: has a ping been let through, and when. Guarded by the class lock. */
    private static boolean pingSent;
    private static long lastPingAtMillis;

    private CoopPingMode() {
    }

    public static boolean isActive() {
        return active;
    }

    public static void setActive(boolean on) {
        active = on;
    }

    public static void toggle() {
        active = !active;
    }

    /** Clears both the mode and the bucket. Test-only: a session change must not hot-wire a mode. */
    public static void resetForTests() {
        active = false;
        pingSent = false;
        lastPingAtMillis = 0L;
    }

    /** The hint row: {@code ПИНГ: ЛКМ — метка, ПКМ — выход} in Russian. */
    public static String hintLine() {
        return CoopUiLang.tr(HINT_EN, HINT_RU);
    }

    /**
     * The token bucket: true when a ping may go out at {@code nowMillis}.
     *
     * <p>Pure in the sense that matters for a test — the answer and the next state depend only on
     * the arguments and the previous call. A clock that steps backwards is treated as "long enough
     * has passed" and re-bases the bucket, rather than freezing the feature until the clock catches
     * up.
     */
    public static synchronized boolean tryAcquirePing(long nowMillis) {
        if (pingSent) {
            long elapsed = nowMillis - lastPingAtMillis;
            if (elapsed >= 0 && elapsed < MIN_INTERVAL_MILLIS) {
                return false;
            }
        }
        pingSent = true;
        lastPingAtMillis = nowMillis;
        return true;
    }

    /**
     * The state machine for one mouse-down, with no event objects: what a click means depends only on
     * the mode and on whether the cursor is on the PING button.
     *
     * <p>The button takes precedence over the map: a click that lands on it toggles the mode and is
     * <em>not</em> also a ping, otherwise turning the mode off would fire a mark through the HUD.
     *
     * @param mouseButton     {@link #MOUSE_LEFT} or {@link #MOUSE_RIGHT}
     * @param cursorOnButton  whether the cursor is inside the PING button when the click happens
     */
    public static ClickResult onMouseDown(int mouseButton, boolean cursorOnButton) {
        if (mouseButton == MOUSE_LEFT && cursorOnButton) {
            toggle();
            return ClickResult.TOGGLED;
        }
        if (mouseButton == MOUSE_LEFT) {
            return active ? ClickResult.PINGED : ClickResult.IGNORED;
        }
        if (mouseButton == MOUSE_RIGHT && active) {
            active = false;
            return ClickResult.EXITED;
        }
        return ClickResult.IGNORED;
    }

    /**
     * The whole input edge for one frame: Esc exits, a left click marks (or toggles on the button), a
     * right click exits. Every event this class acts on is <b>consumed</b>, so vanilla never turns a
     * ping into "fly there" — that is the entire reason the mode exists as a click and not as a key.
     *
     * <p>Events it does not own are left untouched: a left click with the mode off, a right click
     * with the mode off, and every key but Esc are vanilla's.
     *
     * <p>The event's position is read <b>before</b> {@code consume()}: the engine's
     * {@code InputEvent} throws {@code "Attempt to access data of a consumed InputEvent"} from every
     * getter once consumed, and the old code read {@code getX()/getY()} after consuming, so every
     * armed ping was dropped by the catch instead of being sent.
     *
     * @param button  asked per mouse-down whether that click landed on the PING button
     * @return true when at least one event was consumed
     */
    public static boolean handleInput(List<InputEventAPI> events, long nowMillis, ButtonHit button,
                                      PingTarget target, PingSender sender) {
        if (events == null) {
            return false;
        }
        boolean handled = false;
        for (InputEventAPI ev : events) {
            if (ev == null || ev.isConsumed()) {
                continue;
            }
            try {
                if (ev.isKeyDownEvent()) {
                    if (!active || ev.isRepeat() || ev.getEventValue() != Keyboard.KEY_ESCAPE) {
                        continue;
                    }
                    ev.consume();
                    active = false;
                    return true;
                }
                if (!ev.isMouseDownEvent()) {
                    continue;
                }
                // Read everything the event has to say before consuming it; see the class note above.
                int mouseButton = ev.getEventValue();
                int eventX = ev.getX();
                int eventY = ev.getY();
                boolean onButton = button != null && button.isOnButton(eventX, eventY);
                ClickResult result = onMouseDown(mouseButton, onButton);
                if (result == ClickResult.IGNORED) {
                    continue;
                }
                ev.consume();
                handled = true;
                if (result == ClickResult.PINGED) {
                    sendPing(nowMillis, eventX, eventY, target, sender);
                    continue;
                }
                // Toggling the mode - either way - is the one thing this click does.
                return true;
            } catch (RuntimeException | LinkageError ignored) {
                // An event that cannot describe itself is not this mode's; keep looking.
            }
        }
        return handled;
    }

    /**
     * Overload for callers that already know whether the cursor is on the button — the shape the
     * frame-level tests use. A real listener passes {@link ButtonHit} instead, so the answer is per
     * click rather than per frame.
     */
    public static boolean handleInput(List<InputEventAPI> events, long nowMillis, boolean cursorOnButton,
                                      PingTarget target, PingSender sender) {
        return handleInput(events, nowMillis, (x, y) -> cursorOnButton, target, sender);
    }

    /** Rate-limit, convert, label, send. A dropped sample is silent by design. */
    private static void sendPing(long nowMillis, int screenX, int screenY,
                                 PingTarget target, PingSender sender) {
        if (target == null || sender == null) {
            return;
        }
        if (!tryAcquirePing(nowMillis)) {
            return;
        }
        float[] point = target.worldPointAt(screenX, screenY);
        if (point == null || point.length < 2) {
            return;
        }
        sender.send(point[0], point[1], pingLabel(target.nameUnderCursor(), point[0], point[1]));
    }

    /**
     * The mark's caption: the entity's own name when the cursor is over one, else the bare world
     * coordinates. The codec truncates to {@code MAP_MARK_MAX_LABEL} either way, so this must stay a
     * short noun, never a sentence.
     */
    public static String pingLabel(String entityName, float x, float y) {
        String name = entityName == null ? "" : entityName.trim();
        if (!name.isEmpty()) {
            return name;
        }
        return Math.round(x) + ", " + Math.round(y);
    }

    /** The entity name, trimmed, or "" — the shape {@link #pingLabel} wants. */
    public static String entityNameOrEmpty(String rawName) {
        return rawName == null ? "" : rawName.trim();
    }

    /**
     * Screen to world through the campaign viewport. Null when there is no viewport or the engine
     * refuses the conversion: a click that cannot be placed is a click with nothing to say.
     */
    public static float[] worldPointAt(ViewportAPI viewport, int screenX, int screenY) {
        if (viewport == null) {
            return null;
        }
        try {
            return new float[]{
                    viewport.convertScreenXToWorldX(screenX),
                    viewport.convertScreenYToWorldY(screenY)};
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }
}

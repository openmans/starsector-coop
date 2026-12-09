package coop.input;

import com.fs.starfarer.api.campaign.listeners.CampaignInputListener;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.time.CoopSharedPauseCoordinator;

import java.util.List;
import java.util.Set;

public class CoopCampaignInputBlocker implements CampaignInputListener {
    private static final int INPUT_PRIORITY = Integer.MAX_VALUE;
    // Control enum-constant names passed to InputEventAPI.isControlActivated/Down/Up(String).
    // The engine resolves these via Enum.valueOf on the obfuscated control enum in
    // starfarer_obf.jar. An unknown name throws IllegalArgumentException.
    private static final String GENERAL_PAUSE = "GENERAL_PAUSE";
    private static final String FAST_FORWARD = "FAST_FORWARD";
    private static final Set<String> LOCKED_CONTROLS = Set.of(
            GENERAL_PAUSE,
            FAST_FORWARD);

    // Phase 11 shared pause: instead of unconditionally swallowing GENERAL_PAUSE, a guest pause-key
    // press flips the shared-pause intent here; the host folds it into effectivePaused and the
    // guest's clock follows the host snapshot (the guest never setPaused locally). The event is
    // still consumed so vanilla never pauses the guest's clock directly. Null in legacy/unit paths.
    private final CoopSharedPauseCoordinator pauseCoordinator;

    public CoopCampaignInputBlocker() {
        this(null);
    }

    public CoopCampaignInputBlocker(CoopSharedPauseCoordinator pauseCoordinator) {
        this.pauseCoordinator = pauseCoordinator;
    }

    // Phase 9 interaction gate: while the remote player holds an interaction claim, the local
    // player is locked out of the world (COOP_MP_DESIGN.md 8.5). This is layered on top of the
    // always-on pause/fast-forward lock above. Toggled per-frame by CoopNetPump.
    private volatile boolean interactionBlocked;

    // While a vanilla blocking screen (interaction dialog / in-game menu / core tab) owns the
    // keyboard, the guest blocker must NOT consume input: spacebar advances a station dialog to its
    // options and ESC dismisses it, so consuming GENERAL_PAUSE/keys here traps the guest in its own
    // dialog (observed: "You decide to..." with no options, ESC dead). Those screens already stop
    // both clocks via the shared screen-pause, and the guest re-applies the host TIME_SNAPSHOT every
    // frame, so suspending consumption here cannot let the guest independently pause/fast-forward.
    private volatile boolean suspended;

    public void setInteractionBlocked(boolean blocked) {
        this.interactionBlocked = blocked;
    }

    public void setSuspended(boolean suspended) {
        this.suspended = suspended;
    }

    public boolean isSuspended() {
        return suspended;
    }

    public boolean isInteractionBlocked() {
        return interactionBlocked;
    }

    @Override
    public int getListenerInputPriority() {
        return INPUT_PRIORITY;
    }

    @Override
    public void processCampaignInputPreCore(List<InputEventAPI> events) {
        if (suspended) {
            // A blocking screen owns the keyboard; leave every event for the dialog/menu so the guest
            // can navigate and dismiss it (otherwise spacebar/ESC/number keys are eaten).
            return;
        }
        for (InputEventAPI event : events) {
            if (event.isConsumed() || !shouldConsume(event)) {
                continue;
            }
            // On the press edge of GENERAL_PAUSE, record a guest pause-key press; the pump forwards it
            // to the host next frame (resolved against the observed pause state). Consume on all edges
            // so vanilla never pauses the guest's clock locally.
            if (pauseCoordinator != null) {
                if (matchesControlDown(event, GENERAL_PAUSE)) {
                    pauseCoordinator.recordGuestPauseKeyPress();
                } else if (matchesControlDown(event, FAST_FORWARD)) {
                    pauseCoordinator.recordGuestFastForwardKeyPress();
                }
            }
            event.consume();
        }
    }

    private boolean shouldConsume(InputEventAPI event) {
        if (chatWindowOwnsKeyboard() && isKeyboardEvent(event)) {
            // R9: the chat window has the keyboard. It consumes every key itself (that is how the
            // input row gets typed letters instead of the helm reacting to them), and both listeners
            // sit at Integer.MAX_VALUE, so declining here is a fact rather than a race. Mouse input
            // is deliberately not in this exception: the window is non-modal, and the interaction
            // gate still owns the world's clicks while the partner holds a dialog.
            return false;
        }
        if (pingModeOwns(event)) {
            // R8.4: ping mode's clicks are the HUD listener's, not world input - and both listeners
            // sit at Integer.MAX_VALUE, so declining the event here is a fact rather than a race,
            // exactly like the chat and marker keys below.
            return false;
        }
        if (overlayOwns(event)) {
            // R13: the co-op panel's own keys and clicks. The panel is non-modal, so a click beside it
            // is still world input and is still blocked here; only its toggle key and the events it
            // claims while open are let through. Same priority argument as above: the panel's listener
            // also sits at Integer.MAX_VALUE, so the blocker declining is a fact, not an ordering bet.
            return false;
        }
        if (isLockedControl(event)) {
            return true;
        }
        return interactionBlocked && isWorldInput(event);
    }

    /**
     * True for the input ping mode owns: a click on the PING button, or - while the mode is armed -
     * any click, plus Esc. Mouse movement and the wheel stay vanilla's (camera pan and zoom), and the
     * click that disarms the mode has to reach its listener too, or the mode could not be turned off
     * by the one gesture the HUD advertises.
     *
     * <p>The button test is {@link coop.ui.CoopPingButton#isEventInButton}, the same one the HUD's
     * listener uses, so the blocker and the listener can never disagree about whether the click was
     * on the button — including at a non-1 UI scale, where a raw-coordinate comparison against the
     * drawn rectangle reads the click as a world click and swallows it.
     */
    private boolean pingModeOwns(InputEventAPI event) {
        try {
            if (event.isMouseEvent() && !event.isMouseMoveEvent() && !event.isMouseScrollEvent()) {
                if (coop.ui.CoopPingButton.isEventInButton(event.getX(), event.getY())) {
                    return true;
                }
                return coop.ui.CoopPingMode.isActive();
            }
            if (event.isKeyboardEvent() && coop.ui.CoopPingMode.isActive()) {
                return event.getEventValue() == org.lwjgl.input.Keyboard.KEY_ESCAPE;
            }
            return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * True while the chat window holds the keyboard (R9). Its own try: the blocker runs on every
     * frame of input and must never be the thing that throws.
     */
    private boolean chatWindowOwnsKeyboard() {
        try {
            return coop.ui.CoopChatWindow.ownsKeyboard();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * True for the input the R13 co-op panel owns: its toggle key always, and — only while the panel
     * is open — the keys it claims and the clicks that land on it.
     *
     * <p>The predicate is {@link coop.ui.CoopOverlayHud#isOverlayInput} itself rather than a copy of
     * it, for the same reason the ping button's test lives next to the button: the blocker and the
     * panel's listener must never disagree about which events are the panel's. While the panel is
     * closed the predicate owns nothing but F4, so a locked-out guest's world clicks stay blocked
     * rather than becoming a hole in the block.
     */
    private boolean overlayOwns(InputEventAPI event) {
        try {
            return coop.ui.CoopOverlayHud.isOverlayInput(event);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isKeyboardEvent(InputEventAPI event) {
        try {
            return event.isKeyboardEvent();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isWorldInput(InputEventAPI event) {
        // Camera movement stays free so a locked-out player can still look around the campaign map:
        // edge-scroll panning (mouse move) and zoom (scroll wheel) are allowed through. Everything
        // else that drives the world - mouse clicks (move/interact orders) and key presses - is
        // consumed while the remote player holds the interaction. Keyboard camera-pan keys are
        // consumed too in v1; mouse edge-pan and zoom remain the available camera controls.
        if (event.isMouseMoveEvent() || event.isMouseScrollEvent()) {
            return false;
        }
        if (isChatKey(event)) {
            // Same reasoning as the marker key below: the chat listener also sits at
            // Integer.MAX_VALUE, so the blocker declining the key is a fact rather than a race.
            return false;
        }
        if (isMapMarkKey(event)) {
            // F10 asks the partner to look at a spot on the map. It is useless exactly when the
            // blocker is active (the player is looking at a dialog they want to point at), so the
            // blocker must decline it for the same reason it declines the chat and marker keys.
            return false;
        }
        if (isMarkKey(event)) {
            // The log-marker hotkey is never world input. Both listeners sit at Integer.MAX_VALUE
            // and the engine gives equal priorities no defined order, so "install the marker
            // listener first" would be a race; the blocker declining this one key is a fact instead.
            return false;
        }
        if (isDialogRejoinInput(event)) {
            // Let F6 and clicks on the top-center "Rejoin dialog" HUD pill reach CoopLinkHud even
            // while the partner holds an interaction claim.
            return false;
        }
        return event.isMouseEvent() || event.isKeyboardEvent();
    }

    @Override
    public void processCampaignInputPreFleetControl(List<InputEventAPI> events) {
    }

    @Override
    public void processCampaignInputPostCore(List<InputEventAPI> events) {
    }

    /** True for the dialog spectator rejoin hotkey (F6) or clicks on the active rejoin HUD pill. */
    private boolean isDialogRejoinInput(InputEventAPI event) {
        try {
            if (event.isKeyboardEvent()
                    && (coop.ui.CoopLinkHud.hasActiveRejoinPill()
                    || coop.ui.CoopSessionIntelFeed.isDialogSpectatorRejoinAvailable())) {
                return event.getEventValue() == coop.ui.CoopLinkHud.REJOIN_DIALOG_KEY;
            }
            if (event.isMouseEvent() && coop.ui.CoopLinkHud.hasActiveRejoinPill()) {
                return (event.isMouseDownEvent() || event.isMouseUpEvent())
                        && coop.ui.CoopLinkHud.isPointInRejoinPill(event.getX(), event.getY());
            }
            return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }


    /** True for the coop map-mark hotkey (F10), which must reach its listener in a dialog too. */
    private boolean isMapMarkKey(InputEventAPI event) {
        try {
            return event.isKeyboardEvent() && event.getEventValue() == coop.ui.CoopLinkHud.MAP_MARK_KEY;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** True for the key {@code CoopMarkInputListener} is currently watching, if any. */
    private boolean isChatKey(InputEventAPI event) {
        int code = CoopChatInputListener.passThroughKeyCode();
        if (code == coop.mark.CoopMarkKey.KEY_NONE || !event.isKeyboardEvent()) {
            return false;
        }
        try {
            return event.getEventValue() == code;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isMarkKey(InputEventAPI event) {
        int code = CoopMarkInputListener.passThroughKeyCode();
        if (code == coop.mark.CoopMarkKey.KEY_NONE || !event.isKeyboardEvent()) {
            return false;
        }
        try {
            return event.getEventValue() == code;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isLockedControl(InputEventAPI event) {
        for (String control : LOCKED_CONTROLS) {
            if (matchesControl(event, control)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesControl(InputEventAPI event, String control) {
        try {
            return event.isControlActivated(control)
                    || event.isControlDownEvent(control)
                    || event.isControlUpEvent(control);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private boolean matchesControlDown(InputEventAPI event, String control) {
        try {
            return event.isControlDownEvent(control);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}

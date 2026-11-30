package coop.input;

import com.fs.starfarer.api.campaign.listeners.CampaignInputListener;
import com.fs.starfarer.api.input.InputEventAPI;
import coop.mark.CoopMarkKey;
import coop.ui.CoopChatWindow;
import coop.util.CoopLog;

import java.util.List;
import java.util.Objects;

/**
 * The in-game chat key ({@code coop.chatKey}, default {@code F8}), installed for the length of a
 * coop session — and, since R9, the keyboard of the chat <b>window</b>.
 *
 * <p><b>Two jobs, one listener.</b> The key itself is detected by code rather than by a named
 * control (the chat key is a coop setting, not a bindable engine control), on the down edge only,
 * and the event is consumed so vanilla never sees a key the player has bound to something else.
 * Then, while {@link CoopChatWindow#ownsKeyboard()} is true, every keyboard event goes to the window
 * instead of the game: characters through {@code InputEventAPI.getEventChar()} (the engine's
 * Unicode, layout-mapped character — which is what makes Cyrillic typing work), Backspace, Enter,
 * Esc and Up/Down by key code, and all of them consumed so the helm does not steer while someone
 * types.
 *
 * <p><b>Closed means closed.</b> With the window collapsed nothing but the chat key is looked at,
 * let alone consumed — a HUD window that ate the player's keys while hidden would be much worse than
 * no chat at all. That contract is asserted in {@code CoopChatInputListenerTest}.
 *
 * <p><b>The guest's blocker is the other half of this.</b> {@link CoopCampaignInputBlocker} consumes
 * keyboard input while the partner holds an interaction, and listeners at equal priority have no
 * defined order, so the blocker asks {@link #passThroughKeyCode()} and leaves this key alone - exactly
 * as it does for the marker key - and declines everything while the window owns the keyboard.
 */
public final class CoopChatInputListener implements CampaignInputListener {

    private static final int INPUT_PRIORITY = Integer.MAX_VALUE;

    /**
     * The key code the installed listener is watching, or {@link CoopMarkKey#KEY_NONE} when no chat
     * listener is installed. Static because the guest input blocker has to know it and the two
     * listeners are installed independently by {@code CoopTimeLock}.
     */
    private static volatile int passThroughKeyCode = CoopMarkKey.KEY_NONE;

    private final CoopMarkKey key;
    private final Runnable onChat;

    public CoopChatInputListener(CoopMarkKey key, Runnable onChat) {
        this.key = Objects.requireNonNull(key, "key");
        this.onChat = Objects.requireNonNull(onChat, "onChat");
    }

    /** The key the guest input blocker must not eat; {@link CoopMarkKey#KEY_NONE} when none. */
    public static int passThroughKeyCode() {
        return passThroughKeyCode;
    }

    /** Called by {@code CoopTimeLock} on install/remove; the blocker reads the result. */
    public static void setPassThroughKeyCode(int code) {
        passThroughKeyCode = code;
    }

    /** The key this listener is watching. */
    public CoopMarkKey key() {
        return key;
    }

    @Override
    public int getListenerInputPriority() {
        return INPUT_PRIORITY;
    }

    @Override
    public void processCampaignInputPreCore(List<InputEventAPI> events) {
        if (events == null) {
            return;
        }
        // Asked once per frame rather than once per event: this reads Global, and a busy frame can
        // carry dozens of events.
        boolean chatOwnsKeys = CoopChatWindow.ownsKeyboard();
        for (InputEventAPI event : events) {
            if (event == null || event.isConsumed()) {
                continue;
            }
            try {
                if (isChatDownEdge(event)) {
                    event.consume();
                    runToggle();
                    return;
                }
                if (!chatOwnsKeys || !event.isKeyboardEvent()) {
                    continue;
                }
                if (event.isKeyDownEvent()) {
                    CoopChatWindow.handleKeyDown(event.getEventValue(), typedChar(event),
                            event.isCtrlDown() || event.isAltDown());
                }
                // Key-ups are swallowed too: vanilla resolves a few controls on the release, and a
                // release whose press it never saw is exactly the kind of half-event that misfires.
                event.consume();
            } catch (RuntimeException | LinkageError ex) {
                // An event that cannot describe itself is not ours; the frame still is.
                CoopLog.warn(CoopChatInputListener.class, "Coop chat input handling failed", ex);
            }
        }
    }

    @Override
    public void processCampaignInputPreFleetControl(List<InputEventAPI> events) {
    }

    @Override
    public void processCampaignInputPostCore(List<InputEventAPI> events) {
    }

    /** The window's toggle, never allowed to take the campaign frame down with it. */
    private void runToggle() {
        try {
            onChat.run();
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopChatInputListener.class, "Coop chat hotkey failed", ex);
        }
    }

    private boolean isChatDownEdge(InputEventAPI event) {
        try {
            return key.code() != CoopMarkKey.KEY_NONE
                    && event.isKeyDownEvent() && !event.isRepeat()
                    && event.getEventValue() == key.code();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * The Unicode character the engine produced for a key event, or {@code 0}.
     *
     * <p>This is the same character a vanilla text field receives, so a Russian keyboard layout
     * arrives as {@code 'ф'} and not as the Latin key code underneath it. {@code 0} is what the
     * engine reports for keys that produce no character (arrows, F-keys, modifiers).
     */
    static char typedChar(InputEventAPI event) {
        try {
            return event.getEventChar();
        } catch (RuntimeException | LinkageError ex) {
            return 0;
        }
    }
}

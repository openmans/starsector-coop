package coop.combat.live;

import org.lwjgl.input.Keyboard;

/**
 * Which key asks for another hull, and what each one means.
 *
 * <p><b>X is the default.</b> The live pilot report was "by default the button is X" and nothing
 * happened on it: {@code X} used to be captured as {@link CoopCombatNetCodec#CMD_DECEL} (a second
 * decelerate key next to {@code S}), so the press only ever slowed the hull down. {@code F8} and
 * {@code ]} are kept as aliases for players who learned them in 0.4.x, and {@code [} steps back, so
 * the cycle is not one-way.
 *
 * <p>The same mapping drives the observer's camera: an observer has no cockpit to switch, so the
 * key means "look at the next own hull" there.
 *
 * <p>Kept free of the engine and of any state: a key code in, a delta out, so the binding is
 * checkable without a game.
 */
final class CoopShipSwitchKey {

    /** One hull forward in the cycle. */
    static final int NEXT = 1;
    /** One hull back in the cycle. */
    static final int PREVIOUS = -1;

    private CoopShipSwitchKey() {
    }

    /**
     * The step one press of {@code key} asks for, or {@code 0} when the key is not a switch key.
     * Both {@code KEY_X} and the function-key aliases are the same request: the authority (or the
     * observer camera) decides what "next" is, never the key.
     */
    static int deltaForKey(int key) {
        if (key == Keyboard.KEY_X || key == Keyboard.KEY_F8 || key == Keyboard.KEY_RBRACKET) {
            return NEXT;
        }
        if (key == Keyboard.KEY_LBRACKET) {
            return PREVIOUS;
        }
        return 0;
    }

    static boolean isSwitchKey(int key) {
        return deltaForKey(key) != 0;
    }

    /** The key as the player sees it on the HUD and in the log: {@code X}, {@code F8}, {@code ]}, {@code [}. */
    static String nameOf(int key) {
        return switch (key) {
            case Keyboard.KEY_X -> "X";
            case Keyboard.KEY_F8 -> "F8";
            case Keyboard.KEY_RBRACKET -> "]";
            case Keyboard.KEY_LBRACKET -> "[";
            default -> "key#" + key;
        };
    }

    /** The direction in words, for one log line that has to read as what the player asked for. */
    static String describe(int delta) {
        return delta < 0 ? "previous" : "next";
    }
}

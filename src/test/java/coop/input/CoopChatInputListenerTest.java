package coop.input;

import com.fs.starfarer.api.input.InputEventAPI;
import coop.mark.CoopMarkKey;
import coop.ui.CoopChatWindow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The chat listener's two contracts: it publishes the one key the guest blocker must not eat, and it
 * captures the keyboard <b>only</b> while the chat window is open - nothing but the chat key is
 * consumed while the window is collapsed.
 */
class CoopChatInputListenerTest {

    private static final CoopMarkKey CHAT_KEY = CoopMarkKey.resolveChatKey();

    @AfterEach
    void clear() {
        CoopChatInputListener.setPassThroughKeyCode(CoopMarkKey.KEY_NONE);
        CoopChatWindow.resetForTests();
    }

    @Test
    void publishesAndClearsTheKeyTheBlockerMustNotEat() {
        assertEquals(CoopMarkKey.KEY_NONE, CoopChatInputListener.passThroughKeyCode());

        CoopChatInputListener.setPassThroughKeyCode(0x42);
        assertEquals(0x42, CoopChatInputListener.passThroughKeyCode());

        CoopChatInputListener.setPassThroughKeyCode(CoopMarkKey.KEY_NONE);
        assertEquals(CoopMarkKey.KEY_NONE, CoopChatInputListener.passThroughKeyCode());
    }

    @Test
    void theChatKeyTogglesTheWindowAndIsConsumed() {
        List<String> toggles = new ArrayList<>();
        CoopChatInputListener listener = new CoopChatInputListener(CHAT_KEY, () -> toggles.add("toggle"));
        FakeEvent event = FakeEvent.keyDown(CHAT_KEY.code(), '\0');

        listener.processCampaignInputPreCore(List.of(event.proxy()));

        assertEquals(List.of("toggle"), toggles);
        assertTrue(event.consumed, "vanilla must not see a key the player bound to chat");
        assertEquals("", CoopChatWindow.inputText(), "the toggle key is not typed into the row");
    }

    @Test
    void nothingIsConsumedWhileTheWindowIsClosed() {
        CoopChatInputListener listener = new CoopChatInputListener(CHAT_KEY, CoopChatWindow::toggle);
        FakeEvent letter = FakeEvent.keyDown(Keyboard.KEY_A, 'a');
        FakeEvent escape = FakeEvent.keyDown(Keyboard.KEY_ESCAPE, (char) 27);
        FakeEvent enter = FakeEvent.keyDown(Keyboard.KEY_RETURN, (char) 13);

        listener.processCampaignInputPreCore(List.of(letter.proxy(), escape.proxy(), enter.proxy()));

        assertFalse(letter.consumed);
        assertFalse(escape.consumed, "Esc belongs to vanilla while the chat is collapsed");
        assertFalse(enter.consumed);
        assertEquals("", CoopChatWindow.inputText());
    }

    @Test
    void typingGoesIntoTheRowWhileTheWindowIsOpen() {
        CoopChatInputListener listener = new CoopChatInputListener(CHAT_KEY, CoopChatWindow::toggle);
        CoopChatWindow.setOpen(true);
        FakeEvent latin = FakeEvent.keyDown(Keyboard.KEY_H, 'h');
        // A Russian layout key: the engine reports the Cyrillic character, not the Latin key under it.
        FakeEvent cyrillic = FakeEvent.keyDown(Keyboard.KEY_A, 'ф');

        listener.processCampaignInputPreCore(List.of(latin.proxy(), cyrillic.proxy()));

        assertTrue(latin.consumed, "the helm must not hear keys typed into the chat");
        assertTrue(cyrillic.consumed);
        assertEquals("hф", CoopChatWindow.inputText());
    }

    @Test
    void enterSendsAndEscapeClosesThroughTheListener() {
        List<String> sent = new ArrayList<>();
        CoopChatWindow.install(null, sent::add);
        CoopChatInputListener listener = new CoopChatInputListener(CHAT_KEY, CoopChatWindow::toggle);
        CoopChatWindow.setOpen(true);
        CoopChatWindow.setInput("hold the line");

        FakeEvent enter = FakeEvent.keyDown(Keyboard.KEY_RETURN, (char) 13);
        listener.processCampaignInputPreCore(List.of(enter.proxy()));

        assertEquals(List.of("hold the line"), sent);
        assertTrue(enter.consumed);
        assertEquals("", CoopChatWindow.inputText());

        FakeEvent escape = FakeEvent.keyDown(Keyboard.KEY_ESCAPE, (char) 27);
        listener.processCampaignInputPreCore(List.of(escape.proxy()));

        assertTrue(escape.consumed, "Esc closes the window instead of opening the game menu");
        assertFalse(CoopChatWindow.isOpen());
    }

    @Test
    void aModifierKeyDoesNotTypeItsLetter() {
        CoopChatInputListener listener = new CoopChatInputListener(CHAT_KEY, CoopChatWindow::toggle);
        CoopChatWindow.setOpen(true);
        FakeEvent ctrlV = FakeEvent.keyDown(Keyboard.KEY_V, 'v');
        ctrlV.ctrlDown = true;

        listener.processCampaignInputPreCore(List.of(ctrlV.proxy()));

        assertTrue(ctrlV.consumed);
        assertEquals("", CoopChatWindow.inputText(), "Ctrl+V is a shortcut, not a 'v'");
    }

    /** A minimal {@link InputEventAPI} the listener can be driven with. */
    private static final class FakeEvent {
        private boolean keyDown = true;
        private boolean repeat;
        private int keyCode;
        private char typed;
        private boolean ctrlDown;
        private boolean altDown;
        private boolean consumed;

        static FakeEvent keyDown(int keyCode, char typed) {
            FakeEvent event = new FakeEvent();
            event.keyCode = keyCode;
            event.typed = typed;
            return event;
        }

        InputEventAPI proxy() {
            FakeEvent self = this;
            return (InputEventAPI) Proxy.newProxyInstance(
                    InputEventAPI.class.getClassLoader(), new Class<?>[]{InputEventAPI.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "isConsumed":
                                return self.consumed;
                            case "consume":
                                self.consumed = true;
                                return null;
                            case "isKeyDownEvent":
                                return self.keyDown;
                            case "isKeyUpEvent":
                                return !self.keyDown;
                            case "isKeyboardEvent":
                                return true;
                            case "isMouseEvent":
                            case "isMouseDownEvent":
                            case "isMouseMoveEvent":
                            case "isMouseScrollEvent":
                                return false;
                            case "isRepeat":
                                return self.repeat;
                            case "getEventValue":
                                return self.keyCode;
                            case "getEventChar":
                                return self.typed;
                            case "isCtrlDown":
                                return self.ctrlDown;
                            case "isAltDown":
                                return self.altDown;
                            case "isShiftDown":
                                return false;
                            case "isModifierKey":
                                return false;
                            default:
                                throw new UnsupportedOperationException(method.getName());
                        }
                    });
        }
    }
}

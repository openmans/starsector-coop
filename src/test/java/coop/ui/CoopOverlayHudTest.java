package coop.ui;

import com.fs.starfarer.api.input.InputEventAPI;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13: the co-op panel's HUD half, as far as it can be tested without GL — the backdrop's alpha, the
 * key it claims, and the fact that it draws the one model the input path reads. The drawing itself
 * needs a live GL context; everything it draws comes from {@link CoopOverlayModel}, whose geometry is
 * covered by {@link CoopOverlayModelTest}.
 */
class CoopOverlayHudTest {

    @Test
    void theBackdropSitsInTheRoadmapAlphaBand() {
        float alpha = CoopOverlayHud.backdropAlpha();

        assertTrue(alpha >= 0.35f && alpha <= 0.45f,
                "R13 puts the layer at 0.35-0.45 so the world stays visible: " + alpha);
        assertEquals(0.40f, alpha, 0.001f, "the documented middle of the band");
        assertTrue(alpha < CoopUiTheme.MODAL_ALPHA,
                "a panel the player can see the map through is not a modal");
        assertTrue(alpha < CoopUiTheme.DIM_ALPHA,
                "and it must never dim the screen the way a modal does");
    }

    @Test
    void theToggleKeyIsAFreeFunctionKey() {
        assertEquals(Keyboard.KEY_F4, CoopOverlayHud.TOGGLE_KEY);
        assertNotEquals(CoopLinkHud.MAP_MARK_KEY, CoopOverlayHud.TOGGLE_KEY,
                "F10 already marks for the partner");
        assertNotEquals(Keyboard.KEY_ESCAPE, CoopOverlayHud.TOGGLE_KEY,
                "Esc is the panel's close key, not its open key");
        assertNotEquals(Keyboard.KEY_TAB, CoopOverlayHud.TOGGLE_KEY,
                "Tab walks the panel's tabs");
    }

    @Test
    void thePanelAndTheInputPathShareOneModelAndItStartsClosed() {
        CoopOverlayModel model = CoopOverlayHud.model();

        assertNotNull(model);
        assertSame(model, CoopOverlayHud.model(), "one model, or a click and a draw would disagree");
        assertFalse(CoopOverlayHud.isOpen(), "a fresh game must not open behind an overlay");
        assertEquals(CoopOverlayModel.Tab.PARTNER, model.activeTab());

        model.open();
        try {
            assertTrue(CoopOverlayHud.isOpen(), "the listener answers from the model, not a copy");
        } finally {
            model.close();
        }
    }

    @Test
    void thePanelNeverPausesTheWorld() {
        // There is nothing to pause through: the model holds no engine reference and this listener
        // only ever consumes events. The guard is that closing the panel leaves the model's own key
        // handling off, which is what "control goes back to the game" means.
        CoopOverlayModel model = new CoopOverlayModel();
        assertFalse(model.handleKey(CoopOverlayModel.KEY_ESCAPE));

        model.open();
        assertTrue(model.handleKey(CoopOverlayModel.KEY_ESCAPE));
        assertFalse(model.isOpen());
        assertFalse(model.handleKey(CoopOverlayModel.KEY_DOWN),
                "after the panel closes its keys are the game's again");
    }

    @Test
    void everyActionIdThePanelShipsIsNamespacedToItsTab() {
        CoopOverlayModel model = new CoopOverlayModel();
        for (CoopOverlayModel.Tab tab : CoopOverlayModel.Tab.values()) {
            String prefix = switch (tab) {
                case PARTNER -> "partner.";
                case TRADE -> "trade.";
                case PLAYERS -> "players.";
                case OPTIONS -> "options.";
                case MARK -> "mark.";
            };
            for (CoopOverlayModel.Row row : model.rows(tab)) {
                assertTrue(row.id().startsWith(prefix),
                        row.id() + " does not belong to the " + tab + " tab");
            }
        }
    }

    @Test
    void theInputBlockerCanAskWhatThePanelOwns() throws Exception {
        CoopOverlayModel model = CoopOverlayHud.model();
        model.close();
        // Read the point off the panel itself: R13 anchors it to the top edge, so a hard-coded
        // bottom-strip coordinate is a number that stops meaning "on the panel" the moment the
        // geometry moves.
        CoopOverlayModel.Rect panel = model.layout().panel();
        int onPanelX = (int) (panel.x() + panel.w() / 2f);
        int onPanelY = (int) (panel.y() + panel.h() / 2f);
        try {
            assertTrue(CoopOverlayHud.isOverlayInput(keyEvent(CoopOverlayHud.TOGGLE_KEY)),
                    "F4 must reach the panel even for a guest the blocker has locked out");
            assertFalse(CoopOverlayHud.isOverlayInput(keyEvent(Keyboard.KEY_W)),
                    "movement keys stay world input, blocked or not");
            assertFalse(CoopOverlayHud.isOverlayInput(clickAt(onPanelX, onPanelY)),
                    "closed: a click over the panel's future spot is still the world's");

            model.open();
            assertTrue(CoopOverlayHud.isOverlayInput(keyEvent(CoopOverlayModel.KEY_ESCAPE)),
                    "Esc is the panel's while it is open");
            assertTrue(CoopOverlayHud.isOverlayInput(clickAt(onPanelX, onPanelY)),
                    "a click on the open panel is the panel's, so the blocker declines it");
            assertFalse(CoopOverlayHud.isOverlayInput(clickAt((int) panel.x() - 200, onPanelY)),
                    "a click beside it is not");
        } finally {
            model.close();
        }
    }

    /** A keyboard event proxy: the two questions the overlay asks, and nothing else. */
    private static InputEventAPI keyEvent(int keyCode) {
        return event(true, keyCode, 0, 0);
    }

    /** A mouse event proxy at a raw (unconverted) reading. */
    private static InputEventAPI clickAt(int x, int y) {
        return event(false, 0, x, y);
    }

    private static InputEventAPI event(boolean keyboard, int keyCode, int x, int y) {
        return (InputEventAPI) java.lang.reflect.Proxy.newProxyInstance(
                InputEventAPI.class.getClassLoader(), new Class<?>[]{InputEventAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isKeyboardEvent" -> keyboard;
                    case "isMouseEvent" -> !keyboard;
                    case "getEventValue" -> keyCode;
                    case "getX" -> x;
                    case "getY" -> y;
                    case "toString" -> keyboard ? "key" + keyCode : "click " + x + "," + y;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void theSinkInterfaceCarriesOnlyTheActionId() throws Exception {
        // The parent's wiring is one method: the panel reports what the player chose and nothing
        // else — no pump, no session, no coordinates. Asserted so the seam cannot quietly grow.
        assertEquals(1, CoopOverlayHud.ActionSink.class.getDeclaredMethods().length);
        assertEquals(void.class,
                CoopOverlayHud.ActionSink.class.getDeclaredMethods()[0].getReturnType());
        assertEquals(String.class,
                CoopOverlayHud.ActionSink.class.getDeclaredMethods()[0].getParameterTypes()[0]);
    }
}

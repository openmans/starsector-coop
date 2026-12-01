package coop.ui;

import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R8.4 race: ping mode. The four things that must be right without a running game: the click
 * machine, the 30/s budget, the caption, and the screen-to-world conversion.
 */
class CoopPingModeTest {

    @BeforeEach
    @AfterEach
    void clearStaticMode() {
        CoopPingMode.resetForTests();
        CoopPingButton.clear();
    }

    // ---- the budget: 30 pings a second, surplus dropped -------------------------------------------------

    /**
     * Tried once a millisecond for a whole second, the bucket lets exactly thirty through — the
     * first of each 34 ms window. That is the promise {@code 30/с} makes, measured rather than
     * asserted from a constant.
     */
    @Test
    void theBucketLetsThirtyPingsThroughInOneSecond() {
        int accepted = 0;
        for (long t = 0; t < 1000; t++) {
            if (CoopPingMode.tryAcquirePing(t)) {
                accepted++;
            }
        }

        assertEquals(30, accepted, "a one-second window must carry exactly PINGS_PER_SECOND pings");
        assertEquals(34L, CoopPingMode.MIN_INTERVAL_MILLIS, "ceil(1000/30) - never more than 30/s");
    }

    /** The 31st ping in the same instant is dropped; 33 ms later still too early; 34 ms is accepted. */
    @Test
    void theSurplusOfABurstIsDroppedAndTheWindowReopensAtThirtyFourMillis() {
        assertTrue(CoopPingMode.tryAcquirePing(5_000L));
        for (int i = 0; i < 31; i++) {
            assertFalse(CoopPingMode.tryAcquirePing(5_000L), "burst ping " + i + " must be dropped");
        }
        assertFalse(CoopPingMode.tryAcquirePing(5_000L + 33L), "33 ms is inside the window");
        assertTrue(CoopPingMode.tryAcquirePing(5_000L + 34L), "34 ms is the first allowed instant");
    }

    /** A wall clock that steps backwards re-bases the bucket instead of freezing the feature. */
    @Test
    void aBackwardsClockReopensTheBucket() {
        assertTrue(CoopPingMode.tryAcquirePing(10_000L));
        assertTrue(CoopPingMode.tryAcquirePing(9_000L));
        assertFalse(CoopPingMode.tryAcquirePing(9_000L));
    }

    // ---- the mode machine -------------------------------------------------------------------------

    @Test
    void theButtonTogglesTheModeAndThatClickIsNotAPing() {
        assertEquals(CoopPingMode.ClickResult.TOGGLED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_LEFT, true));
        assertTrue(CoopPingMode.isActive());

        assertEquals(CoopPingMode.ClickResult.TOGGLED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_LEFT, true));
        assertFalse(CoopPingMode.isActive());
    }

    @Test
    void aLeftClickOnTheMapIsAPingOnlyWhileTheModeIsOn() {
        assertEquals(CoopPingMode.ClickResult.IGNORED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_LEFT, false),
                "with the mode off, a map click belongs to vanilla");

        CoopPingMode.setActive(true);
        assertEquals(CoopPingMode.ClickResult.PINGED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_LEFT, false));
        assertTrue(CoopPingMode.isActive(), "a ping keeps the mode armed");
    }

    @Test
    void aRightClickExitsTheModeAndIsIgnoredOtherwise() {
        assertEquals(CoopPingMode.ClickResult.IGNORED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_RIGHT, false));

        CoopPingMode.setActive(true);
        assertEquals(CoopPingMode.ClickResult.EXITED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_RIGHT, false));
        assertFalse(CoopPingMode.isActive());
    }

    // ---- the event edge: what is consumed and what is sent ----------------------------------------

    @Test
    void aLeftClickWhileArmedIsConsumedAndSendsThePointUnderTheCursor() {
        CoopPingMode.setActive(true);
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 640, 360);

        CoopPingMode.handleInput(List.of(click.proxy()), 0L, false, fixedTarget(2f, 3f, "Station"),
                sender);

        assertTrue(click.consumed, "vanilla must never read the ping as a move order");
        assertEquals(1, sender.calls.size());
        assertArrayEquals2(new float[]{2f, 3f}, sender.calls.get(0).point);
        assertEquals("Station", sender.calls.get(0).label);
    }

    @Test
    void aLeftClickWithTheModeOffIsNotOurs() {
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 640, 360);

        CoopPingMode.handleInput(List.of(click.proxy()), 0L, false, fixedTarget(2f, 3f, ""), sender);

        assertFalse(click.consumed, "a click the mode does not own must reach vanilla untouched");
        assertTrue(sender.calls.isEmpty());
    }

    @Test
    void aRightClickWhileArmedIsConsumedAndExits() {
        CoopPingMode.setActive(true);
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_RIGHT, 640, 360);

        CoopPingMode.handleInput(List.of(click.proxy()), 0L, false, fixedTarget(2f, 3f, ""), sender);

        assertTrue(click.consumed);
        assertFalse(CoopPingMode.isActive());
        assertTrue(sender.calls.isEmpty(), "exiting is not a ping");
    }

    @Test
    void escapeWhileArmedIsConsumedAndExits() {
        CoopPingMode.setActive(true);
        FakeEvent esc = FakeEvent.keyDown(Keyboard.KEY_ESCAPE);

        CoopPingMode.handleInput(List.of(esc.proxy()), 0L, false, fixedTarget(0f, 0f, ""),
                new RecordingSender());

        assertTrue(esc.consumed);
        assertFalse(CoopPingMode.isActive());
    }

    @Test
    void escapeWithTheModeOffIsVanillas() {
        FakeEvent esc = FakeEvent.keyDown(Keyboard.KEY_ESCAPE);

        CoopPingMode.handleInput(List.of(esc.proxy()), 0L, false, fixedTarget(0f, 0f, ""),
                new RecordingSender());

        assertFalse(esc.consumed, "Esc must still open the game menu when no ping mode is armed");
    }

    @Test
    void everyOtherKeyIsLeftAloneWhileArmed() {
        CoopPingMode.setActive(true);
        FakeEvent key = FakeEvent.keyDown(Keyboard.KEY_F);

        CoopPingMode.handleInput(List.of(key.proxy()), 0L, false, fixedTarget(0f, 0f, ""),
                new RecordingSender());

        assertFalse(key.consumed);
        assertTrue(CoopPingMode.isActive(), "a random key must not disarm the mode");
    }

    @Test
    void clickingTheButtonIsConsumedAndTogglesInsteadOfPinging() {
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 0, 0);

        CoopPingMode.handleInput(List.of(click.proxy()), 0L, true, fixedTarget(2f, 3f, ""), sender);

        assertTrue(click.consumed);
        assertTrue(CoopPingMode.isActive());
        assertTrue(sender.calls.isEmpty(), "the button is not the map");
    }

    /**
     * The button's hit test is asked <b>per event</b>, with that click's own position — the fix for
     * "clicking the button does nothing": a per-frame answer taken from the (twice-scaled) settings
     * mouse could miss the click that was actually made.
     */
    @Test
    void aClickOnTheButtonIsTestedWithTheClicksOwnPositionAndArmsTheMode() {
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 1900, 230);
        List<float[]> asked = new ArrayList<>();

        boolean handled = CoopPingMode.handleInput(List.of(click.proxy()), 0L,
                (x, y) -> {
                    asked.add(new float[]{x, y});
                    return x >= 1828f && x <= 1912f && y >= 220f && y <= 243f;
                },
                fixedTarget(2f, 3f, ""), sender);

        assertTrue(handled, "the listener did consume the click, so the caller must stop");
        assertTrue(click.consumed, "the click on the button is ours, not vanilla's move order");
        assertTrue(CoopPingMode.isActive(), "the click arms the mode");
        assertTrue(sender.calls.isEmpty(), "the button is not the map");
        assertEquals(1, asked.size(), "one mouse-down, one hit test");
        assertEquals(1900f, asked.get(0)[0], 0.0001f, "the test sees the click's x, not a frame value");
        assertEquals(230f, asked.get(0)[1], 0.0001f);
    }

    @Test
    void aClickTheButtonTestRejectsStaysVanillas() {
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 200, 200);

        boolean handled = CoopPingMode.handleInput(List.of(click.proxy()), 0L, (x, y) -> false,
                fixedTarget(2f, 3f, ""), sender);

        assertFalse(handled);
        assertFalse(click.consumed, "a click the button does not own must reach vanilla untouched");
        assertFalse(CoopPingMode.isActive());
        assertTrue(sender.calls.isEmpty());
    }

    /**
     * The regression behind "the mode arms but nothing is ever marked": the engine's
     * {@code InputEvent} throws {@code "Attempt to access data of a consumed InputEvent"} from every
     * getter once consumed, and the old code consumed the click and <em>then</em> read
     * {@code getX()/getY()}. The catch around it swallowed the ping, so the mode looked armed and
     * dead at the same time.
     */
    @Test
    void anArmedPingReadsThePositionBeforeItConsumes() {
        CoopPingMode.setActive(true);
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 640, 360);

        CoopPingMode.handleInput(List.of(click.proxy()), 0L, false, fixedTarget(2f, 3f, "Station"),
                sender);

        assertTrue(click.consumed);
        assertEquals(1, sender.calls.size(), "the ping must be sent, not dropped after consume()");
        assertEquals("Station", sender.calls.get(0).label);
    }

    @Test
    void aSecondClickInTheSameMillisecondIsConsumedButNotSent() {
        CoopPingMode.setActive(true);
        RecordingSender sender = new RecordingSender();
        FakeEvent first = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 10, 10);
        FakeEvent second = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 11, 11);

        CoopPingMode.handleInput(List.of(first.proxy()), 7_000L, false, fixedTarget(1f, 1f, ""), sender);
        CoopPingMode.handleInput(List.of(second.proxy()), 7_000L, false, fixedTarget(2f, 2f, ""), sender);

        assertTrue(first.consumed);
        assertTrue(second.consumed, "a rate-limited click is still ours to swallow");
        assertEquals(1, sender.calls.size(), "the budget lets one ping per 34 ms");
    }

    @Test
    void anAlreadyConsumedEventIsNeverReused() {
        CoopPingMode.setActive(true);
        RecordingSender sender = new RecordingSender();
        FakeEvent click = FakeEvent.mouseDown(CoopPingMode.MOUSE_LEFT, 5, 5);
        click.consumed = true;

        CoopPingMode.handleInput(List.of(click.proxy()), 0L, false, fixedTarget(2f, 3f, ""), sender);

        assertTrue(sender.calls.isEmpty());
    }

    // ---- the caption -----------------------------------------------------------------------------

    @Test
    void theCaptionIsTheEntityNameWhenThereIsOne() {
        assertEquals("Aurora", CoopPingMode.pingLabel("  Aurora ", 1_234.5f, -567.4f));
    }

    @Test
    void theCaptionFallsBackToPlainWorldCoordinates() {
        assertEquals("1235, -567", CoopPingMode.pingLabel("", 1_234.5f, -567.4f));
        assertEquals("1, 2", CoopPingMode.pingLabel(null, 1f, 2f));
        assertEquals("1, 2", CoopPingMode.pingLabel("   ", 1f, 2f));
    }

    @Test
    void anEntityNameIsTrimmedAndNullOrBlankBecomesEmpty() {
        assertEquals("", CoopPingMode.entityNameOrEmpty(null));
        assertEquals("", CoopPingMode.entityNameOrEmpty("   "));
        assertEquals("Al Gebbar", CoopPingMode.entityNameOrEmpty(" Al Gebbar "));
    }

    // ---- the conversion --------------------------------------------------------------------------

    @Test
    void screenCoordinatesGoThroughTheViewport() {
        ViewportAPI viewport = fakeViewport(2f, 10f, -1f, 1_000f);

        float[] point = CoopPingMode.worldPointAt(viewport, 30, 40);

        assertEquals(70f, point[0], 0.0001f, "30 * 2 + 10");
        assertEquals(960f, point[1], 0.0001f, "-40 + 1000");
    }

    @Test
    void noViewportAndAThrowingViewportBothYieldNull() {
        assertNull(CoopPingMode.worldPointAt(null, 1, 1));
        assertNull(CoopPingMode.worldPointAt(throwingViewport(), 1, 1));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static CoopPingMode.PingTarget fixedTarget(float x, float y, String name) {
        return new CoopPingMode.PingTarget() {
            @Override
            public float[] worldPointAt(int screenX, int screenY) {
                return new float[]{x, y};
            }

            @Override
            public String nameUnderCursor() {
                return name;
            }
        };
    }

    private static void assertArrayEquals2(float[] expected, float[] actual) {
        assertEquals(2, actual.length);
        assertEquals(expected[0], actual[0], 0.0001f);
        assertEquals(expected[1], actual[1], 0.0001f);
    }

    private static ViewportAPI fakeViewport(float xMult, float xOffset, float yMult, float yOffset) {
        return (ViewportAPI) Proxy.newProxyInstance(
                ViewportAPI.class.getClassLoader(), new Class<?>[]{ViewportAPI.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "convertScreenXToWorldX":
                            return ((Number) args[0]).floatValue() * xMult + xOffset;
                        case "convertScreenYToWorldY":
                            return ((Number) args[0]).floatValue() * yMult + yOffset;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static ViewportAPI throwingViewport() {
        return (ViewportAPI) Proxy.newProxyInstance(
                ViewportAPI.class.getClassLoader(), new Class<?>[]{ViewportAPI.class},
                (proxy, method, args) -> {
                    throw new IllegalStateException("no live viewport in a test");
                });
    }

    private static final class RecordingSender implements CoopPingMode.PingSender {
        private final List<Call> calls = new ArrayList<>();

        @Override
        public boolean send(float x, float y, String label) {
            calls.add(new Call(new float[]{x, y}, label));
            return true;
        }

        private record Call(float[] point, String label) {
        }
    }

    /** A minimal {@link InputEventAPI} the input edge can be driven with. */
    private static final class FakeEvent {
        private boolean mouseDown;
        private int button;
        private int x;
        private int y;
        private boolean keyDown;
        private boolean repeat;
        private int keyCode;
        private boolean consumed;

        static FakeEvent mouseDown(int button, int x, int y) {
            FakeEvent ev = new FakeEvent();
            ev.mouseDown = true;
            ev.button = button;
            ev.x = x;
            ev.y = y;
            return ev;
        }

        static FakeEvent keyDown(int keyCode) {
            FakeEvent ev = new FakeEvent();
            ev.keyDown = true;
            ev.keyCode = keyCode;
            return ev;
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
                            case "isMouseDownEvent":
                                return self.mouseDown;
                            case "isMouseUpEvent":
                                return false;
                            case "isKeyDownEvent":
                                return self.keyDown;
                            case "isRepeat":
                                return self.repeat;
                            // The engine's InputEvent throws this from every data getter once the
                            // event is consumed (com.fs.starfarer.util.oOOO.C#o00000). Mirroring it
                            // here is what turns "read getX() after consume()" into a failing test.
                            case "getEventValue":
                                self.requireReadable();
                                return self.mouseDown ? self.button : self.keyCode;
                            case "getX":
                                self.requireReadable();
                                return self.x;
                            case "getY":
                                self.requireReadable();
                                return self.y;
                            default:
                                throw new UnsupportedOperationException(method.getName());
                        }
                    });
        }

        private void requireReadable() {
            if (consumed) {
                throw new IllegalStateException("Attempt to access data of a consumed InputEvent");
            }
        }
    }

    /** Guards the "static mode survives a test" hazard the other static HUD state has. */
    @Test
    void theModeStartsOffAfterAReset() {
        CoopPingMode.setActive(true);
        CoopPingMode.resetForTests();

        assertFalse(CoopPingMode.isActive());
        assertTrue(CoopPingMode.tryAcquirePing(0L), "the bucket is cleared with the mode");
        assertSame(CoopPingMode.ClickResult.IGNORED,
                CoopPingMode.onMouseDown(CoopPingMode.MOUSE_LEFT, false));
    }
}

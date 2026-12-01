package coop.ui;

import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import coop.chat.CoopChatLine;
import coop.chat.CoopChatSpot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R9: the chat window. Geometry, the unread counter, the input row's keys, the coordinate tail's box
 * and the click behind it — all pure, all without a game. The drawing itself needs GL and is not
 * asserted here.
 */
class CoopChatWindowTest {

    private static final float SCREEN_WIDTH = 1920f;
    private static final float SCREEN_HEIGHT = 1080f;
    private static final float LINE_HEIGHT = 15f;
    /** A stand-in for the bitmap font: one fixed advance per character. */
    private static final double CHAR_WIDTH = 7.0;

    @BeforeEach
    @AfterEach
    void clear() {
        CoopChatWindow.resetForTests();
        CoopUiLang.resetForTests();
    }

    // ---- geometry ------------------------------------------------------------------------------

    @Test
    void theWindowSitsInTheBottomLeftCornerAboveTheVanillaPanels() {
        CoopLinkHud.PillRect rect = CoopChatWindow.rect(SCREEN_WIDTH, SCREEN_HEIGHT, LINE_HEIGHT, true);

        assertEquals(CoopChatWindow.MARGIN_X, rect.x(), 0.001f);
        assertEquals(CoopChatWindow.MARGIN_BOTTOM, rect.y(), 0.001f);
        assertEquals(CoopChatWindow.WIDTH, rect.w(), 0.001f);
        assertEquals(CoopChatWindow.HEIGHT, rect.h(), 0.001f);
        assertTrue(rect.y() > 40f, "the vanilla campaign bar is a little under 40 px tall: " + rect);
        assertTrue(rect.y() + rect.h() <= SCREEN_HEIGHT, "the window must stay on screen: " + rect);
    }

    @Test
    void theCollapsedWindowIsNotDrawnAtAll() {
        // The player's request: collapsed means invisible — no title bar, no unread count, no panel.
        assertFalse(CoopChatWindow.drawsInFrame(false, true, true),
                "a collapsed window must not put a single pixel on screen");

        CoopLinkHud.PillRect collapsed =
                CoopChatWindow.rect(SCREEN_WIDTH, SCREEN_HEIGHT, LINE_HEIGHT, false);
        assertTrue(collapsed.h() < CoopChatWindow.HEIGHT,
                "the collapsed box is still the smaller one, it is just never drawn: " + collapsed);
        assertEquals(CoopChatWindow.MARGIN_BOTTOM, collapsed.y(), 0.001f);
    }

    @Test
    void onlyAnExpandedWindowWithASessionIsDrawn() {
        assertTrue(CoopChatWindow.drawsInFrame(true, true, true),
                "expanded, with a service and a chat key: the window is the whole point");
        assertFalse(CoopChatWindow.drawsInFrame(true, false, true), "no service, nothing to show");
        assertFalse(CoopChatWindow.drawsInFrame(true, true, false),
                "no chat key installed means no session and no window");
    }

    @Test
    void aCollapsedWindowKeepsNothingClickable() {
        CoopChatWindow.setOpen(true);
        CoopChatWindow.setOpen(false);

        assertFalse(CoopChatWindow.isVisible(),
                "collapsing drops the rect, so the next click on the map is the map's");
        assertTrue(CoopChatWindow.activeRect() == null);
    }

    @Test
    void theWindowNeverTouchesThePingButtonOrTheBottomEdge() {
        CoopLinkHud.PillRect window = CoopChatWindow.rect(SCREEN_WIDTH, SCREEN_HEIGHT, LINE_HEIGHT, true);
        CoopLinkHud.PillRect ping = CoopPingButton.rectFor(SCREEN_WIDTH, 60f, LINE_HEIGHT);

        assertFalse(overlaps(window, ping), "window " + window + " vs PING button " + ping);
        for (float width : new float[]{1280f, 1920f, 2560f, 3440f}) {
            CoopLinkHud.PillRect rect = CoopChatWindow.rect(width, 1080f, LINE_HEIGHT, true);
            assertTrue(rect.x() >= 0f && rect.x() + rect.w() <= width,
                    "the window must stay inside a " + width + " px screen: " + rect);
            assertTrue(rect.y() > 0f);
        }
    }

    @Test
    void aBottomAnchoredHudIsLiftedClearOfTheOpenWindow() {
        CoopLinkHud.PillRect window = CoopChatWindow.rect(SCREEN_WIDTH, SCREEN_HEIGHT, LINE_HEIGHT, true);

        float lift = CoopChatWindow.hudRowLift(CoopHudCorner.BOTTOM_LEFT, window, SCREEN_WIDTH,
                300f, LINE_HEIGHT);

        assertTrue(lift > 0f, "rows at the bottom-left share the window's corner");
        float firstRowTop = CoopLinkHud.BOTTOM_OFFSET + LINE_HEIGHT + lift;
        assertTrue(firstRowTop > window.y() + window.h(),
                "the COOP rows must start above the window: row top " + firstRowTop
                        + " vs window top " + (window.y() + window.h()));
    }

    @Test
    void aTopCornerHudAndAFarRightRowAreNotMoved() {
        CoopLinkHud.PillRect window = CoopChatWindow.rect(SCREEN_WIDTH, SCREEN_HEIGHT, LINE_HEIGHT, true);

        assertEquals(0f, CoopChatWindow.hudRowLift(CoopHudCorner.TOP_RIGHT, window, SCREEN_WIDTH,
                300f, LINE_HEIGHT), 0.001f);
        assertEquals(0f, CoopChatWindow.hudRowLift(CoopHudCorner.BOTTOM_RIGHT, window, SCREEN_WIDTH,
                200f, LINE_HEIGHT), 0.001f,
                "a short right-anchored row never reaches the bottom-left panel");
    }

    // ---- the lines and their tails -------------------------------------------------------------

    @Test
    void aLineWithASpotGetsAClickableTailAtItsEnd() {
        List<CoopChatLine> lines = List.of(
                new CoopChatLine("Arthur", "go here", CoopChatSpot.at("Al Gebbar", 1250f, -340f)));

        List<CoopChatWindow.LineBox> boxes = CoopChatWindow.layoutLines(lines, 10f, 100f,
                LINE_HEIGHT, CoopChatWindow.VISIBLE_LINES, 5f, 370f, s -> s.length() * CHAR_WIDTH);

        assertEquals(1, boxes.size());
        CoopChatWindow.LineBox box = boxes.get(0);
        assertTrue(box.hasTail());
        assertEquals("[Al Gebbar 1250, -340]", box.spot().tail());
        assertEquals(10f + 5f + ("[Arthur] go here ".length() * CHAR_WIDTH),
                box.tailRect().x(), 0.001f);
        assertEquals("[Al Gebbar 1250, -340]".length() * CHAR_WIDTH, box.tailRect().w(), 0.001f);
        assertEquals(100f - LINE_HEIGHT, box.tailRect().y(), 0.001f);
    }

    @Test
    void aLineWithoutASpotHasNoTailToClick() {
        List<CoopChatLine> lines = List.of(new CoopChatLine("Arthur", "regroup", null));

        List<CoopChatWindow.LineBox> boxes = CoopChatWindow.layoutLines(lines, 10f, 100f,
                LINE_HEIGHT, CoopChatWindow.VISIBLE_LINES, 5f, 370f, s -> s.length() * CHAR_WIDTH);

        assertEquals(1, boxes.size());
        assertFalse(boxes.get(0).hasTail());
        assertNull(boxes.get(0).tailRect());
    }

    @Test
    void onlyTheLastVisibleLinesAreLaidOut() {
        List<CoopChatLine> lines = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            lines.add(new CoopChatLine("Arthur", "line " + i, null));
        }

        List<CoopChatWindow.LineBox> boxes = CoopChatWindow.layoutLines(lines, 10f, 100f,
                LINE_HEIGHT, CoopChatWindow.VISIBLE_LINES, 5f, 370f, s -> s.length() * CHAR_WIDTH);

        assertEquals(CoopChatWindow.VISIBLE_LINES, boxes.size());
        assertTrue(boxes.get(boxes.size() - 1).head().endsWith("line 19"));
    }

    @Test
    void aTooLongLineIsCutAndStillKeepsItsTail() {
        List<CoopChatLine> lines = List.of(new CoopChatLine("Arthur",
                "x".repeat(300), CoopChatSpot.at("Al Gebbar", 1f, 2f)));

        List<CoopChatWindow.LineBox> boxes = CoopChatWindow.layoutLines(lines, 10f, 100f,
                LINE_HEIGHT, 8, 5f, 200f, s -> s.length() * CHAR_WIDTH);

        CoopChatWindow.LineBox box = boxes.get(0);
        assertTrue(box.head().endsWith(CoopChatWindow.ELLIPSIS), "cut with the ASCII ellipsis: " + box.head());
        assertTrue(box.head().length() * CHAR_WIDTH <= 200f);
        assertNotNull(box.tailRect(), "the tail is what the line is for; it must survive the cut");
    }

    // ---- focus and keys ------------------------------------------------------------------------

    @Test
    void keysAreOnlyConsumedWhileTheWindowIsOpen() {
        assertFalse(CoopChatWindow.handleKeyDown(Keyboard.KEY_A, 'a', false),
                "a collapsed window must not eat the player's keys");
        assertEquals("", CoopChatWindow.inputText());

        CoopChatWindow.setOpen(true);

        assertTrue(CoopChatWindow.handleKeyDown(Keyboard.KEY_A, 'a', false));
        assertEquals("a", CoopChatWindow.inputText());
    }

    @Test
    void cyrillicArrivesAsTheEnginesOwnCharacter() {
        CoopChatWindow.setOpen(true);

        CoopChatWindow.handleKeyDown(Keyboard.KEY_F, 'ф', false);
        CoopChatWindow.handleKeyDown(Keyboard.KEY_A, 'а', false);

        assertEquals("фа", CoopChatWindow.inputText());
    }

    @Test
    void backspaceDeletesAndTheFieldIsCapped() {
        CoopChatWindow.setOpen(true);
        CoopChatWindow.setInput("abc");

        CoopChatWindow.handleKeyDown(Keyboard.KEY_BACK, (char) 8, false);

        assertEquals("ab", CoopChatWindow.inputText());

        CoopChatWindow.setInput("x".repeat(CoopChatWindow.MAX_INPUT_CHARS + 50));
        assertEquals(CoopChatWindow.MAX_INPUT_CHARS, CoopChatWindow.inputText().length());
    }

    @Test
    void enterSendsTheTypedLineAndClearsTheRow() {
        List<String> sent = new ArrayList<>();
        CoopChatWindow.install(null, sent::add);
        CoopChatWindow.setOpen(true);
        CoopChatWindow.setInput("regroup at the jump point");

        assertTrue(CoopChatWindow.handleKeyDown(Keyboard.KEY_RETURN, (char) 13, false));

        assertEquals(List.of("regroup at the jump point"), sent);
        assertEquals("", CoopChatWindow.inputText());
        assertTrue(CoopChatWindow.isOpen(), "sending does not close the window");
    }

    @Test
    void enterOnABlankRowSendsNothingAndKeepsTheHistoryClean() {
        List<String> sent = new ArrayList<>();
        CoopChatWindow.install(null, sent::add);
        CoopChatWindow.setOpen(true);

        CoopChatWindow.handleKeyDown(Keyboard.KEY_RETURN, (char) 13, false);

        assertTrue(sent.isEmpty());
        assertEquals(0, CoopChatWindow.sentHistorySize());
    }

    @Test
    void escapeClosesTheWindowAndKeepsTheDraft() {
        CoopChatWindow.setOpen(true);
        CoopChatWindow.setInput("half a message");

        assertTrue(CoopChatWindow.handleKeyDown(Keyboard.KEY_ESCAPE, (char) 27, false));

        assertFalse(CoopChatWindow.isOpen());
        assertEquals("half a message", CoopChatWindow.inputText(),
                "the draft survives a collapse so F8 does not throw away a sentence");
    }

    @Test
    void upAndDownWalkTheSentHistoryAndLandBackOnTheDraft() {
        List<String> sent = new ArrayList<>();
        CoopChatWindow.install(null, sent::add);
        CoopChatWindow.setOpen(true);
        CoopChatWindow.setInput("alpha");
        CoopChatWindow.submit();
        CoopChatWindow.setInput("beta");
        CoopChatWindow.submit();
        CoopChatWindow.setInput("draft");

        CoopChatWindow.handleKeyDown(Keyboard.KEY_UP, (char) 0, false);
        assertEquals("beta", CoopChatWindow.inputText());
        CoopChatWindow.handleKeyDown(Keyboard.KEY_UP, (char) 0, false);
        assertEquals("alpha", CoopChatWindow.inputText());
        CoopChatWindow.handleKeyDown(Keyboard.KEY_DOWN, (char) 0, false);
        assertEquals("beta", CoopChatWindow.inputText());
        CoopChatWindow.handleKeyDown(Keyboard.KEY_DOWN, (char) 0, false);
        assertEquals("draft", CoopChatWindow.inputText(), "past the newest line is the draft again");
    }

    // ---- unread --------------------------------------------------------------------------------

    @Test
    void unreadIsCountedWhileCollapsedAndClearedOnOpen() {
        CoopChatWindow.noteMessage();
        CoopChatWindow.noteMessage();

        CoopUiLang.setRussian(true);
        assertEquals(2, CoopChatWindow.unread());
        assertEquals("ЧАТ", CoopChatWindow.title(),
                "the collapsed window draws nothing, so the title carries no counter");

        CoopChatWindow.open();

        assertEquals(0, CoopChatWindow.unread());
        CoopChatWindow.noteMessage();
        assertEquals(0, CoopChatWindow.unread(), "a line read on screen is not unread");
    }

    // ---- clicking a coordinate tail ------------------------------------------------------------

    @Test
    void clickingACoordinatesOnlyTailCopiesThemAndSaysSo() {
        CoopUiLang.setRussian(true);
        RecordingTarget target = new RecordingTarget();

        CoopChatWindow.SpotAction action = CoopChatWindow.activateSpot(
                CoopChatSpot.at("Al Gebbar", 1250f, -340f), target);

        assertEquals(CoopChatWindow.SpotAction.COPIED, action);
        assertEquals(List.of("1250, -340"), target.copied);
        assertEquals(List.of("Координаты скопированы"), target.feedLines);
        assertTrue(target.courseAttempts.isEmpty(), "no entity, no course");
    }

    @Test
    void clickingATailThatNamesAnEntityLaysInACourse() {
        SectorEntityToken entity = proxyEntity();
        List<SectorEntityToken> course = new ArrayList<>();
        CampaignUIAPI ui = proxyCampaignUi(course);
        SectorAPI sector = proxySector(entity);
        RecordingTarget target = new RecordingTarget() {
            @Override
            public boolean layInCourse(String entityId) {
                courseAttempts.add(entityId);
                return CoopChatWindow.layCourse(ui, sector, entityId);
            }
        };

        CoopChatWindow.SpotAction action = CoopChatWindow.activateSpot(
                CoopChatSpot.ofEntity("Al Gebbar", 1250f, -340f, "station-1"), target);

        assertEquals(CoopChatWindow.SpotAction.COURSE, action);
        assertEquals(List.of(entity), course);
        assertEquals(List.of("station-1"), target.courseAttempts);
        assertTrue(target.copied.isEmpty(), "a course is not also a copy");
    }

    @Test
    void anEntityIdThisSectorCannotResolveFallsBackToTheClipboard() {
        CampaignUIAPI ui = proxyCampaignUi(new ArrayList<>());
        SectorAPI sector = proxySector(null);
        RecordingTarget target = new RecordingTarget() {
            @Override
            public boolean layInCourse(String entityId) {
                courseAttempts.add(entityId);
                return CoopChatWindow.layCourse(ui, sector, entityId);
            }
        };

        CoopChatWindow.SpotAction action = CoopChatWindow.activateSpot(
                CoopChatSpot.ofEntity("Al Gebbar", 1250f, -340f, "gone"), target);

        assertEquals(CoopChatWindow.SpotAction.COPIED, action);
        assertEquals(List.of("1250, -340"), target.copied);
    }

    @Test
    void aFailedCopyIsReportedAsNothingRatherThanAsCopied() {
        CoopChatWindow.SpotAction action = CoopChatWindow.activateSpot(
                CoopChatSpot.at("", 1f, 2f), new RecordingTarget() {
                    @Override
                    public boolean copy(String text) {
                        return false;
                    }
                });

        assertEquals(CoopChatWindow.SpotAction.NONE, action);
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static boolean overlaps(CoopLinkHud.PillRect a, CoopLinkHud.PillRect b) {
        return a.x() < b.x() + b.w() && b.x() < a.x() + a.w()
                && a.y() < b.y() + b.h() && b.y() < a.y() + a.h();
    }

    private static SectorEntityToken proxyEntity() {
        return (SectorEntityToken) Proxy.newProxyInstance(
                SectorEntityToken.class.getClassLoader(), new Class<?>[]{SectorEntityToken.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static CampaignUIAPI proxyCampaignUi(List<SectorEntityToken> course) {
        return (CampaignUIAPI) Proxy.newProxyInstance(
                CampaignUIAPI.class.getClassLoader(), new Class<?>[]{CampaignUIAPI.class},
                (proxy, method, args) -> {
                    if ("layInCourseForNextStep".equals(method.getName())) {
                        course.add((SectorEntityToken) args[0]);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static SectorAPI proxySector(SectorEntityToken entity) {
        return (SectorAPI) Proxy.newProxyInstance(
                SectorAPI.class.getClassLoader(), new Class<?>[]{SectorAPI.class},
                (proxy, method, args) -> {
                    if ("getEntityById".equals(method.getName())) {
                        return entity;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /** Records what a tail click asked of the engine. */
    private static class RecordingTarget implements CoopChatWindow.SpotTarget {
        final List<String> courseAttempts = new ArrayList<>();
        final List<String> copied = new ArrayList<>();
        final List<String> feedLines = new ArrayList<>();

        @Override
        public boolean layInCourse(String entityId) {
            courseAttempts.add(entityId);
            return false;
        }

        @Override
        public boolean copy(String text) {
            copied.add(text);
            return true;
        }

        @Override
        public void feed(String line) {
            feedLines.add(line);
        }
    }
}

package coop.ui;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the geometry of the two in-game co-op surfaces. The card chrome is drawn in raw GL from
 * these same rectangles, so a widget that drifts out of its row would otherwise only be visible by
 * launching the game.
 */
class CoopUiLayoutTest {

    private static final float PX = CoopUiTheme.MODAL_PAD_X;
    private static final float INNER_W = 720f - PX * 2f;

    @Test
    void titleCardIsA320x180CardPinned24pxIntoTheBottomLeftCorner() {
        CoopUiLayout.Rect dock = CoopUiLayout.dock(1920f, 1080f);
        assertEquals(24f, dock.x(), 0.01f);
        assertEquals(24f, dock.y(), 0.01f);
        assertEquals(320f, dock.w(), 0.01f);
        assertEquals(180f, dock.h(), 0.01f);
        assertEquals(344f, dock.right(), 0.01f);
    }

    @Test
    void titleCardStaysBelowTheTutorialBandThatTheOldDockClimbedInto() {
        CoopUiLayout.Rect dock = CoopUiLayout.dock(1280f, 757f);
        // The old dock was 256 tall on an 18 px margin (top at 274) and covered the tutorial text.
        assertTrue(dock.top() <= 204f, "card top " + dock.top() + " must stay in the low band");
        assertTrue(dock.h() <= CoopUiTheme.DOCK_MAX_H);
        assertTrue(dock.inside(new CoopUiLayout.Rect(0f, 0f, 1280f, 757f)));
    }

    @Test
    void aTinyWindowStillGetsAReadableCard() {
        CoopUiLayout.Rect dock = CoopUiLayout.dock(320f, 240f);
        assertTrue(dock.w() >= 160f && dock.h() >= 120f);
        assertEquals(24f, dock.x(), 0.01f);
    }

    @Test
    void titleCardStacksHeaderThenInformationThenTheThreeActionsInOrder() {
        CoopUiLayout.Rect header = CoopUiLayout.dockHeader();
        CoopUiLayout.Rect info0 = CoopUiLayout.dockInfo(0);
        CoopUiLayout.Rect info1 = CoopUiLayout.dockInfo(1);
        CoopUiLayout.Rect primary = CoopUiLayout.dockPrimary();
        CoopUiLayout.Rect secondary = CoopUiLayout.dockSecondary();
        CoopUiLayout.Rect ghost = CoopUiLayout.dockGhost();

        assertTrue(info0.top() < header.y(), "player line sits under the header");
        assertEquals(CoopUiTheme.DOCK_INFO_H, info0.h(), 0.01f);
        assertEquals(2f, info0.y() - info1.top(), 0.01f);
        assertFalse(info0.overlaps(info1));
        assertTrue(primary.top() < info1.y());
        assertTrue(secondary.top() < primary.y());
        assertTrue(ghost.top() < secondary.y());
        assertEquals(12f, ghost.y(), 0.01f);

        CoopUiLayout.Rect card = new CoopUiLayout.Rect(0f, 0f, 320f, 180f);
        for (CoopUiLayout.Rect rect : List.of(header, CoopUiLayout.dockStatus(), CoopUiLayout.dockDot(),
                info0, info1, primary, secondary, ghost)) {
            assertTrue(rect.inside(card), "inside the card: " + rect);
        }
        // Buttons stack, never side by side: all three share the inner column.
        assertEquals(primary.w(), secondary.w(), 0.01f);
        assertEquals(primary.w(), ghost.w(), 0.01f);
        assertEquals(320f - 24f, primary.w(), 0.01f);
    }

    @Test
    void statusDotSitsRightOfTheStatusWordsWithoutTouchingThem() {
        CoopUiLayout.Rect status = CoopUiLayout.dockStatus();
        CoopUiLayout.Rect dot = CoopUiLayout.dockDot();
        assertEquals(7f, dot.w(), 0.01f);
        assertEquals(7f, dot.h(), 0.01f);
        assertTrue(dot.x() > status.right());
        assertEquals(6f, dot.x() - status.right(), 0.01f);
        assertEquals(320f - 12f, dot.right(), 0.01f);
    }

    @Test
    void dialogIsA720x540CardCentredOnTheScreen() {
        CoopUiLayout.Rect card = CoopUiLayout.modal(1920f, 1080f);
        assertEquals(600f, card.x(), 0.01f);
        assertEquals(270f, card.y(), 0.01f);
        assertEquals(720f, card.w(), 0.01f);
        assertEquals(540f, card.h(), 0.01f);

        CoopUiLayout.Rect narrow = CoopUiLayout.modal(1280f, 757f);
        assertEquals(280f, narrow.x(), 0.01f);
        assertTrue(narrow.inside(new CoopUiLayout.Rect(0f, 0f, 1280f, 757f)));
    }

    @Test
    void headerIsTitleThenTheTwoLanguageSegmentsThenTheCloseButton() {
        CoopUiLayout.Rect title = CoopUiLayout.modalTitle();
        CoopUiLayout.Rect ru = CoopUiLayout.modalLang(0);
        CoopUiLayout.Rect en = CoopUiLayout.modalLang(1);
        CoopUiLayout.Rect close = CoopUiLayout.modalClose();

        assertEquals(ru.right(), en.x(), 0.01f);
        assertEquals(en.right() + 8f, close.x(), 0.01f);
        assertEquals(720f - PX, close.right(), 0.01f);
        assertTrue(title.right() < ru.x());
        assertEquals(CoopUiTheme.HEADER_H, close.h(), 0.01f);
        assertTrue(title.y() > CoopUiLayout.modalDivider().y(), "header above its hairline");
        assertTrue(ru.y() > CoopUiLayout.modalDivider().y());
        // Still inside the dialog, on its own header row.
        for (CoopUiLayout.Rect rect : List.of(title, ru, en, close)) {
            assertTrue(rect.inside(new CoopUiLayout.Rect(0f, 0f, 720f, 540f)));
        }
    }

    @Test
    void tabsAreOneSegmentedControlAcrossTheWholeInnerWidth() {
        CoopUiLayout.Rect host = CoopUiLayout.modalTab(0);
        CoopUiLayout.Rect join = CoopUiLayout.modalTab(1);
        assertEquals(PX, host.x(), 0.01f);
        assertEquals(host.right(), join.x(), 0.01f);
        assertEquals(PX + INNER_W, join.right(), 0.01f);
        assertEquals(CoopUiTheme.TAB_H, host.h(), 0.01f);
        assertEquals(host.h(), join.h(), 0.01f);
        assertFalse(host.overlaps(join));
        assertTrue(host.top() < CoopUiLayout.modalDivider().y());
    }

    @Test
    void everyFieldHasItsLabelDirectlyAboveItOnTheSameGrid() {
        List<CoopUiLayout.Row> rows = new ArrayList<>();
        rows.add(CoopUiLayout.row(0, false));
        rows.add(CoopUiLayout.row(1, true));
        rows.add(CoopUiLayout.pairRow(2, 140f, true).left());
        rows.add(CoopUiLayout.pairRow(2, 140f, true).right());
        rows.add(CoopUiLayout.row(3, true));

        for (CoopUiLayout.Row row : rows) {
            assertEquals(CoopUiTheme.FIELD_H, row.field().h(), 0.01f);
            assertEquals(row.field().top() + CoopUiTheme.LABEL_GAP, row.label().y(), 0.01f);
            assertEquals(row.label().x(), row.field().x(), 0.01f);
            assertTrue(row.label().w() >= row.field().w() - 0.01f);
        }
        // Two columns of the port/password pair never touch.
        CoopUiLayout.Pair pair = CoopUiLayout.pairRow(2, 140f, true);
        assertEquals(140f, pair.left().field().w(), 0.01f);
        assertEquals(pair.left().field().right() + 8f, pair.right().field().x(), 0.01f);
        assertFalse(pair.left().field().overlaps(pair.right().field()));
    }

    @Test
    void helperButtonsAreRightAlignedBesideTheirFieldAndNeverOverlapIt() {
        for (int index = 0; index <= 3; index++) {
            CoopUiLayout.Row row = CoopUiLayout.row(index, true);
            assertTrue(row.hasHelper());
            assertEquals(CoopUiTheme.HELP_W, row.helper().w(), 0.01f);
            assertEquals(row.field().right() + 8f, row.helper().x(), 0.01f);
            assertEquals(PX + INNER_W, row.helper().right(), 0.01f);
            assertEquals(row.field().y(), row.helper().y(), 0.01f);
            assertFalse(row.helper().overlaps(row.field()));
        }

        CoopUiLayout.Pair pair = CoopUiLayout.pairRow(2, 140f, true);
        assertEquals(pair.right().field().right() + 8f, pair.right().helper().x(), 0.01f);
        assertEquals(PX + INNER_W, pair.right().helper().right(), 0.01f);
    }

    @Test
    void formRowsNeverOverlapEachOtherOrTheTabsAndStayAboveTheStatusBand() {
        CoopUiLayout.Rect previousLabel = null;
        for (int index = 0; index <= 3; index++) {
            CoopUiLayout.Row row = CoopUiLayout.row(index, true);
            assertTrue(row.label().top() <= CoopUiLayout.modalTab(0).y(), "row " + index + " under the tabs");
            assertTrue(row.field().y() > CoopUiLayout.statusBand().top(), "row " + index + " above the band");
            if (previousLabel != null) {
                assertTrue(row.label().top() < previousLabel.y(), "rows stack top-down");
            }
            previousLabel = row.label();
        }
    }

    @Test
    void legendIsFourSmallGhostButtonsInOneRowUnderTheSeedField() {
        CoopUiLayout.Rect first = CoopUiLayout.legend(0);
        CoopUiLayout.Rect second = CoopUiLayout.legend(1);
        CoopUiLayout.Rect third = CoopUiLayout.legend(2);
        CoopUiLayout.Rect fourth = CoopUiLayout.legend(3);
        assertTrue(second.x() > first.right());
        assertTrue(third.x() > second.right());
        assertTrue(fourth.x() > third.right());
        assertTrue(fourth.right() < PX + INNER_W, "the Guests stepper fits the inner width");
        assertEquals(CoopUiTheme.LEGEND_H, first.h(), 0.01f);
        assertTrue(first.top() < CoopUiLayout.row(3, true).field().y());
        assertTrue(first.y() > CoopUiLayout.statusBand().top());
    }

    @Test
    void theEmptyThirdIsAnInsetStatusBandWithThreeLinesThatFit() {
        CoopUiLayout.Rect band = CoopUiLayout.statusBand();
        assertEquals(PX, band.x(), 0.01f);
        assertEquals(INNER_W, band.w(), 0.01f);
        assertTrue(band.y() > CoopUiLayout.actionPrimary().top(), "band above the action bar");
        assertTrue(band.y() - CoopUiLayout.actionPrimary().top() <= 16f);
        assertEquals(74f, band.h(), 0.01f);

        for (int i = 0; i < 3; i++) {
            CoopUiLayout.Rect line = CoopUiLayout.statusLine(i);
            assertTrue(line.inside(band), "status line " + i + " inside the band: " + line);
            assertTrue(line.h() >= 14f);
            if (i > 0) {
                assertTrue(line.top() < CoopUiLayout.statusLine(i - 1).y());
            }
        }
    }

    @Test
    void theSinglePrimaryActionIs220x44AndOnlyDisableIsRed() {
        CoopUiLayout.Rect primary = CoopUiLayout.actionPrimary();
        assertEquals(220f, primary.w(), 0.01f);
        assertEquals(44f, primary.h(), 0.01f);
        assertEquals(PX, primary.x(), 0.01f);
        assertEquals(20f, primary.y(), 0.01f);

        CoopUiLayout.Rect secondary = CoopUiLayout.actionSecondary();
        CoopUiLayout.Rect danger = CoopUiLayout.actionDanger();
        assertEquals(720f - PX, danger.right(), 0.01f);
        assertEquals(danger.x() - 8f, secondary.right(), 0.01f);
        assertEquals(primary.h(), danger.h(), 0.01f);
        assertTrue(primary.right() < secondary.x(), "primary stands alone on the left");
        assertFalse(secondary.overlaps(danger));
        assertFalse(primary.overlaps(secondary));
    }

    @Test
    void theWholeFormFitsInsideTheCardWithoutHolesOrOverhangs() {
        CoopUiLayout.Rect card = new CoopUiLayout.Rect(0f, 0f, 720f, 540f);
        List<CoopUiLayout.Rect> widgets = new ArrayList<>(List.of(
                CoopUiLayout.modalTitle(), CoopUiLayout.modalLang(0), CoopUiLayout.modalLang(1),
                CoopUiLayout.modalClose(), CoopUiLayout.modalTab(0), CoopUiLayout.modalTab(1),
                CoopUiLayout.statusBand(), CoopUiLayout.actionPrimary(),
                CoopUiLayout.actionSecondary(), CoopUiLayout.actionDanger()));
        for (int i = 0; i < 4; i++) {
            CoopUiLayout.Row row = CoopUiLayout.row(i, true);
            widgets.add(row.label());
            widgets.add(row.field());
            if (row.hasHelper()) {
                widgets.add(row.helper());
            }
            if (i < 4) {
                widgets.add(CoopUiLayout.legend(i));
            }
            widgets.add(CoopUiLayout.statusLine(Math.min(i, 2)));
        }
        for (CoopUiLayout.Rect rect : widgets) {
            assertTrue(rect.inside(card), "inside the dialog: " + rect);
        }
    }

    @Test
    void theThemeKeepsOneOrangeAccentOnTheLaunchersDarkCard() {
        assertEquals(0x11, CoopUiTheme.CARD.getRed());
        assertEquals(0x22, CoopUiTheme.CARD.getGreen());
        assertEquals(0x33, CoopUiTheme.CARD.getBlue());
        assertEquals(0xff, CoopUiTheme.ACCENT.getRed());
        assertEquals(0x9e, CoopUiTheme.ACCENT.getGreen());
        assertEquals(0x2c, CoopUiTheme.ACCENT.getBlue());
        assertEquals(0.88f, CoopUiTheme.CARD_ALPHA, 0.001f);
        assertEquals(0.96f, CoopUiTheme.MODAL_ALPHA, 0.001f);
        assertEquals(6f, CoopUiTheme.DOCK_RADIUS, 0.01f);
        assertEquals(8f, CoopUiTheme.MODAL_RADIUS, 0.01f);
        assertEquals(1f, CoopUiTheme.HAIRLINE, 0.01f);
    }
}

package coop.ui;

import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R13: the co-op panel's model — tabs, rows, geometry, hit testing and keys, with no engine, no GL and
 * no clock. Every assertion here is one of the acceptance criteria: the bottom buttons clear the
 * status rows, the primary is unique per tab, clicks are read in UI units, disabled rows are never
 * chosen, and Esc always closes.
 */
class CoopOverlayModelTest {

    private static final float[][] SCREENS = {
            {1280f, 720f}, {1600f, 900f}, {1920f, 1080f}, {2560f, 1440f}, {3440f, 1440f},
            {1024f, 768f}, {800f, 480f}
    };

    private static CoopOverlayModel openModel() {
        CoopOverlayModel model = new CoopOverlayModel();
        model.open();
        return model;
    }

    // ---- labels --------------------------------------------------------------------------------

    @Test
    void everyTabAndRowHasBothLanguages() {
        CoopOverlayModel model = new CoopOverlayModel();
        for (CoopOverlayModel.Tab tab : CoopOverlayModel.Tab.values()) {
            assertFalse(tab.labelRu().isBlank(), tab + " needs a Russian label");
            assertFalse(tab.labelEn().isBlank(), tab + " needs an English label");
            assertFalse(model.rows(tab).isEmpty(), tab + " must offer at least one row");
            for (CoopOverlayModel.Row row : model.rows(tab)) {
                assertFalse(row.id().isBlank(), tab + " row without an action id");
                assertFalse(row.labelRu().isBlank(), row.id() + " needs a Russian label");
                assertFalse(row.labelEn().isBlank(), row.id() + " needs an English label");
            }
        }
    }

    @Test
    void everyTabHasExactlyOnePrimary() {
        CoopOverlayModel model = new CoopOverlayModel();
        for (CoopOverlayModel.Tab tab : CoopOverlayModel.Tab.values()) {
            int primaries = 0;
            for (CoopOverlayModel.Row row : model.rows(tab)) {
                if (row.primary()) {
                    primaries++;
                }
            }
            assertEquals(1, primaries, tab + " must have exactly one orange primary");
            assertNotNull(model.primaryRow(tab), tab + " must expose its primary row");
            assertFalse(model.primaryRow(tab).primary() && !model.primaryRow(tab).enabled(),
                    "the default primary must be usable");
        }
    }

    // ---- geometry ------------------------------------------------------------------------------

    @Test
    void thePanelIsAnchoredToTheTopAndClearsTheStatusRowsAtEveryResolution() {
        for (float[] screen : SCREENS) {
            CoopOverlayModel.Layout layout = CoopOverlayModel.layoutFor(screen[0], screen[1]);
            String at = " at " + screen[0] + "x" + screen[1];
            // R13 live test: the panel used to sit on the bottom edge and covered the fleet status
            // rows and the PING button. It is anchored to the top now, and its lower edge stays
            // clear of the status strip (which starts at y = 60 and grows up).
            assertTrue(layout.panel().y() >= CoopOverlayModel.STATUS_ROWS_Y + 0.01f,
                    "panel bottom " + layout.panel().y() + " reaches the status rows" + at);
            assertTrue(layout.panel().top() <= screen[1] + 0.01f, "panel must stay on screen" + at);
            assertTrue(layout.panel().top() >= screen[1] * 0.5f,
                    "the panel belongs in the upper half" + at);
            assertTrue(layout.primary().y() >= 0f, "the primary must stay on screen" + at);
        }
    }

    @Test
    void thePanelFitsTheScreenAndItsControlsDoNotOverlap() {
        for (float[] screen : SCREENS) {
            CoopOverlayModel.Layout layout = CoopOverlayModel.layoutFor(screen[0], screen[1]);
            String at = " at " + screen[0] + "x" + screen[1];

            assertTrue(layout.panel().x() >= 0f && layout.panel().right() <= screen[0] + 0.01f,
                    "panel crosses the screen edge" + at);
            assertTrue(layout.panel().top() <= screen[1] + 0.01f, "panel is taller than the screen" + at);

            for (CoopOverlayModel.Rect tab : layout.tabs()) {
                assertTrue(tab.inside(layout.panel()), "tab outside the panel" + at);
            }
            for (int i = 0; i < layout.tabs().size(); i++) {
                for (int j = i + 1; j < layout.tabs().size(); j++) {
                    assertFalse(layout.tabs().get(i).overlaps(layout.tabs().get(j)),
                            "tabs " + i + " and " + j + " overlap" + at);
                }
            }
            for (int i = 0; i < layout.rowSlots().size(); i++) {
                CoopOverlayModel.Rect row = layout.rowSlots().get(i);
                assertTrue(row.inside(layout.panel()), "row " + i + " outside the panel" + at);
                assertFalse(row.overlaps(layout.primary()), "row " + i + " sits on the primary" + at);
                assertFalse(row.overlaps(layout.hint()), "row " + i + " sits on the footer hint" + at);
                for (int j = i + 1; j < layout.rowSlots().size(); j++) {
                    assertFalse(row.overlaps(layout.rowSlots().get(j)),
                            "rows " + i + " and " + j + " overlap" + at);
                }
            }
            assertTrue(layout.primary().inside(layout.panel()), "primary outside the panel" + at);
            assertTrue(layout.primary().right() <= layout.hint().x() + 0.01f,
                    "the hint must sit to the right of the primary" + at);
            assertTrue(layout.close().inside(layout.panel()), "close box outside the panel" + at);
            assertTrue(layout.title().right() <= layout.close().x() + 0.01f,
                    "the title must not run under the close box" + at);
        }
    }

    @Test
    void theRowStripSitsBelowTheTabsAndAboveTheFooter() {
        CoopOverlayModel.Layout layout = CoopOverlayModel.layoutFor(1920f, 1080f);
        CoopOverlayModel.Rect lastRow = layout.rowSlots().get(layout.rowSlots().size() - 1);

        assertTrue(lastRow.y() >= layout.primary().top(), "rows must clear the footer");
        assertTrue(layout.rowSlots().get(0).top() <= layout.tabs().get(0).y() + 0.01f,
                "the first row must clear the tab strip");
        assertEquals(CoopOverlayModel.MAX_LIST_ROWS, layout.visibleListRows(),
                "1080 px is tall enough for every slot");
    }

    @Test
    void aShortScreenDropsRowSlotsButNeverTheFooter() {
        CoopOverlayModel.Layout layout = CoopOverlayModel.layoutFor(640f, 400f);

        assertTrue(layout.visibleListRows() < CoopOverlayModel.MAX_LIST_ROWS,
                "a 400 px screen cannot hold seven rows");
        assertTrue(layout.visibleListRows() > 0, "but it must hold some");
        // The panel is top-anchored since R13, so the footer rides inside it - what must never
        // happen is the panel (footer included) reaching down into the campaign status strip.
        assertTrue(layout.primary().y() >= CoopOverlayModel.STATUS_ROWS_Y, "");
        assertTrue(layout.primary().top() <= layout.panel().top(),
                "the footer stays inside the panel");
        assertTrue(layout.panel().y() >= CoopOverlayModel.STATUS_ROWS_Y - 0.01f,
                "shrinking never pushes the panel into the status strip");
    }

    // ---- hit testing ---------------------------------------------------------------------------

    @Test
    void everyTabRectHitsItsOwnTab() {
        CoopOverlayModel model = openModel();
        model.layout(1920f, 1080f);
        CoopOverlayModel.Layout layout = model.layout();

        for (int i = 0; i < layout.tabs().size(); i++) {
            CoopOverlayModel.Rect rect = layout.tabs().get(i);
            CoopOverlayModel.Hit hit = model.hitTest(rect.x() + rect.w() / 2f, rect.y() + rect.h() / 2f);
            assertEquals(CoopOverlayModel.HitKind.TAB, hit.kind());
            assertEquals(CoopOverlayModel.Tab.values()[i], hit.tab());
        }
    }

    @Test
    void aRowRectHitsTheRowDrawnThere() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.TRADE);
        model.layout(1920f, 1080f);
        CoopOverlayModel.Layout layout = model.layout();
        List<CoopOverlayModel.Row> rows = model.visibleListRows(CoopOverlayModel.Tab.TRADE);

        for (int i = 0; i < rows.size(); i++) {
            CoopOverlayModel.Rect rect = layout.slot(i);
            CoopOverlayModel.Hit hit = model.hitTest(rect.x() + rect.w() / 2f, rect.y() + rect.h() / 2f);
            assertEquals(CoopOverlayModel.HitKind.ROW, hit.kind());
            assertEquals(rows.get(i).id(), hit.rowId());
        }
    }

    @Test
    void theFooterButtonIsThePrimariesOwnHit() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.MARK);
        model.layout(1920f, 1080f);
        CoopOverlayModel.Rect primary = model.layout().primary();

        CoopOverlayModel.Hit hit = model.hitTest(primary.x() + 4f, primary.y() + 4f);
        assertEquals(CoopOverlayModel.HitKind.PRIMARY, hit.kind());
        assertEquals("mark.partner", hit.rowId());
    }

    @Test
    void theCloseBoxIsItsOwnTarget() {
        CoopOverlayModel model = openModel();
        model.layout(1920f, 1080f);
        CoopOverlayModel.Rect close = model.layout().close();

        assertTrue(model.clickAt(close.x() + close.w() / 2f, close.y() + close.h() / 2f));
        assertFalse(model.isOpen(), "the close box must close the panel");
    }

    @Test
    void hitTestingTakesUiUnitsAndNeverScalesThemAgain() {
        // The PING button's dead click came from dividing an already-UI-space reading by the screen
        // scale a second time. The model must therefore answer for the point as drawn, and must NOT
        // answer for the same point in pixels.
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.TRADE);
        model.layout(1920f, 1080f);
        CoopOverlayModel.Rect slot = model.layout().slot(0);
        float uiX = slot.right() - 8f;
        float uiY = slot.y() + slot.h() / 2f;

        CoopOverlayModel.Hit asDrawn = model.hitTest(uiX, uiY);
        assertEquals(CoopOverlayModel.HitKind.ROW, asDrawn.kind(), "the point as drawn is the row");

        // A 3840x2160 window at screenScaleMult 2 draws the UI at 1920x1080: the same click reads
        // 2544, 656 in pixels.
        CoopUiScale.Surface surface = CoopUiScale.Surface.of(1920f, 1080f, 2f);
        float pixelX = uiX * 2f;
        float pixelY = uiY * 2f;
        assertEquals(CoopOverlayModel.HitKind.NONE, model.hitTest(pixelX, pixelY).kind(),
                "pixels are not UI units: the model must not expect scaled input");

        // And the one legal conversion — raw reading -> UI units — lands back on the row.
        float[] backToUi = CoopUiScale.toUi(surface, pixelX, pixelY);
        assertEquals(CoopOverlayModel.HitKind.ROW, model.hitTest(backToUi[0], backToUi[1]).kind(),
                "CoopUiScale.toUi is the only scaling on the path");
    }

    @Test
    void aClickBesideThePanelIsNotThePanelsAndIsLeftToTheWorld() {
        CoopOverlayModel model = openModel();
        model.layout(1920f, 1080f);

        assertFalse(model.clickAt(20f, 20f), "a click on the map must reach the map");
        assertFalse(model.clickAt(1900f, 1000f), "top-right is the HUD's corner, not this panel's");
        assertTrue(model.isOpen(), "a click outside must not close the panel");
        assertNull(model.pollAction());
    }

    @Test
    void aClickOnThePanelsEmptySpaceIsSwallowedAndFiresNothing() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.PARTNER);
        model.layout(1920f, 1080f);
        CoopOverlayModel.Rect panel = model.layout().panel();
        // Left of the primary button, inside the panel: panel body, no control.
        float px = panel.x() + 4f;
        float py = panel.y() + 4f;

        assertEquals(CoopOverlayModel.HitKind.PANEL, model.hitTest(px, py).kind());
        assertTrue(model.clickAt(px, py), "the panel body swallows the click so the map never sees it");
        assertNull(model.pollAction(), "but it must not fire an action");
    }

    @Test
    void aDisabledRowIsNeverChosenOrFired() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.PLAYERS);
        model.layout(1920f, 1080f);
        List<CoopOverlayModel.Row> rows = model.visibleListRows(CoopOverlayModel.Tab.PLAYERS);
        int kickIndex = -1;
        for (int i = 0; i < rows.size(); i++) {
            if ("players.kick".equals(rows.get(i).id())) {
                kickIndex = i;
            }
        }
        assertTrue(kickIndex >= 0, "the default rows must include the host-only row");
        assertFalse(rows.get(kickIndex).enabled());

        String before = model.selectedActionId();
        CoopOverlayModel.Rect kick = model.layout().slot(kickIndex);
        assertTrue(model.clickAt(kick.x() + kick.w() / 2f, kick.y() + kick.h() / 2f),
                "the click is still the panel's");
        assertNull(model.pollAction(), "a disabled row must not fire");
        assertEquals(before, model.selectedActionId(), "and must not steal the highlight");
    }

    // ---- selection and keys --------------------------------------------------------------------

    @Test
    void arrowsMoveTheHighlightAndStepOverDisabledRows() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.PLAYERS);
        assertEquals("players.roster", model.selectedActionId());

        model.handleKey(CoopOverlayModel.KEY_DOWN);
        assertEquals("players.follow", model.selectedActionId());
        model.handleKey(CoopOverlayModel.KEY_DOWN);
        assertEquals("players.invite", model.selectedActionId(), "the disabled kick row is stepped over");
        model.handleKey(CoopOverlayModel.KEY_DOWN);
        assertEquals("players.roster", model.selectedActionId(), "and the list wraps");
        model.handleKey(CoopOverlayModel.KEY_UP);
        assertEquals("players.invite", model.selectedActionId(), "up from the first row wraps backwards");
    }

    @Test
    void enterFiresTheHighlightExactlyOnce() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.TRADE);
        assertEquals("trade.open", model.selectedActionId());

        assertTrue(model.handleKey(CoopOverlayModel.KEY_ENTER));
        assertEquals("trade.open", model.pollAction());
        assertNull(model.pollAction(), "one press is one action, not a stream");
    }

    @Test
    void enterOnThePrimaryFiresTheTabsMainAction() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.MARK);
        model.moveSelection(CoopOverlayModel.MAX_LIST_ROWS); // walks to the last item, the primary

        assertEquals("mark.partner", model.selectedActionId());
        model.handleKey(CoopOverlayModel.KEY_ENTER);
        assertEquals("mark.partner", model.pollAction());
    }

    @Test
    void escapeAlwaysClosesAndAlwaysBelongsToThePanel() {
        CoopOverlayModel model = openModel();
        assertTrue(model.handleKey(CoopOverlayModel.KEY_ESCAPE));
        assertFalse(model.isOpen());

        // Even a tab with no rows at all: the spectator window's lesson.
        model.setRows(CoopOverlayModel.Tab.PARTNER, List.of());
        model.open();
        assertTrue(model.handleKey(CoopOverlayModel.KEY_ESCAPE));
        assertFalse(model.isOpen());
    }

    @Test
    void aClosedPanelConsumesNothingAndGivesControlBack() {
        CoopOverlayModel model = new CoopOverlayModel();
        assertFalse(model.isOpen());

        assertFalse(model.handleKey(CoopOverlayModel.KEY_DOWN), "arrows must reach the fleet again");
        assertFalse(model.handleKey(CoopOverlayModel.KEY_ESCAPE), "Esc belongs to the game when closed");
        assertFalse(model.handleKey(Keyboard.KEY_W), "and so does everything else");
        assertFalse(model.clickAt(960f, 200f), "no clicks are the panel's while it is closed");
        assertTrue(model.toggle());
        assertTrue(model.isOpen());
    }

    @Test
    void closingDropsAnActionNobodyPolled() {
        CoopOverlayModel model = openModel();
        model.handleKey(CoopOverlayModel.KEY_ENTER);
        model.close();

        assertNull(model.pollAction(), "a stale action must not fire after the panel is gone");
    }

    @Test
    void tabsSwitchByKeyAndByClick() {
        CoopOverlayModel model = openModel();

        assertTrue(model.handleKey(CoopOverlayModel.KEY_RIGHT));
        assertEquals(CoopOverlayModel.Tab.TRADE, model.activeTab());
        assertTrue(model.handleKey(CoopOverlayModel.KEY_LEFT));
        assertEquals(CoopOverlayModel.Tab.PARTNER, model.activeTab());
        assertTrue(model.handleKey(CoopOverlayModel.KEY_TAB));
        assertEquals(CoopOverlayModel.Tab.TRADE, model.activeTab());
        assertTrue(model.handleKey(Keyboard.KEY_5));
        assertEquals(CoopOverlayModel.Tab.MARK, model.activeTab());
        assertTrue(model.handleKey(Keyboard.KEY_1));
        assertEquals(CoopOverlayModel.Tab.PARTNER, model.activeTab());

        model.layout(1920f, 1080f);
        CoopOverlayModel.Rect tab = model.layout().tabs().get(2);
        assertTrue(model.clickAt(tab.x() + tab.w() / 2f, tab.y() + tab.h() / 2f));
        assertEquals(CoopOverlayModel.Tab.PLAYERS, model.activeTab());
    }

    @Test
    void theModelCanSayWhichKeysItWouldClaimWithoutPressingThem() {
        CoopOverlayModel model = new CoopOverlayModel();
        assertFalse(model.claimsKey(CoopOverlayModel.KEY_ESCAPE),
                "closed: no key belongs to the panel");

        model.open();
        for (int key : new int[]{CoopOverlayModel.KEY_ESCAPE, CoopOverlayModel.KEY_UP,
                CoopOverlayModel.KEY_DOWN, CoopOverlayModel.KEY_LEFT, CoopOverlayModel.KEY_RIGHT,
                CoopOverlayModel.KEY_TAB, CoopOverlayModel.KEY_ENTER, Keyboard.KEY_3}) {
            assertTrue(model.claimsKey(key), "key " + key + " is the panel's while it is open");
            assertTrue(model.handleKey(key), "and handleKey must agree with claimsKey for " + key);
            model.open();
        }
        assertFalse(model.claimsKey(Keyboard.KEY_W), "movement stays the fleet's");
        assertFalse(model.claimsKey(CoopOverlayHud.TOGGLE_KEY),
                "the toggle belongs to the HUD listener, not to the model");
    }

    @Test
    void keysThePanelDoesNotOwnAreLeftAlone() {
        CoopOverlayModel model = openModel();

        assertFalse(model.handleKey(Keyboard.KEY_W), "movement is the fleet's, even with the panel up");
        assertFalse(model.handleKey(Keyboard.KEY_SPACE), "and so is fast-forward");
        assertTrue(model.isOpen(), "an unclaimed key must not close the panel");
    }

    // ---- live rows -----------------------------------------------------------------------------

    @Test
    void severalPrimariesAreNormalisedToOne() {
        CoopOverlayModel model = openModel();
        model.setRows(CoopOverlayModel.Tab.TRADE, List.of(
                new CoopOverlayModel.Row("a", "А", "A", true, true, ""),
                new CoopOverlayModel.Row("b", "Б", "B", true, true, "")));

        assertEquals(1, model.rows(CoopOverlayModel.Tab.TRADE).stream()
                .filter(CoopOverlayModel.Row::primary).count(), "only the first keeps the accent");
        assertEquals("a", model.primaryRow(CoopOverlayModel.Tab.TRADE).id());
        assertEquals(List.of("b"), model.listRows(CoopOverlayModel.Tab.TRADE).stream()
                .map(CoopOverlayModel.Row::id).toList());
    }

    @Test
    void thePanelNeverCoversThePingButton() {
        // Both are click targets on the bottom edge: the panel is centred and the PING button is in
        // the bottom-right corner. A wider panel must not grow under it.
        for (float[] screen : SCREENS) {
            CoopOverlayModel.Layout layout = CoopOverlayModel.layoutFor(screen[0], screen[1]);
            CoopOverlayModel.Rect ping = new CoopOverlayModel.Rect(
                    CoopPingButton.rectFor(screen[0], 64f, 15f).x(),
                    CoopPingButton.rectFor(screen[0], 64f, 15f).y(),
                    CoopPingButton.rectFor(screen[0], 64f, 15f).w(),
                    CoopPingButton.rectFor(screen[0], 64f, 15f).h());

            assertFalse(layout.panel().overlaps(ping),
                    "panel " + layout.panel() + " covers the PING button " + ping
                            + " at " + screen[0] + "x" + screen[1]);
        }
    }

    @Test
    void thePanelHugsTheActiveTabsRowsInsteadOfReservingEverySlot() {
        CoopOverlayModel model = openModel();
        model.layout(1920f, 1080f);
        float defaultBottom = model.layout().panel().y();

        assertEquals(model.listRows(CoopOverlayModel.Tab.PARTNER).size(),
                model.layout().visibleListRows(),
                "an empty slot is a rectangle of nothing: the panel is only as tall as its rows");

        List<CoopOverlayModel.Row> longer = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            longer.add(new CoopOverlayModel.Row("players.p" + i, "Игрок " + i, "Player " + i,
                    true, false, ""));
        }
        longer.add(new CoopOverlayModel.Row("players.invite", "Пригласить", "Invite", true, true, ""));
        model.setRows(CoopOverlayModel.Tab.PARTNER, longer);

        assertEquals(5, model.layout().visibleListRows(), "a live list grows the panel");
        // Anchored to the top: the panel grows DOWNWARD, so its bottom edge is what moves.
        assertTrue(model.layout().panel().y() < defaultBottom,
                "and the panel gets taller, not denser");
        assertTrue(model.layout().panel().y() >= CoopOverlayModel.STATUS_ROWS_Y + 0.01f,
                "growth stops above the status strip, never inside it");
    }

    @Test
    void aLiveRowFeedIsCappedAtTheVisibleSlots() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.PLAYERS);
        model.layout(1920f, 1080f);
        List<CoopOverlayModel.Row> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            many.add(new CoopOverlayModel.Row("players.p" + i, "Игрок " + i, "Player " + i, true, false, ""));
        }
        many.add(new CoopOverlayModel.Row("players.invite", "Пригласить", "Invite", true, true, ""));
        model.setRows(CoopOverlayModel.Tab.PLAYERS, many);

        List<CoopOverlayModel.Row> visible = model.visibleListRows(CoopOverlayModel.Tab.PLAYERS);
        assertEquals(CoopOverlayModel.MAX_LIST_ROWS, visible.size(), "only the slots are drawn");
        assertEquals("players.p0", visible.get(0).id());
        assertEquals("players.invite", model.primaryRow(CoopOverlayModel.Tab.PLAYERS).id());

        CoopOverlayModel.Rect first = model.layout().slot(0);
        assertEquals("players.p0",
                model.hitTest(first.x() + 2f, first.y() + 2f).rowId(),
                "and only the drawn rows are clickable");
    }

    @Test
    void feedingRowsReSeedsTheHighlightForThatTab() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.PLAYERS);
        model.setRows(CoopOverlayModel.Tab.PLAYERS, List.of(
                new CoopOverlayModel.Row("players.host", "Хост", "Host", false, false, ""),
                new CoopOverlayModel.Row("players.guest", "Гость", "Guest", true, false, ""),
                new CoopOverlayModel.Row("players.invite", "Пригласить", "Invite", true, true, "")));

        assertEquals("players.guest", model.selectedActionId(),
                "the highlight lands on the first enabled row of the new list, not a stale index");
    }

    @Test
    void thePanelOpensOnThePartnerTabWithAHighlight() {
        CoopOverlayModel model = new CoopOverlayModel();
        assertEquals(CoopOverlayModel.Tab.PARTNER, model.activeTab());
        model.open();

        assertTrue(model.isOpen());
        assertNotNull(model.selectedRow());
        assertNotNull(model.selectedActionId());
    }

    @Test
    void theModelRemembersTheHighlightPerTab() {
        CoopOverlayModel model = openModel();
        model.setActiveTab(CoopOverlayModel.Tab.TRADE);
        model.moveSelection(1);
        String tradeSelection = model.selectedActionId();

        model.setActiveTab(CoopOverlayModel.Tab.PARTNER);
        model.setActiveTab(CoopOverlayModel.Tab.TRADE);

        assertEquals(tradeSelection, model.selectedActionId(),
                "switching tabs must not reset where the player was");
        assertEquals(CoopOverlayModel.Tab.TRADE, model.activeTab());
    }
}

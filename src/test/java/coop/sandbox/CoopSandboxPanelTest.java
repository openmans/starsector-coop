package coop.sandbox;

import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** R11: the in-combat panel's keyboard and mouse contract. */
class CoopSandboxPanelTest {

    private static CoopSandboxHull hull(String id, String name, CoopSandboxHull.Size size) {
        return new CoopSandboxHull(id, name, "", size, "hegemony", 10, java.util.Set.of(),
                false, false, false, false, false, 2);
    }

    private static CoopSandboxPanel.View view() {
        List<CoopSandboxHull> hulls = List.of(
                hull("wolf", "Wolf", CoopSandboxHull.Size.FRIGATE),
                hull("onslaught", "Onslaught", CoopSandboxHull.Size.CAPITAL_SHIP));
        List<CoopSandboxVariants.Choice> variants = CoopSandboxVariants.build("wolf",
                List.of("wolf_Standard"), List.of(), "wolf_empty");
        List<CoopSandboxShip> ships = List.of(
                new CoopSandboxShip(1L, 11, "wolf", "wolf_Standard", "Wolf #1", 0, true, "",
                        "host", 1_000L),
                new CoopSandboxShip(2L, 12, "hound", "", "Hound", 1, false, "", "guest", 2_000L));
        List<CoopSandboxPanel.SlotRow> slots = List.of(
                new CoopSandboxPanel.SlotRow("WS1", "WS1 (small ballistic)", "autocannon",
                        "Autocannon"),
                new CoopSandboxPanel.SlotRow("WS2", "WS2 (medium energy)", "", ""));
        List<CoopSandboxPanel.WeaponRow> weapons = List.of(
                new CoopSandboxPanel.WeaponRow("autocannon", "Autocannon (5 OP)", true),
                new CoopSandboxPanel.WeaponRow("heavymortar", "Heavy Mortar (10 OP)", false));
        List<CoopSandboxPanel.ModRow> mods = List.of(
                new CoopSandboxPanel.ModRow("heavyauth", "Heavy Armor", false),
                new CoopSandboxPanel.ModRow("armoredmount", "Armored Mount", true));
        return new CoopSandboxPanel.View(hulls, hulls.get(0), variants, "wolf_Standard", ships,
                ships.get(0), List.of("hegemony", "pirates"), slots, weapons, mods, 4, 6,
                "ready");
    }

    private static CoopSandboxPanel.Row row(CoopSandboxPanel panel, String needle) {
        for (CoopSandboxPanel.Row row : panel.rows()) {
            if (row.label().contains(needle)) {
                return row;
            }
        }
        return null;
    }

    private static void click(CoopSandboxPanel panel, CoopSandboxPanel.Row row) {
        assertNotNull(row, "row not found");
        panel.onClick(row.rect().x() + 4f, row.rect().y() + 4f, view());
    }

    @Test
    void thePanelIsClosedUntilOpenedAndLaysOutInsideTheScreen() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        assertFalse(panel.isOpen());
        panel.open();
        assertTrue(panel.isOpen());
        List<CoopSandboxPanel.Row> rows = panel.layout(view(), 1280f, 720f);
        assertFalse(rows.isEmpty());
        CoopSandboxPanel.Rect rect = panel.panelRect();
        assertTrue(rect.x() >= 0f && rect.y() >= 0f);
        assertTrue(rect.x() + rect.w() <= 1280f);
        assertTrue(rect.y() + rect.h() <= 720f);
        assertTrue(panel.contains(rect.x() + 5f, rect.y() + 5f));
        assertFalse(panel.contains(1f, 1f));
    }

    @Test
    void navigationSkipsHeadersAndStopsAtTheEnds() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        assertEquals(1, panel.rowIndex());
        panel.onKey(Keyboard.KEY_UP, '\0', view());
        assertEquals(1, panel.rowIndex());
        panel.onKey(Keyboard.KEY_DOWN, '\0', view());
        assertEquals(2, panel.rowIndex());
        panel.onKey(Keyboard.KEY_HOME, '\0', view());
        assertEquals(1, panel.rowIndex());
    }

    @Test
    void enterOnTheSizeRowCyclesTheSizeFilter() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        panel.onKey(Keyboard.KEY_RETURN, '\0', view());
        assertEquals(CoopSandboxHull.Size.FIGHTER, panel.size());
        panel.layout(view(), 1280f, 720f);
        panel.onKey(Keyboard.KEY_RETURN, '\0', view());
        assertEquals(CoopSandboxHull.Size.FRIGATE, panel.size());
    }

    @Test
    void typingFiltersTheHullListAndBackspaceUndoesIt() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        panel.onKey(0, 'w', view());
        panel.onKey(0, 'o', view());
        assertEquals("wo", panel.search());
        panel.onKey(Keyboard.KEY_BACK, '\0', view());
        assertEquals("w", panel.search());
    }

    @Test
    void clickingAHullSelectsItAndTheSpawnRowAsksForASpawn() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row hullRow = row(panel, "Onslaught");
        assertNotNull(hullRow);
        click(panel, hullRow);
        assertEquals(1, panel.hullIndex());
        panel.layout(viewAfterSelect(1), 1280f, 720f);
        CoopSandboxPanel.Row spawnRow = row(panel, "Spawn the selected hull");
        assertNotNull(spawnRow);
        CoopSandboxPanel.Action spawn = panel.onClick(spawnRow.rect().x() + 4f,
                spawnRow.rect().y() + 4f, viewAfterSelect(1));
        assertEquals(CoopSandboxPanel.Act.SPAWN, spawn.act());
    }

    /** A view whose hull is the one just selected, so the spawn row exists on the same frame. */
    private static CoopSandboxPanel.View viewAfterSelect(int hullIndex) {
        CoopSandboxPanel.View base = view();
        return new CoopSandboxPanel.View(base.hulls(), base.hulls().get(hullIndex),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status());
    }

    @Test
    void theVariantRowSelectsAVariantAndRightCyclesIt() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row variant = row(panel, "Empty hull");
        assertNotNull(variant);
        click(panel, variant);
        assertEquals(1, panel.variantIndex());
        panel.onKey(Keyboard.KEY_RIGHT, '\0', view());
        assertEquals(0, panel.variantIndex());
    }

    @Test
    void tabCyclesTheFourTabsAndEscapeCloses() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        panel.onKey(Keyboard.KEY_TAB, '\0', view());
        assertEquals(CoopSandboxPanel.Tab.SHIPS, panel.tab());
        panel.onKey(Keyboard.KEY_TAB, '\0', view());
        assertEquals(CoopSandboxPanel.Tab.FIT, panel.tab());
        panel.onKey(Keyboard.KEY_TAB, '\0', view());
        assertEquals(CoopSandboxPanel.Tab.SCENE, panel.tab());
        panel.onKey(Keyboard.KEY_TAB, '\0', view());
        assertEquals(CoopSandboxPanel.Tab.SPAWN, panel.tab());
        CoopSandboxPanel.Action closed = panel.onKey(Keyboard.KEY_ESCAPE, '\0', view());
        assertEquals(CoopSandboxPanel.Act.CLOSE, closed.act());
        assertFalse(panel.isOpen());
    }

    @Test
    void theShipTabSelectsAShipAndAsksForItsFit() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setTab(CoopSandboxPanel.Tab.SHIPS);
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row hound = row(panel, "Hound");
        assertNotNull(hound);
        click(panel, hound);
        assertEquals(2L, panel.shipId());
        CoopSandboxPanel.Action action = findAndClick(panel, view(), "Refit this ship");
        assertEquals(CoopSandboxPanel.Act.OPEN_FIT, action.act());
        assertEquals(2L, action.shipId());
    }

    @Test
    void theSeatActionIsOfferedForAFriendlyHullAndRefusedForAnEnemyOne() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setTab(CoopSandboxPanel.Tab.SHIPS);
        panel.beginFit(new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "", "host",
                1_000L), CoopSandboxFit.empty());
        panel.setTab(CoopSandboxPanel.Tab.SHIPS);
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row wolf = row(panel, "Wolf #1");
        click(panel, wolf);
        panel.layout(view(), 1280f, 720f);
        assertNotNull(row(panel, "Take this ship"));
        // The Hound is the enemy hull; selecting it must not offer a seat.
        CoopSandboxPanel.Row hound = row(panel, "Hound");
        click(panel, hound);
        panel.layout(view(), 1280f, 720f);
        assertNullRow(panel, "Take this ship");
        assertNotNull(row(panel, "turn it ally"));
    }

    private static void assertNullRow(CoopSandboxPanel panel, String needle) {
        for (CoopSandboxPanel.Row row : panel.rows()) {
            assertFalse(row.label().contains(needle), "unexpected row: " + row.label());
        }
    }

    @Test
    void theFitScreenLoadsASlotAndAssignsThePickedWeapon() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon")
                .withVents(4).withCaps(6));
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row slot = row(panel, "WS2");
        assertNotNull(slot);
        click(panel, slot);
        assertEquals(CoopSandboxPanel.Screen.WEAPONS, panel.screen());
        assertEquals("WS2", panel.pickSlot());
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row weapon = row(panel, "Heavy Mortar");
        assertNotNull(weapon);
        click(panel, weapon);
        assertEquals(CoopSandboxPanel.Screen.LIST, panel.screen());
        assertEquals("heavymortar", panel.draftFit().weaponOf("WS2"));
    }

    @Test
    void theWeaponsScreenCyclesTheSlotsGroupTypeAndAutofire() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon"));
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row slot = row(panel, "WS1");
        assertNotNull(slot);
        click(panel, slot);
        assertEquals(CoopSandboxPanel.Screen.WEAPONS, panel.screen());

        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row groupRow = row(panel, "[Group:");
        assertNotNull(groupRow);
        click(panel, groupRow);
        assertEquals(2, panel.draftFit().groupNumberOf("WS1"));

        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row typeRow = row(panel, "[Type:");
        assertNotNull(typeRow);
        click(panel, typeRow);
        assertEquals(CoopSandboxFit.Group.ALTERNATING, panel.draftFit().groupOf("WS1").type());

        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row autofireRow = row(panel, "[Autofire:");
        assertNotNull(autofireRow);
        click(panel, autofireRow);
        assertFalse(panel.draftFit().groupOf("WS1").autofire());
    }

    @Test
    void theSlotRowShowsTheGroupItFiresIn() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon")
                .withGroup("WS1", 3, CoopSandboxFit.Group.ALTERNATING, false));
        CoopSandboxPanel.View base = view();
        List<CoopSandboxPanel.SlotRow> slots = List.of(
                new CoopSandboxPanel.SlotRow("WS1", "WS1 (small ballistic)", "autocannon",
                        "Autocannon", 3, CoopSandboxFit.Group.ALTERNATING, false));
        CoopSandboxPanel.View grouped = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                slots, base.weapons(), base.mods(), base.vents(), base.caps(), base.status());
        panel.layout(grouped, 1280f, 720f);
        CoopSandboxPanel.Row slot = row(panel, "WS1 (small ballistic)");
        assertNotNull(slot);
        assertTrue(slot.label().contains("[G3 ALT noAF]"), slot.label());
    }

    @Test
    void aFitOverOpIsShownInRedAndCannotBeApplied() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon"));
        CoopSandboxPanel.View base = view();
        CoopSandboxPanel.View over = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status(), List.of(), List.of(), CoopSandboxOpBudget.of(72, 60));
        panel.layout(over, 1280f, 720f);
        CoopSandboxPanel.Row warning = row(panel, "over by 12");
        assertNotNull(warning);
        assertTrue(warning.warning());
        assertEquals(new java.awt.Color(122, 30, 30, 235),
                CoopSandboxPanel.rowFill(warning));
        CoopSandboxPanel.Row blocked = row(panel, "over OP by 12");
        assertNotNull(blocked);
        assertFalse(blocked.enabled());
    }

    @Test
    void aFitWithinBudgetKeepsTheApplyRow() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon"));
        CoopSandboxPanel.View base = view();
        CoopSandboxPanel.View under = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status(), List.of(), List.of(), CoopSandboxOpBudget.of(42, 60));
        panel.layout(under, 1280f, 720f);
        CoopSandboxPanel.Row apply = row(panel, "Apply this fit");
        assertNotNull(apply);
        assertTrue(apply.enabled());
        CoopSandboxPanel.Row label = row(panel, "OP 42/60");
        assertNotNull(label);
        assertFalse(label.warning());
    }

    @Test
    void anInstalledHullmodCanBeBuiltInAndTakenBackWithTheSModRow() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withHullMod("heavyauth", true));
        CoopSandboxPanel.View base = view();
        List<CoopSandboxPanel.ModRow> mods = List.of(
                new CoopSandboxPanel.ModRow("heavyauth", "Heavy Armor", true, false, true));
        CoopSandboxPanel.View withSMod = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), mods, base.vents(), base.caps(), base.status());
        panel.layout(withSMod, 1280f, 720f);
        CoopSandboxPanel.Row sRow = row(panel, "S: Heavy Armor");
        assertNotNull(sRow);
        panel.onClick(sRow.rect().x() + 4f, sRow.rect().y() + 4f, withSMod);
        assertTrue(panel.draftFit().hasSMod("heavyauth"));
        panel.layout(withSMod, 1280f, 720f);
        CoopSandboxPanel.Row back = row(panel, "S: Heavy Armor");
        assertNotNull(back);
        panel.onClick(back.rect().x() + 4f, back.rect().y() + 4f, withSMod);
        assertFalse(panel.draftFit().hasSMod("heavyauth"));
    }

    @Test
    void aLaunchBayOpensItsWingPickerAndThePickLandsInTheDraft() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "condor", "", "Condor", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty());
        CoopSandboxPanel.View base = view();
        List<CoopSandboxPanel.BayRow> bays = List.of(
                new CoopSandboxPanel.BayRow("WS 010", "WS 010 [medium bay]", "", ""),
                new CoopSandboxPanel.BayRow("WS 011", "WS 011 [medium bay]", "talon", "Talon"));
        List<CoopSandboxPanel.WingRow> wings = List.of(
                new CoopSandboxPanel.WingRow("talon", "Talon (fighter)"),
                new CoopSandboxPanel.WingRow("broadsword", "Broadsword (bomber)"));
        CoopSandboxPanel.View wingView = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status(), bays, wings);

        panel.layout(wingView, 1280f, 720f);
        CoopSandboxPanel.Row bay = row(panel, "WS 010");
        assertNotNull(bay);
        panel.onClick(bay.rect().x() + 4f, bay.rect().y() + 4f, wingView);
        assertEquals(CoopSandboxPanel.Screen.WINGS, panel.screen());
        assertEquals("WS 010", panel.pickBay());

        panel.layout(wingView, 1280f, 720f);
        CoopSandboxPanel.Row pick = row(panel, "Broadsword");
        assertNotNull(pick);
        panel.onClick(pick.rect().x() + 4f, pick.rect().y() + 4f, wingView);
        assertEquals(CoopSandboxPanel.Screen.LIST, panel.screen());
        assertEquals("broadsword", panel.draftFit().wingOf("WS 010"));
    }

    @Test
    void theWingPickerCanClearABay() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "condor", "", "Condor", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWing("WS 010", "talon"));
        CoopSandboxPanel.View base = view();
        List<CoopSandboxPanel.BayRow> bays = List.of(
                new CoopSandboxPanel.BayRow("WS 010", "WS 010 [medium bay]", "talon", "Talon"));
        CoopSandboxPanel.View wingView = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status(), bays, List.of());
        panel.layout(wingView, 1280f, 720f);
        CoopSandboxPanel.Row bay = row(panel, "WS 010");
        assertNotNull(bay);
        panel.onClick(bay.rect().x() + 4f, bay.rect().y() + 4f, wingView);
        panel.layout(wingView, 1280f, 720f);
        CoopSandboxPanel.Row clear = row(panel, "Clear this bay");
        assertNotNull(clear);
        panel.onClick(clear.rect().x() + 4f, clear.rect().y() + 4f, wingView);
        assertEquals("", panel.draftFit().wingOf("WS 010"));
    }

    @Test
    void theFitActionsOfferSaveCopyAndBothResets() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon"));
        CoopSandboxPanel.View base = view();
        CoopSandboxFit stock = CoopSandboxFit.empty().withWeapon("WS1", "lightmg");
        CoopSandboxFit saved = CoopSandboxFit.empty().withWeapon("WS1", "heavymortar");
        CoopSandboxPanel.View withFits = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status(), List.of(), List.of(), CoopSandboxOpBudget.of(40, 60), stock, saved);
        panel.layout(withFits, 1280f, 720f);

        CoopSandboxPanel.Row save = row(panel, "Save this fit as a variant");
        assertNotNull(save);
        assertEquals(CoopSandboxPanel.Act.SAVE_FIT,
                panel.onClick(save.rect().x() + 4f, save.rect().y() + 4f, withFits).act());

        CoopSandboxPanel.Row copy = row(panel, "Copy from Hound");
        assertNotNull(copy);
        CoopSandboxPanel.Action copied = panel.onClick(copy.rect().x() + 4f,
                copy.rect().y() + 4f, withFits);
        assertEquals(CoopSandboxPanel.Act.COPY_FIT, copied.act());
        assertEquals(2L, copied.shipId());

        panel.layout(withFits, 1280f, 720f);
        CoopSandboxPanel.Row resetSaved = row(panel, "Reset to the saved fit");
        assertNotNull(resetSaved);
        panel.onClick(resetSaved.rect().x() + 4f, resetSaved.rect().y() + 4f, withFits);
        assertEquals("heavymortar", panel.draftFit().weaponOf("WS1"));

        panel.layout(withFits, 1280f, 720f);
        CoopSandboxPanel.Row resetStock = row(panel, "Reset to the stock fit");
        assertNotNull(resetStock);
        panel.onClick(resetStock.rect().x() + 4f, resetStock.rect().y() + 4f, withFits);
        assertEquals("lightmg", panel.draftFit().weaponOf("WS1"));
    }

    @Test
    void anOverBudgetFitCannotBeSavedAndThereIsNoSavedResetWithoutOne() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withWeapon("WS1", "autocannon"));
        CoopSandboxPanel.View base = view();
        CoopSandboxPanel.View over = new CoopSandboxPanel.View(base.hulls(), base.hull(),
                base.variants(), base.variantId(), base.ships(), base.ship(), base.factions(),
                base.slots(), base.weapons(), base.mods(), base.vents(), base.caps(),
                base.status(), List.of(), List.of(), CoopSandboxOpBudget.of(90, 60),
                CoopSandboxFit.empty(), CoopSandboxFit.empty());
        panel.layout(over, 1280f, 720f);
        CoopSandboxPanel.Row save = row(panel, "Save this fit as a variant");
        assertNotNull(save);
        assertFalse(save.enabled());
        assertNullRow(panel, "Reset to the saved fit");
        assertNotNull(row(panel, "Reset to the stock fit"));
    }

    @Test
    void aHullmodRowTogglesInTheDraftAndTheVentRowAdjusts() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        CoopSandboxShip ship = new CoopSandboxShip(1L, 11, "wolf", "", "Wolf #1", 0, true, "",
                "host", 1_000L);
        panel.beginFit(ship, CoopSandboxFit.empty().withVents(4).withCaps(6));
        panel.layout(view(), 1280f, 720f);
        CoopSandboxPanel.Row mod = row(panel, "Heavy Armor");
        assertNotNull(mod);
        click(panel, mod);
        assertTrue(panel.draftFit().hasHullMod("heavyauth"));
        CoopSandboxPanel.Row vents = row(panel, "Vents:");
        assertNotNull(vents);
        click(panel, vents);
        assertEquals(5, panel.draftFit().vents());
        panel.onKey(Keyboard.KEY_RIGHT, '\0', view());
        assertEquals(6, panel.draftFit().vents());
        panel.onKey(Keyboard.KEY_LEFT, '\0', view());
        panel.onKey(Keyboard.KEY_LEFT, '\0', view());
        assertEquals(4, panel.draftFit().vents());
    }

    @Test
    void clickingOutsideDoesNothingAndClickingAHeaderIsNotAnAction() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.layout(view(), 1280f, 720f);
        assertEquals(CoopSandboxPanel.Act.NONE, panel.onClick(-10f, -10f, view()).act());
        CoopSandboxPanel.Row header = row(panel, "Filters");
        assertNotNull(header);
        assertEquals(CoopSandboxPanel.Act.NONE, panel.onClick(header.rect().x() + 4f,
                header.rect().y() + 4f, view()).act());
    }

    @Test
    void aClosedPanelHasNoRowsAndIgnoresInput() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        assertEquals(CoopSandboxPanel.Act.NONE,
                panel.onKey(Keyboard.KEY_RETURN, '\0', view()).act());
        assertEquals(CoopSandboxPanel.Act.NONE, panel.onClick(10f, 10f, view()).act());
        assertFalse(panel.contains(10f, 10f));
    }

    // ---- R11.2: hull controls, the scene tab and the observer's read-only panel ----------------

    private static CoopSandboxPanel.View sceneView(boolean paused, boolean verbose) {
        CoopSandboxPanel.View base = view();
        CoopSandboxPanel.Scene scene = new CoopSandboxPanel.Scene(paused,
                paused ? CoopSandboxControls.TIME_HALF : CoopSandboxControls.TIME_FULL,
                paused ? CoopSandboxControls.SpawnPoint.CURSOR
                        : CoopSandboxControls.SpawnPoint.OWN_SHIP,
                verbose, List.of("spawns 3  presets 1  waves 0  kills 2",
                        "samples 40  shots 12/30  hits 7  switches 1  groups 0"),
                "Wolf #1: hull 40%  flux 20%  CR 70%");
        List<CoopSandboxShip> ships = List.of(
                new CoopSandboxShip(1L, 11, "wolf", "wolf_Standard", "Wolf #1", 0, true, "", "host",
                        1_000L, true, true),
                new CoopSandboxShip(2L, 12, "hound", "", "Hound", 1, false, "", "guest", 2_000L));
        return new CoopSandboxPanel.View(base.hulls(), base.hull(), base.variants(),
                base.variantId(), ships, ships.get(0), base.factions(), base.slots(),
                base.weapons(), base.mods(), base.vents(), base.caps(), "ready", scene);
    }

    /**
     * R11.2: the ships and scene tabs are taller than 720 px, so a test walks the row list instead
     * of assuming the row it wants is in the first window. Returns the row when it is drawn (and,
     * with {@code wantEnabled}, only when it is clickable), leaving the panel on that row.
     */
    private static CoopSandboxPanel.Row findRow(CoopSandboxPanel panel,
                                                CoopSandboxPanel.View view, String needle,
                                                boolean wantEnabled) {
        panel.onKey(Keyboard.KEY_HOME, '\0', view);
        for (int step = 0; step < 400; step++) {
            panel.layout(view, 1280f, 720f);
            CoopSandboxPanel.Row hit = null;
            for (CoopSandboxPanel.Row candidate : panel.rows()) {
                if (candidate.label().contains(needle)
                        && (!wantEnabled || candidate.enabled())) {
                    hit = candidate;
                    break;
                }
            }
            if (hit != null) {
                return hit;
            }
            int before = panel.rowIndex();
            panel.onKey(Keyboard.KEY_DOWN, '\0', view);
            if (panel.rowIndex() == before) {
                break;
            }
        }
        return null;
    }

    private static CoopSandboxPanel.Action findAndClick(CoopSandboxPanel panel,
                                                        CoopSandboxPanel.View view,
                                                        String needle) {
        CoopSandboxPanel.Row hit = findRow(panel, view, needle, true);
        assertNotNull(hit, "clickable row not found: " + needle);
        return panel.onClick(hit.rect().x() + 4f, hit.rect().y() + 4f, view);
    }

    @Test
    void theShipsTabExposesEveryHullControlOnTheSelectedHull() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setTab(CoopSandboxPanel.Tab.SHIPS);
        CoopSandboxPanel.View view = sceneView(false, false);
        assertNotNull(findRow(panel, view, "Wolf #1: hull 40%", false), "the live numbers");
        assertNotNull(findRow(panel, view, "Teleport to the cursor", true));
        assertNotNull(findRow(panel, view, "Turn 90 degrees", true));
        assertNotNull(findRow(panel, view, "Turn 180 degrees", true));
        assertNotNull(findRow(panel, view, "Clone beside it", true));
        assertNotNull(findRow(panel, view, "Kill it (explode)", true));
        assertNotNull(findRow(panel, view, "Set hull 100%", true));
        assertNotNull(findRow(panel, view, "Hull -10%", true));
        assertNotNull(findRow(panel, view, "Flux 100%", true));
        assertNotNull(findRow(panel, view, "CR 0%", true));
        assertNotNull(findRow(panel, view, "[X] Invulnerable", true));
        assertNotNull(findRow(panel, view, "[X] Frozen", true));
        assertNotNull(findRow(panel, view, "[X] Ally", true));
        assertNotNull(findRow(panel, view, "[ ] Enemy", true));
        assertNotNull(findRow(panel, view, "[ ] Neutral", true));
        assertEquals(CoopSandboxPanel.Act.ROTATE_90,
                findAndClick(panel, view, "Turn 90 degrees").act());
        assertEquals(CoopSandboxPanel.Act.KILL,
                findAndClick(panel, view, "Kill it (explode)").act());
        assertEquals(CoopSandboxPanel.Act.TOGGLE_FREEZE,
                findAndClick(panel, view, "[X] Frozen").act());
        assertEquals(CoopSandboxPanel.Act.TEAM_NEUTRAL,
                findAndClick(panel, view, "[ ] Neutral").act());
    }

    @Test
    void theSceneTabShowsPauseSpeedSpawnPointWavesPresetsAndCounters() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setTab(CoopSandboxPanel.Tab.SCENE);
        CoopSandboxPanel.View view = sceneView(true, true);
        assertNotNull(findRow(panel, view, "Pause the arena: paused", true));
        assertNotNull(findRow(panel, view, "Time: 0.5x", true));
        assertNotNull(findRow(panel, view, "[X] At the cursor", true));
        assertNotNull(findRow(panel, view, "[ ] Next to my ship", true));
        assertNotNull(findRow(panel, view, "Clear every unseated hull", true));
        assertNotNull(findRow(panel, view, "Reset the arena (base pair)", true));
        assertNotNull(findRow(panel, view, "Spawn that wave", true));
        assertNotNull(findRow(panel, view, "spawns 3", false));
        assertNotNull(findRow(panel, view, "Detailed log for this session: on", true));
        for (CoopSandboxPresets.Blueprint preset : CoopSandboxPresets.presets()) {
            assertNotNull(findRow(panel, view, preset.label(), true),
                    "missing preset row " + preset.label());
        }
        assertEquals(CoopSandboxPanel.Act.TOGGLE_PAUSE,
                findAndClick(panel, view, "Pause the arena: paused").act());
        assertEquals(CoopSandboxPanel.Act.TIME_CYCLE,
                findAndClick(panel, view, "Time: 0.5x").act());
        assertEquals(CoopSandboxPanel.Act.SPAWN_ON_LINE,
                findAndClick(panel, view, "On the line of battle").act());
    }

    @Test
    void aPresetRowAsksForThatPresetById() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setTab(CoopSandboxPanel.Tab.SCENE);
        CoopSandboxPanel.View view = sceneView(false, false);
        CoopSandboxPanel.Action action = findAndClick(panel, view, "Shield -");
        assertEquals(CoopSandboxPanel.Act.PRESET, action.act());
        assertEquals("shield", action.text());
    }

    @Test
    void theWaveRowCyclesTheTemplateWithoutSpawning() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setTab(CoopSandboxPanel.Tab.SCENE);
        CoopSandboxPanel.View view = sceneView(false, false);
        assertTrue(panel.waveId().isEmpty());
        assertEquals(CoopSandboxPanel.Act.NONE, findAndClick(panel, view, "Wave:").act());
        assertEquals("frigates3", panel.waveId());
        assertNotNull(findRow(panel, view, "3 enemy frigates", true));
    }

    @Test
    void anObserverSeesTheSceneReadOnlyButKeepsTheCamera() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setReadOnly(true);
        panel.setTab(CoopSandboxPanel.Tab.SCENE);
        CoopSandboxPanel.View view = sceneView(false, false);
        CoopSandboxPanel.Row remove = findRow(panel, view, "Clear every unseated hull", false);
        assertNotNull(remove);
        assertFalse(remove.enabled(), "an observer cannot clear the arena");
        CoopSandboxPanel.Row preset = findRow(panel, view, "Shield -", false);
        assertNotNull(preset);
        assertFalse(preset.enabled(), "an observer cannot place a preset");
        CoopSandboxPanel.Row focus = findRow(panel, view, "Focus the next hull", true);
        assertNotNull(focus);
        assertTrue(focus.enabled(), "the camera is the observer's job");
        assertEquals(CoopSandboxPanel.Act.FOCUS_NEXT,
                panel.onClick(focus.rect().x() + 4f, focus.rect().y() + 4f, view).act());
        // Even a click that slips past a greyed row cannot act.
        assertEquals(CoopSandboxPanel.Act.NONE, panel.onClick(remove.rect().x() + 4f,
                remove.rect().y() + 4f, view).act());
    }

    @Test
    void theObserverFocusStepsThroughTheRosterAndWraps() {
        CoopSandboxPanel panel = new CoopSandboxPanel();
        panel.open();
        panel.setReadOnly(true);
        panel.setTab(CoopSandboxPanel.Tab.SHIPS);
        CoopSandboxPanel.View view = sceneView(false, false);
        assertEquals(-1, panel.focusNetId());
        assertEquals(CoopSandboxPanel.Act.FOCUS_NEXT,
                findAndClick(panel, view, "Focus the next hull").act());
        assertEquals(11, panel.focusNetId());
        findAndClick(panel, view, "Focus the next hull");
        assertEquals(12, panel.focusNetId());
        findAndClick(panel, view, "Focus the next hull");
        assertEquals(11, panel.focusNetId(), "the cycle wraps");
        findAndClick(panel, view, "Focus the previous hull");
        assertEquals(12, panel.focusNetId());
        assertEquals(CoopSandboxPanel.Act.FOCUS_OFF,
                findAndClick(panel, view, "Back to the overview").act());
        assertEquals(-1, panel.focusNetId());
    }
}

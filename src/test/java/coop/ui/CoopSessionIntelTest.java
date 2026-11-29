package coop.ui;

import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import coop.net.CoopConnectionRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Only the engine-free half of the plugin is covered here: tags, wording, lifecycle flags and the
 * hidden-vs-feed rule. The rendering path needs a live {@code TooltipMakerAPI} and is checked by eye
 * in the smoke pass.
 *
 * <p>The Phase 21 sweep in {@code ensureRegistered} (discard every existing instance, add one fresh
 * one) is not exercised here: it needs a fake {@code IntelManagerAPI} plus a {@code SectorAPI} to
 * hand it to {@code ensureRegistered}/{@code remove}, and no such stub exists yet for either type in
 * this test file or in {@code CoopSessionStatsIntelTest}. Only the null-safety paths are covered
 * below; the sweep itself needs the manual smoke pass.
 */
class CoopSessionIntelTest {

    private final CoopSessionIntel intel = new CoopSessionIntel();

    @BeforeEach
    void englishByDefault() {
        // The page's wording is asserted literally below; another test in the suite may have left the
        // shared language flag on RU.
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void clearStaticHandle() {
        CoopSessionIntelFeed.uninstall();
        CoopUiLang.resetForTests();
    }

    @Test
    void lifecycleFlagsStopTheManagerSweepSoTheModControlsRemovalItself() {
        assertFalse(intel.isEnded());
        assertFalse(intel.isEnding());
        assertFalse(intel.shouldRemoveIntel());
    }

    @Test
    void registrationAndRemovalTolerateANullSector() {
        assertNull(CoopSessionIntel.ensureRegistered(null));
        assertFalse(CoopSessionIntel.remove(null));
    }

    @Test
    void isQuietAndUnpinnable() {
        assertFalse(intel.autoAddCampaignMessage());
        assertNull(intel.getCommMessageSound());
        assertFalse(intel.hasImportantButton());
        assertFalse(intel.isImportant());
        assertFalse(intel.isNew());
        assertNull(intel.getIcon());
    }

    @Test
    void namedAndSortedAsTheCoopSessionEntry() {
        assertEquals("Coop Session", CoopSessionIntel.NAME);
        assertEquals(CoopSessionIntel.NAME, intel.getName());
        assertEquals(CoopSessionIntel.NAME, intel.getSortString());
        assertEquals(IntelInfoPlugin.IntelSortTier.TIER_0, intel.getSortTier());
    }

    @Test
    void usesTheLargePageNotTheSmallOne() {
        assertTrue(intel.hasLargeDescription());
        assertFalse(intel.hasSmallDescription());
    }

    @Test
    void carriesTheCoopTag() {
        Set<String> tags = intel.getIntelTags(null);

        assertTrue(tags.contains(CoopSessionIntel.TAG_COOP));
        assertEquals("Coop", CoopSessionIntel.TAG_COOP);
    }

    @Test
    void hiddenWithNoFeedInstalled() {
        assertTrue(intel.isHidden());
    }

    @Test
    void hiddenWhileTheInstalledFeedHasNoRole() {
        CoopSessionIntelFeed feed = new CoopSessionIntelFeed(() -> 0L);
        CoopSessionIntelFeed.install(feed);

        assertTrue(intel.isHidden());
    }

    @Test
    void visibleOnceARoleIsPublishedAndHiddenAgainWhenTheSessionEnds() {
        CoopSessionIntelFeed feed = new CoopSessionIntelFeed(() -> 0L);
        CoopSessionIntelFeed.install(feed);
        feed.publishSession(CoopConnectionRole.GUEST, "session active", "Ayo");

        assertFalse(intel.isHidden());

        feed.endSession();

        assertTrue(intel.isHidden());
    }

    // ---- R2: the Players section and the host's kick ----------------------------------------------

    private static CoopSessionIntelModel model(CoopConnectionRole role) {
        return new CoopSessionIntelModel(role, "session active", "Ayo", null, null, null,
                java.util.List.of(), null, java.util.List.of());
    }

    private static CoopSessionIntelFeed.PlayerRow row(String playerId, String name) {
        return new CoopSessionIntelFeed.PlayerRow(playerId, name);
    }

    /** Installs a host feed whose guest table is the two names below, and returns the kick recorder. */
    private static java.util.List<String> installHostFeed() {
        java.util.List<String> kicked = new java.util.ArrayList<>();
        CoopSessionIntelFeed feed = new CoopSessionIntelFeed(() -> 0L);
        CoopSessionIntelFeed.install(feed);
        feed.publishSession(CoopConnectionRole.HOST, "session active", "Host");
        feed.setPlayerHooks(() -> java.util.List.of(row("guest-a", "Ayo"), row("guest-b", "Bex")),
                id -> {
                    kicked.add(id);
                    return true;
                });
        return kicked;
    }

    @Test
    void hostPageListsEveryGuestAndTheKickButtonCarriesThePlayerId() {
        installHostFeed();
        RecordingPage page = new RecordingPage();

        intel.render(page.proxy(), model(CoopConnectionRole.HOST), 700f);

        assertTrue(page.headings.contains("Players"), "the host gets the section");
        assertTrue(page.paras.stream().anyMatch(line -> line.startsWith("Ayo") && line.contains("guest-a")),
                "each row names the guest and shows its id: " + page.paras);
        assertTrue(page.paras.stream().anyMatch(line -> line.startsWith("Bex") && line.contains("guest-b")));
        assertEquals(java.util.List.of("Kick Ayo", "Kick Bex"),
                page.buttonLabels.stream().filter(label -> label.startsWith("Kick ")).toList());
        assertEquals(java.util.List.of(new CoopSessionIntel.KickButton("guest-a"),
                        new CoopSessionIntel.KickButton("guest-b")),
                page.buttonIds.stream().filter(CoopSessionIntel.KickButton.class::isInstance).toList(),
                "the button targets the id, not the name");
    }

    @Test
    void guestPageHasNoPlayersSectionAndNoKickButton() {
        installHostFeed();
        RecordingPage page = new RecordingPage();

        intel.render(page.proxy(), model(CoopConnectionRole.GUEST), 700f);

        assertFalse(page.headings.contains("Players"), "a guest has no table to show");
        assertTrue(page.buttonIds.stream().noneMatch(id -> id instanceof CoopSessionIntel.KickButton),
                "and nothing on its page can remove the host: " + page.buttonLabels);
    }

    @Test
    void aHostWithNoGuestsIsToldSoInsteadOfGettingAnEmptySection() {
        CoopSessionIntelFeed feed = new CoopSessionIntelFeed(() -> 0L);
        CoopSessionIntelFeed.install(feed);
        feed.publishSession(CoopConnectionRole.HOST, "waiting for a guest", "n/a");
        feed.setPlayerHooks(java.util.List::of, id -> true);
        RecordingPage page = new RecordingPage();

        intel.render(page.proxy(), model(CoopConnectionRole.HOST), 700f);

        assertTrue(page.headings.contains("Players"));
        assertTrue(page.paras.contains("No guests are connected."));
        assertTrue(page.buttonIds.stream().noneMatch(id -> id instanceof CoopSessionIntel.KickButton),
                "no rows, no controls");
    }

    @Test
    void aKickTakesTheEnginesConfirmStepAndPressesByPlayerId() {
        java.util.List<String> kicked = installHostFeed();
        CoopSessionIntel.KickButton button = new CoopSessionIntel.KickButton("guest-b");

        assertTrue(intel.doesButtonHaveConfirmDialog(button), "one stray click must not end somebody's evening");
        assertFalse(intel.doesButtonHaveConfirmDialog(CoopSessionIntel.BUTTON_OPEN_CHAT));
        assertFalse(intel.doesButtonHaveConfirmDialog(new CoopSessionIntel.KickButton("   ")),
                "a button with no id could not target anyone");
        assertTrue(intel.getConfirmationPromptWidth(button) > 550f, "room for three short lines");

        // A null IntelUIAPI must not throw: the handler runs on the engine's thread.
        intel.buttonPressConfirmed(button, null);

        assertEquals(java.util.List.of("guest-b"), kicked);
    }

    @Test
    void theConfirmPromptNamesTheGuestItWillRemove() {
        installHostFeed();
        RecordingPage prompt = new RecordingPage();

        intel.createConfirmationPrompt(new CoopSessionIntel.KickButton("guest-a"), prompt.proxy());

        assertEquals(1, prompt.paras.size());
        String text = prompt.paras.get(0);
        assertTrue(text.contains("Kick Ayo"), text);
        assertTrue(text.contains("Everybody else stays connected"), text);
    }

    @Test
    void shortPlayerIdKeepsTheRowReadable() {
        assertEquals("guest-a", CoopSessionIntel.shortPlayerId("guest-a"));
        assertEquals("12345678", CoopSessionIntel.shortPlayerId("12345678-90ab-cdef-1234-567890abcdef"));
        assertEquals("", CoopSessionIntel.shortPlayerId(null));
    }

    // ---- R4: the in-game reference -----------------------------------------------------------------

    @Test
    void thePageOffersHelpAndStartsCollapsed() {
        RecordingPage page = new RecordingPage();

        intel.render(page.proxy(), model(CoopConnectionRole.HOST), 700f);

        assertTrue(page.buttonLabels.contains("Help"), "the button is on the page: " + page.buttonLabels);
        assertTrue(page.buttonIds.contains(CoopSessionIntel.BUTTON_HELP));
        assertFalse(intel.isHelpOpen(), "collapsed by default");
        assertFalse(page.headings.contains("Help"), "and nothing of the list is drawn until asked");
    }

    @Test
    void pressingHelpExpandsEveryItemAndPressingItAgainCollapsesThem() {
        // A null IntelUIAPI must not throw: the handler runs on the engine's thread.
        intel.buttonPressConfirmed(CoopSessionIntel.BUTTON_HELP, null);
        assertTrue(intel.isHelpOpen());

        RecordingPage page = new RecordingPage();
        intel.render(page.proxy(), model(CoopConnectionRole.GUEST), 700f);

        assertTrue(page.headings.contains("Help"), page.headings.toString());
        assertTrue(page.paras.contains(CoopSessionHelp.intro()));
        for (String item : CoopSessionHelp.items()) {
            assertTrue(page.paras.stream().anyMatch(line -> line.endsWith(item)),
                    "missing bullet: " + item);
        }
        assertTrue(page.buttonLabels.contains("Hide help"), "the control says what it will do now");

        intel.buttonPressConfirmed(CoopSessionIntel.BUTTON_HELP, null);
        assertFalse(intel.isHelpOpen());

        RecordingPage collapsed = new RecordingPage();
        intel.render(collapsed.proxy(), model(CoopConnectionRole.GUEST), 700f);
        assertFalse(collapsed.paras.contains(CoopSessionHelp.intro()));
    }

    @Test
    void theHelpListFollowsTheLanguageToggle() {
        CoopUiLang.setRussian(true);
        intel.buttonPressConfirmed(CoopSessionIntel.BUTTON_HELP, null);
        RecordingPage page = new RecordingPage();

        intel.render(page.proxy(), model(CoopConnectionRole.HOST), 700f);

        assertTrue(page.buttonLabels.contains("Скрыть справку"), page.buttonLabels.toString());
        assertTrue(page.headings.contains("Помощь"), page.headings.toString());
        assertTrue(page.paras.stream().anyMatch(line -> line.contains("F7") && line.contains("хост")),
                "the RU list is the one drawn: " + page.paras);
        assertTrue(page.paras.stream().anyMatch(line -> line.contains("Тактическая карта")));
    }

    /**
     * A {@code TooltipMakerAPI} that records what the page draws. The page's whole job is wording and
     * rows, so the assertions above are about calls rather than about pixels - and the engine-free
     * colour helpers in {@link CoopSessionIntel} are what let this run without a running game.
     */
    private static final class RecordingPage {
        final java.util.List<String> paras = new java.util.ArrayList<>();
        final java.util.List<String> headings = new java.util.ArrayList<>();
        final java.util.List<String> buttonLabels = new java.util.ArrayList<>();
        final java.util.List<Object> buttonIds = new java.util.ArrayList<>();

        com.fs.starfarer.api.ui.TooltipMakerAPI proxy() {
            return (com.fs.starfarer.api.ui.TooltipMakerAPI) java.lang.reflect.Proxy.newProxyInstance(
                    com.fs.starfarer.api.ui.TooltipMakerAPI.class.getClassLoader(),
                    new Class<?>[]{com.fs.starfarer.api.ui.TooltipMakerAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "addPara" -> {
                            paras.add(String.valueOf(args[0]));
                            yield null;
                        }
                        case "addSectionHeading" -> {
                            headings.add(String.valueOf(args[0]));
                            yield null;
                        }
                        case "addButton" -> {
                            buttonLabels.add(String.valueOf(args[0]));
                            buttonIds.add(args[1]);
                            yield null;
                        }
                        case "toString" -> "RecordingPage";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
        }
    }
}

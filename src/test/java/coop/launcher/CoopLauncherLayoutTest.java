package coop.launcher;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JToggleButton;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;

import com.formdev.flatlaf.util.UIScale;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real Swing layout regressions for the minimal single-screen updater + live log + launch UI. */
class CoopLauncherLayoutTest {
    private CoopLauncherApp app;
    private JFrame frame;

    @BeforeEach
    void buildHiddenWindow() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "Requires a desktop for native window layout");
        SwingUtilities.invokeAndWait(() -> {
            CoopTheme.install();
            app = new CoopLauncherApp();
            invoke("buildFrame");
            frame = field("frame", JFrame.class);
            invoke("updateLaunchGate");
            frame.addNotify();
            frame.validate();
        });
    }

    @AfterEach
    void dispose() throws Exception {
        if (app != null) {
            SwingUtilities.invokeAndWait(() -> invoke("shutdown"));
        }
    }

    @Test
    void minimalSingleScreenShowsLogUpdateLaunchAndOpenFolder() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JLabel title = (JLabel) find(frame, "launcherTitle");
            JLabel version = (JLabel) find(frame, "launcherVersion");
            assertNotNull(title);
            assertNotNull(version);
            assertEquals("STARSECTOR COOP", title.getText());
            Rectangle titleBounds = bounds(title);
            Rectangle versionBounds = bounds(version);
            assertTrue(versionBounds.y >= titleBounds.y + titleBounds.height,
                    "The one version line sits under the wordmark, not beside it");
            assertEquals(titleBounds.x, versionBounds.x,
                    "Wordmark and version line share the left edge of the 24 px gutter");

            assertNotNull(find(frame, "folderCard"), "Game folder card");
            assertNotNull(find(frame, "translationCard"), "Translation card");
            Component logScroll = find(frame, "logScroll");
            assertNotNull(logScroll, "The log is a scroll pane inside its card");
            assertEquals(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
                    ((JScrollPane) logScroll).getHorizontalScrollBarPolicy(),
                    "The log wraps; it never scrolls sideways");
            assertNotNull(find(frame, "logPane"));
            JButton pauseScroll = find(frame, "pauseScrollButton") instanceof JButton b ? b : null;
            assertNotNull(pauseScroll, "The auto-scroll pause control lives in the log header");
            assertFalse(pauseScroll.isVisible(),
                    "It only appears once the player has scrolled away from the newest line");

            assertNotNull(find(frame, "embeddedLogPanel"), "Log window must be embedded directly in main frame");
            assertTrue(find(frame, "embeddedLogPanel").isVisible());
            Component openFolder = find(frame, "openFolderButton");
            assertNotNull(openFolder, "Open folder button must be visible");
            assertTrue(openFolder.getHeight() > 0 && openFolder.getWidth() > 0, "Open folder button must be laid out");
            assertNotNull(find(frame, "installPathField"), "Game path field must be visible");
            assertTrue(find(frame, "installPathField").getHeight() > 0, "Game path field must be laid out");
            assertNotNull(find(frame, "updateActionButton"), "Update button must be visible");
            assertNotNull(find(frame, "reinstallButton"), "Reinstall button must be visible");
            assertNotNull(find(frame, "restartLauncherButton"), "Restart launcher button must exist");
            assertFalse(field("restartLauncherButton", JButton.class).isVisible(),
                    "Restart button stays hidden until a pending launcher jar update is staged");
            assertNotNull(find(frame, "modVersion"), "Separate mod version label must be present");
            assertNotNull(find(frame, "launchButton"), "Launch button must be visible");
            assertNotNull(find(frame, "installRussianBox"), "Optional Russian translation checkbox must be present");
            assertNotNull(find(frame, "autoUpdateBox"), "Auto-update switch must be present");
            assertFalse(field("autoUpdateBox", JCheckBox.class).isSelected(),
                    "Auto-update is off by default: an automatic swap must be chosen");
            assertNull(find(frame, "hostSegment"), "Host tab must not clutter the minimal external launcher");
            assertNull(find(frame, "guestSegment"), "Join tab must not clutter the minimal external launcher");

            JButton launch = field("launchButton", JButton.class);
            assertNotNull(launch.getIcon());
            assertNotNull(field("updateActionButton", JButton.class).getIcon());
            assertNotNull(field("installSummary", JLabel.class).getIcon());
            assertEquals(UIScale.scale(168), launch.getPreferredSize().width,
                    "Launch is the one fixed-size primary action");
            assertEquals(UIScale.scale(44), launch.getPreferredSize().height);

            Rectangle footer = find(frame, "launchFooter").getBounds();
            assertTrue(footer.y >= 0);
            assertTrue(footer.y + footer.height <= frame.getContentPane().getHeight());
        });
    }

    /** The window itself: 900x660, resizable, and never smaller than 780x580. */
    @Test
    void windowOpensAtTheWideSizeAndStaysResizable() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            assertTrue(frame.isResizable(), "The launcher window must be resizable");
            assertEquals(UIScale.scale(900), frame.getSize().width);
            assertEquals(UIScale.scale(660), frame.getSize().height);
            assertEquals(UIScale.scale(780), frame.getMinimumSize().width);
            assertEquals(UIScale.scale(580), frame.getMinimumSize().height);
        });
    }

    /** Every 8 px-grid gap: cards are 16 apart, the gutter is 24 on both sides. */
    @Test
    void cardsSitOnTheSameGridAndShareTheLeftEdge() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Component folder = find(frame, "folderCard");
            Component translation = find(frame, "translationCard");
            Component log = find(frame, "embeddedLogPanel");
            Rectangle folderBounds = bounds(folder);
            Rectangle translationBounds = bounds(translation);
            Rectangle logBounds = bounds(log);
            assertEquals(folderBounds.x, translationBounds.x, "Cards share the left edge");
            assertEquals(folderBounds.x, logBounds.x, "Cards share the left edge");
            assertEquals(folderBounds.width, translationBounds.width, "Cards share the width");
            assertEquals(UIScale.scale(16), translationBounds.y - (folderBounds.y + folderBounds.height),
                    "16 px between cards");
            assertEquals(UIScale.scale(16), logBounds.y - (translationBounds.y + translationBounds.height),
                    "16 px between cards");
            assertEquals(UIScale.scale(24), folderBounds.x, "24 px gutter on the left");
        });
    }

    /** The header and the footer answer to the same gutter as the cards. */
    @Test
    void headerAndFooterAreOnTheSameLeftGutter() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JLabel title = (JLabel) find(frame, "launcherTitle");
            Rectangle titleBounds = bounds(title);
            Rectangle footerBounds = bounds(find(frame, "launchFooter"));
            JButton launch = field("launchButton", JButton.class);
            Rectangle launchBounds = bounds(launch);
            assertEquals(UIScale.scale(24), titleBounds.x, "Wordmark starts on the 24 px gutter");
            assertEquals(frame.getContentPane().getWidth() - UIScale.scale(24),
                    launchBounds.x + launchBounds.width, "Launch ends on the 24 px gutter");
            assertEquals(frame.getContentPane().getWidth(), footerBounds.width);
        });
    }

    @Test
    void launchAndOpenFolderEnableOnceInstallLayoutIsSelected() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            assertFalse(field("openFolderButton", JButton.class).isEnabled());
            assertEquals("Select game .exe", field("launchButton", JButton.class).getText());

            setField("layout", CoopInstallLayout.ofInstallRoot(new File("build/layout-test-install")));
            invoke("updateLaunchGate");
            assertTrue(field("openFolderButton", JButton.class).isEnabled());
            assertEquals("Launch", field("launchButton", JButton.class).getText());
            assertTrue(field("launchButton", JButton.class).isEnabled());
            assertTrue(field("updateActionButton", JButton.class).isEnabled());
        });
    }

    @Test
    void updateNotificationBannerAppearsWhenNewerReleaseArrives() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Component banner = find(frame, "updateBanner");
            JLabel bannerLabel = (JLabel) find(frame, "updateBannerLabel");
            assertNotNull(banner);
            assertNotNull(bannerLabel);
            assertFalse(banner.isVisible());

            app.applyUpdateOutcome(
                    new CoopUpdateCheck.Outcome(CoopUpdateCheck.Kind.UPDATE_AVAILABLE, "0.2.6",
                            "https://github.com/openmans/starsector-coop/releases/tag/v0.2.6", ""),
                    "0.2.5", false);
            assertTrue(banner.isVisible(), "Update banner must appear when an update is available");
            assertTrue(bannerLabel.getText().contains("0.2.6"), bannerLabel.getText());
            assertEquals("Update available", field("updateChip", JButton.class).getText());
            assertEquals("Update now", field("updateNowButton", JButton.class).getText(),
                    "The banner carries the one-button update");
            assertEquals("Update on exit", field("updateOnExitButton", JButton.class).getText(),
                    "And the option to queue the same download for the end of the session");

            app.applyUpdateOutcome(
                    new CoopUpdateCheck.Outcome(CoopUpdateCheck.Kind.UP_TO_DATE, "0.2.5",
                            "https://github.com/openmans/starsector-coop/releases/tag/v0.2.5", ""),
                    "0.2.5", false);
            assertFalse(banner.isVisible(), "Update banner must hide once up to date");
            assertEquals("Up to date", field("updateChip", JButton.class).getText(),
                    "The pill is the only place the update state is repeated");
        });
    }

    @Test
    void anExperimentalUpdateIsLabelledAsSuchInTheBanner() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JLabel bannerLabel = (JLabel) find(frame, "updateBannerLabel");
            assertNotNull(bannerLabel);

            app.applyUpdateOutcome(
                    new CoopUpdateCheck.Outcome(CoopUpdateCheck.Kind.UPDATE_AVAILABLE,
                            "0.8.0-exp.1",
                            "https://github.com/openmans/starsector-coop/releases/tag/v0.8.0-exp.1",
                            "", true),
                    "0.7.0-exp.4", false);

            assertTrue(bannerLabel.getText().startsWith("Experimental update v0.8.0-exp.1"),
                    "A pre-release update must say so in the banner: " + bannerLabel.getText());
            assertTrue(field("updateChip", JButton.class).getText().equals("Update available"));
        });
    }

    @Test
    void updateButtonDisablesWhenModInstalledAndUpToDateWhileReinstallStaysAvailable() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            File tempModRoot = new File("build/layout-test-installed/mods/coop");
            File tempModDir = new File(tempModRoot, "jars");
            tempModDir.mkdirs();
            try {
                new File(tempModRoot, "mod_info.json").createNewFile();
                new File(tempModDir, "coop.jar").createNewFile();
                new File(tempModDir, "coop-forks.jar").createNewFile();
            } catch (java.io.IOException ex) {
                throw new AssertionError(ex);
            }
            setField("layout", CoopInstallLayout.ofInstallRoot(new File("build/layout-test-installed")));
            app.applyUpdateOutcome(
                    new CoopUpdateCheck.Outcome(CoopUpdateCheck.Kind.UP_TO_DATE, "0.2.5",
                            "https://github.com/openmans/starsector-coop/releases/tag/v0.2.5", ""),
                    "0.2.5", false);
            assertFalse(field("updateActionButton", JButton.class).isEnabled(),
                    "Update must be greyed out when already up to date");
            assertTrue(field("reinstallButton", JButton.class).isEnabled(),
                    "Reinstall must stay available when mod is installed");
            assertTrue(field("launcherVersionLabel", JLabel.class).getText().toLowerCase().contains("launcher"),
                    "Header must label the launcher version: "
                            + field("launcherVersionLabel", JLabel.class).getText());
            assertTrue(field("modVersionLabel", JLabel.class).getText().toLowerCase().contains("mod"),
                    "Header must label the mod version: "
                            + field("modVersionLabel", JLabel.class).getText());

            setField("pendingRestartNeeded", true);
            invoke("updateLaunchGate");
            assertTrue(field("restartLauncherButton", JButton.class).isVisible(),
                    "Restart button must appear after a reinstall/update stages pending launcher jars");
            assertTrue(field("restartLauncherButton", JButton.class).isEnabled(),
                    "Restart button must be clickable");
            setField("pendingRestartNeeded", false);
            invoke("updateLaunchGate");
            assertFalse(field("restartLauncherButton", JButton.class).isVisible(),
                    "Restart button hides when no pending restart is needed");

            app.applyUpdateOutcome(
                    new CoopUpdateCheck.Outcome(CoopUpdateCheck.Kind.UPDATE_AVAILABLE, "0.2.6",
                            "https://github.com/openmans/starsector-coop/releases/tag/v0.2.6", ""),
                    "0.2.5", false);
            assertTrue(field("updateActionButton", JButton.class).isEnabled(),
                    "Update must re-enable when a newer version is available");

            // Back to up-to-date, ticking Russian translation checkbox activates Install
            app.applyUpdateOutcome(
                    new CoopUpdateCheck.Outcome(CoopUpdateCheck.Kind.UP_TO_DATE, "0.2.5",
                            "https://github.com/openmans/starsector-coop/releases/tag/v0.2.5", ""),
                    "0.2.5", false);
            assertFalse(field("updateActionButton", JButton.class).isEnabled());
            JCheckBox ruBox = field("installRussianBox", JCheckBox.class);
            assertFalse(ruBox.isSelected());

            ruBox.doClick();
            assertTrue(ruBox.isSelected(), "Russian checkbox must toggle to selected on click");
            assertTrue(field("updateActionButton", JButton.class).isEnabled(),
                    "Ticking Russian translation must enable the Install button");

            // Language toggle must preserve ticked state
            app.setLanguage(CoopLauncherI18n.Lang.RU, false);
            assertTrue(ruBox.isSelected(), "Russian checkbox must stay selected after switching to RU");

            ruBox.doClick();
            assertFalse(ruBox.isSelected(), "Russian checkbox must untick on second click");
            assertFalse(field("updateActionButton", JButton.class).isEnabled(),
                    "Unticking optional checkbox returns Update button to disabled when up to date");

            // Russian translation asset always resolves automatically (never returns null)
            CoopUpdateCheck.ReleaseAsset ruAuto = CoopUpdateCheck.resolveLatestRussianAsset(
                    "0.2.5", (url, agent) -> new CoopUpdateCheck.Response(403, ""));
            assertNotNull(ruAuto);
            assertTrue(ruAuto.zipUrl().startsWith("https://"));
            assertTrue(ruAuto.assetName().endsWith(".zip"));
        });
    }

    @Test
    void languageSwitchFlipsBetweenRuAndEnLive() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            setField("layout", CoopInstallLayout.ofInstallRoot(new File("build/layout-test-install")));
            invoke("updateLaunchGate");

            JToggleButton ru = field("langRuSegment", JToggleButton.class);
            JToggleButton en = field("langEnSegment", JToggleButton.class);
            assertEquals("RU", ru.getText());
            assertEquals("EN", en.getText());
            assertFalse(ru.isSelected(), "The window is built in English until start() applies the preference");
            assertTrue(en.isSelected());
            assertEquals("Launch", field("launchButton", JButton.class).getText());
            assertEquals("Open folder", field("openFolderButton", JButton.class).getText());

            app.setLanguage(CoopLauncherI18n.Lang.RU, false);
            assertTrue(ru.isSelected(), "The active language is the filled half of the switch");
            assertFalse(en.isSelected());
            assertEquals("Запустить", field("launchButton", JButton.class).getText());
            assertEquals("Открыть папку", field("openFolderButton", JButton.class).getText());
            assertTrue(field("installRussianBox", JCheckBox.class).getText().contains("перевод"),
                    field("installRussianBox", JCheckBox.class).getText());

            app.setLanguage(CoopLauncherI18n.Lang.EN, false);
            assertTrue(en.isSelected());
            assertFalse(ru.isSelected());
            assertEquals("Launch", field("launchButton", JButton.class).getText());
            assertEquals("Open folder", field("openFolderButton", JButton.class).getText());
        });
    }

    /**
     * Every control the main window ships that has a Russian entry really is translated by the live
     * switch. A hand-written label that never went through the dictionary stays English here.
     */
    @Test
    void everyMainWindowLabelWithADictionaryEntryIsTranslated() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Map<Component, String> english = new LinkedHashMap<>();
            collectTexts(frame, english);
            assertFalse(english.isEmpty(), "There is a window to walk");

            app.setLanguage(CoopLauncherI18n.Lang.RU, false);

            List<String> stale = new ArrayList<>();
            for (Map.Entry<Component, String> entry : english.entrySet()) {
                String en = entry.getValue();
                if (en.isEmpty() || !CoopLauncherI18n.hasRu(en)) {
                    continue;
                }
                if (en.equals(textOf(entry.getKey()))) {
                    stale.add(en);
                }
            }
            assertTrue(stale.isEmpty(), "Left in English after switching to RU: " + stale);
        });
    }

    private static void collectTexts(Container parent, Map<Component, String> into) {
        for (Component child : parent.getComponents()) {
            String text = textOf(child);
            if (!text.isEmpty()) {
                into.put(child, text);
            }
            if (child instanceof Container nested) {
                collectTexts(nested, into);
            }
        }
    }

    private static String textOf(Component component) {
        String text = null;
        if (component instanceof JLabel label) {
            text = label.getText();
        } else if (component instanceof javax.swing.AbstractButton button) {
            text = button.getText();
        } else if (component instanceof JTextArea area) {
            text = area.getText();
        }
        return text == null ? "" : text;
    }

    private Rectangle bounds(Component component) {
        return SwingUtilities.convertRectangle(component.getParent(), component.getBounds(),
                frame.getContentPane());
    }

    private void setField(String name, Object value) {
        try {
            Field field = CoopLauncherApp.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(app, value);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }

    private void invoke(String name) {
        try {
            Method method = CoopLauncherApp.class.getDeclaredMethod(name);
            method.setAccessible(true);
            method.invoke(app);
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }

    private <T> T field(String name, Class<T> type) {
        try {
            Field field = CoopLauncherApp.class.getDeclaredField(name);
            field.setAccessible(true);
            return type.cast(field.get(app));
        } catch (ReflectiveOperationException ex) {
            throw new AssertionError(ex);
        }
    }

    private static Component find(Container parent, String name) {
        for (Component child : parent.getComponents()) {
            if (name.equals(child.getName())) {
                return child;
            }
            if (child instanceof Container nested) {
                Component match = find(nested, name);
                if (match != null) {
                    return match;
                }
            }
        }
        return null;
    }
}

package coop.ui;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.VisualPanelAPI;
import coop.testing.ProxyDefaults;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R6.4: the dialog that carries {@code showFleetInfo}.
 *
 * <p>The contract worth pinning: exactly one passive card call with the {@code other} fleet argument
 * {@code null}; a single Close option; no throw when the mirror vanished between lookup and open.
 */
class CoopPartnerFleetDialogTest {

    private final List<String> paragraphs = new ArrayList<>();
    private final List<Object[]> cards = new ArrayList<>();
    private final List<String> optionIds = new ArrayList<>();
    private final List<String> escapeIds = new ArrayList<>();

    @BeforeEach
    void englishByDefault() {
        CoopUiLang.setRussian(false);
    }

    @AfterEach
    void resetLanguage() {
        CoopUiLang.resetForTests();
    }

    @Test
    void initDrawsThePassiveCardAndOffersOnlyClose() {
        CampaignFleetAPI fleet = fleet();

        new CoopPartnerFleetInfoDialogPlugin("Ayo", fleet, "6 ships · Corvus · (0, 0)")
                .init(dialog());

        assertEquals(1, cards.size());
        assertEquals("Ayo", cards.get(0)[0]);
        assertSame(fleet, cards.get(0)[1]);
        assertEquals("6 ships · Corvus · (0, 0)", cards.get(0)[2]);
        assertNull(cards.get(0)[3], "no encounter context: the passive overload");
        assertEquals(List.of(CoopPartnerFleetInfoDialogPlugin.OPTION_CLOSE_ID), optionIds);
        assertEquals(List.of(CoopPartnerFleetInfoDialogPlugin.OPTION_CLOSE_ID), escapeIds);
    }

    @Test
    void aVanishedMirrorShowsTheFeedLineInsteadOfThrowing() {
        new CoopPartnerFleetInfoDialogPlugin("Ayo", null, "").init(dialog());

        assertTrue(cards.isEmpty(), "nothing to draw");
        assertTrue(paragraphs.contains(CoopPartnerFleetCards.noFleetLine()),
                "the window says why instead of opening empty: " + paragraphs);
        assertEquals(List.of(CoopPartnerFleetInfoDialogPlugin.OPTION_CLOSE_ID), optionIds,
                "Close is still there: the window must never be a dead end");
    }

    @Test
    void closeIsIdempotentAndDismissesOnce() {
        CampaignFleetAPI fleet = fleet();
        java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
        CoopPartnerFleetInfoDialogPlugin plugin =
                new CoopPartnerFleetInfoDialogPlugin("Ayo", fleet, "", closes::incrementAndGet);
        java.util.concurrent.atomic.AtomicInteger dismisses = new java.util.concurrent.atomic.AtomicInteger();
        plugin.init(dialog(dismisses));

        plugin.close();
        plugin.close();

        assertEquals(1, dismisses.get());
        assertEquals(1, closes.get(), "the pump is told once, so its controller stops retrying");
        assertNull(plugin.fleet(), "a closed window holds no mirror reference");
    }

    @Test
    void theHeaderFallsBackWhenThePartnerHasNoName() {
        assertEquals("Partner's fleet", new CoopPartnerFleetInfoDialogPlugin(
                "", fleet(), "").title());
        assertFalse(new CoopPartnerFleetInfoDialogPlugin("", null, "").title().isBlank());
    }

    // ---- fixtures ---------------------------------------------------------------------------------

    private static CampaignFleetAPI fleet() {
        return (CampaignFleetAPI) Proxy.newProxyInstance(
                CampaignFleetAPI.class.getClassLoader(), new Class<?>[]{CampaignFleetAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isAlive" -> true;
                    case "getName" -> "Ayo";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "partnerMirror";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }

    private InteractionDialogAPI dialog() {
        return dialog(new java.util.concurrent.atomic.AtomicInteger());
    }

    private InteractionDialogAPI dialog(java.util.concurrent.atomic.AtomicInteger dismisses) {
        OptionPanelAPI options = (OptionPanelAPI) Proxy.newProxyInstance(
                OptionPanelAPI.class.getClassLoader(), new Class<?>[]{OptionPanelAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasOption" -> optionIds.contains(String.valueOf(args[0]));
                    case "clearOptions" -> {
                        optionIds.clear();
                        yield null;
                    }
                    case "addOption" -> {
                        optionIds.add(String.valueOf(args[1]));
                        yield null;
                    }
                    case "setEnabled" -> null;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "optionPanel";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
        TextPanelAPI text = (TextPanelAPI) Proxy.newProxyInstance(
                TextPanelAPI.class.getClassLoader(), new Class<?>[]{TextPanelAPI.class},
                (proxy, method, args) -> {
                    if ("addParagraph".equals(method.getName()) && args != null && args.length > 0) {
                        paragraphs.add(String.valueOf(args[0]));
                    }
                    return ProxyDefaults.defaultValue(method.getReturnType());
                });
        VisualPanelAPI visual = (VisualPanelAPI) Proxy.newProxyInstance(
                VisualPanelAPI.class.getClassLoader(), new Class<?>[]{VisualPanelAPI.class},
                (proxy, method, args) -> {
                    if ("showFleetInfo".equals(method.getName()) && args != null && args.length == 4) {
                        cards.add(args);
                    }
                    return ProxyDefaults.defaultValue(method.getReturnType());
                });
        return (InteractionDialogAPI) Proxy.newProxyInstance(
                InteractionDialogAPI.class.getClassLoader(),
                new Class<?>[]{InteractionDialogAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getVisualPanel" -> visual;
                    case "getOptionPanel" -> options;
                    case "getTextPanel" -> text;
                    case "setOptionOnEscape" -> {
                        escapeIds.add(String.valueOf(args[1]));
                        yield null;
                    }
                    case "dismiss" -> {
                        dismisses.incrementAndGet();
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "dialog";
                    default -> ProxyDefaults.defaultValue(method.getReturnType());
                });
    }
}

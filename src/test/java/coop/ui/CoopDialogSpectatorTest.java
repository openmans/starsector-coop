package coop.ui;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import coop.net.CoopMessages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoopDialogSpectatorTest {

    @AfterEach
    void restoreLanguage() {
        CoopUiLang.setRussian(true);
    }

    @Test
    void headerTitleFormatsInRussianAndEnglish() {
        CoopUiLang.setRussian(true);
        assertEquals("Диалог игрока «Артур»", CoopDialogSpectatorState.headerTitle("Артур"));

        CoopUiLang.setRussian(false);
        assertEquals("Dialog of \"Artur\"", CoopDialogSpectatorState.headerTitle("Artur"));
    }

    @Test
    void syncPayloadRoundTripsDialogTradeAndCommViews() {
        CoopDialogSpectatorState.SyncPayload original = new CoopDialogSpectatorState.SyncPayload(
                "host-dlg-7",
                "host-id",
                "Commander Artur",
                "corvus",
                "TRADE",
                true,
                "Jangala",
                "125 000¢ · 420 / 600",
                List.of("The station comm officer greets your fleet."),
                List.of(
                        new CoopDialogSpectatorState.OptionView("Топливо (320) · 24¢ / 19¢", true),
                        new CoopDialogSpectatorState.OptionView("Припасы (150) · 98¢ / 82¢", true)),
                List.of(
                        new CoopDialogSpectatorState.TradeItemView("fuel", "Топливо", 320, 24, 19, "Открытый рынок"),
                        new CoopDialogSpectatorState.TradeItemView("supplies", "Припасы", 150, 98, 82, "Открытый рынок")),
                List.of(
                        new CoopDialogSpectatorState.CommEntryView("Артём", "Комендант станции", "Гегемония", "graphics/portraits/portrait_hegemony01.png")),
                1,
                0.375f,
                0.625f,
                1,
                "Alex");

        String encoded = CoopDialogSpectatorState.encodeSync(original);
        CoopDialogSpectatorState.SyncPayload decoded = CoopDialogSpectatorState.decodeSync(encoded);

        assertNotNull(decoded);
        assertEquals("host-dlg-7", decoded.dialogId());
        assertEquals("corvus", decoded.locationId());
        assertEquals("TRADE", decoded.viewMode());
        assertEquals("125 000¢ · 420 / 600", decoded.subHeader());
        assertEquals(2, decoded.tradeItems().size());
        assertEquals("fuel", decoded.tradeItems().get(0).commodityId());
        assertEquals(320, decoded.tradeItems().get(0).qty());
        assertEquals(24, decoded.tradeItems().get(0).buyPrice());
        assertEquals(1, decoded.commEntries().size());
        assertEquals("Артём", decoded.commEntries().get(0).name());
        assertEquals("graphics/portraits/portrait_hegemony01.png", decoded.commEntries().get(0).portraitSprite());
    }

    @Test
    void sameStarSystemGateBlocksDifferentSystemsAndHyperspace() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        CoopDialogSpectatorState.SyncPayload inCorvus = new CoopDialogSpectatorState.SyncPayload(
                "dlg-1", "p1", "Host", "corvus", "DIALOG", true, "Jangala", "",
                List.of("Hello"),
                List.of(new CoopDialogSpectatorState.OptionView("Hi", true)),
                List.of(), List.of(),
                -1, 0.5f, 0.5f, -1, "");
        state.applyRemoteSync(inCorvus);

        // Same star system -> opens!
        assertTrue(state.shouldAutoOpenSpectator("corvus"));
        // Different star system -> NEVER opens!
        assertFalse(state.shouldAutoOpenSpectator("askonia"));
        // Local player in hyperspace (empty system id) -> NEVER opens!
        assertFalse(state.shouldAutoOpenSpectator(""));
        assertFalse(state.shouldAutoOpenSpectator(null));

        // Speaker in hyperspace (empty locationId) -> NEVER opens even if local is in a system!
        CoopDialogSpectatorState.SyncPayload inHyper = new CoopDialogSpectatorState.SyncPayload(
                "dlg-2", "p1", "Host", "", "DIALOG", true, "Hyperspace", "",
                List.of("Anomaly"), List.of(), List.of(), List.of(),
                -1, 0.5f, 0.5f, -1, "");
        state.applyRemoteSync(inHyper);
        assertFalse(state.shouldAutoOpenSpectator("corvus"));
        assertFalse(state.shouldAutoOpenSpectator(""));
    }

    @Test
    void extractNumberHighlightsFindsCreditsDaysUnitsAndPercents() {
        String ruText = "Доставьте 240 ед. припасов за 15 дней и получите 12 500¢ (+25% к цене).";
        List<String> ru = CoopDialogSpectatorState.extractNumberHighlights(ruText);
        assertTrue(ru.contains("240 ед."), "Expected units highlight, got " + ru);
        assertTrue(ru.contains("15 дней"), "Expected days highlight, got " + ru);
        assertTrue(ru.contains("12 500¢"), "Expected cost highlight, got " + ru);
        assertTrue(ru.contains("+25%"), "Expected percent highlight, got " + ru);

        String enText = "Deliver 150 units within 30 days for 50,000 credits.";
        List<String> en = CoopDialogSpectatorState.extractNumberHighlights(enText);
        assertTrue(en.contains("150 units"), "Expected EN units highlight, got " + en);
        assertTrue(en.contains("30 days"), "Expected EN days highlight, got " + en);
        assertTrue(en.contains("50,000 credits"), "Expected EN credits highlight, got " + en);
    }

    @Test
    void votePayloadRoundTripsThroughCoopMessages() {
        CoopDialogSpectatorState.VotePayload vote = new CoopDialogSpectatorState.VotePayload(
                "guest-dlg-3", "Artur", 2, "Accept the contract");
        String body = CoopDialogSpectatorState.encodeVote(vote);
        CoopMessages.Message msg = CoopMessages.dialogVote("sess-1", 42L, 1_000L, body);

        assertEquals(CoopMessages.Type.DIALOG_VOTE, msg.type());
        assertFalse(CoopMessages.isReliableOneShot(CoopMessages.Type.DIALOG_SYNC));
        assertFalse(CoopMessages.isReliableOneShot(CoopMessages.Type.DIALOG_VOTE));

        CoopDialogSpectatorState.VotePayload decoded =
                CoopDialogSpectatorState.decodeVote(CoopMessages.parseBody(msg));
        assertNotNull(decoded);
        assertEquals("guest-dlg-3", decoded.dialogId());
        assertEquals("Artur", decoded.voterName());
        assertEquals(2, decoded.optionIndex());
        assertEquals("Accept the contract", decoded.optionText());
    }

    @Test
    void autoPullRespectsManualDismissPerDialogIdAndResumesForNextDialog() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        CoopDialogSpectatorState.SyncPayload dlg1 = new CoopDialogSpectatorState.SyncPayload(
                "dlg-1", "p1", "Host", "corvus", "DIALOG", true, "Corvus", "",
                List.of("Hello"),
                List.of(new CoopDialogSpectatorState.OptionView("Hi", true)),
                List.of(), List.of(),
                -1, 0.5f, 0.5f, -1, "");
        state.applyRemoteSync(dlg1);
        assertTrue(state.shouldAutoOpenSpectator("corvus"));

        state.markDismissedByUser("dlg-1");
        assertFalse(state.shouldAutoOpenSpectator("corvus"));
        state.applyRemoteSync(dlg1);
        assertFalse(state.shouldAutoOpenSpectator("corvus"));

        state.applyRemoteSync(new CoopDialogSpectatorState.SyncPayload(
                "dlg-1", "p1", "Host", "corvus", "DIALOG", false, "", "",
                List.of(), List.of(), List.of(), List.of(), -1, 0.5f, 0.5f, -1, ""));
        assertNull(state.activeRemoteDialog());

        CoopDialogSpectatorState.SyncPayload dlg2 = new CoopDialogSpectatorState.SyncPayload(
                "dlg-2", "p1", "Host", "corvus", "DIALOG", true, "Kazeron", "",
                List.of("New encounter"),
                List.of(new CoopDialogSpectatorState.OptionView("Hail", true)),
                List.of(), List.of(),
                0, 0.2f, 0.8f, -1, "");
        state.applyRemoteSync(dlg2);
        assertTrue(state.shouldAutoOpenSpectator("corvus"));
    }

    @Test
    void speakerVoteBannerFormatsAndExpires() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        CoopUiLang.setRussian(true);
        state.recordIncomingVote(new CoopDialogSpectatorState.VotePayload(
                "dlg-5", "Игорь", 0, "Открыть торговлю"), 10_000L);

        assertEquals(0, state.incomingVotedIndexFor("dlg-5"));
        assertEquals("Игорь", state.incomingVoterNameFor("dlg-5"));
        assertEquals("[Голос] Игорь советует: «Открыть торговлю»", state.speakerVoteBanner(15_000L));
        assertEquals("", state.speakerVoteBanner(25_000L));
    }

    @Test
    void pluginFilterBlocksInternalCoopUiDialogs() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        CoopDialogSpectatorPlugin internal = new CoopDialogSpectatorPlugin(state, null, null);
        assertFalse(CoopDialogSpectatorState.isSpectatablePlugin(internal));
        assertFalse(CoopDialogSpectatorState.isSpectatablePlugin(null));

        InteractionDialogPlugin dummyInCoopUi = new InteractionDialogPlugin() {
            @Override public void init(InteractionDialogAPI dialog) {}
            @Override public void optionSelected(String optionText, Object optionData) {}
            @Override public void optionMousedOver(String optionText, Object optionData) {}
            @Override public void advance(float amount) {}
            @Override public void backFromEngagement(EngagementResultAPI battleResult) {}
            @Override public Object getContext() { return null; }
            @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }
        };
        assertFalse(CoopDialogSpectatorState.isSpectatablePlugin(dummyInCoopUi));
    }

    @Test
    void dismissedDialogCanBeRejoinedRepeatedlyAndShowsRejoinBanner() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        CoopDialogSpectatorState.SyncPayload dlg = new CoopDialogSpectatorState.SyncPayload(
                "host-dlg-9", "host", "Артур", "corvus", "DIALOG", true, "Jangala", "",
                List.of("Welcome to Jangala."),
                List.of(new CoopDialogSpectatorState.OptionView("Open market", true)),
                List.of(), List.of(),
                -1, 0.5f, 0.5f, -1, "");
        state.applyRemoteSync(dlg);

        // Before dismissal: auto-opens, no rejoin banner needed.
        assertTrue(state.shouldAutoOpenSpectator("corvus"));
        assertFalse(state.hasRejoinableRemoteDialog("corvus"));
        assertEquals("", state.spectatorRejoinBanner("corvus"));
        assertEquals("Артур — Jangala", state.activeRemoteDialogLabel());

        // User accidentally closes the spectator window -> banner appears, auto-open pauses.
        state.markDismissedByUser("host-dlg-9");
        assertFalse(state.shouldAutoOpenSpectator("corvus"));
        assertTrue(state.hasRejoinableRemoteDialog("corvus"));
        assertFalse(state.hasRejoinableRemoteDialog("askonia"));

        CoopUiLang.setRussian(true);
        String ruBanner = state.spectatorRejoinBanner("corvus");
        assertTrue(ruBanner.contains("Артур"), "RU banner should include speaker: " + ruBanner);
        assertTrue(ruBanner.contains("Jangala"), "RU banner should include target: " + ruBanner);
        assertTrue(ruBanner.contains("F6"), "RU banner should mention F6: " + ruBanner);

        CoopUiLang.setRussian(false);
        String enBanner = state.spectatorRejoinBanner("corvus");
        assertTrue(enBanner.contains("Артур"), "EN banner should include speaker: " + enBanner);
        assertTrue(enBanner.contains("F6"), "EN banner should mention F6: " + enBanner);

        // Player clicks banner / presses F6 -> spectator reopens immediately, local vote preserved.
        state.recordLocalVote("host-dlg-9", 0);
        assertTrue(state.requestReopenDismissed());
        assertTrue(state.shouldAutoOpenSpectator("corvus"));
        assertFalse(state.hasRejoinableRemoteDialog("corvus"));
        assertEquals(0, state.localVotedIndexFor("host-dlg-9"));

        // Player can dismiss and rejoin again during the same station conversation.
        state.markDismissedByUser("host-dlg-9");
        assertFalse(state.shouldAutoOpenSpectator("corvus"));
        assertTrue(state.hasRejoinableRemoteDialog("corvus"));

        // Once the partner closes the station dialog, rejoin banner & availability clear.
        state.applyRemoteSync(new CoopDialogSpectatorState.SyncPayload(
                "host-dlg-9", "host", "Артур", "corvus", "DIALOG", false, "", "",
                List.of(), List.of(), List.of(), List.of(), -1, 0.5f, 0.5f, -1, ""));
        assertFalse(state.hasActiveRemoteDialog());
        assertFalse(state.hasRejoinableRemoteDialog("corvus"));
        assertFalse(state.requestReopenDismissed());
        assertEquals("", state.spectatorRejoinBanner("corvus"));
    }

    // ---- the window must never be a dead end -------------------------------------------------------

    /** Minimal open/closed payload; the auto-close rules only look at the id and the open flag. */
    private static CoopDialogSpectatorState.SyncPayload payload(String dialogId, boolean open) {
        return new CoopDialogSpectatorState.SyncPayload(
                dialogId, "guest-1", "Артур", "corvus", "DIALOG", open, "Jangala", "",
                open ? List.of("Welcome to Jangala.") : List.of(),
                open ? List.of(new CoopDialogSpectatorState.OptionView("Open market", true)) : List.of(),
                List.of(), List.of(), -1, 0.5f, 0.5f, -1, "");
    }

    /** A dialog whose option panel records what was added to it, and nothing else. */
    private static InteractionDialogAPI fakeDialog(java.util.List<Object> addedOptions) {
        com.fs.starfarer.api.campaign.OptionPanelAPI options =
                (com.fs.starfarer.api.campaign.OptionPanelAPI) java.lang.reflect.Proxy.newProxyInstance(
                        com.fs.starfarer.api.campaign.OptionPanelAPI.class.getClassLoader(),
                        new Class<?>[] {com.fs.starfarer.api.campaign.OptionPanelAPI.class},
                        (proxy, method, args) -> {
                            if ("addOption".equals(method.getName()) && args != null && args.length >= 2) {
                                addedOptions.add(args[1]);
                            }
                            return defaultValue(method.getReturnType());
                        });
        return (InteractionDialogAPI) java.lang.reflect.Proxy.newProxyInstance(
                InteractionDialogAPI.class.getClassLoader(),
                new Class<?>[] {InteractionDialogAPI.class},
                (proxy, method, args) -> "getOptionPanel".equals(method.getName())
                        ? options : defaultValue(method.getReturnType()));
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }

    @Test
    void theSpectatorWindowAlwaysCarriesACloseOption() {
        CoopUiLang.setRussian(true);
        assertEquals("Закрыть окно наблюдения (Esc)", CoopDialogSpectatorPlugin.closeOptionLabel());
        CoopUiLang.setRussian(false);
        assertEquals("Close the observation window (Esc)", CoopDialogSpectatorPlugin.closeOptionLabel());
        CoopUiLang.setRussian(true);

        // init() must put that option on the dialog's own option panel - not only inside the custom
        // panel, which is the half that used to be empty when the window became a dead end.
        java.util.List<Object> added = new java.util.ArrayList<>();
        CoopDialogSpectatorPlugin plugin =
                new CoopDialogSpectatorPlugin(new CoopDialogSpectatorState(), null, null);
        plugin.init(fakeDialog(added));

        assertTrue(added.contains(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID),
                "the close option must be on the panel, got " + added);
    }

    @Test
    void choosingTheCloseOptionDismissesTheWindow() {
        java.util.concurrent.atomic.AtomicInteger closed = new java.util.concurrent.atomic.AtomicInteger();
        CoopDialogSpectatorPlugin plugin = new CoopDialogSpectatorPlugin(
                new CoopDialogSpectatorState(), null, closed::incrementAndGet);

        assertFalse(plugin.isDismissedForTest());
        plugin.optionSelected(CoopDialogSpectatorPlugin.closeOptionLabel(),
                CoopDialogSpectatorPlugin.OPTION_CLOSE_ID);

        assertTrue(plugin.isDismissedForTest());
        assertEquals(1, closed.get(), "the controller is told to stop asking for the slot");
    }

    @Test
    void theObservationWindowAutoClosesOnTheThreeAbandonmentEvents() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        long opened = 10_000L;
        state.applyRemoteSync(payload("dlg-1", true), opened);

        // (1) being refreshed: the window stays.
        assertFalse(state.shouldSpectatorClose(opened + 500L, true));
        assertFalse(state.remoteDialogStale(opened + 500L));

        // (2) nothing has arrived for two seconds: the conversation on screen is over.
        long ttl = CoopDialogSpectatorState.REMOTE_DIALOG_TTL_MILLIS;
        assertFalse(state.remoteDialogStale(opened + ttl - 1L));
        assertTrue(state.remoteDialogStale(opened + ttl));
        assertTrue(state.shouldSpectatorClose(opened + ttl, true));

        // A refresh re-arms it.
        state.applyRemoteSync(payload("dlg-1", true), opened + ttl);
        assertFalse(state.shouldSpectatorClose(opened + ttl + 100L, true));

        // (3) the partner dropped: the disconnect and the reconnect grace window both land here.
        assertTrue(state.shouldSpectatorClose(opened + ttl + 100L, false));

        // (1 again) the speaker said the dialog is closed.
        state.applyRemoteSync(payload("dlg-1", false), opened + ttl + 200L);
        assertNull(state.activeRemoteDialog());
        assertTrue(state.shouldSpectatorClose(opened + ttl + 200L, true));

        // An abandoned payload can also be dropped outright rather than waited out.
        state.applyRemoteSync(payload("dlg-2", true), opened + ttl + 300L);
        assertTrue(state.hasActiveRemoteDialog());
        state.clearRemoteDialog();
        assertFalse(state.hasActiveRemoteDialog());
        assertTrue(state.shouldSpectatorClose(opened + ttl + 300L, true));
    }

    @Test
    void aDialogThatWasNeverStampedIsNeverJudgedStale() {
        // The headless and test paths carry no clock; a missing stamp must not close a live window.
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        state.applyRemoteSync(payload("dlg-1", true));
        assertEquals(0L, state.remoteDialogAtMillis());
        assertFalse(state.remoteDialogStale(System.currentTimeMillis()));
        assertFalse(state.shouldSpectatorClose(System.currentTimeMillis(), true));
    }

    // ---- R6.1: the native read-only observation window ------------------------------------------

    @Test
    void nativeWindowIsAllowedOnlyForAResolvableNonFleetTarget() {
        CoopDialogSpectatorNativeState.TargetRef market =
                new CoopDialogSpectatorNativeState.TargetRef(
                        CoopDialogSpectatorNativeState.TargetKind.MARKET, "jangala");
        CoopDialogSpectatorNativeState.TargetRef entity =
                new CoopDialogSpectatorNativeState.TargetRef(
                        CoopDialogSpectatorNativeState.TargetKind.ENTITY, "corvus_gate");
        CoopDialogSpectatorNativeState.TargetRef ownFleet =
                new CoopDialogSpectatorNativeState.TargetRef(
                        CoopDialogSpectatorNativeState.TargetKind.PLAYER_FLEET, "");
        CoopDialogSpectatorNativeState.TargetRef npcFleet =
                new CoopDialogSpectatorNativeState.TargetRef(
                        CoopDialogSpectatorNativeState.TargetKind.NPC_FLEET, "coop_fleet_7");

        // A station or a plain entity that exists on this side: the vanilla window is fine.
        assertTrue(CoopDialogSpectatorNativeState.decide("DIALOG", market, true).nativeAllowed());
        assertTrue(CoopDialogSpectatorNativeState.decide("DIALOG", entity, true).nativeAllowed());

        // Fleets are never opened natively: the engine fleet dialog joins the local player fleet to
        // a battle during init(), which is a world change before any option is pressed.
        assertFalse(CoopDialogSpectatorNativeState.decide("DIALOG", ownFleet, true).nativeAllowed());
        assertEquals(CoopDialogSpectatorNativeState.Refusal.FLEET_ENCOUNTER_UNSAFE,
                CoopDialogSpectatorNativeState.decide("DIALOG", ownFleet, true).refusal());
        assertFalse(CoopDialogSpectatorNativeState.decide("DIALOG", npcFleet, true).nativeAllowed());

        // No target at all: nothing to point a vanilla dialog at.
        assertFalse(CoopDialogSpectatorNativeState.decide("DIALOG", null, true).nativeAllowed());
        assertEquals(CoopDialogSpectatorNativeState.Refusal.NO_TARGET,
                CoopDialogSpectatorNativeState.decide("DIALOG",
                        CoopDialogSpectatorNativeState.TargetRef.NONE, true).refusal());

        // A target this side cannot resolve, and a target that is not backed by a dialog at all.
        assertEquals(CoopDialogSpectatorNativeState.Refusal.UNRESOLVED,
                CoopDialogSpectatorNativeState.decide("DIALOG", market, false).refusal());
        assertEquals(CoopDialogSpectatorNativeState.Refusal.UNRESOLVED,
                CoopDialogSpectatorNativeState.decide("DIALOG",
                        new CoopDialogSpectatorNativeState.TargetRef(
                                CoopDialogSpectatorNativeState.TargetKind.MARKET, ""), true).refusal());
        assertEquals(CoopDialogSpectatorNativeState.Refusal.NOT_A_DIALOG_VIEW,
                CoopDialogSpectatorNativeState.decide("TRADE", market, true).refusal());
        assertEquals(CoopDialogSpectatorNativeState.Refusal.NOT_A_DIALOG_VIEW,
                CoopDialogSpectatorNativeState.decide("FLEET", market, true).refusal());
    }

    @Test
    void targetDescriptorTravelsInTheSyncPayload() {
        CoopDialogSpectatorState.SyncPayload withTarget = new CoopDialogSpectatorState.SyncPayload(
                "dlg-t", "host", "Host", "corvus", "DIALOG", true, "Jangala", "",
                List.of("Welcome."), List.of(), List.of(), List.of(), -1, 0.5f, 0.5f, -1, "",
                new CoopDialogSpectatorNativeState.TargetRef(
                        CoopDialogSpectatorNativeState.TargetKind.MARKET, "jangala"));

        CoopDialogSpectatorState.SyncPayload decoded =
                CoopDialogSpectatorState.decodeSync(CoopDialogSpectatorState.encodeSync(withTarget));
        assertNotNull(decoded);
        assertEquals(CoopDialogSpectatorNativeState.TargetKind.MARKET, decoded.target().kind());
        assertEquals("jangala", decoded.target().id());

        // A payload from an older peer carries no descriptor and must read as "no target".
        CoopDialogSpectatorState.SyncPayload legacy =
                CoopDialogSpectatorState.decodeSync("{\"id\":\"x\",\"open\":true,\"sn\":\"Host\"}");
        assertNotNull(legacy);
        assertEquals(CoopDialogSpectatorNativeState.TargetKind.NONE, legacy.target().kind());
        assertEquals("", legacy.target().id());
    }

    /** Records what the wrapper and the panel actually did, with no engine behind them. */
    private static final class FakeOptionPanel {
        final java.util.List<String> optionIds = new java.util.ArrayList<>();
        final java.util.List<String> escapeOptionIds = new java.util.ArrayList<>();
        int clears;

        com.fs.starfarer.api.campaign.OptionPanelAPI proxy() {
            return (com.fs.starfarer.api.campaign.OptionPanelAPI) java.lang.reflect.Proxy.newProxyInstance(
                    com.fs.starfarer.api.campaign.OptionPanelAPI.class.getClassLoader(),
                    new Class<?>[] {com.fs.starfarer.api.campaign.OptionPanelAPI.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "hasOption" -> optionIds.contains(String.valueOf(args[0]));
                        case "hasOptions" -> !optionIds.isEmpty();
                        case "clearOptions" -> {
                            clears++;
                            optionIds.clear();
                            yield null;
                        }
                        case "addOption" -> {
                            optionIds.add(String.valueOf(args[1]));
                            yield null;
                        }
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    private static InteractionDialogAPI fakeNativeDialog(FakeOptionPanel panel,
                                                         java.util.concurrent.atomic.AtomicInteger dismisses) {
        return (InteractionDialogAPI) java.lang.reflect.Proxy.newProxyInstance(
                InteractionDialogAPI.class.getClassLoader(),
                new Class<?>[] {InteractionDialogAPI.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOptionPanel" -> panel.proxy();
                    case "setOptionOnEscape" -> {
                        panel.escapeOptionIds.add(String.valueOf(args[1]));
                        yield null;
                    }
                    case "dismiss" -> {
                        dismisses.incrementAndGet();
                        yield null;
                    }
                    default -> defaultValue(method.getReturnType());
                });
    }

    /** A vanilla-ish plugin that also re-adds a page of options the way the engine does. */
    private static final class RecordingPlugin implements InteractionDialogPlugin {
        int advances;
        int optionSelections;
        Runnable onAdvance;

        @Override public void init(InteractionDialogAPI dialog) {}
        @Override public void optionSelected(String text, Object data) { optionSelections++; }
        @Override public void optionMousedOver(String text, Object data) {}
        @Override public void advance(float amount) {
            advances++;
            if (onAdvance != null) {
                onAdvance.run();
            }
        }
        @Override public void backFromEngagement(EngagementResultAPI battleResult) {}
        @Override public Object getContext() { return null; }
        @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }
    }

    @Test
    void theReadOnlyPanelEndsUpWithExactlyOneCloseOption() {
        CoopUiLang.setRussian(true);
        FakeOptionPanel panel = new FakeOptionPanel();
        java.util.concurrent.atomic.AtomicInteger dismisses = new java.util.concurrent.atomic.AtomicInteger();
        InteractionDialogAPI dialog = fakeNativeDialog(panel, dismisses);

        // A full vanilla page, as freshly opened: every one of those would trade, jump or engage.
        panel.optionIds.add("FleetInteractionDialogPluginImpl.ENGAGE");
        panel.optionIds.add("FleetInteractionDialogPluginImpl.OPEN_COMM");

        assertTrue(CoopDialogSpectatorNativeState.enforceReadOnlyOptions(
                panel.proxy(), dialog, 2, null));
        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.optionIds);
        assertEquals(1, panel.clears);
        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.escapeOptionIds,
                "Escape must go through the same close option");

        // A steady frame: the panel provably holds only our option, so nothing is rebuilt.
        assertFalse(CoopDialogSpectatorNativeState.enforceReadOnlyOptions(
                panel.proxy(), dialog, 1, null));
        assertEquals(1, panel.clears);

        // The vanilla plugin put its next page back between frames: replaced again.
        panel.optionIds.add("RuleBasedInteractionDialogPluginImpl.BACK");
        assertTrue(CoopDialogSpectatorNativeState.enforceReadOnlyOptions(
                panel.proxy(), dialog, 2, null));
        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.optionIds);
        assertEquals(2, panel.clears);

        // Our option is present but the engine reports more than one button: rebuild rather than trust.
        assertTrue(CoopDialogSpectatorNativeState.enforceReadOnlyOptions(
                panel.proxy(), dialog, 3, null));
        assertEquals(3, panel.clears);
    }

    @Test
    void thePartnerFleetOptionIsAddedOnlyWhenTheMirrorIsHereAndNeverForwarded() {
        CoopUiLang.setRussian(true);
        FakeOptionPanel panel = new FakeOptionPanel();
        java.util.concurrent.atomic.AtomicInteger dismisses = new java.util.concurrent.atomic.AtomicInteger();
        InteractionDialogAPI dialog = fakeNativeDialog(panel, dismisses);
        RecordingPlugin vanilla = new RecordingPlugin();
        java.util.concurrent.atomic.AtomicInteger presses = new java.util.concurrent.atomic.AtomicInteger();

        CoopDialogSpectatorNativePlugin wrapper = new CoopDialogSpectatorNativePlugin(
                vanilla, dialog, new CoopDialogSpectatorState(), "dlg-partner", "Артур",
                () -> true, null, () -> true, presses::incrementAndGet);

        assertEquals(List.of(CoopDialogSpectatorNativeState.OPTION_PARTNER_FLEET_ID,
                        CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.optionIds,
                "the R6.4 row sits next to Close and nothing vanilla survives");
        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.escapeOptionIds,
                "Escape still goes through Close, never through the cards");

        wrapper.optionSelected("Показать флот напарника",
                CoopDialogSpectatorNativeState.OPTION_PARTNER_FLEET_ID);

        assertEquals(1, presses.get(), "the press reaches the pump's opener");
        assertEquals(0, vanilla.optionSelections, "the vanilla plugin never sees the option");
        assertEquals(0, dismisses.get(), "the window stays up unless the pump closes it");
    }

    @Test
    void withoutAPartnerMirrorTheNativeWindowIsCloseOnlyAgain() {
        FakeOptionPanel panel = new FakeOptionPanel();
        java.util.concurrent.atomic.AtomicInteger dismisses = new java.util.concurrent.atomic.AtomicInteger();
        RecordingPlugin vanilla = new RecordingPlugin();

        new CoopDialogSpectatorNativePlugin(vanilla, fakeNativeDialog(panel, dismisses),
                new CoopDialogSpectatorState(), "dlg-partner", "Artur", () -> true, null,
                () -> false, () -> { });

        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.optionIds,
                "no mirror in this system, no cards row");
    }

    @Test
    void theNativeWindowIsRepairedAfterEveryDelegatedFrame() {
        // The engine rebuilds options in the delegate's own advance(); the wrapper must fix the panel
        // afterwards, every frame — not once at open time.
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        state.applyRemoteSync(payload("dlg-native", true));

        FakeOptionPanel panel = new FakeOptionPanel();
        java.util.concurrent.atomic.AtomicInteger dismisses = new java.util.concurrent.atomic.AtomicInteger();
        InteractionDialogAPI dialog = fakeNativeDialog(panel, dismisses);
        RecordingPlugin vanilla = new RecordingPlugin();
        vanilla.onAdvance = () -> {
            panel.optionIds.clear();
            panel.optionIds.add("RuleBasedInteractionDialogPluginImpl.BACK");
            panel.optionIds.add("RuleBasedInteractionDialogPluginImpl.LEAVE");
        };

        CoopDialogSpectatorNativePlugin wrapper = new CoopDialogSpectatorNativePlugin(
                vanilla, dialog, state, "dlg-native", "Артур", () -> true, null);

        wrapper.advance(0.1f);
        wrapper.advance(0.1f);
        wrapper.advance(0.1f);

        assertEquals(3, vanilla.advances, "the vanilla plugin keeps running and drawing");
        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.optionIds,
                "after each frame only the close option may remain");
        assertTrue(panel.clears >= 4, "open + three frames each had to rebuild, got " + panel.clears);
        assertEquals(0, dismisses.get());
    }

    @Test
    void theNativeWindowNeverForwardsAnOptionToTheVanillaPlugin() {
        CoopDialogSpectatorState state = new CoopDialogSpectatorState();
        state.applyRemoteSync(payload("dlg-native", true));
        FakeOptionPanel panel = new FakeOptionPanel();
        java.util.concurrent.atomic.AtomicInteger dismisses = new java.util.concurrent.atomic.AtomicInteger();
        RecordingPlugin vanilla = new RecordingPlugin();
        CoopDialogSpectatorNativePlugin wrapper = new CoopDialogSpectatorNativePlugin(
                vanilla, fakeNativeDialog(panel, dismisses), state, "dlg-native", "Артур",
                () -> true, null);

        wrapper.optionSelected("Engage", "FleetInteractionDialogPluginImpl.ENGAGE");
        wrapper.optionSelected("Open comm link", "FleetInteractionDialogPluginImpl.OPEN_COMM");

        assertEquals(0, vanilla.optionSelections, "a forwarded selection would be a world change");
        assertFalse(wrapper.isDismissedForTest());
        assertEquals(List.of(CoopDialogSpectatorPlugin.OPTION_CLOSE_ID), panel.optionIds);
    }

    @Test
    void theNativeWindowAutoClosesOnTheThreeAbandonmentEventsAndOnClose() {
        CoopUiLang.setRussian(true);

        // (1) the speaker closed the dialog
        CoopDialogSpectatorState closedState = new CoopDialogSpectatorState();
        closedState.applyRemoteSync(payload("dlg-a", true), System.currentTimeMillis());
        java.util.concurrent.atomic.AtomicInteger dismissesA = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger closedCallbacks = new java.util.concurrent.atomic.AtomicInteger();
        CoopDialogSpectatorNativePlugin a = new CoopDialogSpectatorNativePlugin(
                new RecordingPlugin(), fakeNativeDialog(new FakeOptionPanel(), dismissesA),
                closedState, "dlg-a", "Артур", () -> true, closedCallbacks::incrementAndGet);
        closedState.applyRemoteSync(payload("dlg-a", false), System.currentTimeMillis());
        a.advance(0.1f);
        assertTrue(a.isDismissedForTest());
        assertEquals(1, dismissesA.get());
        assertEquals(1, closedCallbacks.get(), "the pump must forget the window");

        // (2) nothing has arrived from the speaker for the TTL
        CoopDialogSpectatorState staleState = new CoopDialogSpectatorState();
        staleState.applyRemoteSync(payload("dlg-b", true),
                System.currentTimeMillis() - CoopDialogSpectatorState.REMOTE_DIALOG_TTL_MILLIS - 5L);
        java.util.concurrent.atomic.AtomicInteger dismissesB = new java.util.concurrent.atomic.AtomicInteger();
        CoopDialogSpectatorNativePlugin b = new CoopDialogSpectatorNativePlugin(
                new RecordingPlugin(), fakeNativeDialog(new FakeOptionPanel(), dismissesB),
                staleState, "dlg-b", "Артур", () -> true, null);
        b.advance(0.1f);
        assertTrue(b.isDismissedForTest());
        assertEquals(1, dismissesB.get());

        // (3) the partner is gone
        CoopDialogSpectatorState liveState = new CoopDialogSpectatorState();
        liveState.applyRemoteSync(payload("dlg-c", true), System.currentTimeMillis());
        java.util.concurrent.atomic.AtomicInteger dismissesC = new java.util.concurrent.atomic.AtomicInteger();
        CoopDialogSpectatorNativePlugin c = new CoopDialogSpectatorNativePlugin(
                new RecordingPlugin(), fakeNativeDialog(new FakeOptionPanel(), dismissesC),
                liveState, "dlg-c", "Артур", () -> false, null);
        c.advance(0.1f);
        assertTrue(c.isDismissedForTest());
        assertEquals(1, dismissesC.get());

        // (4) the player presses "Close" (or Escape, which is bound to the same option)
        CoopDialogSpectatorState userState = new CoopDialogSpectatorState();
        userState.applyRemoteSync(payload("dlg-d", true), System.currentTimeMillis());
        FakeOptionPanel userPanel = new FakeOptionPanel();
        java.util.concurrent.atomic.AtomicInteger dismissesD = new java.util.concurrent.atomic.AtomicInteger();
        CoopDialogSpectatorNativePlugin d = new CoopDialogSpectatorNativePlugin(
                new RecordingPlugin(), fakeNativeDialog(userPanel, dismissesD),
                userState, "dlg-d", "Артур", () -> true, null);
        d.optionSelected(CoopDialogSpectatorPlugin.closeOptionLabel(),
                CoopDialogSpectatorPlugin.OPTION_CLOSE_ID);
        assertTrue(d.isDismissedForTest());
        assertEquals(1, dismissesD.get());
        assertFalse(userState.shouldAutoOpenSpectator("corvus"),
                "a window the player closed must not reopen itself");
        assertTrue(userState.hasRejoinableRemoteDialog("corvus"));
    }
}

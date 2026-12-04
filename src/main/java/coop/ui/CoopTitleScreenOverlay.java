package coop.ui;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import coop.ambient.CoopTitleScreenBridge;
import coop.config.CoopOptionsStore;
import coop.util.CoopLog;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.util.List;

/**
 * Native Starsector title-screen {@code CO-OP} card and the Host / Join configuration window.
 *
 * <p>Driven on the LWJGL main thread via {@code CoopBattleStatusCombatPlugin.advance(...)} while
 * {@code Global.getCurrentState() == GameState.TITLE}. Automatically attaches once per
 * {@code TitleScreenState.screenPanel} instance, hides whenever a vanilla modal dialog
 * (Load Game, New Game, Settings, Codex, Missions) is open, and cleans up cleanly on state exit.
 *
 * <p>Visual language: one dark-space card ({@link CoopUiTheme#CARD}), one hairline border, one
 * orange accent reserved for the single primary action, labels always above their fields, and
 * Russian by default ({@link CoopUiLang#isRussianPlayerUi()}). Geometry lives in
 * {@link CoopUiLayout} so the card chrome, the widgets and the labels share one grid.
 */
public final class CoopTitleScreenOverlay {

    /** Legacy emerald accent still read by the other co-op dialogs (chat, trade, HUD). */
    static final Color GREEN_BRIGHT = new Color(110, 255, 165);

    private static final float DOCK_W = CoopUiTheme.DOCK_W;
    private static final float DOCK_H = CoopUiTheme.DOCK_H;
    private static final float DOCK_MARGIN = CoopUiTheme.DOCK_MARGIN;
    private static final float MODAL_W = CoopUiTheme.MODAL_W;
    private static final float MODAL_H = CoopUiTheme.MODAL_H;

    // Button IDs
    private static final String ID_DOCK_CONNECT = "coop.dock.connect";
    private static final String ID_DOCK_OPEN = "coop.dock.open";
    private static final String ID_DOCK_LOAD = "coop.dock.load";
    private static final String ID_CLOSE = "coop.close";
    private static final String ID_LANG = "coop.lang";
    private static final String ID_LANG_RU = "coop.lang.ru";
    private static final String ID_LANG_EN = "coop.lang.en";
    private static final String ID_TAB_HOST = "coop.tab.host";
    private static final String ID_TAB_JOIN = "coop.tab.join";
    private static final String ID_LOOKUP_IP = "coop.host.lookupIp";
    private static final String ID_GEN_PW = "coop.host.genPw";
    private static final String ID_GEN_SEED = "coop.host.genSeed";
    private static final String ID_SIZE = "coop.host.size";
    private static final String ID_AGE = "coop.host.age";
    private static final String ID_UPNP = "coop.host.upnp";
    private static final String ID_GUESTS = "coop.host.guests";
    private static final String ID_APPLY_HOST = "coop.host.apply";
    private static final String ID_COPY_INVITE = "coop.host.copy";
    private static final String ID_PASTE_INVITE = "coop.join.paste";
    private static final String ID_APPLY_JOIN = "coop.join.apply";
    private static final String ID_DISABLE = "coop.disable";
    private static final String ID_LOBBY_READY = "coop.lobby.ready";
    private static final String ID_LOBBY_START = "coop.lobby.start";
    private static final String ID_LOBBY_LEAVE = "coop.lobby.leave";

    private static UIPanelAPI attachedScreen;
    private static CustomPanelAPI dockPanel;
    private static boolean dockRebuildPending;
    private static long dockLastRevision = -1L;
    private static boolean dockLastRussian;
    private static boolean openModalOnNextConnectError;
    private static boolean pendingOpenLoadGame;
    private static boolean launchingIntoGame;
    private static CustomPanelAPI modalPanel;
    private static boolean modalOpen;
    private static boolean rebuildPending;
    private static volatile String pendingPublicIp;
    private static boolean lookupInFlight;
    private static boolean loggedError;
    /** Scale applied to layout rects while a dialog is built into a panel narrower than 720 px. */
    private static float buildScale = 1f;

    // Active form text fields (read before rebuild / apply)
    private static TextFieldAPI playerNameField;
    private static TextFieldAPI hostAddrField;
    private static TextFieldAPI hostPortField;
    private static TextFieldAPI hostPwField;
    private static TextFieldAPI hostSeedField;
    private static TextFieldAPI guestInviteField;
    private static TextFieldAPI guestHostField;
    private static TextFieldAPI guestPortField;
    private static TextFieldAPI guestPwField;

    private CoopTitleScreenOverlay() {
    }

    /** Called every frame on the LWJGL thread from {@code CoopBattleStatusCombatPlugin}. */
    public static void onTitleFrame() {
        try {
            if (Global.getCurrentState() != GameState.TITLE) {
                coop.CoopModPlugin.markCampaignFrameEntered();
                CoopInGameLauncherSession.shared().stopPreGameLobbyOnStateExit();
                detachAll();
                return;
            }
            if (!launchingIntoGame) {
                coop.CoopModPlugin.shutdownActiveSessionOnTitleScreen();
            }
            UIPanelAPI screen = CoopTitleScreenBridge.currentTitleScreenPanel();
            if (screen == null) {
                return;
            }
            CoopInGameLauncherSession session = CoopInGameLauncherSession.shared();
            session.ensureInitialized();

            // Advance live pre-game lobby networking on the main frame thread
            if (session.tickPreGameLobby(CoopOptionsStore.system())) {
                dockRebuildPending = true;
                if (modalOpen) {
                    rebuildPending = true;
                }
                if (openModalOnNextConnectError) {
                    coop.net.CoopPreGameLobby.State lst = session.preGameLobby().state();
                    if (lst == coop.net.CoopPreGameLobby.State.ERROR) {
                        openModalOnNextConnectError = false;
                        session.setActiveTab(CoopInGameLauncherSession.Tab.JOIN);
                        modalOpen = true;
                        rebuildPending = true;
                    } else if (lst == coop.net.CoopPreGameLobby.State.IN_LOBBY
                            || lst == coop.net.CoopPreGameLobby.State.LAUNCHING) {
                        openModalOnNextConnectError = false;
                    }
                }
            }

            // Apply async IP lookup result safely on the LWJGL main thread
            String foundIp = pendingPublicIp;
            if (foundIp != null) {
                pendingPublicIp = null;
                lookupInFlight = false;
                if (!foundIp.isEmpty()) {
                    session.setHostAddress(foundIp);
                    session.setStatus(
                            session.tr("Detected IP: " + foundIp, "Определён IP: " + foundIp),
                            CoopUiTheme.ONLINE);
                } else {
                    session.setStatus(
                            session.tr("Could not detect public IP; enter manually.",
                                    "Не удалось определить IP; введите адрес вручную."),
                            CoopUiTheme.ACCENT);
                }
                if (modalOpen) {
                    rebuildPending = true;
                }
            }

            if (screen != attachedScreen) {
                detachAll();
                attachedScreen = screen;
            }
            if (launchingIntoGame) {
                removeModal();
                removeDock();
                return;
            }

            boolean vanillaDialogOpen = CoopTitleScreenBridge.isTitleScreenShowingDialog();
            if (vanillaDialogOpen) {
                removeModal();
                removeDock();
                return;
            }

            // NOTE: Never call enterGameFromTitleScreen() or openLoadGameDialog() here!
            // onTitleFrame() runs inside CoopBattleStatusCombatPlugin.advance() -> CombatEngine.advanceInner().
            // Calling TitleScreenState.menuItemSelected(Continue) there invokes CampaignEngine.resetInstance() ->
            // CombatEngine.destroyInstance(), nulling collisionChecker on the CombatEngine frame still on the stack!
            // Instead, DockPlugin.advance() / ModalPlugin.advance() run inside TitleScreenState.screenPanel.advance()
            // BEFORE CombatEngine.advance() and safely invoke flushPendingTitleActions().

            if (modalOpen) {
                removeDock();
                if (modalPanel == null || rebuildPending) {
                    rebuildPending = false;
                    attachModal(screen, session);
                }
            } else {
                if (modalPanel != null) {
                    removeModal();
                }
                long rev = session.preGameLobby().revision();
                boolean ru = CoopUiLang.isRussianPlayerUi();
                if (dockPanel == null || dockRebuildPending || rev != dockLastRevision || ru != dockLastRussian) {
                    dockRebuildPending = false;
                    dockLastRevision = rev;
                    dockLastRussian = ru;
                    attachDock(screen, session);
                }
            }
        } catch (Throwable ex) {
            if (!loggedError) {
                loggedError = true;
                CoopLog.warn(CoopTitleScreenOverlay.class, "Title screen CO-OP overlay error", ex);
            }
        }
    }

    private static void detachAll() {
        removeModal();
        removeDock();
        attachedScreen = null;
        modalOpen = false;
        rebuildPending = false;
        dockRebuildPending = false;
        dockLastRevision = -1L;
        openModalOnNextConnectError = false;
        pendingOpenLoadGame = false;
        launchingIntoGame = false;
    }

    /**
     * Executes deferred Title Screen actions (Continue/New Game auto-enter and Load Save dialog)
     * from {@code screenPanel.advance(dt)} — outside {@code CombatEngine.advanceInner()}, so
     * {@code CampaignEngine.resetInstance()} -> {@code CombatEngine.destroyInstance()} never wipes
     * an actively executing {@code CombatEngine} frame.
     */
    private static void flushPendingTitleActions() {
        try {
            if (Global.getCurrentState() != GameState.TITLE) {
                return;
            }
            if (CoopTitleScreenBridge.isTitleScreenShowingDialog()) {
                return;
            }
            if (pendingOpenLoadGame) {
                pendingOpenLoadGame = false;
                openModalOnNextConnectError = false;
                modalOpen = false;
                removeModal();
                removeDock();
                CoopTitleScreenBridge.openLoadGameDialog();
                return;
            }
            CoopInGameLauncherSession session = CoopInGameLauncherSession.shared();
            if (session.consumePendingAutoEnterGame()) {
                openModalOnNextConnectError = false;
                modalOpen = false;
                removeModal();
                removeDock();
                String savePath = session.consumePendingLoadSavePath();
                boolean entered = !savePath.isEmpty()
                        ? CoopTitleScreenBridge.loadSaveFromTitleScreen(savePath)
                        : CoopTitleScreenBridge.enterGameFromTitleScreen();
                if (entered) {
                    launchingIntoGame = true;
                } else {
                    dockRebuildPending = true;
                }
            }
        } catch (Throwable ex) {
            CoopLog.warn(CoopTitleScreenOverlay.class, "Title screen deferred action failed", ex);
        }
    }

    private static void removeDock() {
        if (attachedScreen != null && dockPanel != null) {
            try {
                attachedScreen.removeComponent(dockPanel);
            } catch (Throwable ignored) {
            }
        }
        dockPanel = null;
    }

    private static void removeModal() {
        if (attachedScreen != null && modalPanel != null) {
            try {
                attachedScreen.removeComponent(modalPanel);
            } catch (Throwable ignored) {
            }
        }
        modalPanel = null;
        clearFieldRefs();
    }

    private static void clearFieldRefs() {
        playerNameField = null;
        hostAddrField = null;
        hostPortField = null;
        hostPwField = null;
        hostSeedField = null;
        guestInviteField = null;
        guestHostField = null;
        guestPortField = null;
        guestPwField = null;
    }

    // ------------------------------------------------------------------ widget placement

    /** Places a widget on the card: layout rects are bottom-up, {@code inTL} is top-down. */
    private static void place(UIComponentAPI widget, CoopUiLayout.Rect rect, float cardH) {
        float k = buildScale;
        PositionAPI position = widget.getPosition();
        position.setSize(rect.w() * k, rect.h() * k);
        position.inTL(rect.x() * k, (cardH - rect.y() - rect.h()) * k);
    }

    /** Player-facing string: Russian unless English was chosen explicitly. */
    private static String t(String en, String ru) {
        return CoopUiLang.trPlayerUi(en, ru);
    }

    // ------------------------------------------------------------------ title screen card

    /**
     * Compact bottom-left {@code CO-OP} card: status, two information lines and three stacked
     * actions (orange primary, outlined secondary, ghost settings). 320 x 180 at a 24 px margin —
     * 76 px shorter than the old dock, which is what used to climb into the centred tutorial box.
     */
    private static void attachDock(UIPanelAPI screen, CoopInGameLauncherSession session) {
        removeDock();
        coop.net.CoopPreGameLobby lobby = session.preGameLobby();
        coop.net.CoopPreGameLobby.State lst = lobby.state();

        CustomPanelAPI panel = Global.getSettings().createCustom(DOCK_W, DOCK_H, new DockPlugin());
        TooltipMakerAPI ui = panel.createUIElement(DOCK_W, DOCK_H, false);

        // Header: wordmark left, status dot + label right (the dot is painted by DockPlugin).
        LabelAPI header = ui.addPara("CO-OP", CoopUiTheme.TEXT, 0f);
        place(header, CoopUiLayout.dockHeader(), DOCK_H);

        String badgeText = CoopUiText.dockStatus(dockState(lobby, lst), CoopUiLang.isRussianPlayerUi());
        LabelAPI badge = ui.addPara(badgeText, dockStateColor(dockState(lobby, lst)), 0f);
        badge.setAlignment(Alignment.RMID);
        place(badge, CoopUiLayout.dockStatus(), DOCK_H);

        String nick = session.lobbyName();
        LabelAPI player = ui.addPara(t("Player: ", "Игрок: ") + nick, CoopUiTheme.TEXT, 0f);
        place(player, CoopUiLayout.dockInfo(0), DOCK_H);

        boolean isHostArmed = session.armedRole() == coop.net.CoopConnectionRole.HOST;
        String modeText;
        Color modeColor;
        if (lobby.isConnected()) {
            modeText = t("Mode: lobby " + lobby.readyCount() + "/" + lobby.totalCount(),
                    "Режим: лобби " + lobby.readyCount() + "/" + lobby.totalCount());
            modeColor = CoopUiTheme.ONLINE;
        } else if (lst == coop.net.CoopPreGameLobby.State.CONNECTING) {
            modeText = t("Mode: connecting to " + session.savedJoinTargetLabel() + "…",
                    "Режим: подключение к " + session.savedJoinTargetLabel() + "…");
            modeColor = CoopUiTheme.TEXT;
        } else if (isHostArmed) {
            modeText = CoopUiText.dockModeHost(portOrDefault(session.hostPort()),
                    CoopUiLang.isRussianPlayerUi());
            modeColor = CoopUiTheme.TEXT;
        } else if (session.hasSavedJoinSettings()) {
            modeText = CoopUiText.dockModeGuest(session.savedJoinTargetLabel(),
                    CoopUiLang.isRussianPlayerUi());
            modeColor = CoopUiTheme.TEXT;
        } else {
            modeText = CoopUiText.dockModeNone(CoopUiLang.isRussianPlayerUi());
            modeColor = CoopUiTheme.MUTED;
        }
        LabelAPI mode = ui.addPara(modeText, modeColor, 0f);
        place(mode, CoopUiLayout.dockInfo(1), DOCK_H);

        // Actions, stacked: one orange primary, one outlined secondary, one ghost.
        if (lobby.isConnected()) {
            if (lobby.isHost()) {
                boolean allReady = lobby.allReady() && !lobby.isTransferringSave();
                String startLabel = lobby.isTransferringSave()
                        ? t("Save " + lobby.saveTransferPercent() + "%", "Сейв " + lobby.saveTransferPercent() + "%")
                        : allReady
                                ? t("Start session", "Старт сессии")
                                : t("Waiting " + lobby.readyCount() + "/" + lobby.totalCount(),
                                        "Ждём " + lobby.readyCount() + "/" + lobby.totalCount());
                ButtonAPI start = primaryButton(ui, startLabel, ID_LOBBY_START,
                        CoopUiLayout.dockPrimary(), DOCK_H, allReady);
                start.setEnabled(allReady);
            } else if (lobby.isLocalReady()) {
                secondaryButton(ui, t("Ready — cancel", "Готов — отменить"), ID_LOBBY_READY,
                        CoopUiLayout.dockPrimary(), DOCK_H);
            } else {
                primaryButton(ui, t("I am ready", "Я готов"), ID_LOBBY_READY,
                        CoopUiLayout.dockPrimary(), DOCK_H, true);
            }
            secondaryButton(ui, t("Copy invite", "Копировать приглашение"), ID_COPY_INVITE,
                    CoopUiLayout.dockSecondary(), DOCK_H);
            ghostButton(ui, t("Leave lobby", "Выйти из лобби"), ID_LOBBY_LEAVE,
                    CoopUiLayout.dockGhost(), DOCK_H, true);
        } else if (lst == coop.net.CoopPreGameLobby.State.CONNECTING) {
            ButtonAPI connecting = primaryButton(ui, t("Connecting…", "Подключение…"), ID_DOCK_CONNECT,
                    CoopUiLayout.dockPrimary(), DOCK_H, false);
            connecting.setEnabled(false);
            ghostButton(ui, t("Settings", "Настройки"), ID_DOCK_OPEN,
                    CoopUiLayout.dockSecondary(), DOCK_H, false);
            ghostButton(ui, t("Cancel", "Отмена"), ID_LOBBY_LEAVE,
                    CoopUiLayout.dockGhost(), DOCK_H, true);
        } else {
            primaryButton(ui, t("Connect", "Подключиться"), ID_DOCK_CONNECT,
                    CoopUiLayout.dockPrimary(), DOCK_H, true);
            secondaryButton(ui, t("Load game", "Загрузить игру"), ID_DOCK_LOAD,
                    CoopUiLayout.dockSecondary(), DOCK_H);
            ghostButton(ui, t("Settings", "Настройки"), ID_DOCK_OPEN,
                    CoopUiLayout.dockGhost(), DOCK_H, false);
        }

        panel.addUIElement(ui).inTL(0f, 0f);
        screen.addComponent(panel).inBL(DOCK_MARGIN, DOCK_MARGIN);
        screen.bringComponentToTop(panel);
        dockPanel = panel;
    }

    private static String dockState(coop.net.CoopPreGameLobby lobby,
                                    coop.net.CoopPreGameLobby.State state) {
        if (lobby.isTransferringSave()) {
            return "TRANSFER";
        }
        if (lobby.isConnected()) {
            return "ONLINE";
        }
        if (state == coop.net.CoopPreGameLobby.State.CONNECTING) {
            return "CONNECTING";
        }
        if (lobby.isLaunchTriggered()) {
            return "LAUNCHING";
        }
        if (state == coop.net.CoopPreGameLobby.State.ERROR) {
            return "ERROR";
        }
        return "OFFLINE";
    }

    private static Color dockStateColor(String state) {
        return switch (state) {
            case "ONLINE", "LAUNCHING" -> CoopUiTheme.ONLINE;
            case "CONNECTING", "TRANSFER" -> CoopUiTheme.ACCENT;
            case "ERROR" -> CoopUiTheme.DANGER;
            default -> CoopUiTheme.MUTED;
        };
    }

    // ------------------------------------------------------------------ button factories

    private static ButtonAPI primaryButton(TooltipMakerAPI ui, String text, Object id,
                                           CoopUiLayout.Rect rect, float cardH, boolean enabled) {
        ButtonAPI button = ui.addButton(text, id,
                enabled ? CoopUiTheme.ON_ACCENT : CoopUiTheme.MUTED,
                enabled ? CoopUiTheme.ACCENT : CoopUiTheme.CARD_EDGE,
                Alignment.MID, CutStyle.ALL, rect.w(), rect.h(), 0f);
        place(button, rect, cardH);
        return button;
    }

    private static ButtonAPI secondaryButton(TooltipMakerAPI ui, String text, Object id,
                                             CoopUiLayout.Rect rect, float cardH) {
        ButtonAPI button = ui.addButton(text, id,
                CoopUiTheme.TEXT, CoopUiTheme.CARD_EDGE,
                Alignment.MID, CutStyle.ALL, rect.w(), rect.h(), 0f);
        place(button, rect, cardH);
        return button;
    }

    private static ButtonAPI ghostButton(TooltipMakerAPI ui, String text, Object id,
                                         CoopUiLayout.Rect rect, float cardH, boolean danger) {
        ButtonAPI button = ui.addButton(text, id,
                danger ? CoopUiTheme.DANGER : CoopUiTheme.MUTED, CoopUiTheme.CARD,
                Alignment.MID, CutStyle.ALL, rect.w(), rect.h(), 0f);
        place(button, rect, cardH);
        return button;
    }

    private static ButtonAPI helperButton(TooltipMakerAPI ui, String text, Object id,
                                          CoopUiLayout.Rect rect, float cardH) {
        ButtonAPI button = ui.addButton(text, id,
                CoopUiTheme.MUTED, CoopUiTheme.CARD,
                Alignment.MID, CutStyle.ALL, rect.w(), rect.h(), 0f);
        place(button, rect, cardH);
        return button;
    }

    private static ButtonAPI dangerButton(TooltipMakerAPI ui, String text, Object id,
                                          CoopUiLayout.Rect rect, float cardH) {
        ButtonAPI button = ui.addButton(text, id, CoopUiTheme.ON_DANGER, CoopUiTheme.DANGER,
                Alignment.MID, CutStyle.ALL, rect.w(), rect.h(), 0f);
        place(button, rect, cardH);
        return button;
    }

    private static void label(TooltipMakerAPI ui, String text, Color color,
                              CoopUiLayout.Rect rect, float cardH) {
        LabelAPI line = ui.addPara(text == null ? "" : text, color, 0f);
        place(line, rect, cardH);
    }

    private static void caption(TooltipMakerAPI ui, String text, CoopUiLayout.Rect rect, float cardH) {
        LabelAPI line = ui.addPara(text, CoopUiTheme.MUTED, 0f);
        line.setOpacity(0.85f);
        place(line, rect, cardH);
    }

    // ------------------------------------------------------------------ Host / Join window

    private static void attachModal(UIPanelAPI screen, CoopInGameLauncherSession session) {
        removeModal();
        float screenW = Global.getSettings().getScreenWidth();
        float screenH = Math.max(Global.getSettings().getScreenHeight(), MODAL_H);
        CoopUiLayout.Rect card = CoopUiLayout.modal(screenW, screenH);

        CustomPanelAPI backdrop = Global.getSettings().createCustom(screenW, screenH,
                new ModalPlugin(card.x(), card.y(), card.w(), card.h()));
        TooltipMakerAPI ui = backdrop.createUIElement(MODAL_W, MODAL_H, false);
        buildModalContents(ui, session, MODAL_W, false, null, null);
        backdrop.addUIElement(ui).inBL(card.x(), card.y());

        screen.addComponent(backdrop).inBL(0f, 0f);
        screen.bringComponentToTop(backdrop);
        modalPanel = backdrop;
    }

    /**
     * Populates the Host / Join form into {@code ui}. Shared between the Title Screen window and
     * the in-campaign {@link CoopCampaignConnectDialog}.
     *
     * <p>Layout: 720 x 540 card, 20/16 insets on an 8 px grid; header (title + {@code RU | EN}
     * segments + close), a full-width segmented Host/Join control, one labelled row per field with
     * its helper button right of the field, an inset status band where the old build had an empty
     * third, and a single orange primary action at the bottom.
     */
    static void buildModalContents(TooltipMakerAPI ui, CoopInGameLauncherSession s, float width,
                                   boolean inCampaign, String liveSessionBanner, Runnable unused) {
        clearFieldRefs();
        // The title screen and the in-campaign window share one card; a panel narrower than 720 px
        // (the campaign interaction dialog is 580 by default) is served by scaling the same grid.
        buildScale = width > 1f
                ? Math.max(0.6f, Math.min(1.5f, width / CoopUiTheme.MODAL_W))
                : 1f;
        try {
            buildModalBody(ui, s, inCampaign, liveSessionBanner);
        } finally {
            buildScale = 1f;
        }
    }

    private static void buildModalBody(TooltipMakerAPI ui, CoopInGameLauncherSession s,
                                       boolean inCampaign, String liveSessionBanner) {
        float h = CoopUiTheme.MODAL_H;
        boolean ru = CoopUiLang.isRussianPlayerUi();

        // ---- Header: wordmark, RU | EN segmented control, close ----
        ui.setParaFont(Fonts.ORBITRON_20AABOLD);
        LabelAPI title = ui.addPara("STARSECTOR CO-OP", CoopUiTheme.TEXT, 0f);
        place(title, CoopUiLayout.modalTitle(), h);
        ui.setParaFontDefault();

        String[] segments = CoopUiLang.languageSegments();
        Color langIdle = new Color(0, 0, 0, 0);
        ButtonAPI segRu = ui.addButton(segments[0], ID_LANG_RU,
                ru ? CoopUiTheme.ON_ACCENT : CoopUiTheme.MUTED,
                ru ? CoopUiTheme.ACCENT : langIdle,
                Alignment.MID, CutStyle.ALL,
                CoopUiTheme.LANG_SEG_W, CoopUiTheme.HEADER_H, 0f);
        place(segRu, CoopUiLayout.modalLang(0), h);
        ButtonAPI segEn = ui.addButton(segments[1], ID_LANG_EN,
                !ru ? CoopUiTheme.ON_ACCENT : CoopUiTheme.MUTED,
                !ru ? CoopUiTheme.ACCENT : langIdle,
                Alignment.MID, CutStyle.ALL,
                CoopUiTheme.LANG_SEG_W, CoopUiTheme.HEADER_H, 0f);
        place(segEn, CoopUiLayout.modalLang(1), h);

        CoopUiLayout.Rect closeRect = CoopUiLayout.modalClose();
        ButtonAPI closeBtn = ui.addButton("X", ID_CLOSE, CoopUiTheme.MUTED, langIdle,
                Alignment.MID, CutStyle.NONE, closeRect.w(), closeRect.h(), 0f);
        place(closeBtn, closeRect, h);
        closeBtn.setShortcut(Keyboard.KEY_ESCAPE, true);
        attachTooltipToPrevious(ui, t("Close (Esc)", "Закрыть (Esc)"));

        // ---- Pre-game lobby view (Title Screen only, while hosting or connected) ----
        if (!inCampaign && s.isPreGameLobbyActive()) {
            buildPreGameLobbyBody(ui, s, h);
            return;
        }

        // ---- Mode tabs: a segmented control across the full inner width ----
        boolean isHost = s.activeTab() == CoopInGameLauncherSession.Tab.HOST;
        tabButton(ui, t("Host a game", "Запустить сервер"), ID_TAB_HOST, CoopUiLayout.modalTab(0), h, isHost);
        tabButton(ui, t("Join a game", "Подключиться"), ID_TAB_JOIN, CoopUiLayout.modalTab(1), h, !isHost);

        // ---- Form: labels above fields, one grid, helper buttons right of their field ----
        int row = 0;
        CoopUiLayout.Row nickRow = CoopUiLayout.row(row, false);
        if (!inCampaign) {
            caption(ui, t("Nickname in the lobby", "Ник в лобби"), nickRow.label(), h);
            playerNameField = createField(ui, nickRow.field().w(), s.playerName(), 28);
            place(playerNameField, nickRow.field(), h);
            row++;
        } else if (liveSessionBanner != null && !liveSessionBanner.isEmpty()) {
            label(ui, liveSessionBanner, CoopUiTheme.ONLINE, nickRow.field(), h);
            row++;
        }

        if (isHost) {
            buildHostBody(ui, s, row, inCampaign);
        } else {
            buildJoinBody(ui, s, row);
        }

        // ---- Status band: invitation / UPnP / hint, filling the space above the action bar ----
        String[] lines = isHost
                ? CoopUiText.hostStatusLines(safeInvite(s), portOrDefault(s.hostPort()),
                        s.portMappingAuto(), s.statusText(), ru)
                : CoopUiText.joinStatusLines(joinTarget(s), s.guestSeed(), s.statusText(), ru);
        for (int i = 0; i < 3; i++) {
            Color lineColor = i == 2 && !s.statusText().isEmpty() ? s.statusColor() : CoopUiTheme.MUTED;
            label(ui, lines[i], lineColor, CoopUiLayout.statusLine(i), h);
        }

        // ---- Action bar: ONE orange primary, secondary right-aligned, red only to disable ----
        primaryButton(ui, isHost ? t("Open host lobby", "Открыть лобби") : t("Connect to host", "Подключиться"),
                isHost ? ID_APPLY_HOST : ID_APPLY_JOIN,
                CoopUiLayout.actionPrimary(), h, true);
        if (isHost) {
            secondaryButton(ui, t("Copy invite", "Копировать приглашение"), ID_COPY_INVITE,
                    CoopUiLayout.actionSecondary(), h);
        }
        dangerButton(ui, inCampaign ? t("Disconnect", "Отключиться") : t("Disable", "Отключить"),
                ID_DISABLE, CoopUiLayout.actionDanger(), h);
    }

    private static void tabButton(TooltipMakerAPI ui, String text, Object id,
                                  CoopUiLayout.Rect rect, float cardH, boolean active) {
        ButtonAPI button = ui.addButton(text, id,
                active ? CoopUiTheme.ON_ACCENT : CoopUiTheme.MUTED,
                active ? CoopUiTheme.ACCENT : CoopUiTheme.CARD,
                Alignment.MID, CutStyle.ALL, rect.w(), rect.h(), 0f);
        place(button, rect, cardH);
    }

    /** Attaches a tooltip to the element added just before; never fatal if the API refuses. */
    private static void attachTooltipToPrevious(TooltipMakerAPI ui, String text) {
        try {
            ui.addTooltipToPrevious(new TooltipMakerAPI.TooltipCreator() {
                @Override
                public boolean isTooltipExpandable(Object tooltipParam) {
                    return false;
                }

                @Override
                public float getTooltipWidth(Object tooltipParam) {
                    return 170f;
                }

                @Override
                public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                    tooltip.addPara(text, 0f);
                }
            }, TooltipMakerAPI.TooltipLocation.LEFT);
        } catch (Throwable ignored) {
        }
    }

    private static int portOrDefault(String text) {
        int port = CoopInGameLauncherSession.parsePort(text);
        return port > 0 ? port : CoopInGameLauncherSession.DEFAULT_PORT;
    }

    private static String safeInvite(CoopInGameLauncherSession s) {
        try {
            String invite = s.buildHostInvite();
            return invite == null ? "" : invite;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String joinTarget(CoopInGameLauncherSession s) {
        String host = s.guestHost().trim();
        if (host.isEmpty()) {
            return s.hasSavedJoinSettings() ? s.savedJoinTargetLabel() : "";
        }
        return host + ":" + s.guestPort();
    }

    /**
     * Pre-game lobby view inside the same 720 x 540 card: heading, world line, roster, the status
     * band and the action bar, all on the Host / Join grid.
     */
    private static void buildPreGameLobbyBody(TooltipMakerAPI ui, CoopInGameLauncherSession s, float h) {
        coop.net.CoopPreGameLobby lobby = s.preGameLobby();
        boolean isHost = lobby.isHost();
        boolean connecting = lobby.state() == coop.net.CoopPreGameLobby.State.CONNECTING;

        LabelAPI heading = ui.addPara(connecting
                        ? t("Connecting to the host lobby…", "Подключение к лобби хоста…")
                        : t("Pre-game lobby", "Лобби ожидания"),
                CoopUiTheme.TEXT, 0f);
        place(heading, CoopUiLayout.modalTitle(), h);

        LabelAPI ready = ui.addPara(t("Ready " + lobby.readyCount() + " / " + lobby.totalCount(),
                        "Готовы " + lobby.readyCount() + " / " + lobby.totalCount()),
                CoopUiTheme.MUTED, 0f);
        ready.setAlignment(Alignment.RMID);
        place(ready, CoopUiLayout.modalTitle(), h);

        String seed = lobby.worldSeed().isEmpty() ? "—" : lobby.worldSeed();
        label(ui, t("Port " + lobby.boundPort() + "   ·   seed " + seed
                        + "   ·   size " + lobby.worldSize() + "   ·   stars " + lobby.worldAge(),
                        "Порт " + lobby.boundPort() + "   ·   сид " + seed
                                + "   ·   сектор " + lobby.worldSize() + "   ·   звёзды " + lobby.worldAge()),
                CoopUiTheme.MUTED,
                new CoopUiLayout.Rect(CoopUiTheme.MODAL_PAD_X, 452f, CoopUiLayout.innerW(), 20f), h);

        List<coop.net.CoopPreGameLobby.Member> members = lobby.members();
        float y = 424f;
        for (int i = 0; i < Math.min(6, members.size()); i++) {
            coop.net.CoopPreGameLobby.Member m = members.get(i);
            String role = m.host() ? t("[host] ", "[хост] ") : t("[guest] ", "[гость] ");
            String vault = (isHost && !m.host() && CoopTitleScreenBridge.hasPlayerSaveZipFor(m.name()))
                    ? t("  ·  save ✓", "  ·  сейв ✓") : "";
            LabelAPI name = ui.addPara(role + m.name() + vault,
                    m.host() ? CoopUiTheme.TEXT : CoopUiTheme.MUTED, 0f);
            place(name, new CoopUiLayout.Rect(CoopUiTheme.MODAL_PAD_X, y,
                    CoopUiLayout.innerW() - 150f, 24f), h);
            LabelAPI state = ui.addPara(m.ready() ? t("ready", "готов") : t("waiting", "ждёт"),
                    m.ready() ? CoopUiTheme.ONLINE : CoopUiTheme.MUTED, 0f);
            state.setAlignment(Alignment.RMID);
            place(state, new CoopUiLayout.Rect(CoopUiTheme.MODAL_W - CoopUiTheme.MODAL_PAD_X - 140f, y,
                    140f, 24f), h);
            y -= 34f;
        }

        String hint;
        if (connecting) {
            hint = t("Handshake in progress — the host must keep the lobby open.",
                    "Идёт рукопожатие — хост должен держать лобби открытым.");
        } else if (isHost) {
            hint = lobby.totalCount() <= 1
                    ? t("Waiting for a partner. Copy the invite and send it over.",
                            "Ждём напарника. Скопируйте приглашение и отправьте его.")
                    : t("Everyone who joined must be ready before the world starts.",
                            "Перед стартом мира все подключившиеся должны быть готовы.");
        } else {
            hint = t("World seed and settings come from the host; waiting for the start.",
                    "Сид и настройки мира приходят от хоста; ждём старта.");
        }
        String[] lines = { CoopUiText.truncateMiddle(safeInvite(s), 96),
                t("UPnP: " + (s.portMappingAuto() ? "automatic" : "off"),
                        "UPnP: " + (s.portMappingAuto() ? "авто" : "выкл")), hint };
        for (int i = 0; i < lines.length; i++) {
            label(ui, lines[i], CoopUiTheme.MUTED, CoopUiLayout.statusLine(i), h);
        }

        if (isHost) {
            boolean allReady = lobby.allReady() && !lobby.isTransferringSave();
            ButtonAPI start = primaryButton(ui, lobby.isTransferringSave()
                            ? t("Sending save " + lobby.saveTransferPercent() + "%",
                                    "Отправка сейва " + lobby.saveTransferPercent() + "%")
                            : allReady
                                    ? t("Start session", "Старт сессии")
                                    : t("Waiting " + lobby.readyCount() + "/" + lobby.totalCount(),
                                            "Ждём " + lobby.readyCount() + "/" + lobby.totalCount()),
                    ID_LOBBY_START, CoopUiLayout.actionPrimary(), h, allReady);
            start.setEnabled(allReady);
            secondaryButton(ui, lobby.isLocalReady() ? t("Unready", "Снять готовность")
                    : t("Mark ready", "Готов"), ID_LOBBY_READY, CoopUiLayout.actionSecondary(), h);
        } else {
            ButtonAPI readyBtn = secondaryButton(ui, lobby.isLocalReady()
                            ? t("Ready — cancel", "Готов — отменить")
                            : t("I am ready", "Я готов"),
                    ID_LOBBY_READY, CoopUiLayout.actionPrimary(), h);
            readyBtn.setEnabled(!connecting);
        }
        dangerButton(ui, isHost ? t("Close lobby", "Закрыть лобби") : t("Leave lobby", "Выйти из лобби"),
                ID_LOBBY_LEAVE, CoopUiLayout.actionDanger(), h);
    }

    private static void buildHostBody(TooltipMakerAPI ui, CoopInGameLauncherSession s, int row,
                                      boolean inCampaign) {
        // Row 1: invite address + Detect IP
        CoopUiLayout.Row addr = CoopUiLayout.row(row++, true);
        caption(ui, t("Address for the invite (public / LAN / VPN IP)",
                "Адрес для приглашения (публичный / LAN / VPN IP)"), addr.label(), MODAL_H);
        hostAddrField = createField(ui, addr.field().w(), s.hostAddress(), 120);
        place(hostAddrField, addr.field(), MODAL_H);
        helperButton(ui, lookupInFlight ? t("Detecting…", "Поиск…") : t("Detect IP", "Узнать IP"),
                ID_LOOKUP_IP, addr.helper(), MODAL_H);

        // Row 2: port + password + Random
        CoopUiLayout.Pair pair = CoopUiLayout.pairRow(row++, 140f, true);
        caption(ui, t("Port", "Порт"), pair.left().label(), MODAL_H);
        hostPortField = createField(ui, pair.left().field().w(), s.hostPort(), 6);
        place(hostPortField, pair.left().field(), MODAL_H);
        caption(ui, t("Password (optional)", "Пароль (необязательно)"), pair.right().label(), MODAL_H);
        hostPwField = createField(ui, pair.right().field().w(), s.hostPassword(), 48);
        place(hostPwField, pair.right().field(), MODAL_H);
        helperButton(ui, t("Random", "Случайный"), ID_GEN_PW, pair.right().helper(), MODAL_H);

        // Row 3: campaign seed + New seed
        CoopUiLayout.Row seed = CoopUiLayout.row(row, true);
        caption(ui, inCampaign
                        ? t("Current sector seed", "Сид текущего сектора")
                        : t("New campaign seed (keep it or generate one)",
                                "Сид новой кампании (оставьте или сгенерируйте)"),
                seed.label(), MODAL_H);
        hostSeedField = createField(ui, seed.field().w(), s.hostSeed(), 40);
        place(hostSeedField, seed.field(), MODAL_H);
        ButtonAPI newSeed = helperButton(ui, t("New seed", "Новый сид"), ID_GEN_SEED,
                seed.helper(), MODAL_H);
        newSeed.setEnabled(!inCampaign);

        // Legend: sector size / star age / UPnP, three small ghost buttons in one row
        ButtonAPI sizeBtn = ghostButton(ui, t("Sector: ", "Сектор: ") + s.sectorSizeLabel(), ID_SIZE,
                CoopUiLayout.legend(0), MODAL_H, false);
        sizeBtn.setEnabled(!inCampaign);
        ButtonAPI ageBtn = ghostButton(ui, t("Stars: ", "Звёзды: ") + s.starAgeLabel(), ID_AGE,
                CoopUiLayout.legend(1), MODAL_H, false);
        ageBtn.setEnabled(!inCampaign);
        ghostButton(ui, "UPnP: " + (s.portMappingAuto() ? t("auto", "авто") : t("off", "выкл")),
                ID_UPNP, CoopUiLayout.legend(2), MODAL_H, false);
        // R2: the session's guest capacity, beside the other launch-level knobs. It is deliberately
        // live in a campaign too: the number is read when the next session starts and by the
        // title-screen lobby on every accept, so a change here needs no restart.
        ghostButton(ui, t("Guests: ", "Гости: ") + s.guestSlots(), ID_GUESTS,
                CoopUiLayout.legend(3), MODAL_H, false);
    }

    private static void buildJoinBody(TooltipMakerAPI ui, CoopInGameLauncherSession s, int row) {
        // Row 1: coop:// invite + paste
        CoopUiLayout.Row invite = CoopUiLayout.row(row++, true);
        caption(ui, t("Paste the host's coop:// invite", "Вставьте приглашение coop:// от хоста"),
                invite.label(), MODAL_H);
        guestInviteField = createField(ui, invite.field().w(), s.guestInvite(), 256);
        place(guestInviteField, invite.field(), MODAL_H);
        helperButton(ui, t("Paste", "Вставить"), ID_PASTE_INVITE, invite.helper(), MODAL_H);

        // Row 2: host address, full width
        CoopUiLayout.Row host = CoopUiLayout.row(row++, false);
        caption(ui, t("Host address (IP or hostname)", "Адрес хоста (IP или домен)"),
                host.label(), MODAL_H);
        guestHostField = createField(ui, host.field().w(), s.guestHost(), 120);
        place(guestHostField, host.field(), MODAL_H);

        // Row 3: port + password
        CoopUiLayout.Pair pair = CoopUiLayout.pairRow(row, 140f, false);
        caption(ui, t("Port", "Порт"), pair.left().label(), MODAL_H);
        guestPortField = createField(ui, pair.left().field().w(), s.guestPort(), 6);
        place(guestPortField, pair.left().field(), MODAL_H);
        caption(ui, t("Password", "Пароль"), pair.right().label(), MODAL_H);
        guestPwField = createField(ui, pair.right().field().w(), s.guestPassword(), 48);
        place(guestPwField, pair.right().field(), MODAL_H);

        // The band the Host tab fills with its size/age legend carries the invite preview here, so
        // the Join tab has no empty strip under the password row.
        String preview;
        if (s.guestSeed().isEmpty()) {
            preview = t("The invite fills in the world seed and settings automatically.",
                    "Сид и параметры мира подставит приглашение.");
        } else {
            preview = t("From the invite: seed ", "Из приглашения: сид ") + s.guestSeed()
                    + (s.guestSectorSize().isEmpty() ? "" : "  ·  " + s.guestSectorSize())
                    + (s.guestSectorAge().isEmpty() ? "" : "  ·  " + s.guestSectorAge());
        }
        label(ui, preview, CoopUiTheme.MUTED,
                new CoopUiLayout.Rect(CoopUiTheme.MODAL_PAD_X, 162f, CoopUiLayout.innerW(), CoopUiTheme.LEGEND_H),
                MODAL_H);
    }

    private static TextFieldAPI createField(TooltipMakerAPI ui, float width, String initial, int maxChars) {
        TextFieldAPI field = ui.addTextField(width, CoopUiTheme.FIELD_H, Fonts.DEFAULT_SMALL, 0f);
        field.setMaxChars(maxChars);
        field.setHandleCtrlV(true);
        field.setBgColor(CoopUiTheme.FIELD);
        field.setBorderColor(CoopUiTheme.CARD_EDGE);
        field.setText(initial == null ? "" : initial);
        return field;
    }

    /** Copies current widget values back into {@link CoopInGameLauncherSession}. */
    static void syncFieldsToSession(CoopInGameLauncherSession s) {
        if (playerNameField != null) s.setPlayerName(playerNameField.getText());
        if (hostAddrField != null) s.setHostAddress(hostAddrField.getText());
        if (hostPortField != null) s.setHostPort(hostPortField.getText());
        if (hostPwField != null) s.setHostPassword(hostPwField.getText());
        if (hostSeedField != null) s.setHostSeed(hostSeedField.getText());
        if (guestInviteField != null) s.setGuestInvite(guestInviteField.getText());
        if (guestHostField != null) s.setGuestHost(guestHostField.getText());
        if (guestPortField != null) s.setGuestPort(guestPortField.getText());
        if (guestPwField != null) s.setGuestPassword(guestPwField.getText());
    }

    /**
     * Handles any modal button press. Returns {@code true} if the modal should rebuild,
     * or closes the modal via {@code onClose}.
     */
    static boolean handleButtonAction(Object buttonId, CoopInGameLauncherSession s,
                                      Runnable onClose, CampaignActions campaignActions) {
        if (!(buttonId instanceof String id)) {
            return false;
        }
        syncFieldsToSession(s);
        switch (id) {
            case ID_CLOSE -> {
                if (onClose != null) onClose.run();
                return false;
            }
            case ID_LANG -> {
                s.toggleLanguage();
                return true;
            }
            case ID_LANG_RU -> {
                CoopUiLang.setRussianPersisted(true);
                return true;
            }
            case ID_LANG_EN -> {
                CoopUiLang.setRussianPersisted(false);
                return true;
            }
            case ID_TAB_HOST -> {
                s.setActiveTab(CoopInGameLauncherSession.Tab.HOST);
                return true;
            }
            case ID_TAB_JOIN -> {
                s.setActiveTab(CoopInGameLauncherSession.Tab.JOIN);
                return true;
            }
            case ID_LOOKUP_IP -> {
                if (!lookupInFlight) {
                    lookupInFlight = true;
                    s.setStatus(s.tr("Detecting public IP...", "Определяем публичный IP..."),
                            CoopUiTheme.MUTED);
                    CoopTitleScreenBridge.lookupPublicIpAsync(ip -> pendingPublicIp = ip == null ? "" : ip);
                }
                return true;
            }
            case ID_GEN_PW -> {
                s.regeneratePassword();
                return true;
            }
            case ID_GEN_SEED -> {
                s.regenerateSeed();
                return true;
            }
            case ID_SIZE -> {
                s.cycleSectorSize();
                return true;
            }
            case ID_AGE -> {
                s.cycleSectorAge();
                return true;
            }
            case ID_UPNP -> {
                s.togglePortMapping();
                return true;
            }
            case ID_GUESTS -> {
                s.cycleGuestSlots();
                return true;
            }
            case ID_COPY_INVITE -> {
                s.copyHostInviteToClipboard();
                return true;
            }
            case ID_PASTE_INVITE -> {
                String clip = CoopTitleScreenBridge.readClipboard();
                if (clip.trim().isEmpty()) {
                    s.setStatus(s.tr("Clipboard is empty.", "Буфер обмена пуст."), CoopUiTheme.ACCENT);
                } else {
                    s.applyPastedInvite(clip);
                }
                return true;
            }
            case ID_APPLY_HOST -> {
                if (campaignActions != null) {
                    campaignActions.onHost(s);
                } else {
                    s.openHostLobby(CoopOptionsStore.system());
                }
                return true;
            }
            case ID_APPLY_JOIN -> {
                if (campaignActions != null) {
                    campaignActions.onJoin(s);
                } else {
                    s.joinHostLobby(CoopOptionsStore.system());
                }
                return true;
            }
            case ID_LOBBY_READY -> {
                s.toggleLobbyReady();
                return true;
            }
            case ID_LOBBY_START -> {
                s.startGameFromLobby();
                return true;
            }
            case ID_LOBBY_LEAVE -> {
                s.leavePreGameLobby();
                return true;
            }
            case ID_DISABLE -> {
                if (campaignActions != null) {
                    campaignActions.onStop(s);
                } else {
                    s.disableCoop(CoopOptionsStore.system());
                }
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    /** Optional live campaign callbacks when the form runs inside an active campaign. */
    interface CampaignActions {
        void onHost(CoopInGameLauncherSession s);
        void onJoin(CoopInGameLauncherSession s);
        void onStop(CoopInGameLauncherSession s);
    }

    static String pollPendingPublicIp() {
        String ip = pendingPublicIp;
        if (ip != null) {
            pendingPublicIp = null;
            lookupInFlight = false;
        }
        return ip;
    }

    // ---- Title Screen bottom-left compact CO-OP card plugin ----

    private static final class DockPlugin implements CustomUIPanelPlugin {
        private float px = DOCK_MARGIN;
        private float py = DOCK_MARGIN;
        private float pw = DOCK_W;
        private float ph = DOCK_H;

        @Override
        public void positionChanged(PositionAPI position) {
            if (position != null) {
                px = position.getX();
                py = position.getY();
                pw = position.getWidth();
                ph = position.getHeight();
            }
        }

        @Override
        public void renderBelow(float alphaMult) {
            drawRoundedRect(px, py, pw, ph, CoopUiTheme.DOCK_RADIUS, CoopUiTheme.CARD,
                    CoopUiTheme.CARD_ALPHA * alphaMult);
            drawRoundedBorder(px, py, pw, ph, CoopUiTheme.DOCK_RADIUS, CoopUiTheme.CARD_EDGE,
                    0.9f * alphaMult);
            // Status dot: green while online or launching, muted otherwise (the label has the words).
            coop.net.CoopPreGameLobby lobby = CoopInGameLauncherSession.shared().preGameLobby();
            String state = dockState(lobby, lobby.state());
            CoopUiLayout.Rect dot = CoopUiLayout.dockDot();
            drawDisc(px + dot.x() + dot.w() / 2f, py + dot.y() + dot.h() / 2f, dot.w() / 2f,
                    dockStateColor(state), 1f * alphaMult);
        }

        @Override public void render(float alphaMult) {}
        @Override public void advance(float amount) {
            flushPendingTitleActions();
        }
        @Override public void processInput(List<InputEventAPI> events) {}

        @Override
        public void buttonPressed(Object buttonId) {
            CoopInGameLauncherSession s = CoopInGameLauncherSession.shared();
            if (ID_DOCK_CONNECT.equals(buttonId)) {
                boolean wasHost = s.armedRole() == coop.net.CoopConnectionRole.HOST;
                boolean started = s.quickConnectLastSettings(CoopOptionsStore.system());
                if (!started) {
                    openModalOnNextConnectError = false;
                    s.setActiveTab(wasHost
                            ? CoopInGameLauncherSession.Tab.HOST
                            : CoopInGameLauncherSession.Tab.JOIN);
                    modalOpen = true;
                    rebuildPending = true;
                } else {
                    openModalOnNextConnectError = !wasHost;
                    dockRebuildPending = true;
                }
                return;
            }
            if (ID_DOCK_LOAD.equals(buttonId)) {
                openModalOnNextConnectError = false;
                pendingOpenLoadGame = true;
                return;
            }
            if (ID_DOCK_OPEN.equals(buttonId)) {
                openModalOnNextConnectError = false;
                modalOpen = true;
                rebuildPending = true;
                return;
            }
            if (ID_LOBBY_READY.equals(buttonId)) {
                s.toggleLobbyReady();
                dockRebuildPending = true;
            } else if (ID_LOBBY_START.equals(buttonId)) {
                s.startGameFromLobby();
                dockRebuildPending = true;
            } else if (ID_COPY_INVITE.equals(buttonId)) {
                s.copyHostInviteToClipboard();
                dockRebuildPending = true;
            } else if (ID_LOBBY_LEAVE.equals(buttonId)) {
                openModalOnNextConnectError = false;
                s.leavePreGameLobby();
                dockRebuildPending = true;
            }
        }
    }

    // ---- Title Screen Host / Join window plugin ----

    private static final class ModalPlugin implements CustomUIPanelPlugin {
        private final float cardX;
        private final float cardY;
        private final float cardW;
        private final float cardH;

        ModalPlugin(float cardX, float cardY, float cardW, float cardH) {
            this.cardX = cardX;
            this.cardY = cardY;
            this.cardW = cardW;
            this.cardH = cardH;
        }

        @Override public void positionChanged(PositionAPI position) {}

        @Override
        public void renderBelow(float alphaMult) {
            float screenW = Global.getSettings().getScreenWidth();
            float screenH = Global.getSettings().getScreenHeight();
            drawRect(0f, 0f, screenW, screenH, 0.02f, 0.05f, 0.08f, CoopUiTheme.DIM_ALPHA * alphaMult);
            drawRoundedRect(cardX, cardY, cardW, cardH, CoopUiTheme.MODAL_RADIUS, CoopUiTheme.CARD,
                    CoopUiTheme.MODAL_ALPHA * alphaMult);

            CoopUiLayout.Rect divider = CoopUiLayout.modalDivider();
            drawRect(cardX + divider.x(), cardY + divider.y(), divider.w(), divider.h(),
                    CoopUiTheme.CARD_EDGE, 0.75f * alphaMult);

            // Segmented Host/Join frame (the active half is filled by its own button)
            CoopUiLayout.Rect hostTab = CoopUiLayout.modalTab(0);
            CoopUiLayout.Rect joinTab = CoopUiLayout.modalTab(1);
            drawBorder(cardX + hostTab.x(), cardY + hostTab.y(), hostTab.w() + joinTab.w(), hostTab.h(),
                    CoopUiTheme.CARD_EDGE, 0.75f * alphaMult);

            // Inset status band, so the space above the action bar reads as a panel, not a hole
            CoopUiLayout.Rect band = CoopUiLayout.statusBand();
            drawRect(cardX + band.x(), cardY + band.y(), band.w(), band.h(),
                    CoopUiTheme.FIELD, 0.55f * alphaMult);
            drawBorder(cardX + band.x(), cardY + band.y(), band.w(), band.h(),
                    CoopUiTheme.CARD_EDGE, 0.6f * alphaMult);

            drawRoundedBorder(cardX, cardY, cardW, cardH, CoopUiTheme.MODAL_RADIUS, CoopUiTheme.CARD_EDGE,
                    0.95f * alphaMult);
        }

        @Override public void render(float alphaMult) {}
        @Override public void advance(float amount) {
            flushPendingTitleActions();
        }

        @Override
        public void processInput(List<InputEventAPI> events) {
            if (events == null) {
                return;
            }
            for (InputEventAPI ev : events) {
                if (ev.isConsumed()) {
                    continue;
                }
                if (ev.isKeyDownEvent() && ev.getEventValue() == Keyboard.KEY_ESCAPE) {
                    ev.consume();
                    modalOpen = false;
                    return;
                }
                if (ev.isMouseEvent()) {
                    float mx = ev.getX();
                    float my = ev.getY();
                    boolean inside = mx >= cardX && mx <= cardX + cardW
                            && my >= cardY && my <= cardY + cardH;
                    if (!inside) {
                        ev.consume();
                    }
                }
            }
        }

        @Override
        public void buttonPressed(Object buttonId) {
            boolean rebuild = handleButtonAction(buttonId, CoopInGameLauncherSession.shared(),
                    () -> modalOpen = false, null);
            if (rebuild) {
                rebuildPending = true;
            }
        }
    }

    // ------------------------------------------------------------------ raw GL chrome

    static void drawRect(float x, float y, float w, float h, float r, float g, float b, float a) {
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glColor4f(r, g, b, a);
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(x, y);
        GL11.glVertex2f(x + w, y);
        GL11.glVertex2f(x + w, y + h);
        GL11.glVertex2f(x, y + h);
        GL11.glEnd();
    }

    static void drawRect(float x, float y, float w, float h, Color color, float alpha) {
        drawRect(x, y, w, h, color.getRed() / 255f, color.getGreen() / 255f,
                color.getBlue() / 255f, alpha);
    }

    static void drawBorder(float x, float y, float w, float h, float r, float g, float b, float a) {
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glLineWidth(CoopUiTheme.HAIRLINE);
        GL11.glColor4f(r, g, b, a);
        GL11.glBegin(GL11.GL_LINE_LOOP);
        GL11.glVertex2f(x, y);
        GL11.glVertex2f(x + w, y);
        GL11.glVertex2f(x + w, y + h);
        GL11.glVertex2f(x, y + h);
        GL11.glEnd();
    }

    static void drawBorder(float x, float y, float w, float h, Color color, float alpha) {
        drawBorder(x, y, w, h, color.getRed() / 255f, color.getGreen() / 255f,
                color.getBlue() / 255f, alpha);
    }

    /** Filled rectangle with rounded corners — the card chrome the launcher also uses. */
    static void drawRoundedRect(float x, float y, float w, float h, float radius, Color color, float alpha) {
        float rad = Math.max(0f, Math.min(radius, Math.min(w, h) / 2f));
        drawRect(x + rad, y, w - rad * 2f, h, color, alpha);
        drawRect(x, y + rad, rad, h - rad * 2f, color, alpha);
        drawRect(x + w - rad, y + rad, rad, h - rad * 2f, color, alpha);

        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glColor4f(color.getRed() / 255f, color.getGreen() / 255f, color.getBlue() / 255f, alpha);
        for (int corner = 0; corner < 4; corner++) {
            float cx = (corner == 0 || corner == 3) ? x + rad : x + w - rad;
            float cy = (corner < 2) ? y + rad : y + h - rad;
            float start = (float) (Math.PI * 0.5 * corner);
            GL11.glBegin(GL11.GL_TRIANGLE_FAN);
            GL11.glVertex2f(cx, cy);
            for (int i = 0; i <= 6; i++) {
                double angle = start + (Math.PI / 2.0) * (i / 6.0);
                GL11.glVertex2f((float) (cx + Math.cos(angle) * rad),
                        (float) (cy + Math.sin(angle) * rad));
            }
            GL11.glEnd();
        }
    }

    /** 1 px outline of a rounded rectangle, drawn as a polyline (never a second filled card). */
    static void drawRoundedBorder(float x, float y, float w, float h, float radius, Color color, float alpha) {
        float rad = Math.max(0f, Math.min(radius, Math.min(w, h) / 2f));
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glLineWidth(CoopUiTheme.HAIRLINE);
        GL11.glColor4f(color.getRed() / 255f, color.getGreen() / 255f,
                color.getBlue() / 255f, alpha);
        GL11.glBegin(GL11.GL_LINE_LOOP);
        addArc(x + w - rad, y + rad, rad, -90f, 0f);
        addArc(x + w - rad, y + h - rad, rad, 0f, 90f);
        addArc(x + rad, y + h - rad, rad, 90f, 180f);
        addArc(x + rad, y + rad, rad, 180f, 270f);
        GL11.glEnd();
    }

    private static void addArc(float cx, float cy, float rad, float fromDeg, float toDeg) {
        int steps = 6;
        for (int i = 0; i <= steps; i++) {
            double angle = Math.toRadians(fromDeg + (toDeg - fromDeg) * (i / (float) steps));
            GL11.glVertex2f((float) (cx + Math.cos(angle) * rad), (float) (cy + Math.sin(angle) * rad));
        }
    }

    /** Small filled circle (the status dot). */
    static void drawDisc(float cx, float cy, float radius, Color color, float alpha) {
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glColor4f(color.getRed() / 255f, color.getGreen() / 255f, color.getBlue() / 255f, alpha);
        GL11.glBegin(GL11.GL_TRIANGLE_FAN);
        GL11.glVertex2f(cx, cy);
        for (int i = 0; i <= 12; i++) {
            double angle = Math.PI * 2.0 * i / 12.0;
            GL11.glVertex2f((float) (cx + Math.cos(angle) * radius), (float) (cy + Math.sin(angle) * radius));
        }
        GL11.glEnd();
    }
}

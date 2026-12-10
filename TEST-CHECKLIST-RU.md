# Чек-лист приёмки Starsector Coop — 0.7.0-exp.5

Сборка: **0.7.0-exp.5**, ветка `experimental` (pre-release). Один zip на обе машины; после установки
перезапустить лаунчер у обоих. Для пунктов P4a включить **Experimental mode** в лаунчере у обоих
(`coop.experimental`, per client, читается на старте).

Два вида пунктов:

- `[авто]` — держится тестом, класс назван. **Шаги:** прогнать класс (команда — `TEST-PLAN-RU.md`,
  часть 0). **Ожидание:** 0 падений. **Лог:** surefire-отчёт класса.
- `[живьём]` — нужны два клиента и глаза. **Шаги → Ожидание → Лог:** строки, которые надо скопировать
  из `starsector.log` (или из ленты, если строка UI).

**Ни один пункт `[живьём]` для 0.7.0-exp.5 ещё не пройден.** Пустая галочка значит «к проверке», а не
«проверено». Пункт, который зависит от ещё не подключённой проводки, помечен в ожидании — его нельзя
закрыть в этой сборке, и это не дефект, а граница волны.

Порядок при экономии времени: **P8 → P9 → P3 → P0 → P4b**, затем R13, R2, R1, остальное.

---

# Часть 1. R1–R13

## R1. Живой бой: надёжность

- [ ] R1.1 `[живьём]` **Шаги:** хост начинает бой, гость вступает через оффер. **Ожидание:** гость
  садится на корабль, `piloted>0`, хост видит его корабль и попадания. **Лог:**
  `Coop ALLY_BATTLE_JOIN pilot=` и `Coop ALLY_BATTLE_JOIN sent owner=`.
- [ ] R1.2 `[живьём]` **Шаги:** убить истребители носителя, выйти из боя, вернуться. **Ожидание:**
  число кораблей у обоих сходится, призраков и «застрявших» истребителей нет. **Лог:**
  `Coop live combat arena tagged fleets allies=`; после боя — `Coop applied post-battle roster to NPC`.
- [ ] R1.3 `[живьём]` **Шаги:** напарник закрывает игру (Alt+F4) в разгар арены. **Ожидание:** второй
  выходит из арены за ≤5 с, кампания цела. **Лог:** `Coop live combat: client arena session closed while the`.
- [ ] R1.4 `[авто]` `CoopLiveCombatGhostShipTest`, `CoopLiveCombatResyncTest`, `CoopStaleBattleGuardTest`,
  `CoopArenaGuardTest`, `CoopLiveCombatMultiPilotTest`, `CoopLiveControlsTest`, `CoopFollowCursorTest`,
  `CoopSpawnPlanTest`, `CoopModuleSpawnTest`, `CoopSpawnLedgerTest`, `CoopBattleBridgeMirrorTest`,
  `CoopBattleBridgeMirrorDeployTest`, `CoopMirrorDeployGuardTest`, `CoopAllyBattleTimingTest`,
  `CoopAllyBattlePumpTest`, `CoopAllyBattleTrackerTest`, `CoopLootShareTest`, `CoopRewardSplitterTest`,
  `CoopWiredOptionsAndRecoveryTest` — призраки, повторный `COMBAT_INIT`, late-init, модули, зеркала,
  тайминг `ALLY_BATTLE_*`, лут.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R2. Сессия

- [ ] R2.1 `[живьём]` **Шаги:** гость вводит неверный пароль. **Ожидание:** отказ за <2 с, внятная
  причина, хост не виснет. **Лог:** `Coop lobby rejected a guest with the wrong password`.
- [ ] R2.2 `[живьём]` **Шаги:** `coop.maxGuests=3`, три гостя играют 10 минут, четвёртый стучится.
  **Ожидание:** все три живы, четвёртый получает отказ, слоты не съезжают. **Лог:**
  `Coop handshake accepted sessionId=` на каждого; отказ в окне — `Lobby is full (3 guests)`.
- [ ] R2.3 `[живьём]` **Шаги:** кикнуть гостя из Intel → Coop Session. **Ожидание:** кикнутый выходит,
  двое других не тронуты. **Лог:** `Coop host kicked guest `.
- [ ] R2.4 `[авто]` `CoopMultiGuestHarnessTest` (три гостя, у каждого свой seed/снапшот, четвёртый
  отказан; падение одного не трогает двух; кик оставляет двух), `CoopRelayThreeClientTest` (host + 2
  guests на реальном релее), `CoopPreGameLobbyTest`, `CoopLobbyRosterTest`, `CoopSessionLeaveWatchdogTest`,
  `CoopRelayRouterTest`, `CoopRelayMultiGuestTest`, `CoopHandshakeManifestTest`, `CoopGameVersionCheckTest`,
  `CoopPlayerIdentityTest`, `CoopSaveLoadSyncTest`, `CoopUpdateCheckTest`, `CoopUpdatePlanTest`,
  `CoopUpdateInstallerTest`, `CoopBuildIdTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R3. Экономика и кампания

- [ ] R3.1 `[живьём]` **Шаги:** оба у одного рынка; партнёр забирает последний предмет, второй пытается
  купить его же. **Ожидание:** покупка отклонена с причиной, кредиты возвращены, сток не уходит в минус.
  **Лог:** `Coop applied MARKET_TXN market=` / `Coop applied host MARKET_TXN market=`; при откате —
  `Coop cannot roll back a refused MARKET_TXN:` (эта строка — WARN, приложить).
- [ ] R3.2 `[живьём]` **Шаги:** перевести кредиты партнёру. **Ожидание:** сумма приходит один раз, повтор
  не удваивает. **Лог:** `Coop credits sent amount=` и `Coop credits received amount=`.
- [ ] R3.3 `[живьём]` **Шаги:** открыть окно обмена, добавить предмет и корабль с обеих сторон, подтвердить.
  **Ожидание:** окно открывается у обоих, пауза от него локальная, предметы/корабли не дублируются.
  **Лог:** отдельных info-строк у нормального обмена нет — доказательство в UI; строк
  `Coop trade could not add`, `Coop trade could not remove`, `Coop trade could not subtract credits`
  быть не должно.
- [ ] R3.4 `[авто]` `CoopTradeHandshakeTest`, `CoopTradeTransferTest`, `CoopTradeShipSelectionTest`,
  `CoopTradeWireTest`, `CoopTradeFrameRecoveryTest`, `CoopTradePumpTest`, `CoopMarketSyncTest`,
  `CoopMarketSyncGateTest`, `CoopCampaignReplicatorMarketTxnTest`,
  `CoopCampaignReplicatorMarketTxnResultTest`, `CoopCommissionSyncTest`, `CoopCommissionRewardSyncTest`,
  `CoopCreditTransferTest`, `CoopCreditTransferLiveEngineTest`, `CoopColonyManagementTest`,
  `CoopColonyMgmtReplicatorTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R4. UX и наблюдаемость

- [ ] R4.1 `[живьём]` **Шаги:** партнёр в другой системе / в гиперпространстве / в бою; открыть F4.
  **Ожидание:** панель называет место и статус, а не «нет данных»; строки и ping не перекрыты.
  **Лог:** отдельной строки нет — доказательство в UI; WARN `Coop could not refresh the co-op panel's rows`
  быть не должно.
- [ ] R4.2 `[живьём]` **Шаги:** включить `coop.feedVerbosity=minimal`, оборвать связь на 5 с. **Ожидание:**
  строка о потере связи видна, обычный шум скрыт. **Лог:** `Coop guest link died mid-session; holding the world`;
  при настоящем рассинхроне — `Coop world fingerprint mismatch component=`.
- [ ] R4.3 `[живьём]` **Шаги:** 1280×720, открыть оверлей и ленту. **Ожидание:** ничего не обрезано,
  панель читается. **Лог:** строк нет — доказательство скриншотом окна.
- [ ] R4.4 `[авто]` `CoopFeedSeverityTest` (какая строка переживает `minimal`: `lost`/`disconnect`/
  `refused`/`too large`/`ended`/`desync` → CRITICAL, цвет и доменные слова → IMPORTANT),
  `CoopHudStateTest`, `CoopSessionStatusTest`, `CoopLinkHudTest`, `CoopOverlayHudTest`, `CoopOverlayModelTest`,
  `CoopUiLayoutTest`, `CoopPauseBannerTest`, `CoopPausePlaceTest`, `CoopUiLangDefaultTest`, `CoopUiTextTest`,
  `CoopWorldFingerprintTest`, `CoopWorldFingerprintMonitorTest`, `CoopWorldFingerprintReportTest`,
  `CoopDesyncDialogTest`, `CoopDesyncReasonTest`, `CoopOptionsPolicyTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R5. Stretch

- [ ] R5.1 `[живьём]` **Шаги:** вызвать партнёра на PvP-дуэль 1v1. **Ожидание:** бой без следов в сейве,
  результат у обоих один. **Лог:** `Coop PvP: offer ` и `Coop PvP: answered offer `.
- [ ] R5.2 `[живьём]` **Шаги:** третий пилот вступает в тот же бой. **Ожидание:** три корабля в бою,
  никто не выкинут, исход один. **Лог:** `Coop ALLY_BATTLE_JOIN pilot=` на каждого.
- [ ] R5.3 `[живьём]` **Шаги:** поднять релей, host + 2 guests, один гость отваливается. **Ожидание:**
  маршрутизация host↔guest работает, guest↔guest недоступен, выжившие играют. **Лог:**
  `Coop host registered on relay ` и `Coop guest joined relay `; отказ третьему — `lobby_full`.
- [ ] R5.4 `[авто]` `CoopRelayThreeClientTest` (реальный `CoopRelayServer` на loopback), `CoopPvpSidesTest`,
  `CoopPvpMatchTest`, `CoopPvpPolicyTest`, `CoopPvpInviteTest`, `CoopPvpResultTest`, `CoopPvpSetupTest`,
  `CoopPvpCodecTest`, `CoopLiveCombatPvpTest`, `CoopPvpCombatOverlayTest`, `CoopLiveCombatMultiClientTest`,
  `CoopContactMissionTest`, `CoopContactMissionLedgerTest`, `CoopContactMissionWatcherTest`,
  `CoopContactCompatTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R6. Верность данным

- [ ] R6.1 `[живьём]` **Шаги:** открыть карточки флота партнёра; сверить hullmods, группы оружия и фит.
  **Ожидание:** совпадает с его экраном, включая порядок групп. **Лог:**
  `Coop opened the partner fleet cards for `.
- [ ] R6.2 `[живьём]` **Шаги:** нативное окно наблюдения за боем партнёра (`CoopDialogSpectatorBridge`).
  **Ожидание:** окно показывает его бой, закрывается без залипания. **Лог:** отдельных строк нет;
  доказательство в UI. **Автотеста нет — только этот пункт.**
- [ ] R6.3 `[авто]` `CoopMirrorHullModsTest`, `CoopMirrorWeaponGroupsTest`, `CoopMirrorFitTest`,
  `CoopShipModsTest`, `CoopPartnerFleetCardsTest`, `CoopPartnerFleetDialogTest`, `CoopShipDetailTest`,
  `CoopShipDetailRebuildTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R7. 3D Sector

- [ ] R7.1 `[живьём]` **Шаги:** установлен `starsector3d`, опция `coop.integration.starsector3d` выключена,
  начать бой. **Ожидание:** живой пилотаж не стартует, кампания продолжается, в ленте честная строка.
  **Лог:** `Coop live combat: starsector3d is enabled and coop.integration.starsector3d=false - live piloting is NOT started`.
- [ ] R7.2 `[живьём]` **Шаги:** та же сборка, опция включена, начать бой. **Ожидание:** WARN о
  неподдержанном 3D-пилотаже, без падения. **Лог:**
  `Coop live combat: starsector3d is enabled and coop.integration.starsector3d=true - live piloting in a 3D battle is NOT supported yet`.
- [ ] R7.3 `[авто]` `CoopStarsector3DGuardTest` — чистая таблица `decide(3D, опция)` и детект по mod id.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёт класса, 0 падений.

## R8. Быт вдвоём

- [ ] R8.1 `[живьём]` **Шаги:** поставить метку на карте в другой системе. **Ожидание:** партнёр видит её
  за <1 с, метка не дублируется. **Лог:** `Coop map mark sent: label=` / `Coop map mark received: `.
- [ ] R8.2 `[живьём]` **Шаги:** оба сохраняются. **Ожидание:** в ленте строка «оба сохранились»,
  можно выходить. **Лог:** `Coop both players have saved; it is safe to leave the session`.
- [ ] R8.3 `[живьём]` **Шаги:** оборвать связь в бою, вернуться. **Ожидание:** возврат в арену, бой не
  начинается заново. **Лог:** `Coop battle reentry armed after a resume;`.
- [ ] R8.4 `[авто]` `CoopMarkFormatTest`, `CoopMarkKeyTest`, `CoopMarkServiceTest`, `CoopPingButtonTest`,
  `CoopPingModeTest`, `CoopPartnerWhereTest`, `CoopSaveStatusTest`, `CoopSaveStatusCodecTest`,
  `CoopReportTest`, `CoopBugReportTest`, `CoopPartnerRightsTest`, `CoopDesyncRepairMessageTest`,
  `CoopBattleReentryTest`, `CoopBattleReentryPumpTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R9. Остатки R1 в живом бою

- [ ] R9.1 `[живьём]` **Шаги:** бой у станции/крейсера: сбить модули и истребители. **Ожидание:** модули
  и wings видны обоим, fallback через 3 с не «оживляет» сбитые. **Лог:** `Coop authority spawn audit: spawned=`.
- [ ] R9.2 `[живьём]` **Шаги:** обычный бой вдвоём, добить противника, проверить дележ лута. **Ожидание:**
  доля приходит обоим, цена обломка считается один раз. **Лог:** `Coop loot split sent ` и
  `Coop loot split: ordinary battle loot value=`.
- [ ] R9.3 `[авто]` `CoopSpawnPlanTest`, `CoopModuleSpawnTest`, `CoopSpawnLedgerTest`,
  `CoopAllyBattleTimingTest`, `CoopLootShareTest`, `CoopRewardSplitterTest`,
  `CoopWiredOptionsAndRecoveryTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R10. Колонии вдвоём

- [ ] R10.1 `[живьём]` **Шаги:** два редактора одной колонии ставят в очередь одну индустрию. **Ожидание:**
  одна операция проходит, второй экземпляр не строится и не списывается дважды. **Лог:**
  `Coop colony queue op ` … ` is settled: the base it was queued on has moved`; WARN
  `Coop COLONY_MGMT queue names industry ` … `; not queued again`.
- [ ] R10.2 `[живьём]` **Шаги:** губернатор, голосование, доход колонии за месяц. **Ожидание:** кнопки
  работают у обоих, голос истекает один раз, доход делится по правилу. **Лог:**
  `Coop colony income split total=`.
- [ ] R10.3 `[авто]` `CoopColonyQueueLeaseTest` (TTL, база, идемпотентность, rebuild, `writableQueue`),
  `CoopColonyGovernanceTest`, `CoopColonyGovernorStateTest`, `CoopColonyLedgerTest`, `CoopColonyDiffTest`,
  `CoopColonyBoardTest`, `CoopColonyVoteTest`, `CoopColonyManagementTest`, `CoopColonyWireTest`,
  `CoopConstructionReplicationTest`, `CoopColonyIncomeTest`, `CoopRaidOutcomeSyncTest`,
  `CoopExpeditionWarningTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений. **Пробел:** `CoopColonyLog` своего
  теста не имеет — лента колоний только глазами.

## R11. Песочница

- [ ] R11.1 `[живьём]` **Шаги:** хост: Coop Session → «Песочница», пригласить гостя, F10, заспавнить 5
  корпусов, подождать 10 с. **Ожидание:** ни один не сдвинулся; тумблер «AI: on» двигает только свой.
  **Лог:** `Coop sandbox: panel opened by HOST`.
- [ ] R11.2 `[живьём]` **Шаги:** гость: F10, спавн, фит, посадка, выстрел по корпусу хоста. **Ожидание:**
  панель живая, хост видит корпус/посадку/попадания, результат боя не применяется. **Лог:**
  `Coop sandbox: guest panel armed (F10)` и `Coop sandbox: panel opened by GUEST`.
- [ ] R11.3 `[живьём]` **Шаги:** «Убрать все», выйти из арены, сохранить/загрузить. **Ожидание:** арена
  пуста, следов в сейве нет. **Лог:** отчёта нет; строк `Coop sandbox: could not apply the arena scene`
  и `Coop sandbox: the engine refused the arena pause` быть не должно. **В 0.7.0-exp.5 живьём не
  проверялось.**
- [ ] R11.4 `[авто]` `CoopSandboxCompatibilityTest`, `CoopSandboxHullTest`, `CoopSandboxFiltersTest`,
  `CoopSandboxVariantsTest`, `CoopSandboxFitRulesTest`, `CoopSandboxFitTest`, `CoopSandboxFitTransferTest`,
  `CoopSandboxWeaponGroupsTest`, `CoopSandboxWingsTest`, `CoopSandboxOpBudgetTest`,
  `CoopSandboxSavedFitsTest`, `CoopSandboxCatalogSavedTest`, `CoopSandboxPanelTest`, `CoopSandboxArenaTest`,
  `CoopSandboxSetupTest`, `CoopSandboxInviteTest`, `CoopSandboxInviteLedgerTest`, `CoopSandboxPolicyTest`,
  `CoopSandboxControlsTest`, `CoopSandboxSceneOpTest`, `CoopSandboxPresetsTest`,
  `CoopSandboxDiagnosticsTest`, `CoopSandboxReportTest`, `CoopSandboxStateTest`, `CoopSandboxOpTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## R12. Подкрепление в живом бою

- [ ] R12.1 `[живьём]` **Шаги:** партнёр в бою, я вступаю в него; выбрать «весь флот» / одного члена.
  **Ожидание:** оффер приходит, выбранный член появляется в арене, исход один. **Лог:**
  `Coop ALLY_JOIN_REPLY sending offer=` и `Coop reinforcement: spawned member=`.
- [ ] R12.2 `[авто]` `CoopReinforcementTest`, `CoopAllyBattleConsentTest`, `CoopAllyBattleMessageTest`,
  `CoopAllyBattlePumpTest`, `CoopAllyBattleTimingTest`, `CoopAllyBattleTrackerTest`. **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты
  классов, 0 падений.

## R13. Мир без общих пауз — сквозная приёмка

- [ ] R13.1 `[живьём]` **Шаги:** 30 минут вдвоём в разных экранах (рынок, флот, карта, интел). **Ожидание:**
  мир тикает у обоих, кредиты/груз/сток сходятся. **Лог:** `Coop sector fingerprint=` (периодическая
  строка); `Coop world fingerprint mismatch component=` быть не должно.
- [ ] R13.2 `[живьём]` **Шаги:** партнёр в бою, я прыгаю в его систему: оффер → вступить / наблюдать →
  отказ → возврат в бой → выход. **Ожидание:** ни одного состояния без выхода. **Лог:**
  `Coop R13 battle join reply offer=`; при истечении — `Coop battle join offer lapsed after `.
- [ ] R13.3 `[живьём]` **Шаги:** разъехаться по разным клеткам, сравнить объём трафика. **Ожидание:**
  `Coop sent NPC_FLEET_SET fleets=` считает только флоты своей клетки; в чужой системе движения нет.
  **Лог:** `Coop sent NPC_FLEET_SET fleets=`.
- [ ] R13.4 `[авто]` `CoopInterestRulesTest`, `CoopInterestTrackerTest`, `CoopCellTest`,
  `CoopNpcFleetReplicatorTest`, `CoopNpcFleetSetSnapshotTest`, `CoopNpcFleetSuppressorTest`,
  `CoopPauseWireTest`, `CoopSharedPauseCoordinatorTest`, `CoopPausePredicateTest`, `CoopHostPauseEdgeTest`,
  `CellStoreTest`, `CellLeaseTest`, `CellLeaseRegistryTest`, `CellVersionTest`, `CoopCellKeyTest`,
  `CoopCellLeaseLifecycleTest`, `CoopCellSnapshotCacheTest`, `CoopWriterRankTest`, `CoopFactLedgerTest`,
  `CoopFactTest`, `CoopCalendarCatchUpTest`, `CoopClockReconcilerTest`, `CoopAuthoritySpawnGateTest`,
  `CoopEngagementConsentTest`, `CoopBattleJoinPromptTest`, `CoopBattleJoinPromptBridgeTest`,
  `CoopBattleJoinPromptFeedTest`, `CoopBattleJoinPumpTest`, `CoopGuestSnapshotTest`, `CoopSaveCheckpointTest`,
  `CoopRecoveryAndHardeningTest`, `CoopReconnectCoordinatorTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

---

# Часть 2. P0–P9 (фазы R13)

## P0. Реестр GLOBAL/INTEREST/LOCAL

- [ ] P0.1 `[авто]` `CoopCellPolicyTest` — 19 видов, 7 GLOBAL / 6 INTEREST / 6 LOCAL, LOCAL никогда не
  уезжает, null — ошибка.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёт класса, 0 падений.
- [ ] P0.2 `[авто]` `CoopCellSnapshotCacheTest` — LOCAL-вид отклоняется, виды не видят друг друга,
  байтовое тело ходит туда-обратно.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёт класса, 0 падений.
- [ ] P0.3 `[живьём]` **Шаги:** докнуться до рынка, отойти и вернуться в пределах 10 минут. **Ожидание:**
  окно открывается из кэша, сток тот же, что применил `MARKET_SNAPSHOT`. **Лог:**
  `Coop adopted the cached cell state of ` … `; the host's next snapshot still wins`.
- [ ] P0.4 `[живьём]` **Шаги:** проверить, что новый производитель payload'а спрашивает реестр. **Ожидание:**
  **непроверяемо в 0.7.0-exp.5:** памп и производители NPC/обломков/боя реестр ещё не вызывают;
  отдельной строки нет. **Лог:** отдельной строки нет — реестр ещё не спрашивают. Пункт закрывается после полной проводки P0, не раньше.

## P1. NPC по клетке

- [ ] P1.1 `[живьём]` **Шаги:** разъехаться по разным системам, постоять 2 минуты. **Ожидание:** в логе
  `fleets=` только флоты своей клетки; в чужой системе никто не движется. **Лог:**
  `Coop sent NPC_FLEET_SET fleets=`.
- [ ] P1.2 `[живьём]` **Шаги:** войти в систему партнёра. **Ожидание:** NPC появляются снапшотом при
  входе, а не «доигрывают» движение за спиной. **Лог:** `Coop sent NPC_FLEET_SET fleets=` и
  `Coop NPC suppressor: ownership cell=`.
- [ ] P1.3 `[авто]` `CoopNpcFleetReplicatorTest`, `CoopNpcFleetSetSnapshotTest`, `CoopNpcFleetSuppressorTest`,
  `CoopInterestRulesTest`, `CoopInterestTrackerTest`, `CoopCellTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## P2. Экран не пауза

- [ ] P2.1 `[живьём]` **Шаги:** один держит открытым флот/карту/интел/рынок, второй летает. **Ожидание:**
  у второго кампания тикает; экран не порождает общей паузы. **Лог:** `Coop host pause edge promoted to a host intent` при этом появляться не должен (это строка голой паузы, не экрана).
- [ ] P2.2 `[живьём]` **Шаги:** явный Esc у любого, затем снятие вторым. **Ожидание:** пауза у обоих,
  в ленте назван держатель; снять может любой. **Лог:** `Coop host pause edge promoted to a host intent`,
  `Coop guest pause intent applied source=`.
- [ ] P2.3 `[живьём]` **Шаги:** открыть `REFIT`/`FLEET`/`CARGO`, смотреть на экран партнёра. **Ожидание:**
  его экран не открывается и не зеркалится. **Лог:** отдельных строк нет — доказательство в UI.
  **Автотеста на кадр «своего экрана» нет — только этот пункт.**
- [ ] P2.4 `[авто]` `CoopPauseWireTest`, `CoopSharedPauseCoordinatorTest`, `CoopPausePredicateTest`,
  `CoopHostPauseEdgeTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## P3. Владение клеткой

- [ ] P3.1 `[живьём]` **Шаги:** слететься в одну систему. **Ожидание:** ровно один adopt, ни одной
  попытки смёржить состояние; второй принимает чужое. **Лог:**
  `Coop cell lease: adopted cell=` и `Coop cell lease: cell=` … `is held by ` … `; adopting their state instead of writing`.
- [ ] P3.2 `[живьём]` **Шаги:** разъехаться. **Ожидание:** клетка отпущена, следующий вход снова даёт
  один adopt. **Лог:** `Coop cell lease: left cell=`.
- [ ] P3.3 `[авто]` `CellStoreTest`, `CellLeaseTest`, `CellLeaseRegistryTest`, `CellVersionTest`,
  `CoopCellKeyTest`, `CoopCellLeaseLifecycleTest`, `CoopWriterRankTest`, `CoopNpcCellSnapshotTest`,
  `CoopCellWreckSetTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.
- [ ] P3.4 `[живьём]` **Шаги:** войти в клетку, где партнёр уже накопил NPC/обломки. **Ожидание:**
  **непроверяемо в 0.7.0-exp.5:** `CoopNpcCellSnapshot` и `CoopCellWreckSet` — чистые модели, памп их не
  отправляет. **Лог:** строк снапшота/дельты нет — модели не подключены; это граница волны, а не дефект.

## P4. Календарь и догон

- [ ] P4a.1 `[живьём]` **Шаги:** гость на 3 дня позади; у обоих `coop.experimental=true` и
  `coop.syncCalendar=true` (политика хоста). **Ожидание:** дата гостя догоняет по одному дню за тик.
  **Лог:** `Coop experimental: calendar caught up by 1 day(s) to the host's date`.
- [ ] P4a.2 `[живьём]` **Шаги:** догон через месячную границу. **Ожидание:** месячный тик один раз на
  день, доход колонии не скачет пачкой. **Лог:** та же строка + `Coop colony income`.
- [ ] P4a.3 `[авто]` `CoopCalendarCatchUpTest`, `CoopClockReconcilerTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.
- [ ] P4b.1 `[живьём]` **Шаги:** убить NPC-флот, выйти на 2–3 минуты, зайти. **Ожидание:** флот не
  воскресает (факт `KILL_CREDIT` в ledger). **Лог:** `Coop despawned NPC fleet destroyed in`; при
  переполнении — WARN `Coop kill ledger is full (`.
- [ ] P4b.2 `[живьём]` **Шаги:** тот же реконнект, искать строку догона. **Ожидание:** **непроверяемо в
  0.7.0-exp.5:** `CoopFactCatchUp` не подключён к пампу, handshake не несёт watermark, ACK и реплея нет.
  Строки догона быть не должно; **Лог:** строки догона нет — планировщик не подключён. Пункт закрывается после проводки P4b.
- [ ] P4b.3 `[авто]` `CoopFactCatchUpTest` — план в порядке хоста, ack не откатывается, cap режет хвост,
  gap по сжатому префиксу; `CoopFactLedgerTest` — cap 4096 отказывает, а не забывает. **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты
  классов, 0 падений.

## P5. Бой и ворота спавна

- [ ] P5.1 `[живьём]` **Шаги:** начать два боя в разных системах одновременно. **Ожидание:** второй не
  затирает первый, оба живут до конца. **Лог:** `Coop BATTLE_BEGIN sent battleId=` на каждый.
- [ ] P5.2 `[авто]` `CoopAuthoritySpawnGateTest`, `CoopStaleBattleGuardTest`, `CoopEngagementConsentTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## P6. Вход в чужой бой

- [ ] P6.1 `[живьём]` **Шаги:** партнёр в бою, я прыгаю в его систему; оффер → вступить / весь флот /
  наблюдать → отказ → возврат → выход. **Ожидание:** у каждого состояния есть выход, watchdog 8 с не
  оставляет вечный баннер. **Лог:** `Coop R13 battle join reply offer=` и `Coop battle join offer lapsed after `.
- [ ] P6.2 `[авто]` `CoopBattleJoinPromptTest`, `CoopBattleJoinPromptBridgeTest`, `CoopBattleJoinPromptFeedTest`,
  `CoopBattleJoinPumpTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## P7. Живой рынок

- [ ] P7.1 `[живьём]` **Шаги:** оба у одного рынка, партнёр забирает последний предмет, я покупаю его же.
  **Ожидание:** отказ с причиной, кредиты возвращены, сток не отрицательный. **Лог:**
  `Coop applied MARKET_TXN market=`; при откате — `Coop cannot roll back a refused MARKET_TXN:`.
- [ ] P7.2 `[авто]` `CoopMarketSyncGateTest`, `CoopCampaignReplicatorMarketTxnResultTest`,
  `CoopMarketSyncTest`, `CoopCampaignReplicatorMarketTxnTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## P8. Очередь колоний на арендах

- [ ] P8.1 `[живьём]` **Шаги:** два редактора одной колонии жмут улучшение одной индустрии. **Ожидание:**
  одна операция проходит, второй экземпляр не строится. **Лог:**
  `Coop colony queue op ` … ` is settled: the base it was queued on has moved` или WARN
  `Coop COLONY_MGMT queue names industry ` … `; not queued again`.
- [ ] P8.2 `[живьём]` **Шаги:** поставить операцию и закрыть клиент автора; подождать 120 с. **Ожидание:**
  аренда истекает, запись в очереди остаётся, второй клиент не висит. **Лог:**
  `Coop colony queue op ` … ` was never confirmed within 120000 ms; its lease is dropped (the entry itself stays queued here)`.
- [ ] P8.3 `[живьём]` **Шаги:** переподключиться после операции, которой у хоста не было. **Ожидание:**
  такая операция не отправляется; общая сохраняет авторство; хозяйская принимается. **Лог:**
  `Coop colony queue for ` … ` rebuilt against the shared state: kept=` … ` dropped=` … ` adopted=`.
- [ ] P8.4 `[авто]` `CoopColonyQueueLeaseTest` (TTL, база, идемпотентность, rebuild, `writableQueue`,
  poll-интеграция), `CoopColonyManagementTest`, `CoopColonyWireTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

## P9. Сейв и реконнект

- [ ] P9.1 `[живьём]` **Шаги:** сохраниться в разных системах, выйти, зайти. **Ожидание:** клетки, бой и
  владение возвращаются те же; lease восстанавливается. **Лог:** `Coop cell lease: adopted cell=`.
- [ ] P9.2 `[живьём]` **Шаги:** докнуться, выйти/зайти, докнуться снова в пределах 10 минут. **Ожидание:**
  окно открывается из кэша, не ожидая хоста. **Лог:**
  `Coop adopted the cached cell state of ` … `; the host's next snapshot still wins`.
- [ ] P9.3 `[живьём]` **Шаги:** проверить снапшоты клеток в сейве и восстановление владения после загрузки.
  **Ожидание:** **непроверяемо в 0.7.0-exp.5:** `coop/save` хранит снапшоты гостя, но не клетки; кэш
  `CoopCellSnapshotCache` живёт в памяти сессии. **Лог:** отдельных строк нет — снапшотов клетки в сейве ещё нет. Пункт закрывается после P9a.
- [ ] P9.4 `[авто]` `CoopCellSnapshotCacheTest` (TTL, cap, виды, байты, LOCAL), `CoopCellLeaseLifecycleTest`,
  `CoopGuestSnapshotTest`, `CoopSaveCheckpointTest`, `CoopRecoveryAndHardeningTest`,
  `CoopReconnectCoordinatorTest`, `CoopSaveLoadSyncTest`.
  **Шаги:** прогнать названные классы. **Ожидание:** 0 падений. **Лог:** отчёты классов, 0 падений.

---

# Часть 3. Как закрывать

1. Сначала `[авто]`: полный прогон по `TEST-PLAN-RU.md` часть 0; каждый названный класс — 0 падений.
2. Потом `[живьём]`: один прогон, оба клиента на одном zip, Experimental mode там, где нужен P4a.
3. Галочка `[живьём]` ставится только после того, как строка из лога скопирована в отчёт. «Похоже,
   работало» — не закрытый пункт.
4. Пункты **P0.4, P3.4, P4b.2, P9.3** в 0.7.0-exp.5 закрыть нельзя: это ещё не подключённая проводка.
   Они переходят в приёмку следующей сборки, а не в «дефекты».

## Что прислать, если что-то не так

`C:/@/Starsector/starsector-core/starsector.log` — хвост со строками `Coop` вокруг момента, что нажимал,
и на какой машине (хост/гость). Для рассинхрона — `Coop world fingerprint mismatch component=` целиком.
Скриншот вместо лога не заменяет строку.

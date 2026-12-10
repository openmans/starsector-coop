# Полный план тестирования Starsector Coop

Версия сборки: **0.6.9** (стабильная) и **0.7.0-exp.4** (ветка `experimental`, часть 3b). Два вида
проверок: автоматические (гоняются одной командой) и живые двумя клиентами (только руками, другого
способа нет). Матрица «что из дорожной карты держится тестом, а что только руками» — в части 1b.

---

## Часть 0. Как запускать автоматические

```bash
export JAVA_HOME=C:/Users/Artur/hermes-tools/jdk17
G=C:/Users/Artur/.gradle/wrapper/dists/gradle-8.10.2-bin/a04bxjujx95o3nb99gddekhwo/gradle-8.10.2/bin/gradle
"$G" test -PstarsectorCore=C:/@/Starsector/starsector-core
```

Счёт брать из XML, не из хвоста лога:

```python
sum(int(x.get('tests')) for x in ElementTree.parse(p).getroot() for p in TEST-*.xml)
```

Эталон 0.6.9: **6602 теста, 0 падений, 0 ошибок, 1 skipped, 478 классов.**

Ветка `experimental` (0.7.0-exp.4), полный прогон на этой машине: **6643 теста, 0 падений, 0 ошибок,
1 skipped, 484 класса.** Счёт по пакетам в таблице ниже снят на этой ветке; на 0.6.9 он был меньше
(`coop.ui` 651, `coop.time` 112, `coop.cell` 77, `coop.net` 1234, `coop.sandbox` 216).

---

## Часть 1. Автоматические проверки: что уже гарантировано

| Пакет | Тестов | Что гарантирует |
|---|---|---|
| `coop.net` | 1235 | кадры, памп, реконнект, гандикапы, пауза-интенты, вход в чужую систему |
| `coop.campaign` | 1194 | репликация кампании, рынок, отношения, снейпшоты, гейты |
| `coop.combat` | 737 | бой, руки/стороны, согласие на бой, результат, зеркала |
| `coop.ui` | 665 | оверлей (вкл. 720p), лента (вкл. severity), локализация, панели |
| `coop.fleet` | 650 | зеркала флотов, набор по клетке, tombstone убитых, заморозка после боя |
| `coop.launcher` | 372 | обновление (коммит, staging, откат, доступ), лобби, конфиг |
| `coop.debug` | 279 | диагностика, дампы, MCP-мост |
| `coop.colony` | 222 | колонии: очередь, диффы, голосование, доход |
| `coop.sandbox` | 217 | песочница/полигон |
| `coop.save` | 129 | снапшоты гостя, индекс сейвов, SESSION_LOAD |
| `coop.time` | 123 | пауза, кластеры, `CoopPauseWire`, скоуп нажатия хоста |
| `coop.config` | 100 | опции, политика, дефолты |
| `coop.cell` | 91 | версии/аренда/запись (модель, в движок не подключена) |
| `coop.ambient` | 72 | титульный экран, фоновые мосты |
| `coop.session` | 60 | состояние сессии, реконнект, kick |
| `coop.pvp` | 57 | тренировочная арена 1v1 |
| `coop.trade` | 42 | двусторонний обмен: CONFIRM/READY/COMMITTED/ABORT |
| `coop.interest` | 37 | клетки, гистерезис 3000/3600, dwell |
| `coop.stats` | 36 | статистика сессии |
| `coop.mark` | 31 | маркер в логе |

**Что запускать точечно перед рискованной правкой**

| Менял | Гоняй |
|---|---|
| пауза/время | `coop.time.*`, `coop.net.CoopNetPumpTest` |
| бой/согласие | `coop.combat.*`, `coop.fleet.CoopAllyBattle*` |
| рынок/колонии | `coop.campaign.*`, `coop.colony.*` |
| лаунчер/обновление | `coop.launcher.*` |
| сетка/кадры | `coop.net.*` (дольше всех, ~40 с) |

---

## Часть 1b. Матрица покрытия: R0–R13

Построчный ответ на вопрос «что из `docs/ROADMAP_V2.md` уже держится автотестом, а что держится
только руками». В столбце «Автотесты» стоят **реальные классы из `src/test/java/coop/`**; если класса
нет — так и написано. Лимит сверху обязательный: **ни одна строка здесь не значит «проверено в игре»**.
Живых прогонов двумя клиентами у текущей ветки нет ни по одному разделу — см. части 2, 3b, 3c и
«Известные пробелы».

| Раздел | Автотесты (класс) | Только живьём |
|---|---|---|
| **R0** Правда в документации | Текста доков не проверяет ни один тест. Автоматически держатся только поставляемые файлы данных и опций: `config/CoopOptionsShippedFileTest`, `config/CoopOptionsRegistryTest`, `campaign/CoopRulesFileTest` | всё; приёмка R0 — это `grep` по исправленным формулировкам и `node docs/roadmap_gen.js` → `No drift`, а не тест |
| **R1** Живой бой: надёжность | призраки и флаги семплов: `combat/live/CoopLiveCombatGhostShipTest`; повторный `COMBAT_INIT` и late-init: `combat/live/CoopLiveCombatResyncTest`, `combat/CoopStaleBattleGuardTest`; арена не кампанийный бой: `combat/live/CoopArenaGuardTest`; ввод и таймауты пилота: `combat/live/CoopLiveCombatMultiPilotTest`, `CoopLiveControlsTest`, `CoopFollowCursorTest`; модули/истребители: `CoopSpawnPlanTest`, `CoopModuleSpawnTest`, `CoopSpawnLedgerTest`; зеркало партнёра: `combat/CoopBattleBridgeMirrorTest`, `CoopBattleBridgeMirrorDeployTest`, `CoopMirrorDeployGuardTest`; тайминг `ALLY_BATTLE_*`: `net/CoopAllyBattleTimingTest`, `net/CoopAllyBattlePumpTest`, `fleet/CoopAllyBattleTrackerTest`; лут-сплит: `rewards/CoopLootShareTest`, `rewards/CoopRewardSplitterTest`, `config/CoopWiredOptionsAndRecoveryTest` | сходимость `engine.getShips()` ±0 в бою с носителем после гибели истребителей; Alt+F4 напарника → выход из арены за ≤5 с; живой join через `ALLY_BATTLE_JOIN` даёт `piloted>0`; два пилота в одном бою на живых клиентах |
| **R2** Сессия | лобби и лимит гостей: `net/CoopPreGameLobbyTest`, `net/CoopNetStartupConfigTest`, `session/CoopMultiGuestTest`, `session/CoopLobbyRosterTest`; kick/leave: `net/CoopSessionLeaveWatchdogTest`; релей: `net/CoopRelayRouterTest`, `net/CoopRelayMultiGuestTest`, `net/CoopRelayTransportTest`, `launcher/CoopRelayAndDigesterTest`; хендшейк, шифрование, внятные отказы: `handshake/CoopHandshakeManifestTest`, `handshake/CoopGameVersionCheckTest`, `net/CoopTransportCodecTest`, `ui/CoopDesyncReasonTest`; имя игрока: `session/CoopPlayerIdentityTest`; `SESSION_LOAD`: `save/CoopSaveLoadSyncTest`; авто-апдейт: `launcher/CoopUpdateInstallerTest`, `launcher/CoopUpdatePlanTest`, `launcher/CoopUpdateCheckTest`, `launcher/CoopBuildIdTest` | A1–A6: неверный пароль → строка за <2 с; kick из Intel → Coop Session; `maxGuests=3` без рестарта; три гостя 10 минут; авто-обновление на настоящем новом релизе; релей живыми тремя клиентами |
| **R3** Экономика и кампания | обмен: `trade/CoopTradeHandshakeTest`, `trade/CoopTradeTransferTest`, `trade/CoopTradeShipSelectionTest`, `trade/CoopTradeWireTest`, `trade/CoopTradeFrameRecoveryTest`, `net/CoopTradePumpTest`; рынок: `campaign/CoopMarketSyncTest`, `campaign/CoopMarketSyncGateTest`, `campaign/CoopCampaignReplicatorMarketTxnTest`, `campaign/CoopCampaignReplicatorMarketTxnResultTest`; комиссии: `campaign/CoopCommissionSyncTest`, `campaign/CoopCommissionRewardSyncTest`; кредиты: `campaign/CoopCreditTransferTest`, `campaign/CoopCreditTransferLiveEngineTest`; способности/slipsurge: `campaign/CoopAbilityEffectApplierTest`, `campaign/CoopAbilityArbiterTest`, `campaign/CoopSlipstreamRecordTest`, `campaign/CoopSlipstreamWorldTest`; конфликт правок колонии (`baseContentHash`): `colony/CoopColonyManagementTest`, `campaign/CoopColonyMgmtReplicatorTest` | D1–D6; durable-сверка после обрыва ровно на commit; slipsurge гостя, видимый хосту; одновременные правки одной колонии в живом UI |
| **R4** UX и наблюдаемость | HUD и оверлей: `ui/CoopHudStateTest`, `ui/CoopSessionStatusTest`, `ui/CoopLinkHudTest`, `ui/CoopOverlayHudTest`, `ui/CoopOverlayModelTest`, `ui/CoopUiLayoutTest`; баннер паузы: `ui/CoopPauseBannerTest`, `ui/CoopPausePlaceTest`; справка: `ui/CoopSessionHelpTest`; RU/EN: `ui/CoopUiLangDefaultTest`, `ui/CoopUiTextTest`; десинк-детект: `desync/CoopWorldFingerprintTest`, `desync/CoopWorldFingerprintMonitorTest`, `desync/CoopWorldFingerprintReportTest`, `ui/CoopDesyncDialogTest`, `ui/CoopDesyncReasonTest`; политика опций (мнимые `inert`): `config/CoopOptionsPolicyTest`; фильтр ленты по `coop.feedVerbosity`: `ui/CoopFeedSeverityTest` | E3 (панель на 1280×720) и читаемость строк; реальное сравнение отпечатков двух живых движков раз в 30 с; кнопка «переслать каноническое состояние» на настоящем рассинхроне |
| **R5** Stretch | PvP-арена: `pvp/CoopPvpSidesTest`, `pvp/CoopPvpMatchTest`, `pvp/CoopPvpPolicyTest`, `pvp/CoopPvpInviteTest`, `pvp/CoopPvpResultTest`, `pvp/CoopPvpSetupTest`, `combat/live/CoopPvpCodecTest`, `combat/live/CoopLiveCombatPvpTest`, `combat/live/CoopPvpCombatOverlayTest`; двое пилотов: `combat/live/CoopLiveCombatMultiPilotTest`, `combat/live/CoopLiveCombatMultiClientTest`; релей host+2: `net/CoopRelayMultiGuestTest`; контакты/Nexerelin: `campaign/CoopContactMissionTest`, `campaign/CoopContactMissionLedgerTest`, `campaign/CoopContactMissionWatcherTest`, `campaign/CoopContactCompatTest` | дуэль PvP на двух клиентах; контактные миссии вдвоём; третий пилот в одном бою; три клиента через настоящий релей |
| **R6** Верность данным | hullmods в ростере: `fleet/CoopMirrorHullModsTest`; группы оружия: `fleet/CoopMirrorWeaponGroupsTest`; фит ростера: `fleet/CoopMirrorFitTest`, `fleet/CoopShipModsTest`; карточки флота напарника: `ui/CoopPartnerFleetCardsTest`, `ui/CoopPartnerFleetDialogTest`; детали корабля: `campaign/CoopShipDetailTest`, `campaign/CoopShipDetailRebuildTest` | R6.1 (нативное окно наблюдения): `CoopDialogSpectatorBridge` **не покрыт ни одним тестом** — только руками; совпадение индексов групп (R6.3) в бою; внешний вид карточек и станционного окна |
| **R7** 3D Sector | предохранитель: `combat/live/CoopStarsector3DGuardTest` — чистая таблица `decide(3D, опция)` и детект по mod id | бой с установленным `starsector3d`: не запускался ни разу. R7.A/R7.B законсервированы, кода нет |
| **R8** Быт вдвоём | метка: `mark/CoopMarkFormatTest`, `mark/CoopMarkKeyTest`, `mark/CoopMarkServiceTest`, `ui/CoopPingButtonTest`, `ui/CoopPingModeTest`; «где напарник»: `ui/CoopPartnerWhereTest`; «оба сохранились»: `net/CoopSaveStatusTest`, `net/CoopSaveStatusCodecTest`; отчёт: `ui/CoopReportTest`, `launcher/CoopBugReportTest`; место паузы: `ui/CoopPausePlaceTest`; обмен на расстоянии: `net/CoopTradePumpTest`; права: `ui/CoopPartnerRightsTest`; десинк-репейр: `net/CoopDesyncRepairMessageTest`; возврат в бой: `combat/live/CoopBattleReentryTest`, `net/CoopBattleReentryPumpTest` | метка за <1 с в другой системе; строка «оба сохранились»; «где он сейчас» в живом бою/на станции; возврат в арену после настоящего обрыва |
| **R9** Остатки R1 в живом бою | модули и истребители: `combat/live/CoopSpawnPlanTest`, `combat/live/CoopModuleSpawnTest`, `combat/live/CoopSpawnLedgerTest`; тайминг `ALLY_BATTLE_*` вне кампанийного тика: `net/CoopAllyBattleTimingTest`; лут-сплит обычного боя: `rewards/CoopLootShareTest`, `rewards/CoopRewardSplitterTest`; цена обломка и восстановление: `config/CoopWiredOptionsAndRecoveryTest` | модули станции/крейсера глазами (включая fallback через 3 с); по-штучные истребители у носителя; выплата доли после настоящего боя вдвоём |
| **R10** Колонии вдвоём | губернатор: `colony/CoopColonyGovernanceTest`, `colony/CoopColonyGovernorStateTest`; ledger: `colony/CoopColonyLedgerTest`; дельта и экран: `colony/CoopColonyDiffTest`, `colony/CoopColonyBoardTest`; голосование: `colony/CoopColonyVoteTest`; управление и проводка: `colony/CoopColonyManagementTest`, `colony/CoopColonyWireTest`, `campaign/CoopConstructionReplicationTest`; доход/рейды/экспедиции: `colony/CoopColonyIncomeTest`, `colony/CoopRaidOutcomeSyncTest`, `colony/CoopExpeditionWarningTest` | два редактора одной очереди постройки; кнопки губернатора в Coop Session; «вернуть половину» реальным переводом; «я иду защищать»; таймаут голосования в игре. Кольцо ленты колоний (`CoopColonyLog`) своего теста не имеет |
| **R11 / R11.2 / R11.3** Песочница | `CoopSandboxCompatibilityTest` и `sandbox/*`: `CoopSandboxHullTest`, `CoopSandboxFiltersTest`, `CoopSandboxVariantsTest`, `CoopSandboxFitRulesTest`, `CoopSandboxFitTest`, `CoopSandboxFitTransferTest`, `CoopSandboxWeaponGroupsTest`, `CoopSandboxWingsTest`, `CoopSandboxOpBudgetTest`, `CoopSandboxSavedFitsTest`, `CoopSandboxCatalogSavedTest`, `CoopSandboxPanelTest`, `CoopSandboxArenaTest`, `CoopSandboxSetupTest`, `CoopSandboxInviteTest`, `CoopSandboxInviteLedgerTest`, `CoopSandboxPolicyTest`, `CoopSandboxControlsTest`, `CoopSandboxSceneOpTest`, `CoopSandboxPresetsTest`, `CoopSandboxDiagnosticsTest`, `CoopSandboxReportTest`, `CoopSandboxStateTest`, `CoopSandboxOpTest` | весь блок S1–S8: панель на 1280×720, «спавн стоит на месте», панель у гостя, посадка и огонь гостя, выход без следов в сейве. Живой прогон 2026-12-10 нашёл два дефекта (R11.3), они починены в `0.7.0-exp.2` — **после починки живого прогона не было** |
| **R13** Мир без общих пауз | P1 клетки/интерес: `interest/CoopInterestRulesTest`, `interest/CoopInterestTrackerTest`, `interest/CoopCellTest`, `fleet/CoopNpcFleetReplicatorTest`, `fleet/CoopNpcFleetSetSnapshotTest`, `fleet/CoopNpcFleetSuppressorTest`; P2 пауза по кластеру: `time/CoopPauseWireTest`, `time/CoopSharedPauseCoordinatorTest`, `time/CoopPausePredicateTest`, `time/CoopHostPauseEdgeTest`; P3 владение клеткой: `cell/CellStoreTest`, `cell/CellLeaseTest`, `cell/CellLeaseRegistryTest`, `cell/CellVersionTest`, `cell/CoopCellKeyTest`, `cell/CoopCellLeaseLifecycleTest`, `cell/CoopCellSnapshotCacheTest`, `cell/CoopWriterRankTest`; P4 ledger и календарь: `ledger/CoopFactLedgerTest`, `ledger/CoopFactTest`, `time/CoopCalendarCatchUpTest`, `time/CoopClockReconcilerTest`; P5/P6 бой и вход в чужую систему: `combat/CoopAuthoritySpawnGateTest`, `combat/CoopStaleBattleGuardTest`, `combat/CoopEngagementConsentTest`, `combat/CoopBattleJoinPromptTest`, `combat/CoopBattleJoinPromptBridgeTest`, `combat/CoopBattleJoinPromptFeedTest`, `net/CoopBattleJoinPumpTest`; P7 рынок: `campaign/CoopMarketSyncGateTest`, `campaign/CoopCampaignReplicatorMarketTxnResultTest`; P9 сейв/реконнект: `save/CoopGuestSnapshotTest`, `save/CoopSaveCheckpointTest`, `save/CoopRecoveryAndHardeningTest`, `net/CoopReconnectCoordinatorTest` | B1–B10 и C1–C10 целиком; «30 минут вдвоём в разных экранах»; число adopt/leave за сессию; падение трафика; сценарий «партнёр в бою, я прыгаю в систему». Правило «свой экран (`REFIT`/`FLEET`/`CARGO`) не зеркалится» в коде есть, теста на кадр — нет |

### Чего нет ни в одном тесте

- **Текст документации (R0).** Проверка — только `grep` и `node docs/roadmap_gen.js`; тестов нет.
- **`CoopDialogSpectatorBridge` (R6.1).** Нативное окно наблюдения не покрыто ничем.
- **`CoopColonyLog` (R10.3).** Лента колоний (кольцо на 64 записи) своего теста не имеет; покрыта
  только дельта `CoopColonyDiff`.
- **Кадр «своего экрана» (R13 P2).** `time/CoopPausePredicateTest` и `time/CoopSharedPauseCoordinatorTest`
  держат правило паузы, но что `REFIT`/`FLEET`/`CARGO` не уезжают партнёру — не проверяет ни один тест.
- **Дедик (R13).** Решение «не делаем», кода нет, тестов нет.
- **Песочница (R11) — только в движке.** Правила и проводка покрыты, но ни одного теста на живой арене.

### Что в этой ветке добавлено в R4

`CoopFeed.inferSeverity` — какая строка ленты переживает `coop.feedVerbosity=minimal`: `shouldDisplay`
был покрыт, а **выбор** severity для `CoopFeed.post(text, colour)` — нет. Новый
`ui/CoopFeedSeverityTest` пиннит таблицу слов (`lost`/`disconnect`/`refused`/`too large`/`ended`/
`desync` → CRITICAL, цвет и доменные слова → IMPORTANT, остальное INFO) и связку
`inferSeverity → shouldDisplay`, то есть ровно то, что видит игрок на тихом режиме ленты.

---

## Часть 2. Живые проверки: полный список

Формат каждого пункта: **шаги → ожидание → доказательство**. Доказательство — всегда строка из
`starsector.log` (или отсутствие ошибки), скриншот — только дополнение.

### A. Базовый вход (R2)

| # | Шаги | Ожидание |
|---|---|---|
| A1 | Хост: создать лобби. Гость: зайти по IP | Оба видят имя друг друга, в ленте «connected» |
| A2 | Гость вводит неверный пароль | Внятная строка за <2 с, не «виснет 15 с» |
| A3 | Хост: max guests = 3, пригласить 3-х | Все входят без рестарта; четвёртый получает «лобби заполнено» |
| A4 | Kick гостя из Intel → Coop Session | Кикнутый отключён, остальные играют |
| A5 | Гость выходит и заходит заново | Реконнект без перезапуска хоста, сессия та же |
| A6 | У гостя другая версия мода | Отказ с внятным текстом про версию/дамп |

### B. Кампания и мир (R1, R3, R13 P1/P2)

| # | Шаги | Ожидание |
|---|---|---|
| B1 | Оба в одной системе, летать 5 мин | NPC двигаются одинаково, рассинхрона нет |
| B2 | Разъехаться по разным системам | Трафик падает (в логе `NPC_FLEET_SET fleets=` только своя клетка), чужие NPC стоят |
| B3 | Один в системе, второй в гиперпространстве | В ленте строка о клетке; флоты второй стороны не двигаются |
| B4 | Вход в гипер на 3000 су / выход на 3600 | Нет дребезга на границе (dwell ≥ 3 с) |
| B5 | Открыть флот/карту/интел | У партнёра кампания **тикает** (экран не пауза) |
| B6 | Явный Esc | Пауза у обоих, в ленте кто держит |
| B7 | Хост в гиперпространстве ставит паузу | Гость в системе **продолжает летать** |
| B8 | Гость в системе ставит паузу | Хост в гиперпространстве продолжает летать |
| B9 | Хост поставил паузу → гость снимает своей | Мир идёт; и наоборот |
| B10 | Оба в одной системе, пауза любого | Мир стоит у обоих |

### C. Бой (R1, R13 P5/P6)

| # | Шаги | Ожидание |
|---|---|---|
| C1 | Пираты нападают на хоста | Бой **ждёт** решения: вступить / наблюдать / симуляция |
| C2 | Не нажимать ничего 30 с | Флоты сцеплены, результат не применяется |
| C3 | «Наблюдать» | Бой идёт, исход применяется по концу |
| C4 | «Симуляция» | Быстрый исход, как в ванили |
| C5 | Гость убивает флот в бою | У хоста `despawned>0`; флот **не возвращается** через 1–2 мин |
| C6 | Хост убивает флот | У гостя то же самое |
| C7 | Победа, окно выбора → «вступить» | **Нет краша** (был фатал `getSideFor is null`) |
| C8 | Гость в бою в другой системе | Хост открывает станцию/NPC; в ленте строка про его бой |
| C9 | Хост подлетает к системе с боем | Появляется предложение вступить; отказ объяснён |
| C10 | Два боя в разных системах одновременно | Оба живут, второй не затирает первый |

### D. Экономика и обмен (R3)

| # | Шаги | Ожидание |
|---|---|---|
| D1 | Оба у одного рынка: гость покупает последний товар, хост тоже | Покупка хоста отклонена с причиной, кредиты возвращены |
| D2 | Обмен с партнёром: корабли | Применяется на обеих сторонах атомарно или ни на одной |
| D3 | Обрыв ровно в момент commit | После реконнекта состояние согласовано (сверка) |
| D4 | Комиссии: гость убивает, хост получает | Жалование/баунти выплачены один раз |
| D5 | Две правки одной колонии одновременно | Конфликт-строка, не молчаливая перезапись |
| D6 | Очередь колонии: оба жмут «улучшить» | Одна проходит, вторая в очереди с номером |

### E. Взаимодействия и UI (R4, R13)

| # | Шаги | Ожидание |
|---|---|---|
| E1 | Док станции, торговля, «Оснащение» | Окно с действиями (не пустое) |
| E2 | Оба у одной станции одновременно | Каждый открывает своё; в ленте чужие взаимодействия |
| E3 | Панель F4 при 1280×720 | Сверху, статус-строки и ping не перекрыты |
| E4 | Партнёр в другой системе | «Banan · <система> · другая система» (не «нет данных») |
| E5 | Партнёр в гиперпространстве / в бою | «· гиперпространство» / «· в бою» |
| E6 | Свой флот/фиты/груз | У партнёра **не** открываются |
| E7 | Окно обмена | Открывается у обоих; пауза от него локальная |

### F. Сейв и реконнект (R2, R13 P9)

| # | Шаги | Ожидание |
|---|---|---|
| F1 | Сохраниться в разных системах, выйти, зайти | Оба в своих системах, дата мира одна |
| F2 | Реконнект в бою | Бой не начинается заново |
| F3 | Выход на 2 минуты, возврат | Догон без скачка флота и камеры |
| F4 | SESSION_LOAD: гость загрузил кампанию | Хост получает уведомление, picker корректен |

### G. Лаунчер (0.6.7+)

| # | Шаги | Ожидание |
|---|---|---|
| G1 | «Update now» при запущенной игре | «закрой игру и запусти лаунчер снова», `mods/coop` целая |
| G2 | Скачана сборка того же номера, другой коммит | Устанавливается (в логе `Same version … different build`) |
| G3 | Обновление при выходе из игры | Встаёт само или ждёт следующего запуска, без «access denied» |
| G4 | Прерванное обновление (убить лаунчер) | При следующем старте staging либо ставится, либо чисто удаляется |

### H. Дедик/многоигрок (после R2)

| # | Шаги | Ожидание |
|---|---|---|
| H1 | 3 гостя + хост, 10 минут | Все живы, рассинхрона нет, ping в норме |
| H2 | Релей host+2 | Маршрутизация host↔guest, guest↔guest недостижим |
| H3 | Гость вылетает, возвращается | Слот перерегистрирован, остальные не тронуты |

---

## Часть 3. Протокол живой сессии

1. Обе машины: один и тот же zip, лончер перезапущен.
2. Хост запускает, гость подключается; **логи обоих** открыты на строках `Coop`.
3. Каждый блок (A…H) проходится отдельно; после блока — `grep -a -E "Coop|ERROR|Exception"` по хвосту.
4. Любое падение — сразу `starsector.log` целиком за сессию, не скриншот.
5. Если проверка не прошла — стоп, фиксируем шаг, не «пробуем ещё раз, вдруг».

**Порядок прогона при экономии времени:** C1–C7 (бой) → B7–B10 (паузы) → E1–E5 (UI) → D1–D3 (экономика)
→ F1–F3 (сейв). Остальное — по мере.

---

## Часть 3b. Экспериментальная ветка

Собирается из ветки `experimental` (идёт параллельно `main`), релизы — **pre-release** (`vX.Y.Z-exp.N`),
обычный авто-апдейт их не видит. Включается галочкой **Experimental mode** в лаунчере (`coop.experimental`,
per client, читается на старте).

| # | Шаги | Ожидание |
|---|---|---|
| X1 | Галочка выкл, запуск | В логе нет строк `Coop experimental`; поведение как в стабильной сборке |
| X2 | Галочка вкл, запуск | В логе `Coop experimental` при первом срабатывании фичи |
| X3 | Хост на 3 дня впереди (дата в сейве старше у гостя), оба с `coop.syncCalendar` | Гость догоняет по одному дню за тик, в логе `calendar caught up by 1 day(s)`; даты миссий у обоих совпадают |
| X4 | Догон на месячной границе | Месячный тик происходит **один раз на день**, а не пачкой; доход колонии не скачет |
| X5 | Гость с выключенным экспериментальным режимом, хост с включённым | Гость живёт по стабильному поведению, дата расходится (ожидаемо); ошибок нет |
| X6 | Выключить галочку после теста | Следующий запуск без экспериментальных эффектов, сейв цел |

**Что прислать при сбое:** `starsector.log`, строки `Coop experimental` и `Coop experimental ... failed`,
и что делали (переход между системами, выход/вход, бой).

## Часть 3c. Песочница (R11.3, ветка experimental)

| # | Шаги | Ожидание |
|---|---|---|
| S1 | Хост: Coop Session → «Песочница», пригласить гостя | Гость получает окно ACCEPT/DECLINE; после ACCEPT оба в арене |
| S2 | Хост: F10, спавн 5 корпусов, подождать 10 с | **Ни один не сдвинулся** (пару пикселей максимум); в ленте строка «F10 открывает панель» |
| S3 | Тумблер «AI: on» на одном корпусе | Сдвигается **только он**, остальные стоят |
| S4 | Гость: F10 | Панель открывается; в логе `Coop sandbox: panel opened by GUEST`; в ленте «вы гость» |
| S5 | Гость: спавнит корпус, ставит фит, садится на него | Хост видит и корпус, и посадку; в ленте автор действия |
| S6 | Гость: стреляет по корпусу хоста | Попадания видны обоим; тренировочный бой без результата/потерь |
| S7 | «Убрать все», выход | Арена пуста; выход без следов в сейве |
| S8 | Гость выходит и заходит снова | Получает late-init, панель работает, арена не пересобирается |

Если что-то не так — прислать `starsector.log` со строками `Coop sandbox`.

## Часть 4. Известные пробелы

- **P3/P4 не покрыты живьём вообще**: `coop/cell` и `coop/ledger` в движок не подключены
  (см. `docs/R13_REMAINING.md`). Проверки «владение клеткой» и «единый календарь» пройдут **только**
  после их проводки.
- **Календарь.** `CoopTimeLock.apply` ставит лишь `paused`/`fastForward`; `campaignDay` едет в снапшоте,
  но не применяется — расхождение дат возможно, и это ожидаемо до P4a.
- **3–4 игрока** живым прогоном не проверялись ни разу.
- **Релей** живым прогоном с тремя клиентами не проверялся.
- **Нет автотеста вообще** (подробности — часть 1b): текст доков R0, `CoopDialogSpectatorBridge`
  (R6.1, нативное окно наблюдения), `CoopColonyLog` (R10.3, лента колоний), кадр «своего экрана»
  `REFIT`/`FLEET`/`CARGO` (R13 P2). Эти четыре пункта держатся только глазами.
- Пакеты `coop/ambient`, `coop/storm` в сборку не входят (в jar их нет), тесты к ним относятся к
  непоставляемому коду.

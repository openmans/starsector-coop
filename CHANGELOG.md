# Changelog

## 0.4.9 — песочница: полигон для проверки фич вдвоём

**Песочница.** На странице Coop Session у хоста появилась кнопка «Песочница (создавать и фитить
корабли)» — ровно при одном госте и без боя. Хост отправляет приглашение (`SANDBOX_INVITE`, TTL 90 с),
гость отвечает ACCEPT/DECLINE, и только ACCEPT поднимает арену: ванильный `startBattle` над двумя
синтетическими флотами в памяти (корпус хоста плюс одиночный idle-«спарринг» на стороне противника),
которые никогда не добавляются в звёздную систему. Сессия помечена training, поэтому арена не строит
`CoopBattleResult`, не применяет потери, репутацию, трофеи, salvage и лут-сплит, не деплоит зеркальный
флот и не включает общую паузу боя. Выход — кнопка «End the sandbox» у хоста (или ванильный выход из
боя): гость получает `EVT_COMBAT_END` и возвращается в кампанию; в сейве от арены не остаётся ничего.

**Создание и фит.** Панель песочницы (F10 или кнопка SANDBOX поверх HUD) — список всех корпусов игры с
фильтрами по поиску, размеру и фракции, выбор варианта (stock, сохранённые в текущем сейве, «пустой
корпус»), спавн рядом с игроком веером, «убрать последний», «убрать все», «на мой корабль». У каждого
корпуса — диалог фита: оружие по слотам (только совместимые по типу и размеру), hullmods (обычные/D/S),
венты и капы. Применение пересоздаёт корпус: движок не применяет hullmods к живому кораблю, поэтому
клон варианта с пустым корпусом спавнится в той же точке, с тем же курсом, скоростью и team; доля HP и
CR сохраняются, arena id остаётся, `netId` меняется. Спавн и удаление идут существующим live-транспортом,
поэтому изменение видно обоим игрокам.

**Управление.** Оба игрока садятся на любой свой корпус (у хоста — `setPlayerShipExternal`, у гостя —
`seatSandboxPilot`), гость может «Leave this seat» и остаться наблюдателем. У выбранного корпуса есть
тумблеры «AI: on/off» (off — `CoopSandboxIdleAI`, корпус стоит) и «Team: ally/enemy» — пересоздание на
fleet manager другой стороны для проверки попаданий и щитов. Сидящий корпус защищён от удаления,
очистки и переворота.

**Чистое ядро.** `coop/sandbox/*`: `CoopSandboxHull`/`Filters`/`Variants` (каталог и фильтры),
`CoopSandboxFitRules`/`Fit` (mount-правила и wire-фит), `CoopSandboxShip`/`Arena` (ростер, счётчики,
события), `CoopSandboxSetup`/`Invite`/`InviteLedger` (INIT-группа, приглашение с TTL), `CoopSandboxOp`/
`State` (команды и снимок с revision), `CoopSandboxPolicy`/`Report`/`Panel` (training-правила, секция
отчёта, state machine панели). Покрыто unit-тестами; полный прогон — 6000 тестов, 0 падений, 0 ошибок.

**Ограничения.** Группы оружия после рефита — дефолтная раскладка движка (ручного выбора групп в
диалоге нет), крылья авианосцев не переносятся (фит собирается с пустого варианта). Если гость спавнит
вариант, которого нет в каталоге хоста, хост соберёт пустой корпус этого hull — фит задаётся диалогом.
Живого прогона двумя клиентами не было: порядок кадров спавна/посадки и вид панели на 1280×720 стоит
проверить в игре.

## 0.4.8 — PvP-арена, контакты напарника и опция «Режим 3D»

**PvP-арена.** В Coop Session у хоста появилась кнопка «PvP-бой (тренировочная арена)» (ровно один
гость в сессии). Хост выбирает два своих боевых корпуса — свой и тот, на котором полетит гость, — и
отправляет приглашение; гость отвечает ACCEPT/DECLINE (`PVP_INVITE`, TTL 60 с), и только ACCEPT
запускает бой. Арена — ванильный `startBattle` над двумя синтетическими флотами в памяти, которые
никогда не добавляются в звёздную систему: в сейве от неё не остаётся ничего. Бой помечен
тренировочным, поэтому не строятся `CoopBattleResult`, не применяются потери/репутация/трофеи, не
деплоится зеркальный флот гостя и не включается общая пауза боя.

Две стороны: хост — team 0 (side 0), гость — team 1 (side 1). `COMBAT_INIT` несёт PvP-группу
(арена, оба id, оба variant id, команды, лимит времени), а puppet-арена гостя инвертирует владельца
(`CoopLiveCombatSession.localEngineSideFor`): свой корпус — side 0, корпуса хоста — side 1. Посадка,
ввод, состояния, снаряды и броня идут существующим транспортом; авторитет дополнительно
регистрирует корпуса гостя как его (иначе гость мог бы рулить чужим) и сажает его на его же hull.

Конец боя решает `CoopPvpMatch` на авторитете: у стороны не осталось кораблей — победа другой; лимит
300 с при обоих живых — ничья; сторона не появилась за 30 с — ничья (сломанный спавн, а не победа).
Вердикт уходит гостю один раз (`EVT_PVP_RESULT`), обе стороны видят оверлей
ПОБЕДА/ПОРАЖЕНИЕ/НИЧЬЯ с причиной и выходят в кампанию по Enter/ЛКМ (авто-выход через 60 с). Ни одна
из сторон не получает последствий.

Чистое ядро — `coop/pvp/*` (`CoopPvpSetup`, `CoopPvpSides`, `CoopPvpMatch`, `CoopPvpResult`,
`CoopPvpInvite(+Ledger)`, `CoopPvpPolicy`, `CoopPvpResultText`), покрыто unit-тестами; кадр
авторитета и кодек — интеграционными (`CoopLiveCombatPvpTest`, `CoopPvpCodecTest`). Живого прогона
на двух клиентах не было; ограничения перечислены в `docs/ROADMAP_V2.md` (R5).

**Журнал контактных миссий.** Раньше результаты контактных работ расходились: игрок брал или
заваливал работу у контакта, а у напарника в Intel не появлялось ничего. Теперь каждая сторона сама
следит за своим intel-менеджером (`BaseHubMission`, не барный, с живым `getPerson()`), и видимый
результат едет двумя новыми сообщениями: `CONTACT_SYNC` — полный набор своих принятых работ на
старте сессии, `CONTACT_MISSION` — одно изменение (взял / завершил / провалил / запись ушла).
`CONTACT_MISSION` — reliable one-shot, `CONTACT_SYNC` — снимок.

**У напарника — та же работа, но read-only.** Появляется запись «Coop» во вкладках Contacts и
Missions: контакт, рынок, доступность контакта (`PRIORITY`/`NON_PRIORITY`/`SUSPENDED`/…), срок
(`timeLimit.days − elapsed`, читается через MethodHandles, при неудаче — «unknown»), награда и
состояние (`ACCEPTED`/`COMPLETED`/`FAILED`/`GONE`). Запись обновляется при завершении или провале
и исчезает, когда у владельца уходит сама intel-запись. Кнопок «принять»/«бросить» нет, деньги не
двигаются: награду платит только движок владельца.

**Без двойной выплаты.** Дедуп по `(missionId, revision)`: ревизия монотонна (часы, поднятые выше
предыдущей) и переживает сессию, поэтому reliable-replay, ретрансляция хостом в трёхместной сессии
и повторный снимок применяются один раз. `CoopContactMissionLedger.completedRewardTotal` суммирует
разные missionId — повторное завершение и «исправленная» награда не удваивают счётчик. Отдельно
учтён общий сейв: гость, загрузивший сейв хоста, начинает с копии миссий хоста, и хост отбрасывает
эти копии по mission id, чтобы не отзеркалить одну работу дважды.

**Nexerelin.** Совместимость честная и минимальная: `getSettings().getModManager().isModEnabled(
"nexerelin")` — и только. Наши сообщения неймспейснуты и его состояние не трогают, поэтому его
контактные работы (если это ванильные `BaseHubMission`) просто попадают в журнал; агенты,
саботажники, дипломатия и вторжения остаются локальными — отражение в чужие классы запрещено.
Строка `Coop contact mission journal active; nexerelin=…` пишется в лог на старте сессии.

**Ограничения (записаны в ROADMAP и player/LIMITATIONS):** сами контакты и списки их предложений
не клонируются и не генерируются у напарника — у каждого свой ростер, поэтому взять одну работу
дважды нельзя; живой smoke на двух клиентах ещё предстоит.

**R7.0.** Coop теперь знает про мод `starsector3d` («3D Sector») и не ломает его арену. На старте
боя `CoopStarsector3DGuard` спрашивает `getModManager().isModEnabled("starsector3d")` — без
рефлексии и без единого класса мода — и сверяет ответ с опцией `coop.integration.starsector3d`
(по умолчанию выкл). Если 3D включён, а опция выключена, живое пилотирование в этом бою не
запускается: хост отвечает на приглашение `LIVE_3D_UNAVAILABLE` и не втягивает зеркало в бой, гость
не принимает `COMBAT_INIT`, а обе ленты получают строку «3D-бой: живое пилотирование недоступно
(включите «Режим 3D» в Coop Options)»; кампанийный кооп при этом работает как обычно. Если опция
включена, поведение прежнее (арена всё равно пытается стартовать в 3D-бою), но в лог идёт честный
WARN, что живое пилотирование в 3D не поддержано до R7.A/R7.B.

**Переключатель «Режим 3D».** Опция есть в обоих местах, где живут настройки: на in-game странице
Coop Options (строка с подписью RU+EN, пояснением под ней и hover-тултипом) и в десктоп-лаунчере
(Settings → General, чекбокс «Режим 3D (3D Sector)» с подсказкой на языке интерфейса). Лаунчер
пишет ключ в `saves/common/coop_options.json.data` только когда значение отличается от дефолта,
поэтому выключенный переключатель не оставляет мусора в файле, а смена языка в лаунчере и в игре
переводит подпись и тултип сразу.

## 0.4.7 — релей на несколько гостей и авто-обновление

**Релей теперь держит комнату на нескольких гостей.** Раньше на комнату была одна пара (host+1).
Теперь комната хранит host и до `maxGuests` гостей: один host-сокет на слот, маршрутизация по
`playerId`, host→свой гость, гость→свой host, гость→гость недостижим. Сверх лимита гость получает
`RELAY_ERR lobby_full` (тот же токен, что прямой коннект) и понятное окно «релей-комната заполнена»
вместо «релей недоступен»; освободившийся слот вытесняется non-blocking диалом, поэтому второй и
третий гость заходят и заменяют ушедшего без рестарта хоста. State-stream в релей-режиме идёт в TCP
с первого кадра.

**Авто-обновление.** `coop.autoUpdate` (по умолчанию выкл — автосвап может оставить одного игрока на
сборке, к которой второй не подключится) плюс кнопки «Обновить сейчас» и «Обновить при выходе»:
скачивание в `mods/.coop-update`, проверка sha256 по digest ассета, распаковка в `mods/coop.new` со
скрытым `mod_info.json.staged` (движок не должен видеть два мода «coop»), на выходе игры
`coop` → `coop.bak-<версия>`, `coop.new` → `coop`, при любом сбое — откат и живой мод цел.
`CoopModJarDigester` больше не хеширует `coop.new`/`coop.bak-*`, а незавершённый stage доводится
при следующем старте лаунчера.

**Релей.** Комната `CoopRelayServer` держит host + до `coop.maxGuests` гостей, а не одну пару:
маршрутизация и очередь слотов вынесены в чистый `CoopRelayRouter` (host + до 3 гостей,
host→свой гость, guest→свой host, guest→guest недостижим). Гость сверх лимита получает
`RELAY_ERR lobby_full` — тот же токен, что прямой коннект, — и видит понятное окно, а не
«релей недоступен». После ухода гостя хост сам перерегистрирует освобождённый слот неблокирующим
диалом, поэтому второй и третий гость могут заходить и заменять ушедших без рестарта; гость так же
переподключается после обрыва моста. State-stream в релей-режиме идёт по TCP с первого кадра.
Живой прогон трёх клиентов через настоящий релей-сервер ещё предстоит.

## 0.4.6 — roadmap v2: бой, обмен, сессия, колонии

Закрыты остатки roadmap v2, кроме отмеченного в `docs/ROADMAP_V2.md` («Что осталось после 0.4.6»).

**Бой (R1/R9).** Модули станций и крейсеров привязываются к тому ребёнку, которого построил движок
(совпадение по variant id, затем по hull id), а не рисуются отдельными кораблями; если движок ребёнка
не построил — модуль прицепляется `setParentStation`, а если родитель так и не пришёл за 2 с, модуль
становится обычным корпусом с объяснением в логе. Истребители идут по одному корпусу на netId
(`FleetMemberType.SHIP`), звено остаётся только как честный fallback с WARN. `coop.lootSplit` делит и
обычный послебоевой лут: ростеры сторон оцениваются на старте боя и разница выплачивается партнёру
через `CREDITS_GRANT` при `equal`, `pilot-keeps` не платит ничего. `ALLY_BATTLE_JOIN/RESULT` уходят с
боевого кадра, а не после боя. После реконнекта гость возвращается в идущий бой (то же место или
наблюдатель, с апгрейдом места, когда корпус появится), а не в кампанию.

**Обмен (R3/R8.6).** Неподтверждённые фазы (LOCK/CONFIRM/READY/COMMITTED/ABORT) повторяются до ответа
партнёра, на COMMITTED приходит `ACK`, на ABORT — эхо; каждый фазовый кадр несёт digest обоих
предложений, и расхождение копий даёт `offer-mismatch` до применения. Замена сделки или повторный
«Trade with Partner» всегда откатывают свою половину и шлют ABORT. Обмен открывается из Coop Session
без стыковки.

**Сессия (R2).** «Max guests» в десктоп-лаунчере и кнопка «Гости» в игре (1..3) пишут живой ключ,
поэтому применяются со следующего коннекта без рестарта; титульное лобби сверяется с лимитом и
отвечает `REJECT lobby_full` с понятной строкой. Имя лобби — `coop.playerName`, дефолт «User»
(имя ОС больше не участвует). У `SESSION_LOAD` есть таймаут с однократным логом.

**UX (R4/R8).** Справка по F7/F8/Coop Session (RU+EN) и правки в `docs/player/CONNECT.md`. Причина
паузы несёт местоположение (`станция:…`, `система:…`, гиперпространство) и рисуется на языке читателя.
В Coop Session — блок «Что можно напарнику» (склад, кредиты, бой за двоих, колонии, индустрии, пауза)
и раздел desync-ремонта: `COOP-DESYNC` показывает компонент, кнопка «Переслать каноническое состояние»
заставляет хост переслать колонии/репутацию/часы/NPC-флоты, гость шлёт `CANONICAL_REQUEST`.
`CoopOptionsPolicy` больше не называет inert четыре работающих ключа. Комиссии: жалование и
комиссионный баунти гостя платятся через `CREDITS_GRANT` с дедупом по отчёту/бою (полная сумма
каждому, из кошелька хоста не делится — записано в LIMITATIONS). Мёртвый `STREAM_DESPAWN` удалён,
остаточный `PersonBountyIntel` гостя чистится при `BOUNTY_SET`.

### Колонии вдвоём (R10)



**Губернатор колонии.** У каждой колонии теперь есть назначенный игрок — по умолчанию основатель,
для старой колонии хост; хранится в памяти рынка (`$coopGovernor`) и едет строкой `G` в том же
абсолютном `COLONY_MGMT`, что и индустрии. Правит только губернатор: правки второго игрока
откатываются на его собственном движке с объяснением, а права можно попросить («Попросить правки»),
выдать и отозвать в Coop Session → Колонии. `coop.colonyShared` снимает губернаторство целиком и
возвращает прежнее поведение «правят оба».

**Лента и экран колоний.** Основание/оставление, старт и конец постройки, апгрейд станции, смена
индустрии, установка и снятие AI-ядра, смена губернатора — строка в ленте COOP и запись в Coop
Session с автором и временем (`HH:mm`). Новая секция «Колонии» показывает по каждой колонии
губернатора и режим правок, доход в месяц, очередь постройки с днями, оборону и стабильность, кто из
игроков в системе, закрепление системы и вклады обоих.

**Вклады и «вернуть половину».** `CoopColonyLedger` записывает, кто сколько заплатил за очередь,
апгрейды и станцию (дедуп по reportId, одна и та же запись не задваивается при rebroadcast хоста).
Кнопка «Вернуть половину вклада напарника» переводит половину его вклада через существующий
`CoopCreditTransfer`; запись возврата уменьшает остаток, поэтому дважды одно и то же не вернуть.

**Разрушительное — под подтверждение.** Снос индустрии и снятие AI-ядра теперь паркуются: запрос
уходит второму игроку телом `CGV1|VOTE_REQUEST` внутри существующего `DIALOG_VOTE`, ответ — на
странице Coop Session, таймаут 30 секунд. Отказ или тишина откатывают рынок к последнему состоянию,
которое было у обоих. `coop.colonyConfirmDestructive=false` возвращает немедленное применение.

**Оборона и закрепление систем.** Кнопка «Я иду защищать» ставит метку `MAP_MARK` на систему колонии
и шлёт `DEFENCE_CLAIM`; партнёр видит и метку, и строку «X идёт защищать». Систему можно закрепить
за собой или снять закрепление (`$coopSystemClaim_<systemId>` в памяти сектора, сообщение
`SYSTEM_CLAIM`): обе стороны видят владельца, а основание колонии в чужой закреплённой системе
попадает в ленту как конфликт.

## 0.4.5 — враги на клиенте, камера наблюдателя, группы оружия и выбор числа кораблей

**Группы оружия и автоогонь.** Корабль клиента в арене — это `playerShip` движка, поэтому ваниль
сама превращает цифры в `SELECT_GROUP`, а `Ctrl`+цифру в `TOGGLE_AUTOFIRE` на этой кукле и съедает
события (`CombatState` в каждой ветке заканчивается `consume()`). Мод читал только не-consumed
события, поэтому на авторитет всегда ехала группа 0 и замороженная маска — отсюда «стреляет только
одним оружием, автоогонь не реагирует». Теперь клиент шлёт фактическое состояние куклы
(`getSelectedGroup()`, `isAutofiring()` по группам), pre-core проход остался страховкой для нажатий,
которые ваниль не применила, а эхо-маска автоогня с авторитета больше не пишется на пилотский
корпус (она откатывала тоггл на круг позже). Из байткода подтверждено: `Ship.fire()` стреляет только
выбранной группой и аргумент группы у `FIRE` игнорирует — выбор и есть то, что решает.

**Сколько кораблей вводит гость.** В диалоге приглашения теперь сначала выбор: **«Только флагман»**
(по умолчанию) и **«Весь боевой флот»**. Выбор едет в `ALLY_JOIN_REPLY` хвостовыми полями (старый
трёхпольный ответ декодируется как «весь флот»), хост хранит запрос по игроку, а чистая
`CoopAllyDeployFilter.selectForDeploy` берёт либо все деплоящиеся корпуса, либо ровно один — по
названному гостем корпусу, иначе флагман зеркала, иначе первый боевой; остальные защёлкиваются на бой,
чтобы ретрай раз в секунду не подтянул следующий. Гражданские и mothballed по-прежнему не берутся.

**Спавн, который движок отказал, пропадал навсегда.** `COMBAT_SPAWN` уходит ровно один раз, а
создание куклы имело четыре тихих выхода: `null` от `getFleetManager`, несобираемый вариант,
`null` от `spawnFleetMember` и исключение — и все четыре заканчивались отсутствием корпуса до конца
боя без единой строки в логе. Отсюда «у друга не синхронизируются враги»: у авторитета корпус есть и
он в каждом тике состояния, у клиента его нет вообще, а сэмплы для неизвестного netId просто
выбрасывались. Теперь клиент ведёт `CoopSpawnLedger`: каждый кадр спавна запоминается, неудачное
создание повторяется с бэкоффом 250 мс → 2 с (сэмпл состояния для такого корпуса повторяет попытку
немедленно), а если кадр вообще не дошёл — уходит `EVT_SPAWN_RESYNC`, и авторитет повторяет все
свои спавны тем же путём, что и для позднего места. Второй маршрут создания (`spawnShipOrWing` по
variant id) спасает корпус, который движок отказался принять как `FleetMember`. Мёртвые и ушедшие
корпуса помечены и реплеем не воскрешаются.

**Замороженная кукла.** Если корпус уходил из движка авторитета, а `EVT_SHIP_REMOVED` терялся,
кукла оставалась в арене навсегда — ровно стоящий враг. Теперь кукла без единого сэмпла 6 с при
живом потоке (последний батч моложе 3 с) снимается: корпус, который всё ещё в движке авторитета,
физически не может молчать шесть секунд. При мёртвом потоке не снимается ничего.

**Диагностика по владельцу.** Клиент раз в 5 с пишет `spawns rx= created= pending= duplicates=
failed= gone= replays= byOwner={0=own:../1=enemy:..}; states byOwner=... unknownShips=
statesForUnknown=`, авторитет — `engineShips= withNetId= byOwner= samples= samplesByOwner= chunks=`.
Плюс по одной строке на корпус: причина отказа создания (netId, owner, hull, reason) и, если
движок и стрим разошлись в стороне корпуса, предупреждение об этом. Числа `duplicates` и
`statesForUnknown` — это и есть ответ «потерялись спавны или не приходят состояния».

Тесты: 5535, 0 падений, 1 пропуск. Новые: `CoopSpawnLedgerTest` (решения по кадрам, бэкофф,
запрет воскрешения, троттлинг реплея, счётчики по владельцу), `CoopLiveCombatEnemySpawnTest`
(враг, которого движок отказал, появляется повтором и встаёт на позицию из кадра; повторный кадр не
плодит куклу; мёртвый враг не воскресает; замороженная кукла снимается; сэмплы считаются по
владельцу) и `CoopLiveCombatResyncTest` (клиент просит реплей по неизвестному netId и не флудит,
авторитет повторяет все корпуса по запросу и отказывает постороннему).

**Камера наблюдателя: писалась не туда.** Вьюпорт получал `setCenter(...)`, а следом
`setViewMult(...)`, но у `CombatViewport` множитель зума выводится из ширины прямоугольника:
`set()` пересчитывает `viewMult = width * worldXtoScreenX / screenWidth`, и отдельный
`setViewMult` оставлял прямоугольник и проекцию в разных значениях. Камера при этом рисовала
мир от левого верхнего угла прямоугольника, а не вокруг центра, а «общий план» 0.6 был *ближе*
фокуса 1.0 — переключение читалось как случайный сдвиг, а не как переезд на корабль. Теперь камера
пишется одним `set(x - w/2, y - h/2, w, h)` (как это делает сам движок), общий план — 1.8, фокус —
0.65 (меньше = ближе), поэтому переключение видно сразу. На каждый X печатается строка с
запрошенным центром/зумом и тем, что вьюпорт реально принял (`[accepted]` / `[NOT accepted]`), плюс
боевое сообщение «Наблюдатель: камера на «…» (2/7)». Фокус пересчитывается каждый кадр, так что
камера едет за кораблём, а не только в кадр нажатия; выход из цикла возвращает центр масс.

**Наблюдатель сидел на чужом корабле.** Арена-наблюдателя открывается временным dummy-флотом, у
которого флагманом шёл маркерный корпус; `CombatFleetManager` повышал его до player ship, и HUD
показывал корабль командира этого флота. Маркер теперь помечается `setAlly(true)`
(`CoopArenaMarker`), поэтому ваниль оставляет seatless shuttle-pod, а клиент дополнительно
подметает опоздавшие маркерные корпуса, которых нет в потоке. В лог один раз пишется, какой именно
player ship видит ваниль.

**Смена корабля без подтверждения.** После выдачи места клиент пишет old→new netId, имя корпуса
и то, принял ли движок `setPlayerShipExternal` (и куда встала камера), а в бою показывает строку
«Корабль: … | управление у тебя». При возврате из observer-ветки вьюпорт отдаётся ванили уже
центрированным на новом корпусе.


## 0.4.4 — щит на 360°, снаряды останавливаются где попадают, X меняет корабль

**Щит исчезал на полном раскрытии.** Дуга щита уезжала по проводу как *угол* (`packAngle16`
нормализует в [0, 360)), поэтому полностью раскрытый щит на 360° приходил на клиент как `0`, и
рендер рисовал его только пока он раскрывается — ровно в момент полного раскрытия дуга обнулялась,
хотя авторитет продолжал им поглощать урон. Теперь у дуги свой `packArc16` (0..360 без
сворачивания, с клампом), а `CoopShieldPresentation` не даёт нулевой дуге погасить включённый щит
(берёт живую дугу куклы, затем полную дугу корпуса) — в том числе в окне клика ПКМ. Фаза-клоак
теперь тоже ведётся по `FLAG_PHASED`, а не только через систему (у корпусов с обоими модулями
клоак оставался на нуле).

**Снаряды пролетали насквозь.** Клиентские выстрелы — визуал с нулевым уроном, который двигался
локальной физикой и снимался только TCP-пакетом попадания, то есть на RTT позже момента, когда
визуально долетал до цели; корабли к тому же рисуются из экстраполированного состояния, так что
снаряд и щит были в разных моментах времени. Новая чистая `CoopProjectileImpact` (отрезок пути
против пузырей щитов с окном дуги и направления, потом корпуса, ближайшее вхождение) плюс
обратимый захват в клиенте: снаряд придерживается на поверхности, которую вот-вот пересечёт,
пакет попадания всё так же его снимает, а 450 мс без пакета отпускают его с исходной скоростью.
Свои корпуса исключены (ванильные выстрелы проходят сквозь свои), позиции ракет на захвате
пропускаются. Выбран прогноз, а не общая задержка рендера: задержка сдвинула бы твой собственный
корабль за твоим же вводом.

**Смена корабля — X.** Клавиша X была занята вторым торможением рядом с S, поэтому привычное
нажатие только тормозило корпус и `switchDelta` оставался нулём — запрос на смену не уходил
вообще (в логе поэтому ни одной строки). Теперь X — дефолт смены корабля (F8/`]`/`[` остаются
алиасами), нажатие читается из трёх источников по порядку (pre-core проход, список событий кадра,
поллинг LWJGL) с защёлками, так что одно физическое нажатие — один запрос. Авторитет двигает место
и на дельту, и на абсолютный запрос, падает на союзные корпуса стороны 0, если свои не сопоставились
или их меньше двух, никогда не забирает корабль хоста или другого клиента и логирует каждую выдачу
или отказ; клиент пишет old→new netId и переоткрывает кокпит.

**Фокус наблюдателя.** `applyObserverCamera` работал только при `isObserverClient()`, поэтому арена
без места (`COMBAT_INIT seat=0`, `observer=false` — как раз «no seat: the arena will open as an
observer») оставалась без внешнего управления камерой и без клавиши фокуса. Теперь камера ведётся
для любой арены без пилотского корпуса, отдаёт вьюпорт ванили в момент появления места, листает
фокус X/F8/`]` вперёд и `[` назад, а список целей расширяется свой флот → сторона 0 → все корпуса.

Тесты: 5460, 0 падений, 1 пропуск.

## 0.4.3 — щит по правой кнопке и свой флот у гостя

**ПКМ больше не переключает щит дважды.** В puppet-арене корабль пилота — это `playerShip`
движка, поэтому ваниль сама переключала ему щит по ПКМ. `capture` в том же кадре пере-выравнивал
`desiredShieldOn` по состоянию корабля (уже «включён» после ванильного клика) и перещёлкивал свой
флаг — на авторитет уходило `false`. Авторитет не включал ничего, а стрим гасил локальную вспышку;
через 350 мс намерение снова пере-выравнивалось в «выключено». Отсюда «ПКМ не работает», при живых
руле и ЛКМ.

Теперь у нажатия один владелец: клиент потребляет ПКМ своего живого пилотского корпуса до
`CombatState.controlPlayerShip`, а `CoopPilotCockpit` дополнительно блокирует
`TOGGLE_SHIELD_OR_PHASE_CLOAK` на пилотируемом корабле как страховку от порядка кадров. Новый
`CoopShieldIntent` разбирает клик против стрима: 1.5 с клик главнее и применяется к кукле сразу,
без RTT; совпавший кадр состояния подтверждает и закрывает окно; истёкшее окно принимает состояние
авторитета вместо требования щита, в котором движок отказал. На авторитете запрос повторяется раз в
250 мс (было — каждый кадр, то есть 60-герцовое мигание при отказе) и называет причину отказа:
нет щита/фазы, перегрузка по потоку, вентиляция, обломок. Клиент пишет в лог каждое нажатие с
запрошенным состоянием — следующий живой тест отличит «клик не дошёл» от «движок отказал».

**Гость больше не получает флот хоста.** Гость без своего сейва загружал сохранение хоста, и при
отсутствии снапшота оставался с флотом из этого сейва — то есть с кораблями, кредитами и карго
хоста. Теперь поиск своего флота идёт по списку кандидатов (`CoopGuestVaultIndex`): лобби-имя,
имя последнего персонажа из индекса сейва гостя, id установки — каждое точно, с отрезанным
префиксом `partner ` и санитайзом; неоднозначные ключи отклоняются, все кандидаты пишутся в лог.
Синхронизация сейвов теперь кладёт гостевое сохранение в vault ещё и по id установки, а HELLO
титульного экрана несёт `pid` и имя персонажа.

Если своего флота нет вообще (первый вход: ни vault, ни снапшота), гость получает явно
определённый модом стартовый флот — **один** фрегат (`wayfarer_Starting`, затем hound/lasher/wolf)
и 1000 кредитов, пустое карго и без офицеров; если ни один корпус не резолвится — пустой флот и те
же кредиты. Флот из сейва хоста не остаётся ни при каком исходе: восстановитель теперь всегда чистит
флот, а пустой снапшот больше не оставляет чужие корабли. Строка в фиде говорит, что именно
произошло.

Тесты: 5425, 0 падений, 1 пропуск.

## 0.4.2 — рабочее управление в живом бою и флот гостя без своего сейва

**Почему в живом бою было «управление заблокировано».** Корабли арены строятся локально из
варианта, пришедшего по сети: у такого свежего `FleetMember` пустой экипаж, и ванильный
`instantiateForCombat` честно считает его неготовым к бою — `setControlsLocked(true)`, флаг
«липкий», а `CombatState.giveCommand` печатает «Корабль не готов к бою. Управление заблокировано.»
и выбрасывает все нажатия. Отсюда «наводиться могу, стрелять не могу»: прицел двигался, команды
не доходили.

**Почему не стреляло даже с разблокированным управлением.** Ваниль стреляет вручную только с
корабля игрока: у группы, стоящей на автоогне, `advance()` уходит в `advanceAuto()`, где ручной
флаг огня выбрасывается. Корабль удалённого пилота — всегда «чужой» для движка, поэтому триггер
был мёртв. Теперь, пока ЛКМ зажата, выбранная группа снимается с автоогня (как это делает ванильная
ветка игрока), прицеливается и стреляет в точку мыши, а на отпускании автоогонь возвращается;
застрявшая маска автоогня больше не может разоружить зажатую ЛКМ, а таймаут ввода отпускает группу
до передачи корабля ИИ.

**Кокпит.** Управление пилотируемого корабля разблокируется явно, при этом свои копии выстрелов
клиент не спавнит (огонь — дело авторитета): блокируются только `FIRE`/`USE_SELECTED_GROUP`, руль,
тяга, вентиляция и системы остаются живыми. `HOLD_FIRE` больше не шлётся каждый кадр: в
`Ship.advance` это переключатель, и старый код мигал флагом с частотой кадров.

**Ложный ноль очков командования.** Арена — это бой на стороне хоста: командование у него. Вместо
необъяснимого нуля HUD теперь постоянно пишет «очков командования здесь нет — боем командует хост»
вместе с режимом и кораблём; пилот без места больше не подписывается «Наблюдатель».

**Сейв гостя без своего флота.** 0.4.1 перенёс `playerId` в `saves/common`, но восстановление
флота при загрузке общего сейва всё ещё спрашивало id из сейва — а там id хоста. Промах молча
проваливался в ветку «первый попавшийся снапшот»: гость получал чужой флот/кредиты/карго или ничего.
Теперь снапшот ищется по id установки, затем по имени (новейшая запись при совпадении имён),
отказывается от записи чужой кампании, помечает найденное по старому ключу для миграции и
переписывает его на id установки. Живой путь (`findForRestore`) больше не отдаёт `latest` при
промахе, хост закрепляет конкретный снапшот при приёме гостя и снимает его в конце сессии, а
восстановитель сначала проверяет, что корпуса резолвятся, и только потом чистит флот. Каждая ветка
отказа теперь логируется и говорит строкой в фид — тихих отказов не осталось.

Тесты: 5391, 0 падений, 1 пропуск.

## 0.4.1 — каждый игрок со своей идентичностью

**Идентичность игрока.** Раньше `playerId` лежал в сохранении кампании. Пока каждый игрок
стартовал со своим сейвом, это работало; но гость без личного сейва получает сохранение хоста с
титульного экрана (`ownSave=false`) и загружает его вместе с данными — и приходит в лобби с id
хоста. Хост принимает «гостя», который является им самим: владелец зеркала, посадочное место,
колонка статистики и автор чата указывают на одного человека. Отчёт 2026-12-01 «друг не
подключается» — ровно это: живая сессия, в которой `hostPlayerId` и `guestPlayerId` совпадали.

Теперь id принадлежит **установке** и живёт в `saves/common/coop_player_id.data` — каталоге,
который переживает обновление мода и никогда не едет вместе с общим сейвом. Копия в сохранении
по-прежнему пишется (её читают старые сборки и учёт переподключений), но больше не решает, кто
этот игрок. Плата одноразовая: кампания, начатая до этой сборки, заведёт новую колонку статистики
рядом со старой.

**Диагностика.** Хост, принявший гостя с собственным id, пишет WARN и строку в фид («у напарника
ваша же идентичность — обновите его установку»), чтобы это не выглядело как сломанный напарник.

Тесты: 5354, 0 падений, 1 пропуск.

## 0.4.0 — an ally that brings only its warships, a camera that follows yours

**Ally fleet composition.** When a partner joins a battle as an AI ally, only their warships deploy:
freighters, tankers and other civilian hulls stay in their campaign fleet instead of drifting into the
line of fire as free kills. The old behaviour is one option away — `coop.allyDeployShips` (`combat`
by default, `all` for the whole fleet) on the options page. The rule lives in `CoopAllyDeployFilter`,
and the "joined your battle (N ships)" line counts the ships that actually deploy.

**Observer camera.** Watching a partner's battle no longer means a camera glued to the centre of mass.
F8 (or `]`) cycles through your own hulls: the camera follows the chosen ship, the HUD names it and its
place in the cycle, and one press past the last hull returns to the overview. A hull that dies hands the
camera to the next one instead of staying on a wreck.

**Live-combat ship sync.** A battle that sent its spawns before the guest had a seat used to lose them:
the second `COMBAT_INIT` of the same battle (the moment the authority seats the guest) wiped the queued
`COMBAT_SPAWN` frames, so ships that were already streaming never appeared — 13 of 35 in the battle that
reported it, the pilot's own hull among them. A repeated INIT for the same battle now keeps the queues,
never takes back a seat, and the authority replays every spawn the battle has already announced to the
guest it just seated. The diagnostic line that printed a hard-coded `initialPilotNetId=0` now prints the
real seat.

**Chat.** Collapsed, the co-op chat window is no longer drawn at all — no title bar, no unread count,
no panel. F8 is the whole entry point: it opens the expanded window, Esc or F8 collapses it back to
nothing. The draft, the sent-line history and the unread counter survive the collapse.

**PING.** The button moved 200 px up from the bottom edge (220 instead of 20), out of the vanilla
campaign bar, and its click now works at every UI scale. Two coordinate bugs were behind the dead
button: the hit test divided the mouse position by `getScreenScaleMult()` although the engine already
reports it in UI units, and the click itself was tested with the frame's mouse position instead of the
event's. Both now go through one hit test (`CoopUiScale`) that the HUD listener and the guest's input
blocker share. A ping's coordinates are also read before the event is consumed — the engine throws on
any getter of a consumed event, which is why an armed mode used to send nothing.

## 0.3.1 — the UI can be looked at

The launcher and the in-game co-op window were the last things that still looked like a prototype.

**Launcher.** 900x660 (min 780x580, resizable), an 8px grid, a wordmark header with one compact version
line instead of three duplicate version blocks, a RU|EN segmented switch and one status pill. Three
titled cards: game folder, translation, log. The log is mono 11px, vertical scroll only, coloured by
level, with auto-scroll that pauses when you scroll up. Footer: status and Details on the left,
Reinstall / Update / Launch on the right, the last one orange. Russian is the default again - a one-time
migration drops an inherited `en`, and an explicit switch still persists.

**In game.** The title-screen panel and the Host/Join dialog were rebuilt on a theme, a layout and a
text layer (`CoopUiTheme`, `CoopUiLayout`, `CoopUiText`) so the GL code only paints rectangles that are
unit-tested. The panel is a 320x180 card docked bottom-left with a status dot, player and mode lines and
one filled Connect button. The lobby is a 720x540 card at 0.96 alpha, title with a RU|EN segment and a
borderless X, segmented Host/Join tabs, labels above full-width fields, helpers beside their field, a
three-line status band instead of the empty third, and one primary action next to Copy Invite and a
single red Disable. The player-facing overlay now defaults to Russian with the same one-time migration
marker as the launcher.

## 0.3.0 — the drop-in milestone

Five releases of live-testing (0.2.43–0.2.52) turned a co-op that only worked when nobody looked at it
into one that survives two players actually playing. This entry is the milestone summary; per-release
detail sits below.

**Joint battle, end to end.** The host now spawns the joining partner's mirror ships itself (vanilla
does not deploy a joined ally), seats a pilot per client with a real `COMBAT_INIT`, refuses an arena
that has no seat instead of handing over an unflyable dummy flagship, and never lets vanilla AI steal
the hull back on a late packet. Mirrored ships carry the owner's fit slot by slot, flux vents and
capacitors, ordinary hullmods and the firing-group layout, so keys 1–5 mean the same weapons on both
sides. Every join outcome answers the replier (`JOINED` / `NO_BATTLE` / `NO_MIRROR` / `JOIN_FAILED` /
`DECLINED`) instead of failing silently. Command points come from your own character. Shift follows the
cursor; the shield stays on the right mouse button. A stale battle is detached before it can crash
vanilla's `startBattle`.

**Watching each other.** "Send your fleet as an AI ally" is a real observer seat (no ship, no input,
camera on the fight). A partner's station or object dialog opens as the game's own window in read-only
mode; fleet dialogs stay a text mirror because vanilla's fleet dialog creates a battle in `init()`, and
`F9` opens the partner's real ship cards through the passive `showFleetInfo` overload. Every spectator
window has a Close, closes itself when the partner's dialog ends or the link drops, and cannot trap
anybody in a dialog with no options.

**Knowing what is going on.** The shared pause says who holds it and why (`Пауза · клиент Артур · бой с
«X»`), heartbeats once a second so a lost "closed" cannot freeze the host, releases itself after ten
seconds of silence, and has a manual release button. A small panel shows the partner's supplies and
their daily drain, fuel with its per-light-year cost and cargo fill. The HUD says where the partner is
and flags that both players have saved. `F10`, or the `ПИНГ` button with a click on the map, marks a
point for the partner - relayed by the host to every guest, capped at 30 a second. Chat is now a real
window that floats over the campaign instead of a modal dialog, keeps history and unread counts, and
its coordinate tails are clickable. Coop Session gained a "copy report" button that gathers versions,
mods, `COOP-*` codes and the log tail with secrets scrubbed.

**Gone on purpose.** The tactical map was removed outright (0.2.46), with a decode fallback so an older
peer loses only the choice, not the fleet. `FEATURE.md` now lists, per feature, what works, what is
partial and what cannot work.

**Still not done**, and it is in the roadmap: PvP, the headless server, contacts/Nexerelin, a colony
governor/feed/shared budget, desync repair, and 3D Sector (parked as R7, needs an explicit go).

## 0.2.52 (R8.1 + R8.2: point at something, and see where your partner is)

- **F10 shows your partner a spot.** The point is the interaction dialog's target if one is open,
  otherwise the course you last set on the map, otherwise your own location - the engine exposes no
  cursor position in map coordinates, and reflection is refused at runtime, so that ladder is the
  honest maximum. The partner gets a feed line (`Артур отметил: Derinkuyu — Al Gebbar, 1 240 su`) and a
  HUD line with an ASCII arrow, distance and direction for five minutes. The key passes through the
  guest input blocker, which otherwise swallows every key while the partner holds an interaction - and
  that is exactly when a player wants to point at the dialog they are reading.
- **The HUD says where your partner is**: `Артур · Al Gebbar · 1 240 su`, `Артур · Corvus · другая
  система`, `Артур · гиперпространство` or `Артур · нет данных`. It reads the existing mirror fleet,
  so no new traffic, cached for a second.
- A marker pin on the map itself is not there yet: the intel-marker anchor needs an entity and could
  not be verified without a client, so version one is the HUD arrow plus the feed line.
- Tests: 39 new, 5 146 total.

## 0.2.51 (R6.3 + R6.4: the owner's firing groups, and the partner's real ship cards)

- **Firing groups travel with the roster (R6.3).** The mirror used to let the engine build its own
  groups, so the guest's group numbers 1-5 could fire a different set of weapons than the owner's. The
  roster now carries each group's type, autofire state and slot list, in order, and the mirror rebuilds
  them on a clone of the variant so index 1 is the same group on both sides. A group left with no slot
  the receiving install recognises is dropped - combat has no empty groups - and the groups below it
  shift up one; that is logged once per ship.
- **The partner's fleet opens as the game's own ship cards (R6.4).** `VisualPanelAPI.showFleetInfo` (the
  passive overload, no encounter context) draws the real list with icons, weapons, hullmods and the CR
  the roster carries. Three ways in: `F9`, a "Partner's Fleet" button on the Coop Session page, and an
  extra option inside the read-only station watch window. A fleet that is not in your system answers
  with a feed line instead of doing nothing, and the station window now says that its own ship tab is
  your fleet, not the partner's.
- Not visible in those cards: live armour cells, flux and ammo - the mirror is a snapshot carrying hull
  fraction and CR only. The battle never starts by construction: the encounter overload is never used.
- Tests: 43 new across the two features, 5 107 total.

## 0.2.50 (R6.1: watching a partner at a station now shows the real interface)

- **The spectator window is the game's own dialog wherever the engine allows it.** Watching a partner
  dock at a station opens the same vanilla interaction dialog on the same target, in read-only: the
  option panel is replaced with a single Close every frame, option selection is never forwarded to
  vanilla, and the window still closes on Close/Esc, when the partner's dialog ends, on disconnect, or
  when no update arrives for two seconds. Real text, real panels, no actions - the engine draws it.
- **Fleet dialogs cannot be shown natively, and that is an engine fact, not a shortcut.**
  `FleetInteractionDialogPluginImpl.init()` creates a battle and pulls the player fleet into it before
  any option is pressed (`createBattle` + `pullInNearbyFleets` -> `battle.join(playerFleet)`), so simply
  opening one would drag the watching player into a fight. Those targets fall back to the text mirror
  with a feed line saying the native view is unavailable. Ship cards for a fleet therefore still need
  a safe path (`visual.showFleetInfo` / `showCore(FLEET, mirror)` is the next thing to test in game).
- Player-owned screens (trade, fleet, refit, comm) and dialogs without a world target stay on the
  mirror as before; the capture now carries the target kind and id so the decision is made from data
  rather than guessed.
- Tests: 6 new in the spectator suite, 5 064 total.

## 0.2.49 (R6.2: ordinary hullmods travel with the roster)

- **A mirrored ship keeps its ordinary hullmods.** Until now the roster carried only the permanent
  ones - D-mods, S-mods and S-upgraded built-ins - because a plain hullmod lives inside the custom
  variant, which is never sent. `CoopFleetSnapshot.Member` now carries a sorted `hullModIds` list as a
  trailing field: old frames still decode as "no hullmods", the field is part of the fleet hash and of
  the canonical order (otherwise a refit would never reach an already-built mirror, and two identical
  hulls differing only in hullmods would hash in capture order).
- Capture sends only ids that resolve in the local spec store and subtracts the built-ins and the
  three permanent lists, so nothing is applied twice. Apply works on a **clone** of the variant - the
  shared spec object is never mutated, which would have modded every ship of that variant in the
  receiving player's universe - and skips ids already present, unknown ids, and ids the hull refuses.
- Carried through the roster cache and the inflation latch, which rebuild `Member` and would otherwise
  drop the field on the way to the mirror.
- The live-combat stream already sent and applied ordinary hullmods (`ShipSpawn.hullMods`), so nothing
  was duplicated there.
- Tests: 21 new, 5 058 total.

## 0.2.48 (the partner's supplies, fuel and cargo on a small panel)

- **A small panel under the COOP line shows the partner's economy**: supplies and their daily drain,
  fuel with its maximum and the per-light-year cost, and cargo fill with the percentage. The numbers
  come from the game itself - `getCargo().getCommodityQuantity`, `getFuel()/getMaxFuel()`,
  `getSpaceUsed()/getMaxCapacity()` and `getLogistics().getTotalSuppliesPerDay()` - so they always
  match what the partner sees in their own HUD.
- Starsector has no fuel-per-day: the panel shows fuel per light year, which is the game's own
  measure, instead of inventing a daily figure.
- Both sides send a sample every two seconds over a new `ALLY_ECONOMY` message; a frame with no
  numbers draws nothing, and a sample older than five seconds reads `нет данных` rather than showing
  stale figures as if they were live. No partner, no panel.
- Tests: 29 new, 5 037 total.

## 0.2.47 (a pause that cannot stick, a spectator window you can close, and why the world stopped)

- **The screen pause is heartbeated.** A guest used to forward its screen level only when it changed,
  so one lost "closed" left the host frozen forever - the 2026-11-29 report of walking into a planet
  description and back. The level is now re-sent once a second while it is up, with a fresh intent
  sequence, and the host applies repeats idempotently, so a desync heals within a second.
- **An abandoned pause releases itself.** If the host is holding a screen pause and the partner has
  sent nothing over TCP for ten seconds, the pause is dropped with a feed line. There is also a manual
  way out: a "Release partner's pause" button on the Coop Session page, shown only while somebody else
  holds the world, plus the same hook in the feed.
- **The spectator window is no longer a dead end.** It always carries a Close option (and Esc), the
  footer button closes it, and a refused `dismiss()` is retried instead of leaving the dialog up. It
  closes by itself when the partner says the dialog is over, when the partner disconnects (including
  the reconnect grace), or when no update about the partner's dialog has arrived for two seconds - the
  2026-11-29 screenshot was exactly that: a host stuck inside somebody else's dialog with no options.
- **The pause says who and why.** `PAUSE_INTENT` now carries a reason and a target: the HUD shows
  `Пауза · клиент Артур · бой с «Пиратский крейсер»`, `торговля со станцией «X»`, `экран флота` or
  `Пауза · хост`, and the feed gets one line per change of description rather than one a second. A
  frame without the new fields is byte-for-byte the old one.
- Tests: 31 new, 5 008 total.

## 0.2.46 (no tactical map, an observer seat that works, five command points, Shift follows the cursor)

- **The tactical map is gone.** `CoopBattleOrder`, `CoopTacticalMapPanel`, `CoopTacticalMapDialogPlugin`,
  the `JOIN_TACTICAL` choice, the `BATTLE_ORDER`/`BATTLE_ORDER_ACK` messages, the dialog-arbiter entry,
  the auto-open latch, the intel button and every mention in the player docs and the help list were
  deleted rather than stubbed. A pre-0.2.46 partner that still sends `JOIN_TACTICAL` now degrades to
  the AI-ally path, so an old guest cannot lose its fleet.
- **"Send your fleet as an AI ally" is now a real spectator seat.** The fleet joins and fights under
  AI, the guest's arena opens with `observer=true` and no seat, the camera follows the live ships, the
  HUD says it is watching, and no input (not even pause or chat) is forwarded. A seat-less INIT
  *without* the observer flag still waits for a real seat, as 0.2.45 established.
- **Five command points instead of zero.** The client arena's placeholder fleet had no commander, so
  the engine computed zero CP. It now takes the player's own person as commander (`getPlayerPerson()`,
  so CP follow the real skills) with a five-point fallback on the commander's stat.
- **Shift follows the cursor again.** 0.2.45 wrongly bound Shift to the shield; the shield stays on the
  right mouse button as in vanilla, and Shift now sends a follow-cursor intent: the hull turns toward
  the pointer (turn command above 5 degrees of error) and thrusts once it is within 45 degrees.
- Tests: 4 977 total, 0 failures (8 tactical-map tests removed, 10 added for the observer seat, the
  follow-cursor geometry and the observer field on the wire).

## 0.2.45 (the seat, the shield, and whose battle this is)

- **A seat-less battle is never opened.** A `COMBAT_INIT` whose pilot seat is zero used to launch the
  puppet arena anyway, which handed the player a dummy flagship that vanilla calls "not ready for
  battle" and refuses to fly. The arena now waits for the INIT that names a real seat - the authority
  sends one as soon as it can seat the guest - and gives up with a feed line after ten seconds instead
  of leaving a broken battle on screen.
- **The AI no longer takes the hull away from the pilot.** A missed input packet used to hand the ship
  to vanilla AI immediately, and `resetDefaultAI()` cannot be undone by the AI object that was
  removed: the hull kept flying and raising its own shields while the pilot was still sending input
  ("the bot takes the controls as if the two of us fly it"). The hull now coasts for 3.5 s, only goes
  to vanilla AI after 12 s of silence, and the authority reattaches the pilot's AI by object identity
  the moment input resumes.
- **Shift raises the shield.** Vanilla binds the shield to the right mouse button, which the capture
  already sent; a pilot's hands expect Shift, so holding either now raises it. When the shield state
  and the stream disagree the host logs one line a second, so a shield that never answers is
  distinguishable from an input that never arrived.
- **The reinforcement prompt says whose battle it is.** It names the fight, the side you would join and
  you yourself - `Ты, Артур, вступаешь на стороне Host как союзник.` - with your own name and the side
  highlighted, instead of one sentence about somebody else's battle.
- Tests: 8 new, 4 974 total.

## 0.2.44 (the partner's ships keep their fit)

- **Weapons and vents travel with the roster.** `CoopFleetSnapshot.Member` now carries the fitted
  weapons slot by slot plus flux vents and capacitors, so a mirrored ship is rebuilt with its owner's
  loadout instead of a stock `variantId` the receiving install may not even have. The 2026-11-29
  smoke is what surfaced it: the partner's ships entered the battle with no fit at all, because a
  custom refit lives under a save-local variant id and the roster had nothing else to send.
- `CoopFleetMirror` clones the stock variant (never mutating the spec store), falls back to an empty
  hull variant when there is no stock id, and then overwrites the fitted slots with the streamed ones;
  each slot is applied on its own, so one weapon the other install does not know costs that slot and
  nothing else.
- The fit is part of `computeFleetHash` and of the canonical ordering: otherwise a refit would never
  reach an already-built mirror, and two identical hulls with different fits would hash in capture
  order.
- The older 14-, 11- and 10-field roster frames still decode - a frame without a fit means "stock",
  exactly as before.
- Not replicated (deliberate, documented): fighters/wings, modules, weapon groups, ammo, non-permanent
  hullmods. NPC fleets (the sector-wide `NPC_FLEET_SET` stream) stay stock for the same byte-budget
  reason the officers there are omitted.
- Tests: 14 new (`CoopMirrorFitTest`), 4 966 total.

## 0.2.43 (the coop's own pages no longer hold the world still)

- **The coop intel pages do not pause.** Opening Coop Session (Players, Kick, Help), Coop Options or
  the session stats page used to register as a vanilla screen, and the shared screen pause then froze
  the partner for as long as the page stayed open - which read as "the pause never lifts", from a
  player who had no idea they were holding anybody. The three pages now mark themselves as a coop view
  (750 ms TTL) and the guest pause predicate skips them, the same way it already skipped the campaign
  map, the tactical map and the chat.
- **The feed says who is holding the world.** When a guest's screen pause engages or lifts, the host
  gets one line: `Coop: <name> is on a screen - the world waits.` / `...is back - the world runs again.`
- **A dropped-in partner's ships now actually appear in the host's battle.** The pre-battle ally
  join only registered the mirror fleet with `BattleAPI` and left the spawning to vanilla, which does
  not deploy a joined ally in every case: the 2026-11-29 smoke had `BATTLE_STATUS … ships=9` - the
  host's own ships and nothing else - so the live-combat authority never found a hull to seat the
  guest on (`pilots={}` for the whole fight, the guest stayed an observer, and the partner's ships
  fought under vanilla AI where the host could see their damage but not the ships themselves). The
  authority now spawns the missing mirror members itself on the first combat frame - idempotent by
  member id, capped per call, retried at most once a second while the seats are empty - which is the
  same `spawnFleetMember` path the mid-battle join already used.
- **A join is never silently dropped.** `handleAllyJoinReply` used to `return` with no log and no
  message when the host was no longer in a battle, when the partner's mirror was not in the system, or
  when the join was refused; the guest was left with its own "joining …" line forever. Every outcome
  now logs and answers with a new `ALLY_JOIN_RESULT` (`JOINED` / `NO_BATTLE` / `NO_MIRROR` /
  `JOIN_FAILED` / `DECLINED`); `NO_BATTLE` closes the guest's prompt and says the battle is over.
- **The seat is no longer lost.** `COMBAT_INIT` names its seat in the log even for a single client, a
  late seat is sent instead of being marked done at zero, the discovery step matches ship ids through
  `getFleetMemberId()` (with the member object as a fallback), and one line per battle reports
  `mirror members=N matched=M owner0NonFighter=K` plus a WARN when a client's mirror is known but no
  hull of it is ever owned.
- **The tactical-map latch survives a refusal.** It is spent only after the request actually lands,
  and the ally-join prompt now blocks the map instead of being silently overridden by it.
- **A stale battle can no longer crash the next engage.** Vanilla's `CampaignState.startBattle` takes
  its player fleet from `battle.getPlayerCombined()`; for a battle the player never joined that is
  null and the very next instruction throws (`NullPointerException: this.playerFleetForBattle is
  null`, the 2026-11-29 autobattle crash). The pump detaches a battle the player is not part of, and
  a staged encounter tries to join the player first instead of opening a dialog whose every option
  leads to that crash.
- Tests: 40 new (28 drop-in + 5 coop pages + 7 stale-battle), 4 952 total.

## 0.2.42 (R5-2 M3: the third pilot can actually be invited)

- **Every guest with a mirror fleet in range gets its own join offer**, addressed to that player; a
  guest ignores an offer addressed to somebody else. The throttle is per player, so offering the
  first guest no longer gags the second.
- **The reply joins the replier's own mirror.** `handleAllyJoinReply` used to pull the first mirror
  fleet in the location, so a second guest's reply re-joined the first guest's fleet.
- **Mirror membership is per player** (`Map<playerId, Set<memberId>>` in `CoopBattleBridge`), and the
  authority receives each pilot's own set; tactical orders are scoped by the sending player.
- **The HUD names the pilots**: `pilots 2` appears only when more than one pilot is in the arena, so
  a 1:1 session reads exactly as before (and the old 8-argument status constructor still works).
- Tests: 12 new (4 912 total, 0 failures).

## 0.2.41 (R5-2 M2: two pilots in one live battle)

- **Two guests can fly the same battle at once.** Each client gets its own `COMBAT_INIT` (addressed,
  with its own seat), its own `EVT_PILOT_SWITCH`, its own input slot, seq and timeout, and the host
  refuses a `COMBAT_INPUT` that names a hull the sender does not own - so one pilot cannot move the
  other's ship. A pilot joining after the arena opened gets a late addressed init.
- **The world stream stays a single broadcast** (states, armor, projectiles, missiles, beams), so a
  second pilot does not double the bandwidth.
- **1:1 is untouched, byte for byte**: with one client the init is unaddressed with the old body
  (`CI|battle-1|18000|16000|Host|guest-1|1`), the pilot switch is the old 11-field frame, and the
  `playerId` is an optional twelfth field that is a no-op when empty. Existing live-combat tests were
  not modified and stay green.
- Tests: 18 new (4 900 total, 0 failures).

## 0.2.40 (R4: quiet desync detection, Russian player docs; R5: relay holds 2-3 guests)

- **Quiet world desync is detected.** Every 30 s both sides send a deterministic fingerprint of the
  parts of the world that must match - campaign day/hour, player colonies with their industries,
  faction reputation, and the NPC fleet counts in the current system (nothing personal: credits,
  cargo, your own fleet are excluded on purpose). A mismatch names the component that differs, writes
  one feed line, a WARN and a `COOP-DOCTOR code=COOP-DESYNC` marker; nothing is repaired. Reports are
  throttled to one per two minutes and stop after three in a row.
- **Russian player documentation**: `docs/player/ru/` carries CONNECT, INSTALL, LIMITATIONS, LISTING
  and REPORTING, each pointing at its English original as authoritative, linked from README and
  LISTING.
- **The relay holds a host and 2-3 guests** (`coop.maxGuests`): the host opens one `RELAY_REGISTER`
  socket per guest slot, the room keeps a pool of host sockets and each `RELAY_JOIN` takes its own,
  so no frame tagging was needed. One guest leaving tears down only its pair; `maxGuests=1` keeps the
  old two-field handshake byte for byte.
- Documentation truth pass on the findings of the translation: CONNECT no longer claims plaintext is
  the only encryption (AES-256-GCM exists) and lists `TR` in `coop.hudCorner`; versions in LISTING
  and INSTALL bumped; the Wingman removal reads 0.2.33 everywhere.
- Tests: 4 870 total, 0 failures.

## 0.2.39 (R4: a status line that tells you how the session is, and help where you need it)

- **Session status line in the HUD**, under the role line, on the same 100 ms tick and with no extra
  traffic: `COOP · 24 ms · 2 ms · ok` when everything is fine, expanding to ping, jitter, loss, tcp
  fallback, dropped live-combat messages, state rate and player count when something is wrong
  (`warn` / `degraded` colours). A failure in the line cannot take the HUD down with it.
- **Built-in help** on Intel -> Coop Session: a collapsed `Help` row that opens ten one-line entries
  on F7 (lobby), F8 (chat), F11 (COOP-MARK), the tactical map, Players/Kick, the COOP status row,
  which files to send with a bug, and what `COOP-CRYPTO`, `COOP-MODS`, `COOP-SEED`, `COOP-GAME` and
  `COOP-SESSION` mean. RU + EN.
- Tests: 29 new (4 841 total, 0 failures).

## 0.2.38 (R2c: settings that take effect, a load-follow that nudges, a password that stays in memory)

- **`coop.maxGuests` applies at the next session start**, not the next game launch: the peer table is
  rebuilt from freshly reloaded settings on every `startHost`/`connect`, and the lobby's admission
  number follows it (`Coop maxGuests=N (from settings)` in the log). A guest's table stays one slot.
  Note: there is still no stepper for this key in Coop Options (it is a launch-read policy key) - the
  label now says the value is read at the next session.
- **`SESSION_LOAD` nags once if the guest does not load.** The load-follow resolves the guest's own
  save by campaign id, opens the picker, and if the campaign is still running 20 s later the feed
  repeats the instruction at most three times, no faster than every 30 s. No new message types; a
  missing save still gets one line and no picker.
- **The lobby password no longer lands in `saves\common\coop_options.json.data`.** The launcher
  hands it to the game through the child process environment (`COOP_LAUNCH_PASSWORD`) - `starsector.exe`
  ignores `-D`, and writing it to `vmparams` would put the secret on disk - and the file is actively
  scrubbed of any legacy key. The in-game title screen keeps the typed password in a system property
  for the session only; an explicitly empty field outranks the launcher handoff.
- Tests: 25 new (4 812 total, 0 failures).

## 0.2.37 (R3b: the guest's slipsurge, the host's live trades, colony conflicts that speak)

- **A guest's slipsurge now happens on the host too.** `generate_slipsurge` from a guest was answered
  with `SKIP_UNHANDLED`, so the surge existed only on the guest's engine. The host now activates the
  vanilla ability on the guest's mirror fleet (long ability, countdown ticks on the mirror), the
  resulting terrain is captured by the stream authority and replicated back as `STREAM_ADD`; the
  guest's own native surge is *adopted* instead of duplicated (no `$coopStreamId`, native fade-in
  script, matching segment count and start within 5000 units), which keeps its travel intact.
- **The host's own market transactions are replicated live.** They went only to the host's canonical
  market, so the guest saw new stock only on the next dock. Both sides now send `MARKET_TXN` through
  the same allowlisted path, and the guest applies host transactions with the same dedup ledger;
  storage and `local_resources` stay out, as before.
- **Colony edits detect a conflict instead of silently overwriting.** `baseContentHash` is finally
  populated (SHA-256 of the serialized colony content with the per-industry build phase excluded, so
  normal construction progress is not a conflict); a mismatched base no longer applies - the host
  refuses the report, writes a feed line ("Colony edit rejected: the local version changed") and
  answers with its canonical state, which the guest applies. No merge and no refund: the losing edit
  is dropped, but loudly.
- Tests: 16 new (4 787 total, 0 failures).

## 0.2.36 (trade that can hand over a ship, and cannot half-apply)

- **Ships move in player-to-player trade.** The offer already carried ship ids; nothing moved them.
  Now each side picks up to eight of its own ships (flagship, mothballed, fighters and destroyed hulls
  are excluded) and the receiver rebuilds them from its own spec store; name, class, hull fraction
  and CR survive, D-mods and custom hullmods do not.
- **The exchange is two-phase and all-or-nothing.** `CONFIRM` no longer applies anything: each side
  prepares (validates its credits, cargo, own ships and the ships it must receive) and only mutually
  ready sides commit; `ABORT` - from a failed check, a failed commit, the Cancel button or simply
  closing the dialog - rolls back whatever the other side already applied. One bad ship now cancels
  the whole trade instead of silently dropping credits and cargo.
- Wire: the existing `TRADE_SYNC` message grew `D|` (ship descriptor) and `R|` (abort reason) lines;
  the old `S|` body still decodes, and the old `CANCEL` reads as `ABORT`.
- Tests: 31 new across transfer, handshake, wire and dialog-close (4 771 total, 0 failures).

## 0.2.35 (network refusals that say what they mean)

- **An encryption mismatch is now visible.** Frames that fail to open are counted per peer; three in
  a row before the session is proven raise a `COOP-CRYPTO` doctor marker, one feed banner and a line
  in the lobby verdict ("the partner's frames cannot be decrypted - check that coop.password and
  coop.encryption match on both PCs", RU+EN). Any frame that opens clears the counter. This replaces
  the old behaviour: 15 s of silence, a reconnect, and no reason anywhere.
- **A half-configured relay refuses to start** instead of silently going direct: `coop.relayAddress`
  without both `coop.relayRoom` and `coop.relayToken` is now a startup error (host and guest alike),
  as is a malformed `host:port`. A guest in relay mode can no longer fall back to a direct connect
  behind your back, and the error is reported as a relay problem rather than "port busy".
- **Relayed sessions are on TCP from the first frame.** The state stream used to wait 10 s of UDP
  silence before falling back; a relay cannot carry UDP at all, so the fallback is armed as soon as
  RELAY_REGISTER/JOIN succeeds and the "UDP blocked" banner is not raised for a relay session.
- Tests: 13 new (4 740 total, 0 failures).

## 0.2.34 (kick, a lobby that matches the session, and a name you chose)

- **The host can kick a guest.** Intel -> Coop Session -> **Players** lists every connected guest
  with a `Kick <name>` button (the button carries the playerId, not the name) and the engine's
  confirmation prompt. The guest is told "the host removed you from the session", the retry loop
  stops instead of dialling back in, and the desync dialog says the host removed them rather than
  claiming they quit to the menu. Everybody else stays connected; kicking the only guest ends the
  session with no grace window. Guests never see the section.
- **The title-screen lobby accepts only as many people as the session can hold** - `coop.maxGuests`
  (1..3) instead of a hard-coded eight, which used to seat guests a host could never start.
- **The lobby name is yours.** `coop.playerName` now wins, then the name you typed on the title
  screen, then `User`. The OS account name is no longer used - it was how a Windows username
  ("Artur", "denis") appeared in the lobby out of nowhere.
- Tests: +19 for kick (4772 total, 0 failures; one order-dependent feed assertion pinned to English).

## 0.2.33 (Wingman removed from the code; live-battle leftovers)

- **The Wingman seam is gone.** `coop/wingman` (3 classes), the `WINGMAN_HELLO` message type, the
  `coop.wingmanBattles` option (and its hidden-key entry), port 24816, the launcher's optional
  Wingman install and its GitHub lookups are all removed - from the Java mod, the Swing launcher and
  the C# launcher executable. Joint battles are native and need no third-party mod. Old settings
  files that still carry `coop.wingmanBattles` are tolerated and ignored.
- **`EVT_PILOT_SWITCH` no longer confuses a delta with a netId.** Values were always shipped in
  `argInt1`, so `1` meant both "next ship" and "ship 1" - and netId 1 is handed out first in every
  battle. The mode now rides in `argInt2` (0 = absolute netId, 1 = delta).
- **Dead event types removed:** `EVT_EMP_ARC` and `EVT_EXPLOSION` had client handlers but no sender
  (the engine API cannot enumerate existing explosions/arcs), and `EVT_OBJ_OWNER` was sent with no
  handler - objective ownership already travels inside `BATTLE_STATUS`.
- Docs: `CODEBASE_MAP`, README, LIMITATIONS and LISTING now say the integration is gone rather than
  "retired but present"; `docs/ROADMAP_V2.md` carries the 0.2.33 status.

## 0.2.32 (roadmap V2: R0 documentation truth, R1 live-battle reliability)

First release built against `docs/ROADMAP_V2.md`, which audited every feature end to end
(sender -> transport -> handler -> engine) instead of trusting this file. R0 and the live-battle part
of R1 are in; R2/R3 follow.

### Documentation (R0)

- `docs/player/LISTING.md` rewritten: it still described the pre-0.2.6 mod and denied native joint
  combat, player trade, chat, AES-GCM, 3-4 players and shared bounties.
- Wingman removed from the player docs as a capability (the code path is a no-op, `WINGMAN_HELLO` is
  ignored and the option is hidden); the launcher still mentions it, which is tracked for the next cut.
- Combat pause described truthfully (`coop.liveWorldInCombat=true` by default; the map, tactical map
  and chat never pause), allied wreck recovery documented, inert-option rows and
  `guestColonizationConsent` removed, `maxGuests 1..3` stated, headless/Nexerelin claims dropped from
  the roadmap page, versions and `CODEBASE_MAP` refreshed, missing CHANGELOG entries 0.2.22-0.2.24
  restored.

### Live combat (R1)

- **Ghost ships fixed.** The authority sweeps `shipToNetId` against `engine.getShips()` every 750 ms and
  sends `EVT_SHIP_REMOVED` for anything that vanished without dying (fighters back in the hangar,
  cleared hulks, removed stations), then forgets it. `FLAG_DEAD/FLAG_HULK/FLAG_RETREATED` in the state
  stream are applied as a backstop. `removed=N` in the arena's 10 s diagnostic.
- **A dead link no longer freezes the arena.** The client keeps ticking with the socket down, and after
  8 s without states leaves the battle with a banner instead of a frozen screen.
- **Mid-battle join marks the mirror fleet.** `handleMidBattleAllyJoinReply` now calls
  `notePartnerMirrorFleet`; without it no ship counted as the partner's, `initialPilotNetId` stayed 0
  and the joiner could not fly ("connected but nothing happens").
- **Duplicate `COMBAT_INIT` is ignored** while our arena runs, and an authority ignores any `COMBAT_INIT`
  at all; previously it reset the client and re-armed a launch that deleted every streamed ship.
- **Arena launch deadline (20 s).** A launch that never reached a combat frame used to leave
  `clientArenaActive=true` forever, which made the next real battle look like a puppet arena (no
  `BATTLE_BEGIN`, deployment screen suppressed). The session is released with a notice instead.
- **`BATTLE_ORDER` outside a battle gets an ACK** ("the battle is not running on this side") instead of
  silence, and the tactical panel times a missing ACK out after 5 s.
- **A pause no longer drops the partner to the vanilla AI.** A long gap between combat frames is
  recognised as a pause and re-anchors the input timeout instead of firing it.
- `partnerMirrorMemberIds` is cleared when the battle ends.

## 0.2.31 (live battle: stop hijacking the fight owner's ship)

The 28.11 live test (host joined the guest's battle, 92 s, arena ran, spawns arrived) exposed a
compound failure in the physical co-op battle. Findings came from a parallel audit of the whole
`CoopLiveCombatAuthority -> transport -> CoopLiveCombatClient` path and from the battle log.

- **The fight owner's own flagship is no longer taken away.** "Is this the partner's ship" was
  `ship.isAlly()`, which is true for the owner's own fleet too, so the authority picked the owner's
  flagship, attached `CoopRemotePilotShipAI` to it and told the joiner to pilot it. Partner ships are
  now taken from the mirror fleet that actually joined the battle
  (`CoopBattleBridge.notePartnerMirrorFleet`), the local player's ship is never eligible, and
  `ship.isAlly()` is gone from the predicate.
- **The deployment screen is really suppressed now.** The second-chance call in `CoopNetPump` still
  used `getClass().getMethod(...)`; the scripts loader refuses `java.lang.reflect`, so it threw
  `SecurityException` on every arena launch and the dialog stayed up over the streamed battle. Both
  call sites now use `MethodHandles.publicLookup().findVirtual(...)`, and the plugin keeps asking for
  the first ten seconds in case `init()` runs before the arena exists.
- **No more empty input packets.** The client sent 60 Hz `COMBAT_INPUT` with `shipNetId=0` before any
  piloted ship existed; those packets refreshed the authority's keep-alive, so
  `CoopRemotePilotShipAI` never fell back to the vanilla AI and nobody flew the ship. Input is sent
  only while a piloted ship exists, and a zero ship id is no longer a wildcard.
- **Puppets die when they should.** Lethal damage lifted only the hull multiplier, so a raised shield
  (0x shield multiplier) swallowed it and the puppet never became a hulk. All four damage channels
  are lifted now.
- **The stream is observable.** Every live-combat message that reaches the pump is counted and the
  counters are logged every 10 s (`Coop live combat rx [CLIENT]: COMBAT_STATE=1830 COMBAT_SPAWN=9
  COMBAT_INPUT=0 dropped=0 piloted=3`), plus a `no ship states for N ms` warning. The 28.11 log
  could not answer "did states land?" because nothing logged them.

## 0.2.30 (UPnP in the Title Screen lobby)

Opening the Host lobby on the Title Screen never asked the router to forward the port: UPnP only
ran *after* entering a campaign, and the desktop launcher explicitly deleted its own temporary UPnP
mapping when clicking Launch. A remote friend clicking CONNECT from the Title Screen was therefore
blocked by the router even when the host was listening on `7777`.

- **Title Screen Host Lobby now maps TCP+UDP via UPnP / NAT-PMP (`CoopPortMapper`)** immediately
  when opening the lobby, and automatically promotes a local LAN address (e.g. `10.2.3.12`) in the
  host field/invite to the mapped public WAN IP.
- **No gap into campaign launch.** Leaving the Title Screen into the campaign closes the lobby
  mapper sockets without deleting the router lease (`CoopPortMapper#closeWithoutRelease`), so the
  mapping stays open while the campaign pump takes over renewals. Leaving the lobby or disabling
  co-op releases the router mapping cleanly.

## 0.2.29 (7777 everywhere - the launcher and the in-game screen agree)

0.2.28 stopped the Java preferences from restoring an old port, but the port also lived in
`saves/common/coop_options.json.data`: the launcher restored it into its Host field and the in-game
screen adopted it from the settings store. A host could therefore come up on 7788 while the guest
was told 7777.

- **Launcher Host field always opens on 7777.** It no longer restores the last port, and the value
  it launches with is what gets written for the session.
- **The in-game Host screen takes the port from the launch only.** A port passed as
  `-Dcoop.hostPort` is honoured (that is a real launch); a port merely remembered from a previous
  session is ignored and the field starts on `DEFAULT_PORT`.

## 0.2.28 (the lobby starts at 7777 with no password, every time)

- **No preset secret.** The in-game Host screen still generated a password on start-up
  (`CoopInGameInvite.generatePassword()`) and stored it in the Java preferences, so a lobby could
  open behind a password the player never typed - and the stored flag said "password is set" even
  when the stored password was blank. Generation is gone: the field ships empty, `Regenerate` is
  still there when you want one, and **no host or guest password is ever written to the preferences**
  (`lastJoinSettings` keeps only host/port).
- **Port starts at 7777.** The host screen used to restore the last port it had seen, so an old
  experiment (7788) came back on every launch. It now always opens on `DEFAULT_PORT`, and only that
  session uses whatever you type.

## 0.2.27 (no auto-pause for the map)

- **Opening the campaign map no longer stops the shared world.** The guest screen pause still covers
  the tabs that vanilla itself pauses behind (fleet, character, refit, cargo, intel, outposts), but
  `MAP` is excluded: it is the one tab you open to *look* at the galaxy, and pausing on it froze the
  partner's world every time somebody checked where they were.
- **The coop Tactical Map and the chat dialog never pause either.** They are interaction dialogs, so
  they used to count as a menu; both are views onto a world that is still running - a tactical map
  that stopped the battle it was displaying made no sense. `coop.pauseOnGuestScreens` still governs
  the vanilla tabs, `false` still stops pausing anywhere.

## 0.2.26 (lobby defaults: port 7777, no password, name "User")

- **No generated password.** The launcher used to fill the host password field with a random one on
  every switch to Host. The lobby now ships with **no password**, and the invite says "Open session /
  Без пароля"; type one if you want the gate (it is still a gate, not encryption).
- **Default name is "User".** A player with no `coop.playerName` and no loaded character (the
  title-screen lobby) is shown as `User` on both sides instead of `Host`/`Guest`/`Player`. A character
  name still wins, and `coop.playerName` still overrides everything.
- **Port stays 7777** on both host and guest screens and in invites.

## 0.2.25 (Wire the features that were only classes: chat, encryption, restore, wrecks, relay)

- **Chat hotkey (`coop.chatKey`, default F8):** the chat service, dialog and `CHAT_MSG` existed but
  nothing opened the dialog from a key. New `CoopChatInputListener` installs for the session like the
  marker listener, the guest input blocker passes the key through, and the dialog yields to any
  higher-priority coop screen. The dialog also gained a **free-text field** (the four canned messages
  stay).
- **Transport encryption (`coop.encryption=aes-gcm`):** `CoopCipher` was never constructed, so the
  option did nothing. `CoopTransportCodec` is now the single seam for every TCP frame and UDP
  datagram: frames are sealed on send and opened on receive, and a plaintext frame on an encrypted
  transport (or the reverse) is refused rather than decoded - a downgrade cannot pass. The datagram
  budget follows the seal, so a payload that would not fit the wire after base64 expansion takes the
  existing TCP escalation instead of being dropped. aes-gcm without `coop.password` runs plaintext
  with one warning that says so.
- **Guest fleet restore (`GUEST_SNAPSHOT_RESTORE`):** the host stored every guest snapshot and the
  guest had a handler, but nothing sent the message. A guest that adopts the host campaign (deleted
  save + `coop.adoptCampaignId=true`, or a pre-6b save) now gets its stored fleet back on the first
  live-session frame. A guest that kept its own save is left alone.
- **Allied wreck recovery (Item 2.5):** the battle tracker named no wrecks and nothing offered them.
  Destroyed non-fighter ships of the partner's fleet are now offered to their owner after the battle
  (`CoopAllyRecoveryDialogPlugin`, arbiter kind `ALLY_RECOVERY`), with vanilla's quarter hull, 15% CR
  and two fresh D-mods, paid in supplies.
- **Loot split (`coop.lootSplit`):** with `equal`, each recovered wreck pays the partner half the
  hull's base value through the ordinary `CREDITS_GRANT` ledger; `pilot-keeps` pays nothing. The
  option had no consumer before.
- **Multiguest reconnect:** per-guest grace windows are now actually used. A guest dropping while
  others stay connected keeps its slot and row for the grace window and its resume is accepted; the
  session keeps running for everybody else. Single-guest sessions are unchanged.
- **CGNAT relay (`coop.relayAddress` + new `coop.relayRoom`/`coop.relayToken`):** the mod now dials
  the relay that `coop-launcher.jar --relay` serves - the host registers, the guest joins, and the
  bridged socket becomes the peer channel. UDP cannot traverse the relay, so relay sessions ride the
  existing TCP state-stream fallback. One bridged socket means one guest per room.
- **Load follow (`SESSION_LOAD`):** when the host loads another save, the partner is told which
  campaign before the transport goes down, and the mod opens their load screen with their own save
  of that campaign named. Starsector exposes no programmatic save load (the loader is obfuscated and
  the script sandbox refuses both reflection and `java.io`), so the final click stays with the
  player - but nobody has to guess which of a dozen saves to open.
- **Live-combat join no longer opens the deployment screen.** The puppet arena starts from two
  synthetic marker fleets, so vanilla offered the joining pilot a deployment dialog listing one
  marker frigate and no command points; the streamed battle only appeared after confirming a screen
  that meant nothing. `CoopBattleStatusCombatPlugin.init` now clears the engine's deployment-dialog
  flag for the arena only, and the arena logs how many marker ships it removed.
- **Removed, not wired:** `AMBIENT_CALL`, `COLONY_CONSENT_*`, `CONTACT_SET` and `NEX_EVENT` had no
  senders at all, and `CoopCommissionRewardSync` would have paid guests a share of a commission
  amount vanilla never exposes - four classes, their message types and the
  `coop.guestColonizationConsent` option are gone, and the docs now say contacts, Nexerelin and
  commission payouts are not synchronized.

## 0.2.24 (remove the dedicated/headless server; built-in client-server only)

The headless dedicated server was a laggy WIP and is gone; co-op is the built-in host/guest model
again, with the ordinary in-game host or the Title Screen lobby.

- **Removed `coop.headless.CoopHeadlessConsole` and the `-Dcoop.headless` path**, together with
  `Start Headless Dedicated Server.cmd`, `scripts/start-headless-dedicated.sh`,
  `scripts/start-headless.ps1`, the Null-LWJGL shim sources and `jars/coop-headless-lwjgl.jar`.
- **Dropped the dedicated-host branches** from `CoopNetStartupConfig`, `CoopSharedPauseCoordinator`,
  `CoopTitleScreenOverlay`, `CoopInGameLauncherSession` and the option registry; `coop.jar` no longer
  carries headless-only classes or settings.
- **Packaging no longer builds or ships a headless jar**; `coop.jar`, `coop-forks.jar` and
  `coop-launcher.jar` are the only artifacts.

## 0.2.23 (multi-guest socket attach, relay clock/roster replay, storm warning spam)

- **A second guest attaching no longer drops the first.** Multi-guest hosts share one
  `connectionGeneration` counter across peer slots; accepting guest 2 bumps it while guest 1 is still
  connected, and that bump is now ignored while other guests remain (`multiGuestHost`), instead of
  running the single-peer disconnect teardown.
- **New guests receive the other guests' rosters.** The host caches each guest's raw `FLEET_ROSTER`
  and replays the others to a newly joined guest, so every guest renders every other guest's fleet.
- **One motion clock for relayed snapshots.** Relayed `FLEET_SNAPSHOT` datagrams are re-stamped with
  the host's stream clock, and relayed rosters get a fresh sequence, so each client's shared
  `motionTimeline` follows one axis.
- **Reconnect no longer wipes a co-guest's roster cache.** The roster reset on resume runs only when
  the session has one guest or fewer.
- **Storm sync failures log once per interval.** A failing `syncStormReplication` resets the host
  authority and warns at most once per `FAILURE_LOG_INTERVAL_MILLIS`, instead of one warning per
  frame.

## 0.2.22 (COOP-SEED guest drop-in adoption, isolate guest seed-lock rejects)

- **Drop-in saves downloaded from the host's live lobby now adopt the host's campaign.** Such a save
  can lack the host's in-memory campaign id if the host has not saved to disk since the first player
  joined; the in-game lobby arms the one-shot `coop.adoptCampaignId` consent when it extracts the
  downloaded save, so seed lock adopts the campaign instead of refusing with `COOP-SEED`.
  `coop.adoptCampaignId` joins the one-shot keys that are struck from the settings file after
  publication.
- **One bad guest no longer ends a multi-guest lobby.** When a guest fails the seed-lock ACK
  fingerprint check or is rejected while other guests remain active, the host drops only that guest
  (`hostRemoveGuest` + `dropGuest`) and keeps its lobby and the other sessions running.
- **Single-guest sessions keep the old terminal behaviour**, so a two-player refusal still rewinds
  the host to `HOST_WAITING` and shows the desync dialog.

## 0.2.21 (Allow Title Screen Drop-In & Vault Save Download Directly from a Live Dedicated Server / Host)

- **Fixed `Missing string field: type` on the live host/dedicated port (`CoopNetService`, `CoopPeerLink`, `CoopNetPump`):**
  when a Title Screen client clicked `CONNECT` / `ВОЙТИ В ЛОББИ` while the Dedicated Server (or Host) was already inside `CampaignState`, `CoopNetService` rejected the Pre-Game Lobby `{"t":"HELLO",...}` packet as an invalid gameplay frame.
  Live hosts now accept Title Screen `CoopPreGameLobby` handshakes cleanly on the same game port, verify the lobby password, stream the player's personal save from `saves/coop_vault/<name>.zip` (or the host's fallback save + snapshot), send `START` with synced seed/world settings, and detach the temporary transfer socket without affecting active players.

## 0.2.20 (Headless dedicated server: no window, no GPU, no OpenGL/OpenAL)

- **Headless Dedicated Server (`Start Headless Dedicated Server.cmd`, `scripts/start-headless-dedicated.sh`):**
  runs the real engine and the real mod with `jars/coop-headless-lwjgl.jar` first on the classpath, so
  every `org.lwjgl.*` class is a stub: no window is created, no native LWJGL/OpenGL/OpenAL library is
  loaded and no GPU context is opened. No X server or Xvfb is needed on Linux.
- **Console control (`-Dcoop.headless=true`):** `status`, `save`, `kick <name>`, `stop` on stdin, a
  status line every 30 s, and `SIGINT`/`SIGTERM` handled as save-then-exit instead of a hard kill.
  Commands run on the campaign thread; a second signal halts immediately.
- **`jars/coop-headless-lwjgl.jar`:** generated Null-LWJGL stubs over the game's own `lwjgl.jar`
  classes (one complete jar, because `lwjgl.jar` is sealed), plus two engine shims — the real
  `CombatMain` renamed so the launcher's three-argument screen probe never runs, and the launcher
  settings class with its `Toolkit.getScreenSize()` probe rewritten to a fixed 1920x1080 screen.
- **`coop.jar` additions:** `coop.headless.CoopHeadlessConsole` (inert without the property) and
  `CoopNetService.dropGuest(senderId, reason)` for per-guest kicks; the graphical client and the
  ordinary `-Dcoop.dedicatedHost` launch are unchanged.


## 0.2.19 (Fix Dedicated Server launcher script & -D auto-start config isolation)

- **Fixed `Start Dedicated Server.cmd` not launching Starsector (`Start Dedicated Server.cmd`):**
  previously checked for `starsector.exe` inside `starsector-core/` (whereas it resides in the root
  folder) and used a partial classpath. Now reads the install's real `vmparams` (ensuring
  `coop-forks.jar` stays first on the classpath), passes `-Dcoop.dedicatedHost=true`,
  `-Dcoop.hostPort`, `-Dcoop.maxGuests=4`, `-Dcoop.liveWorldInCombat=true`, and
  `-Dcoop.allowMidSessionJoin=true`, and launches `jre\bin\java.exe` with `WorkingDirectory`
  in `starsector-core`.
- **Clean `-D` Dedicated launch isolation (`CoopTitleScreenOverlay`):**
  launching via `-Dcoop.dedicatedHost=true -Dcoop.hostPort=...` no longer overwrites normal
  singleplayer/client settings in `saves/common/coop_options.json.data`.

## 0.2.18 (Bannerlord-style Live World in Combat & Dedicated Host Mode)

- **Bannerlord-style Live World in Combat (`coop.liveWorldInCombat`, default `true`):**
  fighting a battle no longer freezes everyone else on a forced pause. Instead, fast-forward (`Shift`)
  is locked to `1x` speed while any player is in combat, allowing partners to travel, enter stations,
  trade, or join/start fights in real time. Toggable live in Intel → `Coop Options`.
- **Dedicated Host Server Mode (`coop.dedicatedHost` & `Start Dedicated Server.cmd`):**
  run a dedicated Starsector instance (`Выделенный сервер: ВКЛ` in the Host menu or via
  `Start Dedicated Server.cmd`) that automatically loads the latest save on launch, hides and parks
  its observer fleet (`FLEET_IGNORED_BY_OTHER_FLEETS`), unlocks mid-session drop-in/out for `4+`
  players, auto-pauses when `0` guests are connected, unpauses immediately when a player joins,
  never slows down for server-side battles, and runs periodic synced autosaves every 10 minutes
  preserving per-player saves in `coop_vault/<name>.zip`.

## 0.2.17 (Per-player Save Vault by lobby name, live save sync, Title Screen load session fix)

- **Fixed session disappearing right after loading from Title Screen Pre-Game Lobby (`CoopModPlugin`, `CoopTitleScreenOverlay`, `CoopNetPump`):**
  loading a save via `CoopTitleScreenBridge.loadSaveFromTitleScreen()` could run `CoopModPlugin.onGameLoad()`
  while `Global.getCurrentState()` still briefly reported `GameState.TITLE` on the same frame, causing
  `shutdownActiveSessionOnTitleScreen()` to tear down the newly started host/guest session 31 ms later.
  Added an `awaitingCampaignEntryAfterLoad` guard cleared once campaign frames start ticking.
- **Per-player Save Vault on the Host keyed by lobby player name (`CoopTitleScreenBridge`, `CoopPreGameLobby`, `CoopInGameLauncherSession`):**
  on `СТАРТ СЕССИИ`, each guest receives their **own** saved campaign (`<saves>/coop_vault/<sanitizedName>.zip`,
  extracted into `save_coop_<key>/`) with their own ships, credits, and progress whenever the host has it;
  first-time guests with no stored save fall back to the host's save + snapshot restore. The lobby member list
  displays `[Сейв ✓]` next to guests who already have a personal save on the host.
- **Automatic live save sync (`CoopMessages.PLAYER_SAVE_SYNC`, `CoopNetPump`, `CoopModPlugin.afterGameSave`):**
  whenever a guest saves manually (`F5`) or via coordinated autosave, their save is packaged and streamed in
  chunks to the host's `coop_vault` automatically so the host always keeps every player's latest save.

## 0.2.16 (Allow mid-campaign resume on matching campaignId + seedString despite live sector fingerprint drift)

- **Fixed false-positive `COOP-SEED` rejection when resuming an existing co-op campaign (`CoopNetPump.handleSeedLockRequest`):**
  on campaigns saved separately (e.g. in hyperspace) after runtime market, faction, or system
  changes drifted the live `CoopSectorFingerprint`, guests with the **exact same `campaignId` and
  `seedString`** were erroneously blocked with `COOP-SEED`. When resuming a matching `campaignId`
  (`minted=false`) and matching `seedString`, live `sectorFingerprint` drift now logs a warning and
  canonical dump while allowing the session to resume cleanly; fresh campaigns and mismatched seeds
  still enforce strict fingerprint verification.

## 0.2.15 (Shared host save download & synced load, persistent host password, zero port leak on exit)

- **Shared Host Save download & automatic synced load (`CoopPreGameLobby`, `CoopTitleScreenBridge`, `CoopModPlugin`):**
  when the Host clicks **`СТАРТ СЕССИИ`** in the Title Screen Pre-Game Lobby, the Host's latest
  save (`campaign.xml` + `descriptor.xml`) is compressed into a ZIP and streamed cleanly over the
  lobby TCP connection (`SAVE_BEGIN` / `SAVE_CHUNK` / `SAVE_END` / `SAVE_ACK`) to all connected
  Guests into `saves/save_coop_shared/` with live progress (`Отправка/Скачивание сейва: N%`). Both
  Host and Guest then load that exact same save together from the Title Screen, and the Guest's own
  fleet, credits, cargo, officers, and location are automatically restored from the save's embedded
  `CoopGuestSnapshot`.
- **Fixed `"Address already in use"` when returning to the Main Menu or reloading (`CoopModPlugin`, `CoopTitleScreenOverlay`):**
  added `CoopModPlugin.shutdownActiveSessionOnTitleScreen()` triggered as soon as the player returns
  to `GameState.TITLE` (and stopped the pre-game lobby socket at the top of `onGameLoad()`), so
  port 7777 is always freed cleanly without restarting the game.
- **Persisted Host Lobby password across restarts and menu exits (`CoopTitleScreenBridge`, `CoopInGameLauncherSession`):**
  the Host's lobby password & port are now saved and restored (`lastHostPort` / `lastHostPassword`),
  instead of generating a fresh random password every time the game starts.

## 0.2.14 (Live battle join NPE fix, tactical map close, >48h clock sync, tabular trade, Fleet view)

- **Fixed partner live co-op battle join silently failing (`CoopNetPump.launchLiveCombatClientArena`):**
  temporary puppet arena fleets lacked a `LocationAPI` (`setContainingLocation`), causing
  `BattleCreationPluginImpl.createMap()` to throw `NullPointerException` when launching combat
  on the joining player's client. Now assigns the player's current location reference without
  adding entities to the campaign map, and closes interfering coop dialogs before entering combat.
- **Fixed Tactical Map getting stuck open (`CoopTacticalMapDialogPlugin`, `CoopTacticalMapPanel`, `CoopNetPump`):**
  `onTacticalMapDialogClosed()` now clears `tacticalMapDialogs`, `OPTION_CLOSE` binds `ESC`, and
  the tactical map panel adds a clickable top-right `[X] Закрыть` (`Close`) button and handles
  `ESC` even before layout bounds arrive.
- **Session-load & >48h clock alignment (`CoopClockReconciler`, `CoopNetPump`):**
  keeps `<= 48h` monotonic convergence intact while immediately aligning any excessive clock
  mismatch (`> 48h` ahead or behind, such as `315h ahead` from mismatched saves) on session
  start/load and reporting a notice in the campaign feed.
- **Compact tabular Trade & Cargo UI (`CoopDialogSpectatorPlugin`, `CoopTradeDialogPlugin`):**
  both the market spectator Trade view and direct player-to-player trade cargo list now render in a
  dense single-row table format with aligned columns (`Товар | Кол-во | Покупка | Продажа | Совет`
  and `Товар | Трюм | Отдам | Кол-во`).
- **Live Fleet / Refit spectator visibility (`CoopDialogSpectatorBridge`, `CoopNetPump`, `CoopDialogSpectatorPlugin`):**
  opening the Fleet (`F`) or Refit (`R`) tab inside a shared star system now broadcasts the ship
  roster table (ship name/hull, DP, hull %, CR %, officer) to the partner so they can follow
  fleet management and recommend ships in real time.

## 0.2.13 (Fix Title Screen crash when starting/loading a game from the Lobby dock)

- **Fixed fatal `NullPointerException` (`CombatEngine.advanceInner` / `this.ÔÕ0000 is null`) when launching or loading a save from the Title Screen `CO-OP ЛОББИ` dock (`CoopTitleScreenOverlay`):**
  previously `enterGameFromTitleScreen()` ran inside `CoopBattleStatusCombatPlugin.advance()`
  (inside `CombatEngine.advanceInner()`), where `CampaignEngine.resetInstance()` called
  `CombatEngine.destroyInstance()` and nulled `collisionChecker` on the very `CombatEngine` frame
  still on the call stack. Deferred Title Screen transitions (`enterGameFromTitleScreen()` and
  `openLoadGameDialog()`) now execute strictly from `DockPlugin.advance()` / `ModalPlugin.advance()`
  inside `TitleScreenState.screenPanel.advance()` — before `CombatEngine.advance()` is entered.

## 0.2.12 (Rejoin minimized/closed shared station dialog via HUD button, F6, Comm Link, or Intel)

- **Rejoin an accidentally closed shared station/partner dialog anytime (`CoopDialogSpectatorState`, `CoopLinkHud`, `CoopNetPump`):**
  closing or minimizing the live BG3-style partner dialog spectator window (`ESC` / `Свернуть`)
  now displays a clickable glowing top-center HUD banner (`«Ник» в диалоге (Станция) · [F6 / Клик — вернуться]`)
  for as long as the partner's dialog remains open, letting you return straight back into the
  live dialog text, cursor view, and option voting with one click or by pressing **`F6`**
  (even while the guest interaction blocker is active).
- **Additional rejoin entry points (`CoopPartnerCommPlugin`, `CoopSessionIntel`, `CoopSessionIntelFeed`):**
  added a **`Вернуться в диалог напарника`** (`Rejoin partner's live dialog`) option at the top
  of the Partner Comm Link dialog (clicking the partner's fleet) and on the **Coop Session** Intel page.

## 0.2.11 (Host-aware CONNECT + Load button in Lobby dock + zero test registry pollution)

- **Fixed bogus `192.168.1.50:7788` / `Тестер` registry pollution from headless unit tests:**
  `CoopInGameLauncherSession` and `CoopUiLang` now persist `Preferences` (`lastJoinHost/Port/Password`,
  `playerName`, `lang`) strictly inside a real live Starsector JVM (`Global.getSettings() != null`),
  never during headless unit tests.
- **Host-aware `CONNECT` + direct `Загрузка` (`Load Save`) button in the bottom-left Lobby dock:**
  when armed as **HOST**, the dock displays `Режим: ХОСТ (порт ...)` instead of a guest IP;
  clicking **`CONNECT`** immediately opens the Host Lobby right in the dock, and **`Загрузка`**
  opens Starsector's Save/Load screen directly in one click.

## 0.2.10 (Unified bottom-left Lobby dock + instant game start + no duplicate in-save lobby)

- **Removed redundant green `CO-OP` button below Exit on the Title Screen (`CoopTitleScreenOverlay`):**
  kept only the compact bottom-left **`CO-OP ЛОББИ`** window with clean **`Настройки`** and
  **`Выйти из лобби`** buttons for both Host and Guest alongside **`CONNECT`**, **`ГОТОВ`**, and
  **`СТАРТ СЕССИИ`** (enabled once all lobby participants are ready).
- **One-click session start straight into the game (`CoopTitleScreenBridge.enterGameFromTitleScreen`):**
  pressing **`СТАРТ СЕССИИ`** when all participants are ready immediately launches both Host and
  Guest into the campaign (Continue latest save, or New Game with the synced seed if no save exists).
- **Eliminated duplicate in-save lobby dialog (`CoopNetPump`):**
  sessions launched from the Title Screen Pre-Game Lobby now auto-ready and skip the second
  in-campaign `CoopLobbyDialog`, dropping both players directly into live gameplay.

## 0.2.9 (Remember user-selected Starsector install folder across launcher restarts)

- **Remember chosen `starsector.exe` path across restarts (`CoopInstallLayout` + `CoopLauncherApp` + `StarsectorCoopLauncher.exe`):**
  selecting a custom `starsector.exe` via **Browse .exe** now persists the install root to the
  shared `%LOCALAPPDATA%\StarsectorCoop\install-path.txt` file (plus Java `Preferences`) and both
  the Java launcher and `Starsector Coop Launcher.exe` now prioritize the user's remembered folder
  ahead of default auto-discovery (`C:\Starsector`).

## 0.2.8 (Pre-game lobby connect fix + always-open bottom-left Lobby dock with one-click CONNECT)

- **Fixed `"Host closed the lobby"` on real network connections (`CoopPreGameLobby.tickGuest`):**
  fixed a non-blocking NIO race where `tickGuest` fell through to `readLines()` on frame 1 while
  `SocketChannel.finishConnect()` was still returning `false`, throwing `NotYetConnectedException`
  and misreporting `"Host closed the lobby"` on any connection with >1 ms TCP handshake latency;
  also added a graceful 300 ms flush window on wrong-password `REJECT` so clients always receive
  the exact password error instead of a reset socket.
- **Always-open bottom-left Title Screen Lobby & Participants dock (`CoopTitleScreenOverlay`):**
  added a compact emerald-bordered `CO-OP ЛОББИ` dock pinned to the bottom-left of the Title
  Screen showing live lobby participants and Ready status, persisted last connection settings
  (`CoopTitleScreenBridge` Preferences), and a one-click **`CONNECT`** button that connects using
  previous settings and automatically opens the full Join settings modal with the exact error
  banner if connecting fails.

## 0.2.7 (Mid-battle live co-op hot-join + <700 su Fight Alongside live piloting fix)

- **Seamless mid-battle hot-join into live co-op combat (`ALLY_JOIN_REPLY` during active combat):**
  if the engaging player clicks into battle before their nearby partner answers the reinforcement
  prompt, `CoopNetPump.drainCombatInbound` now handles `ALLY_JOIN_REPLY` live inside the running
  `CombatEngineAPI`, hot-deploys the partner's mirrored ships onto Side 0 (`ship.setAlly(true)`)
  when they were not pulled in pre-battle, arms `CoopLiveCombatAuthority` immediately, and drops
  the partner straight into the ongoing battle at the helm of their flagship.
- **Close-range (`< 700 su`) `Fight Alongside` live-join fix & clean prompt dismissal:**
  partners already pulled into the battle by vanilla's `700 su` ally radius still receive the
  interactive `ALLY_JOIN_OFFER` prompt for live real-time piloting, and `allyJoinDialogs.close()`
  clears cleanly on choice so the dialog controller never re-requests the prompt.

## 0.2.6 (Native Real-Time Co-op Combat + Direct Player Trade + Pre-Game Lobby)

- **Native Real-Time Co-op Physical Combat (replaces Wingman completely):**
  implemented our own built-in authoritative real-time joint combat system under `coop.combat.live`
  (`CoopCombatNetCodec`, `CoopLiveCombatSession`, `CoopRemotePilotShipAI`,
  `CoopCombatInputCapture`, `CoopLiveCombatAuthority`, `CoopLiveCombatClient`,
  `CoopCombatBeamRenderer`). When a nearby partner chooses **«Войти в бой лично — управление
  кораблём в реальном времени»** (`JoinChoice.JOIN_LIVE_COMBAT`, including when already pulled in
  closer than `700 su` with `Fight Alongside` active), they launch directly into an isolated native
  `CombatEngineAPI` puppet arena with zero campaign side effects, pilot their own ship in real time
  at up to 60 Hz over UDP (WASD/strafe, world-space mouse aim, LMB fire, RMB shield/phase, ship
  system `F`, flux vent `V`, weapon groups `1..7` & autofire `Ctrl+1..7`, fighter recall `Z`, live
  ship switching `F8`/`[`/`]`, and synchronized `Space` pause), and see full live synchronization of
  ships, fighters, shields (`ShieldAPI`), sparse delta-compressed armor grids (`ArmorGridAPI`),
  flux/overloads/venting (`FluxTrackerAPI`), ship systems & phase cloaks (`ShipSystemAPI`), turret
  tracking & ammo (`WeaponAPI`), ballistic/energy projectiles (`COMBAT_PROJ_SPAWN`/`HIT`), guided
  missiles & mines (`COMBAT_MISSILE_STATE`), active beam rays (`CoopCombatBeamRenderer`),
  explosions, EMP arcs, and ship destruction. Automatically falls back to vanilla AI on input
  timeout or disconnect and applies post-battle outcomes cleanly via `CoopAllyLossApplier`.
- **Direct player-to-player commodity exchange & credit transfers on partner fleet click:**
  clicking a friend's mirrored fleet on the campaign map releases the engagement shield strictly
  for the targeted partner mirror (`CoopNetPump.assertMirrorEngagementShields`), identifies the
  exact partner (`CoopMirrorTags.PLAYER_MIRROR_OWNER_ID` / `CoopPartnerCampaignPlugin`), and opens
  the Partner Comm Link (`CoopPartnerCommPlugin`) with one-click access to the rebuilt native
  `CoopTradeDialogPlugin`. Initiating a trade immediately auto-opens the trade window on the
  partner's screen (`TRADE_SYNC` `OPEN`/`OFFER`/`LOCK`/`UNLOCK`/`CONFIRM`/`CANCEL`) with live
  frame-by-frame refresh (`CoopTradeSession.revision()`), lists every real commodity stack in the
  player's cargo with native icons and clamped `-50/-10/-1/+1/+10/+50/All` controls, supports
  custom credit amounts + quick `+1k/+10k/+50k/+100k` transfer buttons (both two-way swaps and
  one-way gifts), enforces two-step mutual confirmation (`Lock` -> `Confirm`) with automatic unlock
  on any edit, and atomically validates both credits and every commodity stack before settling.

## 0.2.5 (3-mode Starsector launcher + .exe installer + 3000 su tactical battles & partner comm link)
- **Baldur's Gate 3-style live dialog, trade & Comm Directory spectating, partner cursor & option voting:**
  added symmetric Host &harr; Guest live mirroring (`CoopDialogSpectatorBridge`,
  `CoopDialogSpectatorState`, `CoopDialogSpectatorPlugin`, `DIALOG_SYNC` / `DIALOG_VOTE`): whenever
  either Host or Guest opens a gameplay dialog, **Market Trade** (`CoreUITabId.CARGO`), or **Comm
  Directory** (`CommDirectoryAPI`) while both players are in the **same star system** (never across
  different systems or hyperspace), partner(s) are automatically pulled into a live spectator window
  titled top-center `Диалог игрока «Ник»` / `Dialog of "Name"`. Includes auto-scrolling to new lines
  (bars/quests), gold highlighting of numbers (days, credits, units, %) plus inline native commodity
  icons, dedicated Trade table with commodity icons/stock/prices, dedicated Comm Directory view with
  NPC portraits/posts, live OpenGL partner cursor, and clickable BG3-style option voting.
- **Native in-game green `CO-OP` button on the Title Screen, live Pre-Game Lobby & in-campaign Host/Join (`F7`):**
  added a native emerald-green `CO-OP` button directly beneath the main menu on Starsector's Title
  Screen (`CoopTitleScreenBridge`, `CoopTitleScreenOverlay`, `CoopInGameLauncherSession`) with a
  live non-blocking NIO **Pre-Game Lobby** (`CoopPreGameLobby`) right inside the same green modal:
  Host and Guest(s) set their nickname, see each other live in the roster, toggle Ready status,
  auto-sync the host's sector seed/size/star age, and launch together into the world (automatically
  releasing the lobby port on campaign transition); also accessible live inside any loaded campaign
  via `F7` (`CoopCampaignConnectDialog`, `CoopNetPump.startHostRuntime` / `startGuestRuntime` /
  `stopRuntimeSession`).
- **Phase 26 completion (guest-proximity encounter triggering + multi-guest despawn + M3 polish):**
  added `CoopGuestEncounterTrigger` on the host so guests travelling away from the host in
  hyperspace / Abyssal Hyperspace trigger native abyssal systems, free-standing abyssal lights,
  and slipstream encounters around their own fleet (replicated to all peers, sharing
  `EncounterManager` timeouts to avoid double-spawning); upgraded `CoopAbyssalDespawner` to track
  all connected guests (`updateGuestPresences`) so multi-guest players never lose an active abyssal
  system; closed `CoopLightDeferredEngagement` in-place owner/target replacement and immediate
  `retireForLight` cleanup.
- **Transparent ally battle reinforcement (up to 3,000 su):** added host-configurable
  `coop.allyJoinRange` (default `3000`, range `700..10000`) and interactive reinforcement dialog
  (`CoopAllyReinforceCoordinator`, `CoopAllyJoinDialogPlugin`) letting nearby partners join any
  battle via **Tactical Map** (live ship orders) or **AI ally**, or **Decline** (Wingman battle
  integration removed).
- **Partner Comm Link & live Trade:** clicking a partner's mirrored fleet on the campaign map now
  opens live Comm Link (`CoopPartnerCampaignPlugin`, `CoopPartnerCommPlugin`) with working
  `TRADE_SYNC` credit/cargo settlement in `CoopNetPump`.
- **Native Windows `.exe` launcher & one-click bootstrapper** (`Starsector Coop Launcher.exe`):
  single standalone GUI `.exe` (no console window) that detects/picks `starsector.exe`, requests
  UAC elevation when needed, downloads the latest GitHub release (plus optional Wingman),
  repairs/patches `vmparams`, enables mods in `enabled_mods.json`, swaps `.pending` jars, and
  opens the main launcher.
- **Minimal single-screen updater & launch utility (`coop-launcher.jar`):** simplified the external
  launcher to one clean screen (Starsector path + **Open folder**, optional **The Wingman Project**
  and **Starsector 0.98.5a-RC9 Russian translation** high-contrast checkboxes with fully automatic
  GitHub download & silent vanilla-only installation — no manual `.zip` picker required, embedded
  live **Log** panel with bug-report/log-folder/clear buttons, compact **Reinstall**, **Update**
  [disabled when up to date], and **Launch** actions, automatic startup GitHub update check with
  amber notification banner, and live **RU / EN** toggle defaulting to Russian).

## 0.2.4 (Wingman battles + phases 22/25/26/27/34 + hardening)

Release build of the expanded 0.2.3 tree. Everything below is new relative to the
released 0.2.3: global pause/fast-forward, guest bounties, tactical orders and map, multi-guest
3-4 players, ambient system-call sync, the hardened Wingman path (MethodHandles, auto-join,
UPnP), chat, trade UI, transport encryption, the CGNAT relay server, guest snapshot restore,
allied wreck recovery, the Nexerelin adapter and the Linux/macOS launcher.

## 0.2.3 (Wingman battles)

Full battle synchronisation through The Wingman Project (0.9.4-beta or later, installed and
enabled on both PCs). When `coop.wingmanBattles` is on (default), the coop host opens its
Wingman session from the campaign map and every battle the host fights is served by Wingman:
the guest connects Wingman to the host's PC once and then flies in the host's battles in real
time, with real damage to their own ships, reconciled into the shared campaign by the existing
battle-result path.

- Host: opens the Wingman session at coop session start, maps port `24816` (TCP+UDP) via
  UPnP/NAT-PMP when `coop.portMapping` is `auto`, pumps Wingman on campaign frames, learns the
  guest's Wingman name (new reliable `WINGMAN_HELLO` message), and tracks/reserves the guest's
  current mirror-fleet flagship for them (updating automatically if the flagship changes and
  clearing stale reservations on session reset) so the guest gets their own ship whenever their
  fleet deploys (Fight Alongside toggle).
- Guest: reports its Wingman name, posts a one-time hint with the configured host address and
  Wingman port, and keeps the coop battle bridge in spectator mode while inside a Wingman join
  battle (including when Wingman launches combat before `BATTLE_BEGIN` arrives over TCP, while
  preserving guest-initiated local battles against mirrored NPC fleets and Dweller encounters).
- Every Wingman call binds via sandbox-safe `java.lang.invoke.MethodHandles` (never
  `java.lang.reflect`), checks whether Wingman is enabled before loading `WingmanAPI`, logs
  failures once, and fails closed to the classic solo own-fleet model; with Wingman absent nothing
  changes at all.
- New host-policy option `coop.wingmanBattles` (Coop Options page, default on).
- Release polish: `COOP TEST` career start is now dev-mode only (`$global.isDevMode`), and
  `coop.version` / launcher update checks point consistently at the `openmans/starsector-coop`
  fork.
- **Phase 25 (Global Pause & Fast-Forward Control):** wired `coop.allowGuestPause` (default on) so
  any player can toggle global pause (Spacebar) and global fast-forward (Shift, new `FF_INTENT`
  message) immediately without a confirmation step, while keeping screen-open, combat, and reconnect
  holds intact.
- **Phase 34 (Bounties for the Guest):** host replicates active person and system bounties to guests
  via `BOUNTY_SET` (`CoopPersonBountyIntel` / `CoopSystemBountyIntel`), suppresses the guest's
  divergent `SystemBountyManager`, and settles person & system bounty payouts via `CREDITS_GRANT`
  in a pre-reconcile hook before `BATTLE_RESULT` despawns the target fleet.
- **Phase 22 (Tactical Orders for Joined Ships):** extended `BATTLE_STATUS` (5 Hz, fog-filtered)
  with ship positions, facing, CR, objectives, and map bounds; added an opt-in GL-drawn
  `CoopTacticalMapPanel` opened from **Intel → Coop Session** while a partner fights; added
  `BATTLE_ORDER` / `BATTLE_ORDER_ACK` + combat-frame inbound drain so the non-fighting owner can
  issue ENGAGE, ESCORT, DEFEND, CAPTURE, WAYPOINT, RETREAT, and CANCEL orders to their joined allied
  ships.
- **Phase 27 (Multi-Guest 3–4 Players):** lifted `coop.maxGuests` cap to `1..3` (default `1`) and
  wired `coop.allowMidSessionJoin`; added multi-peer `CoopSessionState`, multi-guest presence and
  player-mirror registries with host-side snapshot/roster relay, N-way colony income split,
  per-guest `coop.guestFleetSnapshots` saves, per-guest departure cleanup, targeted `ENGAGE_GUEST` /
  customs dispatch, and per-guest Wingman flagship reservations.
- **Reliability & Cross-Platform:** added transparent chunking (`CoopMarketSnapshotChunker`, up to
  16 MiB) for large shared storage lockers past the 1 MiB frame cap, excluded unmirrored empty NPC
  fleets from structural `NPC_FLEET_SET` churn (S4-C), and added `Coop Launcher.sh` for Linux/macOS.
- **Full Hardening, All Options Wired & Extended Features:**
  - **Wingman clean path:** forward-compatible optional `MethodHandles` hooks for `join(host, port)`,
    `disconnect()`, and `closeHost()` in `ReflectiveCoopWingmanApi` / `CoopWingmanIntegration` +
    upstream PR specification in `docs/WINGMAN_API_PR.md`.
  - **Colony administrators & conflict guard:** sandbox-safe `MethodHandles` read of `Market.admin`
    without triggering lazy mutation (`CoopColonyManagement` `A|` / `B|` lines), replicating
    `PLAYER`, `AI_CORE`, and `PERSON` admins, plus optimistic `baseContentHash` concurrent-edit
    conflict detection.
  - **Phase 26 system-call sync & multi-guest forks:** upgraded all 8 presence/ambient forks under
    `forks/` + `CoopFullFidelitySystemDriver` for multi-guest iteration (`CoopPresenceRegistry.getAllForFork`),
    added `CoopAmbientSystemSync` (`AMBIENT_CALL`) for guest-proximity abyssal encounter triggers
    and slipsurge/flare host dispatch.
  - **Recovery & Integrity:** per-peer reconnect grace windows in `CoopReconnectCoordinator`,
    host-to-guest save restoration (`CoopGuestSnapshotRestorer` + `GUEST_SNAPSHOT_RESTORE`),
    allied battle wreck recovery (`CoopAllyWreckRecovery` + `recoverableDestroyedIds`), and real
    launcher-side mod `.jar` SHA-256 digests (`CoopModJarDigester` -> `coop.launcher.modJarDigests`).
  - **Zero inert options:** wired all 5 remaining options (`coop.incomeSplit` `equal|host-banks`,
    `coop.lootSplit` `equal|pilot-keeps`, `coop.guestColonizationConsent` + `COLONY_CONSENT_REQ/RES`,
    `coop.feedVerbosity` `all|important|minimal`, and `coop.partnerColor` presets / `#RRGGBB`);
    `CoopOptionsView.INERT_KEYS` is now empty.
  - **Campaign content sync & functional test framework:** added `CoopCommissionRewardSync`
    (monthly stipend & hostile-kill commission bounties for guests), `CoopContactAuthority`
    (`CONTACT_SET` + first-come contact-mission claim arbitration), and `CoopStorySyncFramework`
    (`STORY_STATE` for Galatia `$ga*` and Sindrian Diktat `$sd*` flags + divergence detector).
  - **Extended capabilities:** direct player-to-player atomic trade UI (`CoopTradeSession` +
    `CoopTradeDialogPlugin`, `TRADE_SYNC`), in-game co-op text chat (`CoopChatService` +
    `CoopChatDialog`, `CHAT_MSG`, `coop.chatKey`), opt-in AES-256-GCM transport encryption
    (`CoopCipher`, `coop.encryption`), standalone CGNAT TCP relay (`CoopRelayProtocol` +
    `CoopRelayServer`, `coop.relayAddress`, `coop-launcher.jar --relay <port>`), and optional
    Nexerelin diplomacy/invasion sync adapter (`CoopNexerelinAdapter`, `NEX_EVENT`).
  - **Launcher `vmparams` classpath integrity guard & repair:** added `CoopVmparamsText.classpathSanity`
    and a blocking red `vmparams classpath integrity` check in `CoopInstallCheck` that catches
    third-party tuning-pack corruption (double quotes, embedded spaces, absolute drive/UNC paths,
    non-`.jar` entries, missing required stock jars such as `janino.jar`), paired with idempotent
    `CoopInstallFixer.repairClasspath` (preserving all JVM tuning flags, `-Dcoop.*` properties, and
    the main class, with one-time `vmparams.backup`).

## 0.2.2 (community port to 0.98.5a-RC9)

This is a community port of the 0.2.1 preview to **Starsector 0.98.5a-RC9** (upstream 0.2.1 targets
0.98.5a-RC5, which Fractal Softworks no longer offers for download). Back up both co-op saves and
install the same `coop-0.2.2.zip` on both PCs. If the game update reset `vmparams`, open
**Installation Details** in the co-op launcher and click **Fix** beside the classpath check.

- Game version pin moved from `0.98.5a-RC5` to `0.98.5a-RC9` (mod_info.json, handshake and hook
  version strings).
- Fork porting verified against the RC9 engine jars: all 21 forked classes keep their field
  layouts and method signatures; `Misc.hasFunctionalHeavyIndustry`, added by a 0.98.5a hotfix, is
  added to the Misc fork so RC9 engine callers cannot hit a `NoSuchMethodError`.
- The full-fidelity guest-system drive resolves the RC9 signature of `BaseLocation.advance`
  (second parameter class moved to `com.fs.starfarer.util.oOOO$new`).
- `StarfarerSettings` toggle handles and `CampaignState.fastForward` verified present in RC9 with
  the same names; fast-forward toggle mode needs no change.
- Version Checker feed points at the fork; mod version bumped to 0.2.2.

## 0.2.1 preview

This preview targets **Starsector 0.98.5a-RC5**. Back up both co-op saves and install
`coop-0.2.1.zip` on both PCs. If the game update reset `vmparams`, open **Installation Details**
in the co-op launcher and click **Fix** beside the classpath check.

- Updated nine engine forks, the fast-forward and guest-system hooks, the seasonal slipstream
  tools, and the Galatia Academy rules for RC5.
- Shared lights preserve the Juvenile Dweller's lifetime and battle type.
- Co-op campaigns use Normal mode. Loading a Survival save blocks the co-op connection.

Fresh two-player campaigns and a copied RC8 campaign pair passed the RC5 smoke test, including
fast-forward and coordinated saves. The new Sindrian storyline and support fleet interactions
still need co-op testing.

## 0.2.0 preview

Shares more of the hyperspace world. Install the same packaged preview ZIP on both PCs and back
up both saves first. Download this preview manually. The launcher continues to follow the stable
release feed.

- Host seasonal slipstreams and slipsurges are shared, with local discovery preserved. Native
  Leviathan and Calf trails share shape and fade checkpoints as they grow.
- Floating hyperspace wrecks share resolved salvage and lifetime. Guest recovery and partial
  salvage reach Host, including transmitter-trap fleet creation directed at the Guest.
- Supported temporary abyssal systems share their generated contents, survey and consumed salvage.
  Free-standing lights and Dweller encounters are shared; rewards belong to the consuming player.
- Host owns the hyperspace storm grid and native storm phases. Ability-driven clearing and boost
  controls keep their owner rules. Guest cosmetic sensor ghosts run locally.
- Light callback failures are contained, retries are bounded, and uncertain rewards cannot grant
  twice. Natural expiry no longer grows saved consumption histories. A failed seasonal cleanup no
  longer prevents NPC replication. Idle trails and timer-only storm changes avoid repeated full
  snapshots; storms retain a five-second full refresh.
- Developer MCP dependencies are updated. They remain outside the player archive.

Guest-proximity encounter generation remains unbuilt. Guest ability surges, cosmetic ghosts, star
flares and visual timing retain local behavior. Native storm/boost/mirror and ghost/trail visual
acceptance remains open; this preview does not claim those checks passed. See
[Known limitations](docs/player/LIMITATIONS.md) for supported content and replay limits.

## 0.1.5

Fixes to credit transfers, reconnects, consecutive ally battles, and the launcher.

**Credits and reconnecting**

- A credit transfer is marked delivered only after the recipient's balance is updated. A refused
  balance update leaves the gift eligible for delivery when the connection resumes.
- An undelivered gift is refunded to the campaign it came from. Loading another save no longer
  puts the old campaign's refund into that save's balance.
- A gift rejected by a full outgoing message queue now returns the sender's credits.
- A late reconnect reply from a replaced connection can no longer resume the wrong connection.

**Battles**

- Moving straight from one ally battle into another preserves the second battle's starting roster.
  Each battle's damage and ship losses are reported in order.

**Launcher**

- The host's connection check keeps its router mapping open and renews it while the launcher waits
  for the guest. Repeated guest checks can reach it. The mapping is released before the game starts.
- Launching again from the same open launcher preserves preferences changed in-game, including
  **Hide the link HUD** and **Event feed detail**.
- **Start over inside the host's campaign** is cleared after a successful launch, so the next launch
  requires fresh consent.

Automated checks: 3,791 tests passed, one skipped. The two-player check is complete.

## 0.1.4

Your partner's fleet can now fight beside you as an AI ally. The toggle is called Fight Alongside
and sits on your ability bar.

**Battles**

- Your fleet can fight in your partner's battles as an AI ally. A toggle ability on your ability
  bar controls it, one per fleet, off by default and saved with the campaign. Turn it on and your
  partner's encounters may pull your fleet in, exactly as a friendly patrol is pulled in. Your
  partner has no say in it either way.
- It joins only a fight against a side your fleet is already hostile to. That is the vanilla rule
  for allies: attacking a neutral trader with your partner parked on top of it is still a solo
  fight, and nothing goes wrong, nothing is listed in the dialog.
- Losses are real. Ships destroyed in your partner's battle are removed from your fleet, and the
  hull and CR the fight left your survivors at are written onto your real ships. You get one line
  naming what was lost. Destroyed is destroyed: vanilla offers no recovery dialog for allied
  wrecks and neither does this.
- No spoils are split. The player who pilots the fight keeps the XP, the salvage, the credits and
  the ship recoveries, as vanilla does for a battle fought with allies.
- Your officers go with your ships. The fleet snapshot now carries each ship's officer and your
  own fleet-wide skills, so the ally fights near the strength it has on your screen.
- You get a line on the HUD when your fleet is pulled into a fight, naming your partner and what
  they are fighting, and a second line with the result when the battle ends.

## 0.1.3

Fixes from the first two-player Internet session on 0.1.2 (68 minutes, nine link drops from
minimized windows, no gameplay fault seen), plus documentation work. No gameplay changes.

**Reconnecting**

- A link drop inside the reconnect window no longer tears down the guest's world. NPC mirror
  fleets and the mirrored pirate and Pather bases stay in place while the countdown runs, and the
  host's full rebroadcast on resume corrects whatever changed during the stall. Before, every resume
  ended all six hidden bases and rebuilt them under new market ids and re-created every mirror.
  Teardown still happens once when the window expires or the partner leaves.
- `Wait 5 more minutes` stops at 30 minutes remaining. Presses past that do nothing and the
  countdown stays put. One guest pressed it 53 times in 16 seconds and held a window of over four
  hours.
- When the partner has said it is leaving, the socket reset that follows is one info line in the
  log instead of a warning with a stack trace.

**Log markers**

- The day in a marker line was a 39-digit number on both sides, because the engine answers the largest float
  for a zero timestamp. It is now the cycle times 360 plus the day into the cycle, hours as a fraction.
- Characters above ASCII in a marker note are written as `\uXXXX` escapes, so both logs hold the
  same bytes whatever code page each Windows uses.

**Launcher**

- Settings has an **Agent bridge** checkbox in the Developer group. Off for normal play. Ticked, the game
  starts with the 127.0.0.1 socket the developer tooling talks to, on port 7801 for a host launch and
  7802 for a guest launch unless the port field beside it says otherwise. The typed port survives
  unticking the box.
- A check in the Installation window whose detail runs past one line now wraps inside its own row.
  Each row was measured before the window had a width, so it was given one line of room and drew the
  rest of its text over the rows above and below it, hiding their dots and names. The stale
  `-Dcoop.*` warning, which lists every flag it found on the java line, did this on every install
  that had one.
- Loading a save that has never been in a co-op session while the invite names a campaign now
  shows the wrong-save notice at load, naming the save to load. Before, that case waited for
  the seed lock's refusal on connect.
- The wrong-version notice, the wrong-save notices and the Installation window's game-version row now point at the Developer tab of the Settings window. They said "Advanced", a card the launcher has not had since the Settings window replaced it.

**Developer tooling**

- New read-only bridge verb `hirable`: the markets that currently hold officers or administrators for
  hire, nearest the player fleet first, with each person's name, level and personality.

**Documentation**

- `docs/player/LIMITATIONS.md` and `docs/player/CONNECT.md` explain the minimized-window stall:
  the other side sees the link drop after 15 seconds and the session resumes on its own when the
  window is restored.
- `docs/CONNECTIVITY.md` is retired; `docs/player/CONNECT.md` is the one networking guide.
  `docs/COOP_MP_DESIGN.md` describes the code as built. `docs/CODEBASE_MAP.md` is new: packages,
  the per-frame pump order, the wire contract and the in-game traps, for developers and AI workers.

## 0.1.2

A hotkey that stamps a marker into both players' logs, for the first sessions played over the
Internet. No gameplay changes.

**Log markers**

- Press F11 in the campaign when something looks wrong. The mod writes one line into your log and
  the same line into your partner's, carrying a marker number, the campaign day, the system you are
  in and the sync sequence number. Search either file for `COOP-MARK` afterwards and every marker
  from both players is there, in the same words on both sides.
- On the open map the key also opens a note box. What you type goes under the same marker number
  in both logs. In combat, inside a market or in any other dialog there is no box; the marker still
  lands, so say the number out loud or write it down.
- Both players see it on the link readout for five seconds: `marked host#3: the note` on the one
  who pressed it, `partner marked host#3: the note` on the other.
- The key is the **Log marker key** field in the launcher's Settings window, an LWJGL key name such
  as `F11` or `F10`. An unknown name is logged and falls back to F11. `REPORTING.md` describes what
  to do with the markers.

**Documentation**

- The README was rewritten around what the mod does today, and three internal notes files were
  folded into the runtime-limitations section of the plan.

## 0.1.1

Shared storage, shared submarkets and player-to-player credits, plus everything five two-player test
sessions turned up in 0.1.0. The last of those sessions ran with the second player on the far side of
an Internet tunnel instead of on the same LAN.

**Shared storage and submarkets**

- Storage is shared at every market that has a locker. Either player's 5000-credit unlock opens it
  for both, and a ship one of you parks comes out for the other with its refit, weapon groups, hull
  damage and modules. Each game still bills its own monthly storage fee against the contents.
- The black market and the military submarket are shared on the same terms as the open market: the
  host's shelf, refreshed each time either of you docks. What a trade causes stays local, so
  smuggling suspicion, scan odds, blueprints learned from a sale and price impact are still each
  game's own.
- A commission held by the host lets the guest buy that faction's commission-gated military items.
  The salary and the commission's own bounties stay with the host, and the guest can no longer sign
  or resign a commission.
- Pirate and Luddic Path bases share their shop between the two games. Each game still names the
  base and places its orbit itself, and a base carries no storage locker.
- Ship listings now carry weapon groups, current hull damage, the variant's display name and module
  loadouts, so a refitted ship survives the round trip in either direction.

**Credits**

- A Send credits row on the Coop Options page moves money between players: type the amount, press
  Send, confirm. It leaves your account on send and lands once on the other side, and a transfer made
  while the link is down goes through on the resume.

**A dropped link no longer eats what you were doing**

- 0.1.0 lost any message that was still on its way when the connection died. Three were confirmed
  lost in testing: a market purchase, a 3,000 credit transfer and a 50 supply storage deposit. In
  each case the goods or the money left one side and never arrived on the other. Reliable messages
  are now acknowledged, kept until the acknowledgement comes back, and resent after the reconnect.
  They land exactly once.
- A transfer that can never be delivered, because the other game is gone for good, is put back in
  your account when the session ends, with a line in the message feed.
- A resent message could arrive one millisecond before the reconnect finished and be thrown away for
  arriving too early, and nothing retried it. Messages from a connection that has not proved itself
  yet are held and delivered behind the resume.

**Encounters and NPC fleets**

- A fleet that caught the guest with its transponder off always offered a free **Leave**. The engine
  treats a fleet as hostile to a transponder-off player only once it has identified them, and a
  mirrored fleet carries none of that memory, so the encounter was never forced. It is now.
- Mirrored fleets could show every ship at 0% combat readiness in the guest's encounter dialog. The
  roster was rebuilt without a crew, and the dialog holds the game paused, so the crew never arrived
  while the dialog was open. Rosters are crewed on the same frame now. The host also fills in a
  fleet's real loadout and d-mods before sending it to a guest standing close enough to read them.
- Jump points in a system neither player had visited sat at a different angle in each game, in one
  case 30,000 units apart. A guest jumping in landed beside its own copy of the exit and then watched
  it move away. The host now corrects every system's jump points in the background at one system a
  second, 233 systems and 460 jump points in about four minutes, and an arrival stays put.
- Planets and jump points are kept in step in the guest's system too, not just the host's.
- Ship hulls a trade fleet is carrying as cargo draw as mothballed instead of as warships at 0%.
- Nothing engages a player whose game is paused.
- NPC tooltips stopped driving the traffic. One fleet's action line changing from "returning to X" to
  "delivering Y" re-sent all 33 fleets in the sector, once a second for minutes at a time, at roughly
  20 KB a send. Action text and ship health now ride a 10 second floor, and only fleets in a system
  one of you is standing in force an immediate send.

**Colonies, gates and the bar**

- A gate one of you scans now shows up in the other's Gates intel tab. It was marked scanned and
  counted, but the part of the vanilla rule that the tab actually reads was never run.
- Both players could accept the same bar mission. First-come claiming was built but nothing at the
  bar ever called it. The loser now reads `<partner> already took that offer.` and keeps no orphan
  mission in their intel.
- A colony edit that failed to apply rolled the other player's edit back with it.
- The guest no longer carries a Hostile Activity meter for a shared colony, which only the host's
  economy drives, and the Galatia Academy story chain is off on the guest rather than half working.
- A guest sitting alone in a system no longer has ambient fleets spawned on top of it.

**Markets**

- Commodity stacks on the guest sat a unit below the host's on every stack the economy was decaying
  toward its limit. The guest's own market plugin ran its restock pass after the mod had applied the
  host's numbers and shaved a unit off each over-limit stack on every dock. Its timers are reset
  after each sync now.
- A ship in shared storage was torn down and rebuilt every time the locker was opened, because the
  two games list a ship's weapon groups in different order and the comparison read the order. It
  compares a sorted form now, so the ship keeps its identity.

**Saving and quitting**

- The coordinated save gave up after 30 seconds if the other player had a screen open, left the two
  saves out of step and told nobody. It now waits up to ten minutes and says on the host's message
  feed whether it caught up.
- Quitting to the menu or closing the game tells the other player at once. They used to wait out the
  full 60 second reconnect countdown for someone who had left on purpose.
- Load a save from the wrong campaign and the refusal now names the save that does match, and points
  at the launcher checkbox rather than at a command line switch.
- The credit transfer is one amount field and a Send button instead of a row of stepper buttons.

**Launcher**

- Compact Host/Join setup keeps the Launch bar in place. Campaign, connection, installation and
  settings details open separately; Logs is a movable window that can stay open during play.
- Full-size Copy/Paste actions, stable progress labels, keyboard-accessible controls and explicit
  connection results replace the small inline actions. Changed invitations prompt a fresh copy;
  stale connection results are discarded when the role or endpoint changes.
- Outline icons and aligned header, connection status and Launch action match the UI prototype.
  The pencil beside Copy invite opens connection settings without adding another row.

**Under the hood**

- Round trip times measured across a battle are discarded. A guest sitting in the combat screen is
  not answering the campaign pump, so the host measured 43 seconds of round trip, warned about a
  degraded connection after every fight the guest had, and widened the distance at which it hands a
  chasing fleet over to the guest from about 100 units to nearly 4,000.
- A diagnostic probe on your own fleet, silent unless diagnostics are switched on, records every drop
  in combat readiness, hull or supplies alongside the engine event that caused it. It is what
  identified the storm limitation below.
- A battle result can no longer name a player's own fleet.

**Known limitations**

The full list is in `docs/player/LIMITATIONS.md` and has not changed since 0.1.0, but one entry is
worth stating plainly because it looks exactly like a bug. Hyperspace storms are rolled separately in
each game. A storm cell that hits your fleet does not exist on your partner's screen, so they watch
your combat readiness fall with nothing on their map to explain it, and the same the other way round.
In one test run the guest lost 12%, 20% and 33% combat readiness to three storm hits over four days
of hyperspace travel, then repaired back to 70% over the next three weeks; the host saw none of it.
The damage is real, and it is only ever done to the fleet standing in the cell.

## 0.1.0, first release

Two-player co-operative Starsector. One shared sector, one campaign clock, two fleets.

**Playing together**

- One sector generated from a shared seed. Both players start in it and stay in it.
- One campaign clock. Time passes for both of you or neither; a menu, a dialog or a battle on either
  side pauses the other, and the status line names who is holding it.
- Fast-forward is shared. Both clocks speed up together.
- A status line in the corner of the campaign screen: role, session state, who is pausing, round
  trip, packet loss and which transport your fleet positions are travelling over.
- A "Coop Session" page in the intel screen with link history, what your partner measures, and a log
  of everything that has gone wrong this session.
- A "Coop Stats" page tallying the campaign: battles, travel, trade, colonies and every ship lost,
  per player and as a team.
- A "Coop Options" page. The host sets the session's rules there and they travel with the campaign's
  save and sync to the guest; each player sets their own preferences separately.
- Every setting also lives in a file: `saves\common\coop_options.json.data` for yours, which the
  options page writes for you, and a shipped `data\config\coop_options.json` listing every key, its
  default and when a change takes effect. The `.data` suffix is the engine's; the contents are
  plain JSON.
- The host can let the world keep running while the guest reads its map, cargo or refit screen.
  Interaction dialogs, the menu and combat still pause both games.

**The world**

- Your partner's fleet moves on your map, with its real ships, cargo, sensor profile and abilities.
- Patrols, traders, pirates and bounty fleets are simulated once and mirrored, so you both see the
  same fleets doing the same things, including the ones chasing your partner.
- Markets, shop stock, officer pools and bar offers are shared. Docking refreshes what you see.
- Salvage, surveys and exploration are shared: one of you loots the wreck, both of you see it gone.
- Faction reputation is shared. Your partner's smuggling shows up on your standing.

**Colonies**

- One player faction, two governors. Both of you can found colonies, build industries, run the
  construction queue and use colony storage, on the same colonies.
- Monthly income is split evenly.
- Raids and bombardments work in both directions, and an incoming expedition raises a warning with a
  countdown on both screens.

**Combat**

- Each player pilots their own battles. The other is held paused and gets a banner when the fight
  starts and ends.
- Battle results are reconciled into the shared world: losses, salvage, reputation, bounties.

**Connecting**

- The host is the only side that has to be reachable. The game asks the router to open the port over
  UPnP or NAT-PMP at startup and tells you in the log what happened.
- Optional lobby password. It stops strangers from joining an open port; it does not encrypt the
  session.
- A dropped link is held for 60 seconds with a countdown on both screens. The session picks up where
  it left off when the connection returns, including when the other player had to restart the game
  and reload their co-op save.
- A lobby in front of every session. Both games load with the world paused, the guest's five join
  steps are on screen as they pass, and the clock starts when the host presses Start and a three
  second countdown runs out.
- A refused or ended session gets a dialog naming the cause and what to do about it, with a code
  (`COOP-SEED`, `COOP-MODS`, `COOP-SESSION`) that also lands in both logs.
- A "connection doctor" block in the log answers "why can't we connect" in one screen, on both sides.

**Starting the game**

- `Coop Launcher.cmd` in the mod folder: a dark-themed window with the settings in it, so nobody has
  to learn a `-D` property to play. It runs on the JRE that ships with the game, writes
  `saves\common\coop_options.json.data`, and starts the game; the vanilla launcher still comes up and
  you still press Play there. Windows only in this release. Its Advanced card, folded shut by default,
  exposes the developer flags (diagnostics, datagram wiretap, frame profiler, the full-fidelity
  guest-system and shared fast-forward and clock-reconciler switches, and the guest's one-shot
  start-over-in-the-host's-campaign override) as checkboxes instead of `-D` properties.
- An invite line, `coop://host:port/?seed=...&pw=...&size=...&age=...`. The host presses Copy invite,
  the guest presses Paste invite and has the address, the port, the password, the seed, the sector
  size and the star age filled in at once. The password is generated for the host rather than left
  empty.
- The launcher names the save to load. A Starsector save folder is named after the character, and
  the game's load screen lists it by character and date; neither says which co-op campaign it
  belongs to, so two campaigns meant guessing. The host now picks the campaign from a drop-down that
  lists each of their co-op campaigns as its newest save, the invite carries the pick, and both
  players get one line under the card: `Load the save "Kaz Alba", level 12, saved 2026-05-28 18:16
  (folder save_Kaz_...)`, or that this session is a new campaign and neither of you loads anything.
  Picking a save greys the seed, sector size and star age, which only do anything for a new game. A
  save folder the game has already pruned is never named.
- If you load the wrong save anyway, the mod says so in-game and names the right one: character,
  level, in-game date and folder. It is a warning you close, not a refusal; the seed check at connect
  still has the last word.
- Check my connection on the host runs the port mapping and the connection doctor before the game is
  loaded and puts the result on screen. It then holds the port so the guest's Test connection can
  measure TCP, UDP and round trip against it.
- An install check that names what is wrong: the missing classpath entry, an unticked mod, a mixed-up
  pair of jars, an unreadable settings file, and a leftover `-Dcoop.*` in `vmparams` that would
  silently outrank everything you set in the launcher.
- A **Fix** button on the two rows the launcher can put right itself. It adds
  `..\mods\coop\jars\coop-forks.jar;` to the front of the classpath in `vmparams`, keeping a copy of
  the old file as `vmparams.backup` and changing nothing else on the line, and it adds `coop` to
  `mods\enabled_mods.json` without touching the other mods in the list. A Starsector update wipes the
  classpath entry out again; the row goes red and the same button puts it back. If the game lives
  under `Program Files`, where Windows refuses the write, the launcher offers to restart itself as
  administrator. The by-hand instructions stay in `INSTALL.md` for the installs that refuse both, and
  a leftover `-Dcoop.*` is never deleted for you.
- The mod checks the Starsector it is running on against the one it was built for, and refuses to
  start a session on any other version with the code `COOP-GAME`. Parts of the mod are compiled
  against the game's own classes, so this is the failure that produced the strangest bug reports.
  The launcher shows it as a `Game version` row, read out of `starsector.log`, before you press
  LAUNCH. Testers can turn the refusal off with **Allow game version mismatch** under Advanced.
- Save a bug report: one zip on your Desktop with both game logs, the launcher log, your settings,
  your `vmparams`, your mod list, your newest save and a summary carrying the last `[COOP-DOCTOR]`
  line. The password is blanked out of everything in it. Both players press it; `REPORTING.md` says
  what to do with the two files.
- An update check at start, one request to GitHub's releases API, shown as a row in the install
  check. LazyWizard's Version Checker is supported too, through a `coop.version` file. Both matter
  more here than in a single-player mod: the handshake compares the commit baked into the jar, so a
  stale download on one side refuses the session.
- The release is one packaged artifact. `scripts\package-release.ps1` builds the zip and refuses to
  make one from an uncommitted tree, mismatched version strings, or jars built at another commit, so
  the download both players install is the same download.

**Saving**

- Co-ordinated saves on both machines. The guest rejoins by loading its co-op save.

**Fixed before release**

Found in the two-player test run on 2026-09-03 and in the launcher work that followed, and fixed the
same day.

- A player who had to restart the game was refused for the whole 60 second wait. Reloading the co-op
  save now ends the wait the moment it connects, and "wait longer" no longer pushes it further away.
- The lobby kept the row of the player who had just come back, so it listed three players and
  offered to start without the one sitting there ready.
- The reconnect countdown counted up from the drop instead of down to the deadline.
- A guest whose sector did not match was reported as a lost connection, and the host waited 60
  seconds for a guest it had already refused. Both sides now say `COOP-SEED` straight away.
- The lobby, connecting and reconnect screens rebuilt themselves once a second, which read on screen
  as a flashing panel.
- A seed longer than the game can store crashed it on the New Game screen. An unusable seed is now
  ignored with a log line, and the launch scripts refuse it before writing it into `vmparams`.
- Two of the refusal dialogs handed the host the instructions meant for the player at the other end.
- The seed, the sector size and the star age could only be given as `-D` properties, which left the
  launcher no way to set them. All three now read from `saves\common\coop_options.json.data` as well.
- The guest's New Game banner said the seed and world settings come from the host. They do not: the
  guest generates its own sector and the seed lock verifies it afterwards. It now says the seed comes
  from the invite.
- The mod's description in Starsector's own mod list was reworded.

**Fixed in the pre-release audit**

A full read of the code, the scripts and the documents on 2026-09-03 and 2026-09-04, before the
release build. 107 confirmed defects, fixed across twelve passes. The ones a player would have met:

- The launcher replayed the whole game log from the top whenever the game wrote a byte it could not
  decode, which spun a core and eventually truncated the live log during a rollover. It also kept
  holding the co-op port after a connection check that finished late, so the game it then started
  could not bind it.
- A colony upgrade the guest cancelled came back on the next sync, and an industry the mirror had
  already finished could be reported as a downgrade. Colony state is now compared as content, per
  industry, and a failure in one industry no longer starves the ones behind it.
- Two players could edit the same colony from the command tab at once and one player's edit was
  dropped without a refund. The colony editor is now claimed by whoever opens it.
- A second hostile act in the same raid was dropped, so part of a raid's outcome never reached the
  other player.
- A battle result built from a roster the engine would not fully read could report a live fleet as
  destroyed. An unreadable roster is now omitted from the result instead.
- Ship repair state was paired to the wrong ships whenever a fleet was merely reordered.
- A guest that pressed "Cancel countdown" during a start-anyway countdown was ignored; the session
  started anyway.
- Mirror fleets stopped for a customs stop stayed eligible to be pulled into someone else's battle
  for the rest of their lives.
- A port already mapped by another device on the network was evicted on every renewal. The mod now
  asks who owns it and says to pick another port.
- A guest that lost its save could be told the campaign was already in flight because a failed seed
  lock had written the campaign id anyway.
- A build from a modified checkout was stamped with the last commit's hash, so two players could
  shake hands on different code. It reports `<hash>-dirty` now.

Development tooling gained the agent bridge verbs the smoke checks were missing: `cargo` (supplies,
fuel, crew, capacity, overload) and `addship`, and the bridge accepts four clients at once instead of
one. None of it runs unless the bridge is switched on.

**Known limits.** Both players need identical Starsector versions and identical mod lists, and one
line of `vmparams` changed on both PCs, which the launcher's Fix button does for you. Traffic is
plaintext. One guest. Both players piloting in the same battle is not in this release.
`docs/player/LIMITATIONS.md` has the full list of where two co-op campaigns differ from one solo
campaign.

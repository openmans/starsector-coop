# Делегирование по ролям (Hermes)

При вызове `delegate_task` загружайте профильный скилл и ограничивайте область правок:
- Сеть, протокол (`CoopMessages`, `CoopNetPump`, `CoopNetService`, `coop_options.json`, `CoopOptionsRegistry`) → `coop-net-core`
- Кампания, бои, флот, UI, ввод, `src/launcher`, скрипты запуска → `coop-gameplay-ui`
- `forks/`, `coop/{rng,presence,ambient,storm}` → `coop-forks`
- Тесты, аудит песочницы/мёртвого кода, MCP/логи → `coop-tester`

Не запускайте параллельно двух субагентов на `CoopNetPump.java` или `CoopMessages.java` — сначала доменные правки (`coop-gameplay-ui` / `coop-forks`), затем проводка (`coop-net-core`), затем проверка (`coop-tester`).

Все агенты наследуют общие правила песочницы (`coop-net-core` / `coop-gameplay-ui`): `java.nio` неблокирующий, запрет Thread / `java.io.*` / `java.nio.file.Files` / `java.lang.reflect.*`, `MethodHandles` для доступа к движку, sandbox-тесты зелёные.

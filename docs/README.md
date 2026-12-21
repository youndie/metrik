# docs — документация metrik

Документация живёт внутри репозитория продукта и разложена по слоям: от «что и зачем» к «как это
устроено на проводе» и «как это эксплуатируется».

```
[ Feature (что и зачем + BDD) ]
            │
            ▼
[ API / протокол (контракт на проводе) ]
            │
            ▼
[ Service (кто владеет, как деплоится) ]
```

| Слой | Папка | Отвечает на вопрос |
|---|---|---|
| Research | `research/` | почему архитектура именно такая; что проверено, что гипотеза |
| Feature | `features/` | что делает система и зачем, BDD-сценарии = критерии приёмки |
| API | `api/` | контракты: провод агент→сервер и HTTP дашборда |
| Service | `services/` | зона ответственности, конфиг, деплой, грабли |

## Оговорка про статус

Инвариант docs-подхода — «`main` описывает то, что есть». Код по всем вехам написан, поэтому
документы переведены в `status: active`, а места, где реализация разошлась с замыслом, переписаны
по коду (закрытые API Ktor, отсутствие колонки `partial`, кодирование статуса). Если правите
утверждение — перепроверяйте источник, а не соседний документ.

## Документы

**Research**
- [research-architecture](research/research-architecture.md) — проверенные факты, решения, риски.
  **Точка входа для любого, кто берётся за задачу.**
- [research-mcp-and-cli](research/research-mcp-and-cli.md) — доступ агентов по MCP и клиент для
  терминала: чем обоснованы, что проверено спайком, как устроены графики символами

**Features**
- [feature-request-metrics](features/feature-request-metrics.md) — метрики HTTP-запросов
- [feature-system-metrics](features/feature-system-metrics.md) — heap/CPU/треды без JMX
- [feature-alerting](features/feature-alerting.md) — алерты в Telegram

**API**
- [protocol-ingest](api/protocol-ingest.md) — UDP-протокол агент → сервер, v1
- [endpoint-query](api/endpoint-query.md) — HTTP API дашборда
- [mcp-tools](api/mcp-tools.md) — инструменты MCP: те же данные для агентов и клиента в терминале

**Services**
- [metrik-agent](services/metrik-agent.md) — KMP Ktor-плагин
- [metrik-server](services/metrik-server.md) — Kotlin/Native + SQLite
- [metrik-web](services/metrik-web.md) — Compose Wasm дашборд
- [metrik-cli](services/metrik-cli.md) — клиент для терминала

**Бэклог** — [../BACKLOG.md](../BACKLOG.md), задачи `M-NN` по вехам M0…M10.

## Мутационное тестирование

`server`, `shared` и `agent` применяют конвенцию sborka `io.github.youndie.sborka.mutation`. Она
подключает [kaputt](https://github.com/youndie/kaputt) и держит его версию. Пока `mutationTest` не
назван в командной строке, ничего не инструментируется. Когда назван, мутанты получают только строки,
изменённые с `origin/main`, и каждый мутант гоняет только достающие до него тесты:

```bash
./gradlew :server:mutationTest -Pmutation.targets=jvm                          # строки, изменённые с origin/main
./gradlew :server:mutationTest -Pmutation.targets=jvm -Pmutation.since=<sha>~1 # повтор фикса
```

Выжившие первого прогона — в M-136 ([BACKLOG.md](../BACKLOG.md)).

## Соглашения

- `id` в frontmatter = имя файла.
- **Главный потребитель — Claude Code.** Каждый документ даёт якоря кода: путь к файлу, а не
  пересказ его содержимого. Путь остаётся верным, копия протухает.
- Числа, статусы и тексты ошибок в BDD — только проверенные по коду; пока кода нет, они помечены
  как целевые.
- Гипотезы называются гипотезами (см. раздел про Kotlin/Native в feature-system-metrics) —
  документ, который не отличает проверенное от предполагаемого, вреднее отсутствия документа.
- Язык — русский; идентификаторы, URL, заголовки HTTP — как в коде.

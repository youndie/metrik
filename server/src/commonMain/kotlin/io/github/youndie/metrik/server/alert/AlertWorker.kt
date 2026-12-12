package io.github.youndie.metrik.server.alert

import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.impl.extensions.asInt
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLongOrNull
import io.github.smyrgeorge.sqlx4k.sqlite.ISQLite
import io.github.youndie.metrik.api.AlertDelivery
import io.github.youndie.metrik.api.AlertView
import io.github.youndie.metrik.server.query.AdminService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

const val ALERT_STATE_OK = "OK"
const val ALERT_STATE_FIRING = "FIRING"

private const val MINUTE_MS = 60_000L

/**
 * Машина состояний алертов.
 *
 * Нотификация уходит **на переходе**, а не на каждой проверке, и на выход из FIRING нужен
 * гистерезис: без него шумный порог даёт флаппинг, после которого алерты перестают читать.
 * Пока инцидент длится, напоминание не чаще cooldown.
 */
@Suppress(
    "ktlint:kapkan:wall-clock",
    "`nowMs` и есть порт: часы входят одним умолчанием, тесты подставляют свои",
)
@OptIn(ExperimentalTime::class)
class AlertWorker(
    private val db: ISQLite,
    private val admin: AdminService,
    private val notifier: AlertNotifier,
    private val evaluator: AlertEvaluator = AlertEvaluator(db, admin),
    private val cooldownMs: Long = 30 * MINUTE_MS,
    private val intervalMs: Long = MINUTE_MS,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private var job: Job? = null

    /** Как настроена доставка — тем, кто её показывает (M-132). */
    fun delivery(): AlertDelivery = AlertDelivery(channel = notifier.channel, cooldownMinutes = cooldownMs / MINUTE_MS)

    @Suppress(
        "ktlint:kapkan:swallowed-failure",
        "вычисление правила не должно останавливать цикл тревог",
    )
    fun start(scope: CoroutineScope) {
        job =
            scope.launch(Dispatchers.Default) {
                while (currentlyActive()) {
                    try {
                        tick()
                    } catch (cause: CancellationException) {
                        throw cause
                    } catch (_: Throwable) {
                        // Воркер алертов, падающий от одной ошибки, хуже отсутствующего.
                    }
                    delay(intervalMs)
                }
            }
    }

    /**
     * Останавливает цикл и ЖДЁТ проход, который уже идёт. `cancel()` без `join` возвращался, пока
     * проход ещё был в запросе к базе, и тот доезжал до стадии, закрывающей пул.
     */
    suspend fun stop() {
        val running = job
        job = null
        running?.cancelAndJoin()
    }

    suspend fun tick() {
        val now = nowMs()

        db
            .fetchAll("SELECT id, name FROM services")
            .getOrThrow()
            .rows
            .forEach { row ->
                val serviceId = row.get("id").asLong()
                val serviceName = row.get("name").asString()
                val rules = admin.rules(serviceId).associateBy { it.ruleId }

                evaluator.evaluate(serviceId, now).forEach { verdict ->
                    val windows = rules[verdict.ruleId]?.windows ?: 1
                    applyVerdict(serviceId, serviceName, verdict, windows, now)
                }
            }
    }

    private suspend fun applyVerdict(
        serviceId: Long,
        serviceName: String,
        verdict: RuleVerdict,
        windows: Int,
        now: Long,
    ) {
        val state = loadState(serviceId, verdict.ruleId, now)

        val breaches = if (verdict.breached) state.breaches + 1 else 0
        val recoveries = if (verdict.breached) 0 else state.recoveries + 1

        var newState = state.state
        var since = state.since
        var lastNotified = state.lastNotifiedAt

        if (state.state == ALERT_STATE_OK && verdict.breached && breaches >= windows) {
            newState = ALERT_STATE_FIRING
            since = now
            lastNotified = now
            notify(serviceId, serviceName, verdict, firing = true, since = now)
        } else if (state.state == ALERT_STATE_FIRING && !verdict.breached && recoveries >= windows) {
            newState = ALERT_STATE_OK
            since = now
            lastNotified = now
            notify(serviceId, serviceName, verdict, firing = false, since = state.since)
        } else if (state.state == ALERT_STATE_FIRING && verdict.breached) {
            val previous = state.lastNotifiedAt
            if (previous == null || now - previous >= cooldownMs) {
                lastNotified = now
                notify(serviceId, serviceName, verdict, firing = true, since = state.since)
            }
        }

        saveState(serviceId, verdict.ruleId, newState, since, lastNotified, breaches, recoveries)
    }

    @Suppress(
        "ktlint:kapkan:swallowed-failure",
        "вычисление правила не должно останавливать цикл тревог",
    )
    private suspend fun notify(
        serviceId: Long,
        serviceName: String,
        verdict: RuleVerdict,
        firing: Boolean,
        since: Long,
    ) {
        val text =
            if (firing) {
                "🔴 $serviceName — ${verdict.ruleId}: ${verdict.detail}"
            } else {
                val minutes = (nowMs() - since) / MINUTE_MS
                "🟢 $serviceName — ${verdict.ruleId} recovered (lasted $minutes min)"
            }

        val _ =
            db
                .execute(
                    Statement
                        .create(
                            """
                            INSERT INTO alert_history (service_id, rule_id, state, at, detail)
                            VALUES (:id, :rule, :state, :at, :detail)
                            """.trimIndent(),
                        ).bind("id", serviceId)
                        .bind("rule", verdict.ruleId)
                        .bind("state", if (firing) ALERT_STATE_FIRING else ALERT_STATE_OK)
                        .bind("at", nowMs())
                        .bind("detail", verdict.detail),
                ).getOrThrow()

        val rule = admin.rules(serviceId).firstOrNull { it.ruleId == verdict.ruleId }

        // Заглушение глушит только доставку. Состояние, история и подсветка в UI остаются:
        // «заглушил» — это «не буди меня», а не «считай, что всё хорошо».
        if (rule?.mutedUntil != null) return

        // Ошибка доставки не должна ни ронять воркер, ни терять состояние: следующая проверка
        // попробует снова. Отмена — не ошибка доставки: `runCatching` глотал её здесь, и внешний
        // цикл, который её как раз перебрасывает, до неё не доходил.
        try {
            notifier.notify(text, rule?.telegramChatId)
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Throwable) {
            // Следующая проверка попробует снова.
        }
    }

    private suspend fun loadState(
        serviceId: Long,
        ruleId: String,
        now: Long,
    ): StoredState {
        val row =
            db
                .fetchAll(
                    Statement
                        .create(
                            """
                            SELECT state, since, last_notified_at, breaches, recoveries
                            FROM alert_states WHERE service_id = :id AND rule_id = :rule
                            """.trimIndent(),
                        ).bind("id", serviceId)
                        .bind("rule", ruleId),
                ).getOrThrow()
                .rows
                .firstOrNull()
                ?: return StoredState(ALERT_STATE_OK, now, null, 0, 0)

        return StoredState(
            state = row.get("state").asString(),
            since = row.get("since").asLong(),
            lastNotifiedAt = row.get("last_notified_at").asLongOrNull(),
            breaches = row.get("breaches").asInt(),
            recoveries = row.get("recoveries").asInt(),
        )
    }

    private suspend fun saveState(
        serviceId: Long,
        ruleId: String,
        state: String,
        since: Long,
        lastNotifiedAt: Long?,
        breaches: Int,
        recoveries: Int,
    ) {
        val _ =
            db
                .execute(
                    Statement
                        .create(
                            """
                            INSERT INTO alert_states (service_id, rule_id, state, since, last_notified_at, breaches, recoveries)
                            VALUES (:id, :rule, :state, :since, :notified, :breaches, :recoveries)
                            ON CONFLICT(service_id, rule_id) DO UPDATE SET
                                state = excluded.state,
                                since = excluded.since,
                                last_notified_at = excluded.last_notified_at,
                                breaches = excluded.breaches,
                                recoveries = excluded.recoveries
                            """.trimIndent(),
                        ).bind("id", serviceId)
                        .bind("rule", ruleId)
                        .bind("state", state)
                        .bind("since", since)
                        .bind("notified", lastNotifiedAt)
                        .bind("breaches", breaches)
                        .bind("recoveries", recoveries),
                ).getOrThrow()
    }

    /**
     * Отправляет тестовое уведомление тем же путём, что и настоящие.
     *
     * @return false, если нотификатор не настроен или доставка не удалась — UI обязан показать
     *   именно это, а не бодрое «отправлено».
     */
    @Suppress(
        "ktlint:kapkan:swallowed-failure",
        "контракт функции — Boolean, и KDoc выше говорит почему: UI показывает «не доставлено»",
    )
    suspend fun sendTest(chatId: String? = null): Boolean =
        // Отмена не «доставка не удалась»: запрос ушёл вместе с тем, кто его ждал, и отвечать ему
        // `false` некому. Она уходит наверх, а `false` остаётся ответом про настоящую неудачу.
        try {
            notifier.notify("🧪 metrik: тестовое уведомление, проверка доставки", chatId)
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Throwable) {
            false
        }

    suspend fun active(): List<AlertView> =
        db
            .fetchAll(
                """
                SELECT s.name AS service, a.rule_id, a.state, a.since, m.until AS muted_until
                FROM alert_states a
                JOIN services s ON s.id = a.service_id
                LEFT JOIN alert_mutes m ON m.service_id = a.service_id AND m.rule_id = a.rule_id
                WHERE a.state = '$ALERT_STATE_FIRING'
                ORDER BY a.since DESC
                """.trimIndent(),
            ).getOrThrow()
            .rows
            .map { row ->
                AlertView(
                    service = row.get("service").asString(),
                    ruleId = row.get("rule_id").asString(),
                    state = row.get("state").asString(),
                    since = row.get("since").asLong(),
                    mutedUntil = row.get("muted_until").asLongOrNull()?.takeIf { it > nowMs() },
                )
            }

    suspend fun history(limit: Int = 100): List<AlertView> =
        db
            .fetchAll(
                """
                SELECT s.name AS service, h.rule_id, h.state, h.at, h.detail
                FROM alert_history h JOIN services s ON s.id = h.service_id
                ORDER BY h.at DESC LIMIT ${limit.coerceIn(1, 500)}
                """.trimIndent(),
            ).getOrThrow()
            .rows
            .map { row ->
                AlertView(
                    service = row.get("service").asString(),
                    ruleId = row.get("rule_id").asString(),
                    state = row.get("state").asString(),
                    since = row.get("at").asLong(),
                    detail = row.get("detail").asStringOrNull(),
                )
            }

    private suspend fun currentlyActive(): Boolean = kotlin.coroutines.coroutineContext.isActive

    private class StoredState(
        val state: String,
        val since: Long,
        val lastNotifiedAt: Long?,
        val breaches: Int,
        val recoveries: Int,
    )
}

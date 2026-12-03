package io.github.youndie.metrik.web.core.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn

/**
 * Сколько циклы экрана живут после того, как его перестали собирать: переход между записями стека
 * короче, и опрос на нём не перезапускается.
 */
const val STOP_TIMEOUT_MS = 5_000L

/** Бесконечный цикл: [block], пауза [periodMs], снова. Ничего не излучает — см. [withLoops]. */
fun repeatEvery(
    periodMs: Long,
    block: suspend () -> Unit,
): Flow<Nothing> =
    flow {
        while (true) {
            block()
            delay(periodMs)
        }
    }

/**
 * Состояние экрана, к которому привязаны его циклы опроса: они идут, пока экран кто-то собирает, и
 * встают через [STOP_TIMEOUT_MS] после того, как перестали.
 *
 * Циклы не запускаются из `init`: там они начинались при создании ViewModel и шли, пока жива запись
 * стека, — «Обзор» под открытым поверх него сервисом опрашивал сервер дальше, по запросу ряда на
 * каждый сервис раз в 30 с. Экран собирает состояние через `collectAsStateWithLifecycle`, поэтому
 * экран, ушедший из композиции, отпускает и свои циклы. Вернувшийся экран сразу запрашивает заново:
 * цикл начинается с запроса, а не с паузы.
 */
fun <T> StateFlow<T>.withLoops(
    scope: CoroutineScope,
    vararg loops: Flow<Nothing>,
): StateFlow<T> = merge(this, *loops).stateIn(scope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), value)

package io.github.youndie.metrik.web.feature.services.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.youndie.metrik.api.AlertView
import io.github.youndie.metrik.api.ServiceSummary
import io.github.youndie.metrik.api.isFiring
import io.github.youndie.metrik.web.core.domain.NoParams
import io.github.youndie.metrik.web.core.domain.REFRESH_MS
import io.github.youndie.metrik.web.core.domain.Range
import io.github.youndie.metrik.web.core.domain.TimeSource
import io.github.youndie.metrik.web.core.ui.repeatEvery
import io.github.youndie.metrik.web.core.ui.withLoops
import io.github.youndie.metrik.web.feature.alerts.domain.GetActiveAlertsUseCase
import io.github.youndie.metrik.web.feature.service.domain.GetTimeSeriesUseCase
import io.github.youndie.metrik.web.feature.services.domain.GetServicesUseCase
import io.github.youndie.metrik.web.ui.ChartPoint
import io.github.youndie.metrik.web.ui.TimeWindow
import io.github.youndie.metrik.web.ui.toChart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

data class OverviewUiState(
    val range: Range = Range.HOUR,
    val services: List<ServiceSummary> = emptyList(),
    val firingAlerts: List<AlertView> = emptyList(),
    val sparklines: Map<Long, List<ChartPoint>> = emptyMap(),
    /** `from..to`, с которым просили [sparklines]: ось спарклайнов (M-123). */
    val window: TimeWindow? = null,
    /**
     * Не сбрасывается при смене диапазона: иначе экран на мгновение схлопывался бы в спиннер
     * вместо того, чтобы держать старые цифры до прихода новых.
     */
    val loaded: Boolean = false,
)

sealed interface OverviewUiAction {
    data class SelectRange(
        val range: Range,
    ) : OverviewUiAction
}

/**
 * «Обзор» сам себе хозяин по данным: в отличие от рельса (тот всегда показывает «живой» срез за
 * последние пять минут) здесь есть переключатель диапазона, и он обязан реально перезапрашивать
 * список сервисов и спарклайны за выбранный период, а не просто перекрашивать кнопку.
 */
class OverviewViewModel(
    private val getServices: GetServicesUseCase,
    private val getTimeSeries: GetTimeSeriesUseCase,
    private val getActiveAlerts: GetActiveAlertsUseCase,
    private val timeSource: TimeSource,
) : ViewModel() {
    private val _uiState = MutableStateFlow(OverviewUiState())

    /**
     * `collectLatest` по диапазону: смена диапазона отменяет идущую загрузку. Без отмены ответ за
     * старый диапазон, пришедший позже запроса за новым, молча перезаписал бы свежие данные.
     */
    private val loads =
        flow<Nothing> {
            _uiState.map { it.range }.distinctUntilChanged().collectLatest { range ->
                repeatEvery(REFRESH_MS) { refresh(range) }.collect()
            }
        }

    val uiState: StateFlow<OverviewUiState> = _uiState.withLoops(viewModelScope, loads)

    fun onAction(action: OverviewUiAction) {
        when (action) {
            is OverviewUiAction.SelectRange -> {
                _uiState.update { it.copy(range = action.range) }
            }
        }
    }

    private suspend fun refresh(range: Range) {
        val to = timeSource.nowMs()
        val from = to - range.ms

        val services = getServices(GetServicesUseCase.Params(from, to)).getOrNull()
        val alerts = getActiveAlerts(NoParams).getOrNull()

        val sparklines =
            services?.let { list ->
                coroutineScope {
                    list
                        .map { service ->
                            service.id to
                                async {
                                    getTimeSeries(GetTimeSeriesUseCase.Params(service.id, from, to, range.step))
                                        .getOrNull()
                                        ?.points
                                        ?.toChart { it.requestsPerSecond }
                                        .orEmpty()
                                }
                        }.associate { (id, deferred) -> id to deferred.await() }
                }
            }

        _uiState.update { state ->
            state.copy(
                services = services ?: state.services,
                firingAlerts = alerts?.filter { it.isFiring } ?: state.firingAlerts,
                sparklines = sparklines ?: state.sparklines,
                window = if (sparklines != null) TimeWindow(from, to) else state.window,
                loaded = true,
            )
        }
    }
}

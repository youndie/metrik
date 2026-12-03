package io.github.youndie.metrik.web.core.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import io.github.youndie.metrik.api.AlertDelivery
import io.github.youndie.metrik.api.AlertRuleView
import io.github.youndie.metrik.api.AlertView
import io.github.youndie.metrik.api.RouteRow
import io.github.youndie.metrik.api.ServiceSummary
import io.github.youndie.metrik.api.SlowRow
import io.github.youndie.metrik.api.Step
import io.github.youndie.metrik.api.SystemPoint
import io.github.youndie.metrik.api.TimeSeries
import io.github.youndie.metrik.web.core.domain.REFRESH_MS
import io.github.youndie.metrik.web.core.domain.Range
import io.github.youndie.metrik.web.core.domain.TimeSource
import io.github.youndie.metrik.web.feature.alerts.domain.AlertsRepository
import io.github.youndie.metrik.web.feature.alerts.domain.GetActiveAlertsUseCase
import io.github.youndie.metrik.web.feature.service.domain.GetRoutesUseCase
import io.github.youndie.metrik.web.feature.service.domain.GetSlowRequestsUseCase
import io.github.youndie.metrik.web.feature.service.domain.GetSystemPointsUseCase
import io.github.youndie.metrik.web.feature.service.domain.GetTimeSeriesUseCase
import io.github.youndie.metrik.web.feature.service.domain.ServiceMetricsRepository
import io.github.youndie.metrik.web.feature.service.ui.ServiceUiAction
import io.github.youndie.metrik.web.feature.service.ui.ServiceViewModel
import io.github.youndie.metrik.web.feature.services.domain.DeleteServiceUseCase
import io.github.youndie.metrik.web.feature.services.domain.GetServicesUseCase
import io.github.youndie.metrik.web.feature.services.domain.ServicesRepository
import io.github.youndie.metrik.web.feature.services.ui.OverviewUiAction
import io.github.youndie.metrik.web.feature.services.ui.OverviewViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Опрос живёт, пока экран собирает состояние. Раньше циклы запускались из `init` и шли, пока жива
 * запись стека: «Обзор» под открытым поверх него сервисом продолжал опрашивать сервер.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PollingTest {
    private val dispatcher = StandardTestDispatcher()
    private val services = CountingServices()
    private val metrics = CountingMetrics()
    private val time = TimeSource { dispatcher.scheduler.currentTime }

    /**
     * ViewModel'и теста чистятся в конце каждого теста, как при уходе записи из стека: иначе цикл,
     * запущенный мимо `uiState`, крутит виртуальное время `runTest` вечно, и тест виснет, а не падает.
     */
    private val store = ViewModelStore()

    private fun <T : ViewModel> T.kept(): T = also { store.put(it.toString(), it) }

    private fun test(block: suspend TestScope.() -> Unit) =
        runTest(dispatcher) {
            try {
                block()
            } finally {
                store.clear()
            }
        }

    @BeforeTest
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun overview() =
        OverviewViewModel(
            getServices = GetServicesUseCase(services),
            getTimeSeries = GetTimeSeriesUseCase(metrics),
            getActiveAlerts = GetActiveAlertsUseCase(NoAlerts),
            timeSource = time,
        ).kept()

    private fun service() =
        ServiceViewModel(
            getServices = GetServicesUseCase(services),
            getTimeSeries = GetTimeSeriesUseCase(metrics),
            getRoutes = GetRoutesUseCase(metrics),
            getSlowRequests = GetSlowRequestsUseCase(metrics),
            getSystemPoints = GetSystemPointsUseCase(metrics),
            deleteService = DeleteServiceUseCase(services),
            timeSource = time,
        ).kept()

    private fun TestScope.waitPolls(n: Int) {
        advanceTimeBy(n * REFRESH_MS)
        runCurrent()
    }

    @Test
    fun `a screen nobody collects asks nothing`() =
        test {
            overview()
            service().onAction(ServiceUiAction.Open(1))
            waitPolls(10)

            assertEquals(0, services.listed)
        }

    @Test
    fun `the overview asks on arrival, every period while shown, and stops once its screen leaves`() =
        test {
            val viewModel = overview()
            val screen = backgroundScope.launch { viewModel.uiState.collect {} }
            runCurrent()
            assertEquals(1, services.listed, "the first request leaves with the first collector, not after a period")

            waitPolls(1)
            assertEquals(2, services.listed)

            screen.cancel()
            waitPolls(10)
            assertEquals(2, services.listed, "a screen under another one went on polling")

            backgroundScope.launch { viewModel.uiState.collect {} }
            runCurrent()
            assertEquals(3, services.listed, "a returning screen asks at once")
        }

    @Test
    fun `a short gap between collectors does not restart polling`() =
        test {
            val viewModel = overview()
            val screen = backgroundScope.launch { viewModel.uiState.collect {} }
            runCurrent()
            screen.cancel()
            advanceTimeBy(STOP_TIMEOUT_MS / 2)
            backgroundScope.launch { viewModel.uiState.collect {} }
            runCurrent()

            assertEquals(1, services.listed)
        }

    @Test
    fun `a new range asks at once and keeps one loop`() =
        test {
            val viewModel = overview()
            backgroundScope.launch { viewModel.uiState.collect {} }
            runCurrent()

            viewModel.onAction(OverviewUiAction.SelectRange(Range.DAY))
            runCurrent()
            assertEquals(2, services.listed)
            assertEquals(Range.DAY.ms, services.lastWindow)

            waitPolls(1)
            assertEquals(3, services.listed, "the old range's loop is still running beside the new one")
        }

    @Test
    fun `a deleted service is not polled any more`() =
        test {
            val viewModel = service()
            backgroundScope.launch { viewModel.uiState.collect {} }
            viewModel.onAction(ServiceUiAction.Open(1))
            runCurrent()
            assertEquals(1, metrics.series)

            viewModel.onAction(ServiceUiAction.ConfirmDelete)
            runCurrent()
            waitPolls(10)

            assertEquals(1, metrics.series)
        }

    private class CountingServices : ServicesRepository {
        var listed = 0
        var lastWindow: Long? = null

        override suspend fun services(
            from: Long?,
            to: Long?,
        ): List<ServiceSummary> {
            listed++
            lastWindow = if (from != null && to != null) to - from else null
            return listOf(ServiceSummary(1, "api", 0.0, 0.0, 0.0, instances = 1, clockSkew = false))
        }

        override suspend fun delete(serviceId: Long) = Unit
    }

    private class CountingMetrics : ServiceMetricsRepository {
        var series = 0

        override suspend fun timeSeries(
            serviceId: Long,
            from: Long,
            to: Long,
            step: Step,
        ): TimeSeries {
            series++
            return TimeSeries(step, emptyList())
        }

        override suspend fun routes(
            serviceId: Long,
            from: Long,
            to: Long,
        ): List<RouteRow> = emptyList()

        override suspend fun slow(
            serviceId: Long,
            from: Long,
            to: Long,
        ): List<SlowRow> = emptyList()

        override suspend fun system(
            serviceId: Long,
            from: Long,
            to: Long,
        ): List<SystemPoint> = emptyList()
    }

    private object NoAlerts : AlertsRepository {
        override suspend fun active(): List<AlertView> = emptyList()

        override suspend fun history(): List<AlertView> = emptyList()

        override suspend fun delivery(): AlertDelivery = error("not used")

        override suspend fun rules(serviceId: Long): List<AlertRuleView> = emptyList()

        override suspend fun updateRule(
            serviceId: Long,
            rule: AlertRuleView,
        ): List<AlertRuleView> = error("not used")

        override suspend fun mute(
            serviceId: Long,
            ruleId: String,
            minutes: Long,
        ): List<AlertRuleView> = error("not used")

        override suspend fun unmute(
            serviceId: Long,
            ruleId: String,
        ): List<AlertRuleView> = error("not used")

        override suspend fun sendTest(): Boolean = error("not used")
    }
}

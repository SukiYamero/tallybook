package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ProblemReport
import com.kurobello.tallybook.core.model.ThemeMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ErrorReportingTest {

  private val sink = RecordingSink()
  private val preferences =
      MutableStateFlow<DataOutcome<AppPreferencesState>>(
          DataOutcome.Success(AppPreferencesState.Uninitialized)
      )

  private fun TestScope.reporting(sink: ErrorReportSink = this@ErrorReportingTest.sink) =
      ErrorReporting(
          sink,
          FakePreferences(preferences),
          CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
      )

  private fun ready(enabled: Boolean) =
      DataOutcome.Success(
          AppPreferencesState.Ready(AppPreferences(Moneda.COP, errorReportsEnabled = enabled))
      )

  @Test
  fun enabledByDefaultWhenPreferenceAbsent() = runTest {
    reporting()

    assertEquals(listOf(true), sink.enabledChanges)
  }

  private fun TestScope.deferredReporting() =
      ErrorReporting(
          sink,
          FakePreferences(preferences),
          CoroutineScope(StandardTestDispatcher(testScheduler)),
      )

  @Test
  fun nothingCapturedBeforeFirstPreferenceWhenStoredValueIsOff() = runTest {
    preferences.value = ready(enabled = false)
    val reporting = deferredReporting()

    reporting.onWrite(DataOperation.MOVIMIENTO_CREATE)
    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    reporting.navigated("home")
    assertTrue(sink.captured.isEmpty())
    assertTrue(sink.breadcrumbs.isEmpty())
    runCurrent()

    assertTrue(sink.captured.isEmpty())
    assertTrue(sink.breadcrumbs.isEmpty())
    assertEquals(listOf(false), sink.enabledChanges)
  }

  @Test
  fun eventsHeldBeforeFirstPreferenceAreFlushedWhenEnabled() = runTest {
    preferences.value = ready(enabled = true)
    val reporting = deferredReporting()

    reporting.onWrite(DataOperation.MOVIMIENTO_CREATE)
    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    assertTrue(sink.captured.isEmpty())
    runCurrent()

    assertEquals(1, sink.captured.size)
    assertEquals(listOf("movimiento.create"), sink.breadcrumbs)
  }

  @Test
  fun failureArrivingWhileSinkStartsIsDeliveredAfterIt() = runTest {
    preferences.value = ready(enabled = true)
    val reporting = deferredReporting()
    sink.duringSetEnabled = {
      reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    }

    runCurrent()

    assertEquals(listOf("enabled:true", "capture"), sink.log)
  }

  @Test
  fun failureArrivingWhileSinkStopsIsNotDelivered() = runTest {
    val reporting = reporting()
    sink.duringSetEnabled = {
      reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    }

    preferences.value = ready(enabled = false)

    assertEquals(listOf("enabled:true", "enabled:false"), sink.log)
  }

  @Test
  fun failedPreferenceReadCountsAsDisabled() = runTest {
    preferences.value = DataOutcome.Failure(DataError.Local(IllegalStateException()))
    val reporting = deferredReporting()

    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    runCurrent()
    reporting.onFailure(DataOperation.CATEGORIA_OBSERVE_ALL, IllegalStateException())

    assertTrue(sink.captured.isEmpty())
    assertEquals(listOf(false), sink.enabledChanges)
  }

  @Test
  fun turningOffDisablesSink() = runTest {
    reporting()

    preferences.value = ready(enabled = false)

    assertEquals(listOf(true, false), sink.enabledChanges)
  }

  @Test
  fun sameOperationAndCauseTypeCapturedOnce() = runTest {
    val reporting = reporting()

    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException("a"))
    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException("b"))

    assertEquals(1, sink.captured.size)
  }

  @Test
  fun differentCauseTypeCapturedAgain() = runTest {
    val reporting = reporting()

    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, UnsupportedOperationException())
    reporting.onFailure(DataOperation.CATEGORIA_OBSERVE_ALL, IllegalStateException())

    assertEquals(3, sink.captured.size)
  }

  @Test
  fun writeAddsBreadcrumb() = runTest {
    reporting().onWrite(DataOperation.MOVIMIENTO_CREATE)

    assertEquals(listOf("movimiento.create"), sink.breadcrumbs)
  }

  @Test
  fun readAddsNoBreadcrumb() = runTest {
    reporting().onFailure(DataOperation.CATEGORIA_OBSERVE_ALL, IllegalStateException())

    assertTrue(sink.breadcrumbs.isEmpty())
  }

  @Test
  fun navigationAddsScreenBreadcrumb() = runTest {
    reporting().navigated("home")

    assertEquals(listOf("screen:home"), sink.breadcrumbs)
  }

  @Test
  fun throwingSinkDoesNotPropagate() = runTest {
    val reporting = reporting(ThrowingSink)

    reporting.onWrite(DataOperation.MOVIMIENTO_CREATE)
    reporting.onFailure(DataOperation.MOVIMIENTO_CREATE, IllegalStateException())
    reporting.navigated("home")
    assertFalse(reporting.sendProblemReport(ProblemReport("hi", null)))
  }

  @Test
  fun problemReportCapabilityFollowsTheSink() = runTest {
    assertTrue(reporting().canSendProblemReport)
    assertFalse(reporting(ErrorReportSink.None).canSendProblemReport)
  }

  @Test
  fun problemReportWithoutContextWhenDisabled() = runTest {
    val reporting = reporting()
    val report = ProblemReport("hi", "a@b.c")

    preferences.value = ready(enabled = false)
    reporting.sendProblemReport(report)
    preferences.value = ready(enabled = true)
    reporting.sendProblemReport(report)

    assertEquals(listOf(false, true), sink.feedbackContexts)
  }

  private class RecordingSink : ErrorReportSink {
    val enabledChanges = mutableListOf<Boolean>()
    val breadcrumbs = mutableListOf<String>()
    val captured = mutableListOf<ReportedFailure>()
    val feedbackContexts = mutableListOf<Boolean>()
    val log = mutableListOf<String>()
    var duringSetEnabled: () -> Unit = {}

    override val canSendFeedback = true

    override suspend fun setEnabled(enabled: Boolean) {
      enabledChanges += enabled
      duringSetEnabled()
      log += "enabled:$enabled"
    }

    override fun breadcrumb(message: String) {
      breadcrumbs += message
    }

    override fun capture(failure: ReportedFailure) {
      captured += failure
      log += "capture"
    }

    override suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean {
      feedbackContexts += includeContext
      return true
    }
  }

  private object ThrowingSink : ErrorReportSink {
    override val canSendFeedback = true

    override suspend fun setEnabled(enabled: Boolean) = error("boom")

    override fun breadcrumb(message: String) = error("boom")

    override fun capture(failure: ReportedFailure) = error("boom")

    override suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean =
        error("boom")
  }

  private class FakePreferences(override val preferences: Flow<DataOutcome<AppPreferencesState>>) :
      AppPreferencesRepository {
    override suspend fun initialize(monedaPrincipal: Moneda) = DataOutcome.Success(Unit)

    override suspend fun setMonedaPrincipal(moneda: Moneda) = DataOutcome.Success(Unit)

    override suspend fun setThemeMode(themeMode: ThemeMode) = DataOutcome.Success(Unit)

    override suspend fun setAppLocale(appLocale: AppLocale?) = DataOutcome.Success(Unit)

    override suspend fun setErrorReportsEnabled(enabled: Boolean) = DataOutcome.Success(Unit)
  }
}

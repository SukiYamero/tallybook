package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.dataset.OrphanKeepReason
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReport
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.sync.DurationBucket
import com.kurobello.tallybook.core.model.sync.SizeBucket
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncOutcome
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTagKeys
import com.kurobello.tallybook.core.model.sync.toOutcome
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
          DataOutcome.Success(AppPreferencesState.Ready(AppPreferences()))
      )

  private fun TestScope.reporting(sink: ErrorReportSink = this@ErrorReportingTest.sink) =
      ErrorReporting(
          sink,
          FakePreferences(preferences),
          CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
      )

  private fun ready(enabled: Boolean) =
      DataOutcome.Success(AppPreferencesState.Ready(AppPreferences(errorReportsEnabled = enabled)))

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

  @Test
  fun syncEventReachesTheSinkWithItsKeyAndTags() = runTest {
    val reporting = reporting()

    reporting.event(
        SyncReport(
            SyncEventKey.COMPACTION_ABORTED,
            reason = SyncReasonCode.OUTBOX_CHANGED,
            counts = mapOf(SyncCountKey.FILES to 4),
        )
    )

    assertEquals(
        listOf(
            "sync.compaction.aborted" to mapOf("reason" to "outbox_changed", "count.files" to "4")
        ),
        sink.events,
    )
  }

  @Test
  fun syncBreadcrumbReachesTheSinkAsItsMessage() = runTest {
    val reporting = reporting()

    reporting.breadcrumb(SyncBreadcrumb.CycleStart)
    reporting.breadcrumb(SyncBreadcrumb.Pause(SyncPause.DriveFull))

    assertEquals(listOf("sync:cycle.start", "sync:pause:drive_full"), sink.breadcrumbs)
    assertTrue(sink.events.isEmpty())
  }

  @Test
  fun syncSignalsAreHeldUntilConsentResolvesThenFlushedInOrder() = runTest {
    preferences.value = ready(enabled = true)
    val reporting = deferredReporting()

    reporting.breadcrumb(SyncBreadcrumb.CycleStart)
    reporting.event(SyncReport(SyncEventKey.DRIVE_FULL))
    assertTrue(sink.events.isEmpty())
    assertTrue(sink.breadcrumbs.isEmpty())
    runCurrent()

    assertEquals(listOf("sync:cycle.start"), sink.breadcrumbs)
    assertEquals(listOf("sync.drive.full"), sink.events.map { it.first })
  }

  @Test
  fun syncSignalsHeldBeforeConsentAreDroppedWhenTheSwitchIsOff() = runTest {
    preferences.value = ready(enabled = false)
    val reporting = deferredReporting()

    reporting.breadcrumb(SyncBreadcrumb.CycleStart)
    reporting.event(SyncReport(SyncEventKey.DRIVE_FULL))
    runCurrent()
    reporting.event(SyncReport(SyncEventKey.MERGE_INVARIANT))
    reporting.breadcrumb(SyncBreadcrumb.CompactionVerified)

    assertTrue(sink.events.isEmpty())
    assertTrue(sink.breadcrumbs.isEmpty())
  }

  @Test
  fun syncSignalsStopWhenTheSwitchIsTurnedOff() = runTest {
    val reporting = reporting()
    reporting.event(SyncReport(SyncEventKey.DRIVE_FULL))

    preferences.value = ready(enabled = false)
    reporting.event(SyncReport(SyncEventKey.MERGE_INVARIANT))
    reporting.breadcrumb(SyncBreadcrumb.CycleStart)

    assertEquals(listOf("sync.drive.full"), sink.events.map { it.first })
    assertTrue(sink.breadcrumbs.isEmpty())
  }

  @Test
  fun syncEventsOffSwitchDoNotSpendTheirDedupeKey() = runTest {
    preferences.value = ready(enabled = false)
    val reporting = reporting()
    reporting.event(SyncReport(SyncEventKey.DRIVE_FULL))

    preferences.value = ready(enabled = true)
    reporting.event(SyncReport(SyncEventKey.DRIVE_FULL))

    assertEquals(1, sink.events.size)
  }

  @Test
  fun syncEventIsSentOncePerKeyAndReason() = runTest {
    val reporting = reporting()
    val streak = SyncReport(SyncEventKey.REPEATED_FAILURE, reason = SyncReasonCode.CONFIGURATION)

    reporting.event(streak)
    reporting.event(streak.copy(counts = mapOf(SyncCountKey.FAILURE_STREAK to 3)))
    assertEquals(1, sink.events.size)
    reporting.event(streak.copy(reason = SyncReasonCode.PERMISSION_DENIED))
    reporting.event(SyncReport(SyncEventKey.DRIVE_FULL, reason = SyncReasonCode.CONFIGURATION))
    reporting.event(SyncReport(SyncEventKey.REPEATED_FAILURE))
    reporting.event(SyncReport(SyncEventKey.REPEATED_FAILURE))

    assertEquals(4, sink.events.size)
  }

  @Test
  fun eraseIncompleteIsSentOncePerReasonInAProcess() = runTest {
    val reporting = reporting()
    val stillListed =
        SyncReport(SyncEventKey.ERASE_INCOMPLETE, reason = SyncReasonCode.STILL_LISTED)

    reporting.event(stillListed)
    reporting.event(stillListed.copy(counts = mapOf(SyncCountKey.PENDING to 2)))
    assertEquals(1, sink.events.size)
    reporting.event(stillListed.copy(reason = SyncReasonCode.PERMISSION_DENIED))

    assertEquals(2, sink.events.size)
  }

  @Test
  fun nothingAroundASyncFailureLeavesTheDeviceInAnyPayload() = runTest {
    val driveFileId = "1AbC_driveFileId_9xYz"
    val email = "ada.lovelace@example.com"
    val googleSubject = "109876543210987654321"
    val token = "ya29.a0AfH6SMBtokenValue"
    val amount = "12345.67"
    val categoryName = "Almuerzo"
    val surroundingState = listOf(driveFileId, email, googleSubject, token, amount, categoryName)
    val reporting = reporting()

    SyncEventKey.entries.forEach { key ->
      reporting.event(
          SyncReport(
              key = key,
              reason = SyncReasonCode.UNKNOWN,
              step = SyncStep.UPLOAD,
              counts = SyncCountKey.entries.associateWith { Int.MAX_VALUE },
              sizeBucket = SizeBucket.FROM_5_MIB,
              durationBucket = DurationBucket.FROM_2_MIN,
              formatVersion = Int.MAX_VALUE,
              schemaVersion = Int.MAX_VALUE,
          )
      )
    }
    reporting.breadcrumb(
        SyncBreadcrumb.CycleEnd(
            SyncStep.UPLOAD,
            SyncStatus.Failed("$email $token $driveFileId", retryable = false).toOutcome(),
        )
    )
    reporting.breadcrumb(SyncBreadcrumb.Cleanup(Int.MAX_VALUE, Int.MAX_VALUE))

    assertEquals(SyncEventKey.entries.map { it.key }, sink.events.map { it.first })
    val allowedKeys =
        SyncTagKeys.fixed + SyncCountKey.entries.map { SyncTagKeys.COUNT_PREFIX + it.code }
    val tagValue = Regex("[A-Za-z0-9_.<≥]{1,32}")
    sink.events.forEach { (_, tags) ->
      assertTrue(allowedKeys.containsAll(tags.keys), tags.keys.toString())
      assertTrue(tags.values.all(tagValue::matches), tags.values.toString())
    }
    val everythingSent =
        sink.events.flatMap { (key, tags) -> listOf(key) + tags.keys + tags.values } +
            sink.breadcrumbs
    surroundingState.forEach { secret ->
      assertTrue(everythingSent.none { secret in it }, "$secret reached a payload")
    }
  }

  @Test
  fun anOrphanReportIsHandedOnWhenTheSwitchIsOn() = runTest {
    val reporting = reporting()

    assertTrue(reporting.report(OrphanKeepReason.NotBuilding, IllegalStateException("kept")))

    assertEquals(
        listOf(DataOperation.DATASET_RECOVER_ORPHAN),
        sink.captured.map { it.operation },
    )
  }

  @Test
  fun anOrphanReportHeldUntilTheChoiceResolvesCountsAsHandedOn() = runTest {
    preferences.value = ready(enabled = true)
    val reporting = deferredReporting()

    assertTrue(reporting.report(OrphanKeepReason.NotBuilding, IllegalStateException("kept")))
    assertTrue(sink.captured.isEmpty())
    runCurrent()

    assertEquals(1, sink.captured.size)
  }

  @Test
  fun anOrphanReportIsNotHandedOnWhenTheSwitchIsOffAndDoesNotSpendItsKey() = runTest {
    preferences.value = ready(enabled = false)
    val reporting = reporting()

    assertFalse(reporting.report(OrphanKeepReason.NotBuilding, IllegalStateException("kept")))
    preferences.value = ready(enabled = true)

    assertTrue(reporting.report(OrphanKeepReason.NotBuilding, IllegalStateException("kept")))
    assertEquals(1, sink.captured.size)
  }

  @Test
  fun aRepeatedOrphanExceptionTypeIsNotHandedOnButAnotherTypeIs() = runTest {
    val reporting = reporting()

    assertTrue(reporting.report(OrphanKeepReason.NotBuilding, IllegalStateException("kept")))
    assertFalse(reporting.report(OrphanKeepReason.NotBuilding, IllegalStateException("kept")))
    assertTrue(reporting.report(OrphanKeepReason.NoGuest, IllegalArgumentException("kept")))
    assertEquals(2, sink.captured.size)
  }

  @Test
  fun syncBreadcrumbsAreNotDeduped() = runTest {
    val reporting = reporting()

    reporting.breadcrumb(SyncBreadcrumb.CycleStart)
    reporting.breadcrumb(SyncBreadcrumb.CycleStart)

    assertEquals(2, sink.breadcrumbs.size)
  }

  @Test
  fun throwingSinkDoesNotBreakSyncSignals() = runTest {
    val reporting = reporting(ThrowingSink)

    SyncEventKey.entries.forEach { reporting.event(SyncReport(it)) }
    SyncStep.entries.forEach {
      reporting.breadcrumb(SyncBreadcrumb.CycleEnd(it, SyncOutcome.FAILED))
    }
  }

  private class RecordingSink : ErrorReportSink {
    val events = mutableListOf<Pair<String, Map<String, String>>>()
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

    override fun captureEvent(key: String, tags: Map<String, String>) {
      events += key to tags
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

    override fun captureEvent(key: String, tags: Map<String, String>) = error("boom")

    override suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean =
        error("boom")
  }

  private class FakePreferences(override val preferences: Flow<DataOutcome<AppPreferencesState>>) :
      AppPreferencesRepository {
    override suspend fun setThemeMode(themeMode: ThemeMode) = DataOutcome.Success(Unit)

    override suspend fun setAppLocale(appLocale: AppLocale?) = DataOutcome.Success(Unit)

    override suspend fun setErrorReportsEnabled(enabled: Boolean) = DataOutcome.Success(Unit)
  }
}

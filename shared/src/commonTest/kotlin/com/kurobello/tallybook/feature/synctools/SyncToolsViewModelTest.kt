package com.kurobello.tallybook.feature.synctools

import com.kurobello.tallybook.core.data.sync.debug.DriveInspection
import com.kurobello.tallybook.core.data.sync.debug.DriveReading
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.LocalSyncSnapshot
import com.kurobello.tallybook.core.data.sync.debug.RecordingDebugLog
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncToolsBackend
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsRun
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val UP_TO_DATE = SyncStatus.UpToDate(Instant.fromEpochSeconds(0))

private class FakeBackend : SyncToolsBackend {
  override val status: MutableStateFlow<SyncStatus> = MutableStateFlow(SyncStatus.Pending)
  var local: LocalSyncSnapshot? = snapshot()
  var drive: DriveReading = DriveReading.Inspected(DriveInspection(emptyList(), "ready", 0, 0))
  var gate: CompletableDeferred<Unit>? = null
  var observedCompactNow = emptyList<Boolean>()
  var controls: SyncDebugControls? = null
  var wipeResult: DriveWipe = DriveWipe.Deleted(0)
  var runs = 0
  var wipes = 0
  var reads = 0

  override suspend fun localState(): LocalSyncSnapshot? = local

  override suspend fun inspectDrive(): DriveReading {
    reads++
    return drive
  }

  override suspend fun backUpNow(): SyncStatus {
    runs++
    observedCompactNow += controls?.overrides?.value?.compactNow ?: false
    gate?.await()
    return UP_TO_DATE
  }

  override suspend fun deleteDatasetDriveFiles(): DriveWipe {
    wipes++
    gate?.await()
    return wipeResult
  }
}

private fun snapshot() =
    LocalSyncSnapshot(
        outbox = 0,
        verifiedBaseSuffix = "ab12",
        stagedKind = null,
        pause = null,
        compactionPhase = CompactionPhase.None,
        lastPublishAt = null,
        appliedFiles = 1,
        quarantinedFiles = 0,
        cleanupPending = 0,
    )

@OptIn(ExperimentalCoroutinesApi::class)
internal class SyncToolsViewModelTest {
  private val controls = SyncDebugControls()
  private val log = RecordingDebugLog()

  @Test
  fun withoutAGoogleDatasetThereIsNothingToRunOrRead() = runTest {
    val viewModel = viewModel(backend = null)
    runCurrent()

    viewModel.onRunCycle()
    viewModel.onRunCompaction()
    viewModel.onRefresh()
    runCurrent()

    val state = viewModel.uiState.value
    assertFalse(state.hasGoogleDataset)
    assertFalse(state.canRun)
    assertNull(state.drive)
    assertTrue(log.lines.isEmpty())
  }

  @Test
  fun openingTheScreenReadsLocalStateAndDrive() = runTest {
    val backend = FakeBackend()
    val viewModel = viewModel(backend)

    runCurrent()

    val state = viewModel.uiState.value
    assertEquals(backend.local, state.local)
    assertEquals(backend.drive, state.drive)
    assertEquals("pending", state.statusCode)
    assertFalse(state.refreshing)
  }

  @Test
  fun runCycleGoesThroughTheCoordinatorOnceAndRefreshesAfterwards() = runTest {
    val backend = FakeBackend().apply { gate = CompletableDeferred() }
    val viewModel = viewModel(backend)
    runCurrent()
    val readsBefore = backend.reads

    viewModel.onRunCycle()
    viewModel.onRunCycle()
    runCurrent()
    assertEquals(SyncToolsRun.Cycle, viewModel.uiState.value.running)
    assertFalse(viewModel.uiState.value.canRun)
    assertEquals(1, backend.runs)

    backend.gate?.complete(Unit)
    runCurrent()

    assertNull(viewModel.uiState.value.running)
    assertEquals("up_to_date", viewModel.uiState.value.lastRunCode)
    assertEquals(readsBefore + 1, backend.reads)
    assertEquals(
        listOf("sync:debug:run.start:cycle", "sync:debug:run.end:cycle:up_to_date"),
        log.lines,
    )
  }

  @Test
  fun runCompactionForcesTheThresholdOnlyForThatRun() = runTest {
    val backend = FakeBackend().apply { this.controls = this@SyncToolsViewModelTest.controls }
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onRunCompaction()
    runCurrent()

    assertEquals(listOf(true), backend.observedCompactNow)
    assertFalse(controls.overrides.value.compactNow)
    assertEquals(1, backend.runs)
  }

  @Test
  fun refreshStaysAvailableWhileACycleIsHeldAtACheckpoint() = runTest {
    val backend = FakeBackend().apply { gate = CompletableDeferred() }
    val viewModel = viewModel(backend)
    runCurrent()
    viewModel.onRunCycle()
    runCurrent()
    val readsBefore = backend.reads

    viewModel.onRefresh()
    runCurrent()

    assertEquals(readsBefore + 1, backend.reads)
    assertEquals(SyncToolsRun.Cycle, viewModel.uiState.value.running)
  }

  @Test
  fun overridesAreSharedWithTheControlsAndResettable() = runTest {
    val viewModel = viewModel(FakeBackend())
    runCurrent()

    viewModel.onChangeThreshold(3)
    viewModel.onDelayCheckpoint(SyncCheckpoint.AfterCreate)
    viewModel.onDelayDuration(45.seconds)
    viewModel.onDelayOnlyInCompaction(true)
    viewModel.onForceHashMismatch(true)
    runCurrent()

    val armed = viewModel.uiState.value.overrides
    assertEquals(controls.overrides.value, armed)
    assertEquals(3, armed.changeThreshold)
    assertEquals(SyncCheckpoint.AfterCreate, armed.delayAt)
    assertEquals(45.seconds, armed.delay)
    assertTrue(armed.delayOnlyInCompaction)
    assertTrue(armed.forceHashMismatch)

    viewModel.onResetOverrides()
    runCurrent()

    assertEquals(SyncDebugControls().overrides.value, viewModel.uiState.value.overrides)
  }

  @Test
  fun aFailedReadIsShownAsAFailureNotACrash() = runTest {
    val backend =
        object : SyncToolsBackend {
          override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus.Pending)

          override suspend fun localState(): LocalSyncSnapshot? = error("storage")

          override suspend fun inspectDrive(): DriveReading = DriveReading.NoSyncState

          override suspend fun backUpNow(): SyncStatus = UP_TO_DATE

          override suspend fun deleteDatasetDriveFiles(): DriveWipe = DriveWipe.Deleted(0)
        }
    val viewModel = viewModel(backend)

    runCurrent()

    assertEquals(DriveReading.Failed("local_storage"), viewModel.uiState.value.drive)
    assertTrue(viewModel.uiState.value.canRefresh)
  }

  @Test
  fun deleteDriveFilesOnlyArmsOnTheFirstTap() = runTest {
    val backend = FakeBackend()
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onDeleteDriveFiles()
    runCurrent()

    assertTrue(viewModel.uiState.value.wipeArmed)
    assertEquals(0, backend.wipes)
    assertTrue(log.lines.isEmpty())
  }

  @Test
  fun deleteDriveFilesRunsOnceOnTheSecondTapAndRefreshesAfterwards() = runTest {
    val backend =
        FakeBackend().apply {
          gate = CompletableDeferred()
          wipeResult = DriveWipe.Deleted(3)
        }
    val viewModel = viewModel(backend)
    runCurrent()
    val readsBefore = backend.reads

    viewModel.onDeleteDriveFiles()
    viewModel.onDeleteDriveFiles()
    viewModel.onDeleteDriveFiles()
    runCurrent()

    assertEquals(SyncToolsRun.Wipe, viewModel.uiState.value.running)
    assertFalse(viewModel.uiState.value.wipeArmed)
    assertEquals(1, backend.wipes)

    backend.gate?.complete(Unit)
    runCurrent()

    assertNull(viewModel.uiState.value.running)
    assertEquals(DriveWipe.Deleted(3), viewModel.uiState.value.lastWipe)
    assertEquals(readsBefore + 1, backend.reads)
    assertEquals(listOf("sync:debug:wipe.start", "sync:debug:wipe.end:3"), log.lines)
  }

  @Test
  fun aFailedDeleteIsShownWithTheCodeAndTheCountSoFar() = runTest {
    val backend = FakeBackend().apply { wipeResult = DriveWipe.Failed("failed", 2) }
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onDeleteDriveFiles()
    viewModel.onDeleteDriveFiles()
    runCurrent()

    assertEquals(DriveWipe.Failed("failed", 2), viewModel.uiState.value.lastWipe)
    assertEquals(
        listOf("sync:debug:wipe.start", "sync:debug:wipe.end:failed:failed:2"),
        log.lines,
    )
    assertTrue(viewModel.uiState.value.canRun)
  }

  @Test
  fun anyOtherActionDisarmsTheDeletion() = runTest {
    val actions: List<(SyncToolsViewModel) -> Unit> =
        listOf(
            { it.onRefresh() },
            { it.onRunCycle() },
            { it.onRunCompaction() },
            { it.onChangeThreshold(3) },
            { it.onDelayCheckpoint(SyncCheckpoint.AfterCreate) },
            { it.onDelayDuration(45.seconds) },
            { it.onDelayOnlyInCompaction(true) },
            { it.onForceHashMismatch(true) },
            { it.onResetOverrides() },
        )
    actions.forEach { other ->
      val backend = FakeBackend()
      val viewModel = viewModel(backend)
      runCurrent()
      viewModel.onDeleteDriveFiles()
      assertTrue(viewModel.uiState.value.wipeArmed)

      other(viewModel)
      runCurrent()
      assertFalse(viewModel.uiState.value.wipeArmed)

      viewModel.onDeleteDriveFiles()
      runCurrent()
      assertEquals(0, backend.wipes)
    }
  }

  @Test
  fun deleteDriveFilesIsBlockedWhileACycleRuns() = runTest {
    val backend = FakeBackend().apply { gate = CompletableDeferred() }
    val viewModel = viewModel(backend)
    runCurrent()
    viewModel.onRunCycle()
    runCurrent()

    viewModel.onDeleteDriveFiles()
    viewModel.onDeleteDriveFiles()
    runCurrent()

    assertFalse(viewModel.uiState.value.wipeArmed)
    assertEquals(0, backend.wipes)
  }

  @Test
  fun withoutAGoogleDatasetDeleteDriveFilesDoesNothing() = runTest {
    val viewModel = viewModel(backend = null)
    runCurrent()

    viewModel.onDeleteDriveFiles()
    viewModel.onDeleteDriveFiles()
    runCurrent()

    assertFalse(viewModel.uiState.value.wipeArmed)
    assertTrue(log.lines.isEmpty())
  }

  private fun TestScope.viewModel(backend: SyncToolsBackend?) =
      SyncToolsViewModel(backend, controls, log, backgroundScope)
}

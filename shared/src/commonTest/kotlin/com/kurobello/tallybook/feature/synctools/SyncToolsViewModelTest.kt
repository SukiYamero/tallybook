package com.kurobello.tallybook.feature.synctools

import com.kurobello.tallybook.core.data.sync.debug.AccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.AllFilesWipe
import com.kurobello.tallybook.core.data.sync.debug.DriveInspection
import com.kurobello.tallybook.core.data.sync.debug.DriveReading
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.LocalSyncSnapshot
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.data.sync.debug.PoisonUpload
import com.kurobello.tallybook.core.data.sync.debug.RecordingDebugLog
import com.kurobello.tallybook.core.data.sync.debug.RowCounts
import com.kurobello.tallybook.core.data.sync.debug.StoreReset
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncToolsBackend
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.feature.synctools.ui.poisonDeleteLabel
import com.kurobello.tallybook.feature.synctools.ui.readoutLines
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
import kotlinx.coroutines.flow.Flow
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
  var uploadResult: PoisonUpload = PoisonUpload.Uploaded
  var poisonDeleteResult: DriveWipe = DriveWipe.Deleted(0)
  val uploaded = mutableListOf<PoisonKind>()
  val plantedMarkers = mutableListOf<String>()
  var runs = 0
  var wipes = 0
  var poisonDeletes = 0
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

  override suspend fun uploadPoison(kind: PoisonKind): PoisonUpload {
    uploaded += kind
    gate?.await()
    return uploadResult
  }

  override suspend fun plantEraseMarker(datasetId: String): PoisonUpload {
    plantedMarkers += datasetId
    gate?.await()
    return uploadResult
  }

  override suspend fun deletePoisonFiles(): DriveWipe {
    poisonDeletes++
    gate?.await()
    return poisonDeleteResult
  }
}

private const val ACCOUNT_A = "subject-a"
private const val ACCOUNT_B = "subject-b"

private class FakeAccountDrive(linked: Boolean) : AccountDriveTools {
  val subject = MutableStateFlow(ACCOUNT_A.takeIf { linked })
  var result = AllFilesWipe(DriveWipe.Deleted(0), remaining = 0)
  var gate: CompletableDeferred<Unit>? = null
  var wipes = 0
  val wipedFor = mutableListOf<String>()

  override val googleSubject: Flow<String?> = subject

  override suspend fun wipeEveryFile(expectedSubject: String): AllFilesWipe {
    wipes++
    wipedFor += expectedSubject
    gate?.await()
    return result
  }
}

private fun inspectionWithPoison(count: Int) =
    DriveReading.Inspected(DriveInspection(emptyList(), "ready", 0, 0, poisonFiles = count))

private fun snapshot() =
    LocalSyncSnapshot(
        hashPrefix = "0123456789ab",
        rows = RowCounts(movimiento = 4, cuenta = 2, categoria = 11, etiqueta = 3),
        outbox = 0,
        verifiedBaseSuffix = "ab12",
        stagedKind = null,
        pause = null,
        compactionPhase = CompactionPhase.None,
        lastPublishAt = null,
        appliedFiles = 1,
        quarantinedByReason = emptyMap(),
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

          override suspend fun uploadPoison(kind: PoisonKind): PoisonUpload = PoisonUpload.Uploaded

          override suspend fun plantEraseMarker(datasetId: String): PoisonUpload =
              PoisonUpload.Uploaded

          override suspend fun deletePoisonFiles(): DriveWipe = DriveWipe.Deleted(0)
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
            { it.onUploadPoison(PoisonKind.FutureStamp) },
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

  @Test
  fun theReadoutShowsTheHashPrefixTheRowCountsAndTheOutboxFromTheBackend() = runTest {
    val viewModel = viewModel(FakeBackend())
    runCurrent()

    assertEquals(
        listOf(
            "Canonical hash: 0123456789ab",
            "Rows: movimiento 4, cuenta 2, categoria 11, etiqueta 3",
            "Outbox: 0",
        ),
        readoutLines(viewModel.uiState.value.local),
    )
  }

  @Test
  fun refreshRereadsTheReadoutAfterTheDatasetChanged() = runTest {
    val backend = FakeBackend()
    val viewModel = viewModel(backend)
    runCurrent()
    backend.local =
        snapshot().copy(hashPrefix = "ffffffffffff", rows = RowCounts(5, 2, 11, 3), outbox = 1)

    viewModel.onRefresh()
    runCurrent()

    assertEquals(
        listOf(
            "Canonical hash: ffffffffffff",
            "Rows: movimiento 5, cuenta 2, categoria 11, etiqueta 3",
            "Outbox: 1",
        ),
        readoutLines(viewModel.uiState.value.local),
    )
  }

  @Test
  fun aReadoutThatCouldNotBeReadSaysSo() {
    val local = snapshot().copy(hashPrefix = null, rows = null)

    assertEquals(
        listOf("Canonical hash: unavailable", "Rows: unavailable", "Outbox: 0"),
        readoutLines(local),
    )
  }

  @Test
  fun everyPoisonUploadRunsOnceThroughTheBackendAndRefreshes() = runTest {
    PoisonKind.entries.forEach { kind ->
      val backend = FakeBackend().apply { gate = CompletableDeferred() }
      val viewModel = viewModel(backend)
      runCurrent()
      val readsBefore = backend.reads

      viewModel.onUploadPoison(kind)
      viewModel.onUploadPoison(kind)
      runCurrent()
      assertEquals(SyncToolsRun.PoisonUpload, viewModel.uiState.value.running)
      assertEquals(listOf(kind), backend.uploaded)

      backend.gate?.complete(Unit)
      runCurrent()

      assertNull(viewModel.uiState.value.running)
      assertEquals(PoisonUpload.Uploaded, viewModel.uiState.value.lastPoisonUpload?.result)
      assertEquals(kind, viewModel.uiState.value.lastPoisonUpload?.kind)
      assertEquals(readsBefore + 1, backend.reads)
    }
  }

  @Test
  fun aFailedPoisonUploadIsShownWithItsCodeAndLoggedWithoutAnyId() = runTest {
    val backend = FakeBackend().apply { uploadResult = PoisonUpload.Failed("offline") }
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onUploadPoison(PoisonKind.UnreadableBase)
    runCurrent()

    assertEquals(
        PoisonUpload.Failed("offline"),
        viewModel.uiState.value.lastPoisonUpload?.result,
    )
    assertEquals(
        listOf(
            "sync:debug:poison.upload.start:unreadable_base",
            "sync:debug:poison.upload.end:unreadable_base:failed:offline",
        ),
        log.lines,
    )
  }

  @Test
  fun aTypedDatasetIdIsPlantedAsAnEraseMarkerAndNeverLogged() = runTest {
    val backend = FakeBackend()
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onPlantEraseMarker()
    runCurrent()
    assertTrue(backend.plantedMarkers.isEmpty())

    viewModel.onMarkerTargetChange("11111111-2222-3333-4444-555555555555")
    viewModel.onPlantEraseMarker()
    runCurrent()

    assertEquals(listOf("11111111-2222-3333-4444-555555555555"), backend.plantedMarkers)
    assertEquals(PoisonUpload.Uploaded, viewModel.uiState.value.lastPoisonUpload?.result)
    assertNull(viewModel.uiState.value.lastPoisonUpload?.kind)
    assertEquals(
        listOf(
            "sync:debug:poison.upload.start:erase_marker",
            "sync:debug:poison.upload.end:erase_marker:ok",
        ),
        log.lines,
    )
  }

  @Test
  fun theListedDatasetsOfTheLastReadingCanAimAMarker() = runTest {
    val listed = listOf(checkNotNull(DatasetId.parse("aaaa-1111")))
    val backend =
        FakeBackend().apply {
          drive =
              DriveReading.Inspected(
                  DriveInspection(emptyList(), "ready", 0, 0, datasetIds = listed)
              )
        }
    val viewModel = viewModel(backend)
    runCurrent()

    assertEquals(listed, viewModel.uiState.value.listedDatasetIds)
    viewModel.onMarkerTargetChange(listed.single().value)
    viewModel.onPlantEraseMarker()
    runCurrent()

    assertEquals(listOf("aaaa-1111"), backend.plantedMarkers)
  }

  @Test
  fun deletePoisonFilesShowsTheCountFirstAndRunsOnTheSecondTap() = runTest {
    val backend =
        FakeBackend().apply {
          drive = inspectionWithPoison(3)
          poisonDeleteResult = DriveWipe.Deleted(3)
        }
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onDeletePoisonFiles()
    runCurrent()

    assertTrue(viewModel.uiState.value.poisonDeleteArmed)
    assertEquals(
        "Tap again to delete 3 poison files from Drive",
        poisonDeleteLabel(viewModel.uiState.value),
    )
    assertEquals(0, backend.poisonDeletes)

    viewModel.onDeletePoisonFiles()
    runCurrent()

    assertEquals(1, backend.poisonDeletes)
    assertFalse(viewModel.uiState.value.poisonDeleteArmed)
    assertEquals(DriveWipe.Deleted(3), viewModel.uiState.value.lastPoisonDelete)
    assertEquals(
        listOf("sync:debug:poison.delete.start", "sync:debug:poison.delete.end:3"),
        log.lines,
    )
  }

  @Test
  fun deletePoisonFilesDoesNothingWhileNoPoisonFileIsListed() = runTest {
    val backend = FakeBackend().apply { drive = inspectionWithPoison(0) }
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onDeletePoisonFiles()
    viewModel.onDeletePoisonFiles()
    runCurrent()

    assertFalse(viewModel.uiState.value.poisonDeleteArmed)
    assertEquals(0, backend.poisonDeletes)
  }

  @Test
  fun anyOtherActionDisarmsThePoisonDeletion() = runTest {
    val actions: List<(SyncToolsViewModel) -> Unit> =
        listOf(
            { it.onRefresh() },
            { it.onRunCycle() },
            { it.onChangeThreshold(3) },
            { it.onDelayCheckpoint(SyncCheckpoint.AfterApply) },
            { it.onResetOverrides() },
            { it.onUploadPoison(PoisonKind.NewerFormat) },
            { it.onDeleteDriveFiles() },
        )
    actions.forEach { other ->
      val backend = FakeBackend().apply { drive = inspectionWithPoison(2) }
      val viewModel = viewModel(backend)
      runCurrent()
      viewModel.onDeletePoisonFiles()
      assertTrue(viewModel.uiState.value.poisonDeleteArmed)

      other(viewModel)
      runCurrent()
      assertFalse(viewModel.uiState.value.poisonDeleteArmed)

      viewModel.onDeletePoisonFiles()
      runCurrent()
      assertEquals(0, backend.poisonDeletes)
    }
  }

  @Test
  fun deletingPoisonFilesAndDeletingTheDatasetFilesAreNeverArmedTogether() = runTest {
    val backend = FakeBackend().apply { drive = inspectionWithPoison(2) }
    val viewModel = viewModel(backend)
    runCurrent()

    viewModel.onDeleteDriveFiles()
    viewModel.onDeletePoisonFiles()

    assertTrue(viewModel.uiState.value.poisonDeleteArmed)
    assertFalse(viewModel.uiState.value.wipeArmed)
  }

  @Test
  fun withoutAGoogleDatasetPoisonActionsDoNothing() = runTest {
    val viewModel = viewModel(backend = null)
    runCurrent()

    viewModel.onUploadPoison(PoisonKind.FutureStamp)
    viewModel.onDeletePoisonFiles()
    runCurrent()

    assertNull(viewModel.uiState.value.lastPoisonUpload)
    assertFalse(viewModel.uiState.value.poisonDeleteArmed)
    assertTrue(log.lines.isEmpty())
  }

  @Test
  fun resettingTheAccountStoreNeedsASecondTapAndWorksWithoutAGoogleDataset() = runTest {
    val discards = mutableListOf<StoreReset>()
    val viewModel = viewModel(backend = null) { StoreReset.Discarded.also(discards::add) }
    runCurrent()
    assertTrue(viewModel.uiState.value.canResetAccountStore)

    viewModel.onResetAccountStore()
    runCurrent()
    assertTrue(viewModel.uiState.value.resetAccountStoreArmed)
    assertTrue(discards.isEmpty())

    viewModel.onResetAccountStore()
    runCurrent()

    assertEquals(listOf(StoreReset.Discarded), discards)
    assertFalse(viewModel.uiState.value.resetAccountStoreArmed)
    assertEquals(StoreReset.Discarded, viewModel.uiState.value.lastAccountStoreReset)
    assertEquals(listOf("sync:debug:account_store.reset:discarded"), log.lines)
  }

  @Test
  fun anyOtherActionDisarmsTheAccountStoreReset() = runTest {
    val discards = mutableListOf<StoreReset>()
    val viewModel = viewModel(backend = FakeBackend()) { StoreReset.Readable.also(discards::add) }
    runCurrent()

    viewModel.onResetAccountStore()
    viewModel.onRefresh()
    runCurrent()
    assertFalse(viewModel.uiState.value.resetAccountStoreArmed)
    viewModel.onResetAccountStore()
    viewModel.onDeleteDriveFiles()
    viewModel.onResetAccountStore()
    runCurrent()

    assertTrue(discards.isEmpty())
    assertTrue(viewModel.uiState.value.resetAccountStoreArmed)
  }

  @Test
  fun withoutTheResetSeamThereIsNoAccountStoreAction() = runTest {
    val viewModel = viewModel(backend = null)
    runCurrent()

    viewModel.onResetAccountStore()
    runCurrent()

    assertFalse(viewModel.uiState.value.canResetAccountStore)
    assertFalse(viewModel.uiState.value.resetAccountStoreArmed)
  }

  @Test
  fun withAGoogleLinkAndNoDatasetTheWipeOfTheWholeFolderArmsThenRuns() = runTest {
    val account = FakeAccountDrive(linked = true).apply { result = wiped(deleted = 7, left = 0) }
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()
    assertFalse(viewModel.uiState.value.hasGoogleDataset)
    assertFalse(viewModel.uiState.value.canRun)
    assertTrue(viewModel.uiState.value.canWipeAll)

    viewModel.onWipeAllDriveFiles()
    runCurrent()
    assertTrue(viewModel.uiState.value.wipeAllArmed)
    assertEquals(0, account.wipes)
    assertTrue(log.lines.isEmpty())

    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(1, account.wipes)
    assertNull(viewModel.uiState.value.running)
    assertFalse(viewModel.uiState.value.wipeAllArmed)
    assertEquals(wiped(deleted = 7, left = 0), viewModel.uiState.value.lastWipeAll)
    assertEquals(
        listOf("sync:debug:wipe_all.start", "sync:debug:wipe_all.end:7:left:0"),
        log.lines,
    )
  }

  @Test
  fun aGuestLinkKeepsTheWipeOfTheWholeFolderOff() = runTest {
    val account = FakeAccountDrive(linked = false)
    val viewModel = viewModel(backend = FakeBackend(), accountDrive = account)
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertFalse(viewModel.uiState.value.canWipeAll)
    assertFalse(viewModel.uiState.value.wipeAllArmed)
    assertEquals(0, account.wipes)
    assertTrue(log.lines.isEmpty())
  }

  @Test
  fun withoutTheAccountToolsThereIsNoWipeOfTheWholeFolder() = runTest {
    val viewModel = viewModel(backend = null)
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertFalse(viewModel.uiState.value.canWipeAll)
    assertTrue(log.lines.isEmpty())
  }

  @Test
  fun theLinkLeavingWhileArmedStopsTheWipe() = runTest {
    val account = FakeAccountDrive(linked = true)
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()
    viewModel.onWipeAllDriveFiles()

    account.subject.value = null
    runCurrent()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(0, account.wipes)
    assertNull(viewModel.uiState.value.running)
  }

  @Test
  fun theWipeRunsForTheAccountItWasArmedOn() = runTest {
    val account = FakeAccountDrive(linked = true)
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(listOf(ACCOUNT_A), account.wipedFor)
  }

  @Test
  fun anotherAccountLinkedWhileArmedDisarmsTheWipe() = runTest {
    val account = FakeAccountDrive(linked = true)
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()
    viewModel.onWipeAllDriveFiles()
    assertTrue(viewModel.uiState.value.wipeAllArmed)

    account.subject.value = ACCOUNT_B
    runCurrent()
    assertFalse(viewModel.uiState.value.wipeAllArmed)
    assertTrue(viewModel.uiState.value.canWipeAll)

    viewModel.onWipeAllDriveFiles()
    runCurrent()
    assertEquals(0, account.wipes)
    assertTrue(viewModel.uiState.value.wipeAllArmed)

    viewModel.onWipeAllDriveFiles()
    runCurrent()
    assertEquals(listOf(ACCOUNT_B), account.wipedFor)
  }

  @Test
  fun theLinkGoingOffAndBackOnWhileArmedDisarmsTheWipe() = runTest {
    val account = FakeAccountDrive(linked = true)
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()
    viewModel.onWipeAllDriveFiles()

    account.subject.value = null
    runCurrent()
    account.subject.value = ACCOUNT_A
    runCurrent()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(0, account.wipes)
    assertTrue(viewModel.uiState.value.wipeAllArmed)
  }

  @Test
  fun aSecondTapWhileTheWipeRunsStartsNothing() = runTest {
    val account = FakeAccountDrive(linked = true).apply { gate = CompletableDeferred() }
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(SyncToolsRun.WipeAll, viewModel.uiState.value.running)
    assertEquals(1, account.wipes)
    assertFalse(viewModel.uiState.value.canWipeAll)

    account.gate?.complete(Unit)
    runCurrent()
    assertNull(viewModel.uiState.value.running)
    assertTrue(viewModel.uiState.value.canWipeAll)
  }

  @Test
  fun aFailedWipeOfTheWholeFolderKeepsTheCodeTheCountAndWhatIsLeft() = runTest {
    val account =
        FakeAccountDrive(linked = true).apply {
          result = AllFilesWipe(DriveWipe.Failed("offline", deleted = 2), remaining = 5)
        }
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(account.result, viewModel.uiState.value.lastWipeAll)
    assertEquals(
        listOf("sync:debug:wipe_all.start", "sync:debug:wipe_all.end:failed:offline:2:left:5"),
        log.lines,
    )
    assertTrue(viewModel.uiState.value.canWipeAll)
  }

  @Test
  fun anUnreadableSecondListingIsLoggedAsUnknown() = runTest {
    val account =
        FakeAccountDrive(linked = true).apply {
          result = AllFilesWipe(DriveWipe.Deleted(3), remaining = null)
        }
    val viewModel = viewModel(backend = null, accountDrive = account)
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals("sync:debug:wipe_all.end:3:left:unknown", log.lines.last())
  }

  @Test
  fun anyOtherActionDisarmsTheWipeOfTheWholeFolder() = runTest {
    val actions: List<(SyncToolsViewModel) -> Unit> =
        listOf(
            { it.onRefresh() },
            { it.onRunCycle() },
            { it.onMarkerTargetChange("x") },
            { it.onChangeThreshold(3) },
            { it.onResetOverrides() },
            { it.onDeleteDriveFiles() },
            { it.onResetAccountStore() },
        )
    actions.forEach { other ->
      val account = FakeAccountDrive(linked = true)
      val viewModel = viewModel(FakeBackend(), accountDrive = account) { StoreReset.Readable }
      runCurrent()
      viewModel.onWipeAllDriveFiles()
      assertTrue(viewModel.uiState.value.wipeAllArmed)

      other(viewModel)
      runCurrent()
      assertFalse(viewModel.uiState.value.wipeAllArmed)

      viewModel.onWipeAllDriveFiles()
      runCurrent()
      assertEquals(0, account.wipes)
    }
  }

  @Test
  fun theWholeFolderWipeAndTheDatasetWipeAreNeverArmedTogether() = runTest {
    val viewModel =
        viewModel(backend = FakeBackend(), accountDrive = FakeAccountDrive(linked = true))
    runCurrent()

    viewModel.onDeleteDriveFiles()
    viewModel.onWipeAllDriveFiles()
    assertTrue(viewModel.uiState.value.wipeAllArmed)
    assertFalse(viewModel.uiState.value.wipeArmed)

    viewModel.onDeleteDriveFiles()
    assertTrue(viewModel.uiState.value.wipeArmed)
    assertFalse(viewModel.uiState.value.wipeAllArmed)
  }

  @Test
  fun withAGoogleDatasetTheWholeFolderWipeRefreshesTheReadingAfterwards() = runTest {
    val backend = FakeBackend()
    val account = FakeAccountDrive(linked = true)
    val viewModel = viewModel(backend, accountDrive = account)
    runCurrent()
    val readsBefore = backend.reads

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertEquals(1, account.wipes)
    assertEquals(0, backend.wipes)
    assertEquals(readsBefore + 1, backend.reads)
  }

  @Test
  fun aRunOfTheDatasetBlocksTheWholeFolderWipe() = runTest {
    val backend = FakeBackend().apply { gate = CompletableDeferred() }
    val account = FakeAccountDrive(linked = true)
    val viewModel = viewModel(backend, accountDrive = account)
    runCurrent()
    viewModel.onRunCycle()
    runCurrent()

    viewModel.onWipeAllDriveFiles()
    viewModel.onWipeAllDriveFiles()
    runCurrent()

    assertFalse(viewModel.uiState.value.wipeAllArmed)
    assertEquals(0, account.wipes)
  }

  private fun wiped(deleted: Int, left: Int) =
      AllFilesWipe(DriveWipe.Deleted(deleted), remaining = left)

  private fun TestScope.viewModel(
      backend: SyncToolsBackend?,
      accountDrive: AccountDriveTools? = null,
      discardAccountStore: (suspend () -> StoreReset)? = null,
  ) =
      SyncToolsViewModel(
          backend,
          controls,
          log,
          backgroundScope,
          discardAccountStore,
          accountDrive,
      )
}

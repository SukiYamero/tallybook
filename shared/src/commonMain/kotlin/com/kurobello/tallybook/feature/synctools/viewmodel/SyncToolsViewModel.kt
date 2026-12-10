package com.kurobello.tallybook.feature.synctools.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.sync.debug.AccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.AllFilesWipe
import com.kurobello.tallybook.core.data.sync.debug.DriveReading
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.LocalSyncSnapshot
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.data.sync.debug.PoisonUpload
import com.kurobello.tallybook.core.data.sync.debug.StoreReset
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugLog
import com.kurobello.tallybook.core.data.sync.debug.SyncOverrides
import com.kurobello.tallybook.core.data.sync.debug.SyncToolsBackend
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.toOutcome
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the person asked the screen to run and is still waiting for. */
internal enum class SyncToolsRun {
  Cycle,
  Compaction,
  Wipe,
  WipeAll,
  PoisonUpload,
  PoisonDelete,
}

/** The one deletion that has been tapped once and runs on the next tap. */
internal enum class SyncToolsArm {
  Wipe,
  WipeAll,
  PoisonDelete,
  ResetAccountStore,
}

/** How the last poison upload ended; a [kind] of `null` is the valid erase marker. */
internal data class PoisonUploadResult(val kind: PoisonKind?, val result: PoisonUpload)

internal data class SyncToolsUiState(
    val hasGoogleDataset: Boolean = false,
    val googleSubject: String? = null,
    val armedSubject: String? = null,
    val statusCode: String? = null,
    val local: LocalSyncSnapshot? = null,
    val drive: DriveReading? = null,
    val overrides: SyncOverrides = SyncOverrides(),
    val running: SyncToolsRun? = null,
    val refreshing: Boolean = false,
    val lastRunCode: String? = null,
    val armed: SyncToolsArm? = null,
    val lastWipe: DriveWipe? = null,
    val lastWipeAll: AllFilesWipe? = null,
    val markerTarget: String = "",
    val lastPoisonUpload: PoisonUploadResult? = null,
    val lastPoisonDelete: DriveWipe? = null,
    val canResetAccountStore: Boolean = false,
    val lastAccountStoreReset: StoreReset? = null,
) {
  val wipeArmed: Boolean
    get() = armed == SyncToolsArm.Wipe

  val wipeAllArmed: Boolean
    get() = armed == SyncToolsArm.WipeAll

  val poisonDeleteArmed: Boolean
    get() = armed == SyncToolsArm.PoisonDelete

  val resetAccountStoreArmed: Boolean
    get() = armed == SyncToolsArm.ResetAccountStore

  /** The poison files the last Drive reading listed, which the delete action would remove. */
  val poisonFileCount: Int
    get() = (drive as? DriveReading.Inspected)?.inspection?.poisonFiles ?: 0

  /** The datasets the last Drive reading found named by a listed file, to aim a marker at. */
  val listedDatasetIds: List<DatasetId>
    get() = (drive as? DriveReading.Inspected)?.inspection?.datasetIds.orEmpty()

  val canRun: Boolean
    get() = hasGoogleDataset && running == null

  val canRefresh: Boolean
    get() = hasGoogleDataset && !refreshing

  val googleLinked: Boolean
    get() = googleSubject != null

  val canWipeAll: Boolean
    get() = googleLinked && running == null
}

@Suppress("TooManyFunctions")
internal interface SyncToolsActions {
  fun onRefresh()

  fun onRunCycle()

  fun onRunCompaction()

  /** The first call arms the deletion and the next one runs it; any other action disarms. */
  fun onDeleteDriveFiles()

  /**
   * Deletes every Tallybook file of the linked account's Drive folder, whatever dataset it belongs
   * to. The first call arms it for the account then linked and the next one runs it; any other
   * action, and any change of the linked account, disarms. It needs a Google link but no open
   * dataset.
   */
  fun onWipeAllDriveFiles()

  fun onUploadPoison(kind: PoisonKind)

  fun onMarkerTargetChange(text: String)

  /** Plants a valid erase marker naming the typed or picked dataset ID. */
  fun onPlantEraseMarker()

  /**
   * The first call arms the deletion, showing how many poison files are listed, and the next one
   * runs it; any other action disarms. It never deletes a good dataset file.
   */
  fun onDeletePoisonFiles()

  fun onChangeThreshold(count: Int?)

  fun onDelayCheckpoint(point: SyncCheckpoint?)

  fun onDelayDuration(duration: Duration)

  fun onDelayOnlyInCompaction(enabled: Boolean)

  fun onForceHashMismatch(enabled: Boolean)

  fun onResetOverrides()

  /**
   * The first call arms the discard of an unreadable device account store and the next one runs it;
   * any other action disarms. A readable store is never changed.
   */
  fun onResetAccountStore()
}

/**
 * The Sync tools screen of a debug build. [backend] is `null` while no Google dataset is open. Runs
 * go through the coordinator, so they queue behind any automatic cycle instead of racing it.
 * [accountDrive] works on the linked account's Drive with or without an open dataset.
 */
@Suppress("TooManyFunctions")
internal class SyncToolsViewModel(
    private val backend: SyncToolsBackend?,
    private val controls: SyncDebugControls,
    private val log: SyncDebugLog,
    scope: CoroutineScope? = null,
    private val discardUnreadableAccountStore: (suspend () -> StoreReset)? = null,
    private val accountDrive: AccountDriveTools? = null,
) : ViewModel(), SyncToolsActions {

  private val coroutineScope = scope ?: viewModelScope

  val uiState: StateFlow<SyncToolsUiState>
    field =
        MutableStateFlow(
            SyncToolsUiState(
                hasGoogleDataset = backend != null,
                canResetAccountStore = discardUnreadableAccountStore != null,
            )
        )

  init {
    controls.overrides
        .onEach { overrides -> uiState.update { it.copy(overrides = overrides) } }
        .launchIn(coroutineScope)
    accountDrive
        ?.googleSubject
        ?.onEach { subject ->
          uiState.update { it.copy(googleSubject = subject).disarmedIfAccountMoved() }
        }
        ?.launchIn(coroutineScope)
    backend
        ?.status
        ?.onEach { status -> uiState.update { it.copy(statusCode = status.toOutcome().code) } }
        ?.launchIn(coroutineScope)
    onRefresh()
  }

  override fun onRefresh() {
    disarmDeletes()
    val source = backend ?: return
    if (!uiState.value.canRefresh) return
    uiState.update { it.copy(refreshing = true) }
    coroutineScope.launch {
      try {
        reload(source)
      } finally {
        uiState.update { it.copy(refreshing = false) }
      }
    }
  }

  override fun onRunCycle() = run(SyncToolsRun.Cycle)

  override fun onRunCompaction() = run(SyncToolsRun.Compaction)

  private fun run(kind: SyncToolsRun) {
    disarmDeletes()
    val source = backend ?: return
    if (!uiState.value.canRun) return
    uiState.update { it.copy(running = kind) }
    if (kind == SyncToolsRun.Compaction) controls.update { it.copy(compactNow = true) }
    log.line("sync:debug:run.start:${kind.name.lowercase()}")
    coroutineScope.launch {
      var result: SyncStatus? = null
      try {
        result = source.backUpNow()
      } finally {
        if (kind == SyncToolsRun.Compaction) controls.update { it.copy(compactNow = false) }
        val code = result?.toOutcome()?.code
        log.line("sync:debug:run.end:${kind.name.lowercase()}:${code ?: "cancelled"}")
        uiState.update { it.copy(running = null, lastRunCode = code) }
      }
      reload(source)
    }
  }

  override fun onDeleteDriveFiles() {
    val source = backend
    if (source == null || !uiState.value.canRun) return
    if (uiState.value.wipeArmed) {
      wipe(source)
    } else {
      uiState.update { it.copy(armed = SyncToolsArm.Wipe) }
    }
  }

  override fun onWipeAllDriveFiles() {
    val tools = accountDrive
    if (tools == null || !uiState.value.canWipeAll) return
    val state = uiState.value
    val armedFor = state.armedSubject
    if (state.wipeAllArmed && armedFor != null) {
      wipeAll(tools, armedFor)
    } else {
      uiState.update { it.copy(armed = SyncToolsArm.WipeAll, armedSubject = it.googleSubject) }
    }
  }

  override fun onUploadPoison(kind: PoisonKind) = plant(kind, kind.code) { it.uploadPoison(kind) }

  override fun onMarkerTargetChange(text: String) {
    disarmDeletes()
    uiState.update { it.copy(markerTarget = text) }
  }

  override fun onPlantEraseMarker() {
    val target = uiState.value.markerTarget
    if (target.isBlank()) return
    plant(null, ERASE_MARKER_CODE) { it.plantEraseMarker(target) }
  }

  /** The log names only [code]: the dataset a marker names never reaches the debug log. */
  private fun plant(
      kind: PoisonKind?,
      code: String,
      upload: suspend (SyncToolsBackend) -> PoisonUpload,
  ) {
    disarmDeletes()
    val source = backend
    if (source == null || !uiState.value.canRun) return
    uiState.update { it.copy(running = SyncToolsRun.PoisonUpload) }
    log.line("sync:debug:poison.upload.start:$code")
    coroutineScope.launch {
      var result: PoisonUpload? = null
      try {
        result = upload(source)
      } finally {
        log.line("sync:debug:poison.upload.end:$code:${result.logCode()}")
        uiState.update {
          it.copy(
              running = null,
              lastPoisonUpload = result?.let { done -> PoisonUploadResult(kind, done) },
          )
        }
      }
      reload(source)
    }
  }

  override fun onDeletePoisonFiles() {
    val source = backend
    val state = uiState.value
    if (source == null || !state.canRun) return
    when {
      state.poisonDeleteArmed -> deletePoison(source)
      state.poisonFileCount > 0 -> uiState.update { it.copy(armed = SyncToolsArm.PoisonDelete) }
    }
  }

  private fun deletePoison(source: SyncToolsBackend) {
    uiState.update { it.copy(running = SyncToolsRun.PoisonDelete, armed = null) }
    log.line("sync:debug:poison.delete.start")
    coroutineScope.launch {
      var result: DriveWipe? = null
      try {
        result = source.deletePoisonFiles()
      } finally {
        log.line("sync:debug:poison.delete.end:${result.logCode()}")
        uiState.update { it.copy(running = null, lastPoisonDelete = result) }
      }
      reload(source)
    }
  }

  private fun wipe(source: SyncToolsBackend) {
    uiState.update { it.copy(running = SyncToolsRun.Wipe, armed = null) }
    log.line("sync:debug:wipe.start")
    coroutineScope.launch {
      var result: DriveWipe? = null
      try {
        result = source.deleteDatasetDriveFiles()
      } finally {
        log.line("sync:debug:wipe.end:${result.logCode()}")
        uiState.update { it.copy(running = null, lastWipe = result) }
      }
      reload(source)
    }
  }

  private fun wipeAll(tools: AccountDriveTools, subject: String) {
    uiState.update { it.copy(running = SyncToolsRun.WipeAll, armed = null) }
    log.line("sync:debug:wipe_all.start")
    coroutineScope.launch {
      var result: AllFilesWipe? = null
      try {
        result = tools.wipeEveryFile(subject)
      } finally {
        log.line("sync:debug:wipe_all.end:${result.logCode()}")
        uiState.update { it.copy(running = null, lastWipeAll = result) }
      }
      backend?.let { reload(it) }
    }
  }

  override fun onResetAccountStore() {
    val discard = discardUnreadableAccountStore ?: return
    if (!uiState.value.resetAccountStoreArmed) {
      uiState.update { it.copy(armed = SyncToolsArm.ResetAccountStore) }
      return
    }
    uiState.update { it.copy(armed = null) }
    coroutineScope.launch {
      val result = discard()
      log.line("sync:debug:account_store.reset:${result.name.lowercase()}")
      uiState.update { it.copy(lastAccountStoreReset = result) }
    }
  }

  private fun disarmDeletes() = uiState.update { it.copy(armed = null) }

  /** A failed read is shown as a failure code; a developer screen must never take the app down. */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun reload(source: SyncToolsBackend) {
    try {
      val local = source.localState()
      val drive = source.inspectDrive()
      uiState.update { it.copy(local = local, drive = drive) }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      log.line("sync:debug:refresh.failed:${error::class.simpleName}")
      uiState.update { it.copy(drive = DriveReading.Failed(LOCAL_FAILURE)) }
    }
  }

  override fun onChangeThreshold(count: Int?) = updateControls { it.copy(changeThreshold = count) }

  override fun onDelayCheckpoint(point: SyncCheckpoint?) = updateControls {
    it.copy(delayAt = point)
  }

  override fun onDelayDuration(duration: Duration) = updateControls { it.copy(delay = duration) }

  override fun onDelayOnlyInCompaction(enabled: Boolean) = updateControls {
    it.copy(delayOnlyInCompaction = enabled)
  }

  override fun onForceHashMismatch(enabled: Boolean) = updateControls {
    it.copy(forceHashMismatch = enabled)
  }

  override fun onResetOverrides() {
    disarmDeletes()
    controls.reset()
  }

  private fun updateControls(transform: (SyncOverrides) -> SyncOverrides) {
    disarmDeletes()
    controls.update(transform)
  }
}

private fun PoisonUpload?.logCode(): String =
    when (this) {
      null -> "cancelled"
      PoisonUpload.Uploaded -> "ok"
      is PoisonUpload.Failed -> "failed:$outcome"
    }

private fun DriveWipe?.logCode(): String =
    when (this) {
      null -> "cancelled"
      is DriveWipe.Deleted -> count.toString()
      is DriveWipe.Failed -> "failed:$outcome:$deleted"
    }

/** A wipe armed for one account must not stay armed once the link has been anything else. */
private fun SyncToolsUiState.disarmedIfAccountMoved(): SyncToolsUiState =
    if (wipeAllArmed && armedSubject != googleSubject) copy(armed = null) else this

private fun AllFilesWipe?.logCode(): String =
    this?.let { "${deletion.logCode()}:left:${remaining ?: "unknown"}" } ?: "cancelled"

private const val LOCAL_FAILURE = "local_storage"
private const val ERASE_MARKER_CODE = "erase_marker"

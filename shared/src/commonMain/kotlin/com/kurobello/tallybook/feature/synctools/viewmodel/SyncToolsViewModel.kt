package com.kurobello.tallybook.feature.synctools.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.sync.debug.DriveReading
import com.kurobello.tallybook.core.data.sync.debug.DriveWipe
import com.kurobello.tallybook.core.data.sync.debug.LocalSyncSnapshot
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugLog
import com.kurobello.tallybook.core.data.sync.debug.SyncOverrides
import com.kurobello.tallybook.core.data.sync.debug.SyncToolsBackend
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
}

internal data class SyncToolsUiState(
    val hasGoogleDataset: Boolean = false,
    val statusCode: String? = null,
    val local: LocalSyncSnapshot? = null,
    val drive: DriveReading? = null,
    val overrides: SyncOverrides = SyncOverrides(),
    val running: SyncToolsRun? = null,
    val refreshing: Boolean = false,
    val lastRunCode: String? = null,
    val wipeArmed: Boolean = false,
    val lastWipe: DriveWipe? = null,
) {
  val canRun: Boolean
    get() = hasGoogleDataset && running == null

  val canRefresh: Boolean
    get() = hasGoogleDataset && !refreshing
}

internal interface SyncToolsActions {
  fun onRefresh()

  fun onRunCycle()

  fun onRunCompaction()

  /** The first call arms the deletion and the next one runs it; any other action disarms. */
  fun onDeleteDriveFiles()

  fun onChangeThreshold(count: Int?)

  fun onDelayCheckpoint(point: SyncCheckpoint?)

  fun onDelayDuration(duration: Duration)

  fun onDelayOnlyInCompaction(enabled: Boolean)

  fun onForceHashMismatch(enabled: Boolean)

  fun onResetOverrides()
}

/**
 * The Sync tools screen of a debug build. [backend] is `null` while no Google dataset is open. Runs
 * go through the coordinator, so they queue behind any automatic cycle instead of racing it.
 */
@Suppress("TooManyFunctions")
internal class SyncToolsViewModel(
    private val backend: SyncToolsBackend?,
    private val controls: SyncDebugControls,
    private val log: SyncDebugLog,
    scope: CoroutineScope? = null,
) : ViewModel(), SyncToolsActions {

  private val coroutineScope = scope ?: viewModelScope

  val uiState: StateFlow<SyncToolsUiState>
    field = MutableStateFlow(SyncToolsUiState(hasGoogleDataset = backend != null))

  init {
    controls.overrides
        .onEach { overrides -> uiState.update { it.copy(overrides = overrides) } }
        .launchIn(coroutineScope)
    backend
        ?.status
        ?.onEach { status -> uiState.update { it.copy(statusCode = status.toOutcome().code) } }
        ?.launchIn(coroutineScope)
    onRefresh()
  }

  override fun onRefresh() {
    disarmWipe()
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
    disarmWipe()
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
    if (uiState.value.wipeArmed) wipe(source) else uiState.update { it.copy(wipeArmed = true) }
  }

  private fun wipe(source: SyncToolsBackend) {
    uiState.update { it.copy(running = SyncToolsRun.Wipe, wipeArmed = false) }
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

  private fun disarmWipe() = uiState.update { it.copy(wipeArmed = false) }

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
    disarmWipe()
    controls.reset()
  }

  private fun updateControls(transform: (SyncOverrides) -> SyncOverrides) {
    disarmWipe()
    controls.update(transform)
  }
}

private fun DriveWipe?.logCode(): String =
    when (this) {
      null -> "cancelled"
      is DriveWipe.Deleted -> count.toString()
      is DriveWipe.Failed -> "failed:$outcome:$deleted"
    }

private const val LOCAL_FAILURE = "local_storage"

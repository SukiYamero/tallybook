package com.kurobello.tallybook.feature.sync.viewmodel

import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.GoogleDataErasure
import com.kurobello.tallybook.core.data.dataset.LocalEraseResult
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/** The part of the sync and dataset layers the D3 sheet drives, narrow enough to fake in tests. */
internal interface BackupsMissingGateway {
  /** The open Google session's backup status; `null` while none is open. */
  val status: Flow<SyncStatus?>

  val transition: StateFlow<TransitionState>

  /** Forgets the verified base and uploads a fresh one; returns when that cycle has ended. */
  suspend fun backUpAgain()

  /**
   * Deletes the Google dataset from this phone; `null` when the transition failed, and a refusal
   * when nothing was changed.
   */
  fun erase(): Deferred<LocalEraseResult?>
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionBackupsMissingGateway(
    private val datasets: ActiveDatasetController,
    transitions: DatasetTransitions,
    private val erasure: GoogleDataErasure,
) : BackupsMissingGateway {
  override val transition: StateFlow<TransitionState> = transitions.state

  override val status: Flow<SyncStatus?> =
      datasets.active.flatMapLatest { active ->
        (active as? ActiveDataset.Open)?.session?.coordinator()?.status ?: flowOf(null)
      }

  override suspend fun backUpAgain() {
    val session = (datasets.active.value as? ActiveDataset.Open)?.session
    session?.coordinator()?.backUpAgain()
  }

  override fun erase(): Deferred<LocalEraseResult?> = erasure.erase()
}

// Only a linked Google session has a coordinator; a scope that closed meanwhile has none either.
private fun DatasetSession.coordinator(): SyncCoordinator? =
    if (syncsToDrive) scope.getOrNull<SyncCoordinator>() else null

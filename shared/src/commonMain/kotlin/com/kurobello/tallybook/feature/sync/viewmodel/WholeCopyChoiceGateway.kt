package com.kurobello.tallybook.feature.sync.viewmodel

import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.choice.ChoicePreviewResult
import com.kurobello.tallybook.core.data.sync.choice.ChoiceResult
import com.kurobello.tallybook.core.data.sync.choice.WholeCopyChoice
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/** The part of the sync and dataset layers the whole-copy sheet drives, narrow enough to fake. */
internal interface WholeCopyChoiceGateway {
  /** The open Google session's backup status; `null` while none is open. */
  val status: Flow<SyncStatus?>

  val transition: StateFlow<TransitionState>

  suspend fun preview(): ChoicePreviewResult

  suspend fun useDriveCopy(): ChoiceResult

  suspend fun keepThisPhone(): ChoiceResult
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionWholeCopyChoiceGateway(
    private val datasets: ActiveDatasetController,
    transitions: DatasetTransitions,
) : WholeCopyChoiceGateway {
  override val transition: StateFlow<TransitionState> = transitions.state

  override val status: Flow<SyncStatus?> =
      datasets.active.flatMapLatest { active ->
        (active as? ActiveDataset.Open)?.session?.googleScopeOf<SyncCoordinator>()?.status
            ?: flowOf(null)
      }

  override suspend fun preview(): ChoicePreviewResult =
      choice()?.preview() ?: ChoicePreviewResult.Failed(retryable = false)

  override suspend fun useDriveCopy(): ChoiceResult =
      choice()?.useDriveCopy() ?: ChoiceResult.Failed(retryable = false)

  override suspend fun keepThisPhone(): ChoiceResult =
      choice()?.keepThisPhone() ?: ChoiceResult.Failed(retryable = false)

  private fun choice(): WholeCopyChoice? =
      (datasets.active.value as? ActiveDataset.Open)?.session?.googleScopeOf<WholeCopyChoice>()
}

// Only a Google session binds these; a guest scope would fail to build them, not return null.
private inline fun <reified T : Any> DatasetSession.googleScopeOf(): T? =
    if (dataset is Dataset.Google) scope.getOrNull<T>() else null

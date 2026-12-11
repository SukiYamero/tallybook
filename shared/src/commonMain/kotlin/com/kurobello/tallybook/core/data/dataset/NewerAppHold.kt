package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.namedDataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** The IDs of the listed files that name [dataset], whatever their kind or state. */
internal fun List<SyncFile>.fileIdsOf(dataset: DatasetId): Set<String> =
    filter { it.namedDataset() == dataset }.mapTo(mutableSetOf()) { it.fileId }

/**
 * The winner whose files a convergence stopped on because they need a newer app, with the IDs of
 * the files the finding was made from. It stands until a run builds or reads other permanent news
 * about them, or until a listing ([listed]) no longer shows one of those files: a replaced base (a
 * compaction) or an erased winner may be readable or gone. A file that only appears next to them
 * does not end it, because every edit of the newer device adds one and each end would run a
 * convergence that fails the same way.
 */
internal class NewerAppHold {
  private class Held(val winner: DatasetId, val files: Set<String>)

  private val held = MutableStateFlow<Held?>(null)

  val winner: StateFlow<DatasetId?> = WinnerView(held)

  fun hold(winner: DatasetId, files: Set<String>) {
    held.value = Held(winner, files)
  }

  fun clear() {
    held.value = null
  }

  /** Ends the finding when [listing], one a cycle took anyway, lacks a file it was made from. */
  fun listed(listing: List<SyncFile>) {
    val current = held.value ?: return
    val now = listing.fileIdsOf(current.winner)
    if (now.isEmpty() || !now.containsAll(current.files)) held.compareAndSet(current, null)
  }

  // The winner of [held], so a reader of the winner can never see the files of another hold.
  @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
  private class WinnerView(private val held: StateFlow<Held?>) : StateFlow<DatasetId?> {
    override val value: DatasetId?
      get() = held.value?.winner

    override val replayCache: List<DatasetId?>
      get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<DatasetId?>): Nothing {
      held.map { it?.winner }.distinctUntilChanged().collect(collector)
      awaitCancellation()
    }
  }
}

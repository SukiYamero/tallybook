package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ConvergenceCheck
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Turns the requests of sync cycles that found a lower dataset's files into a [DatasetConvergence]
 * run ([converge], whose result is `null` when it failed and `false` when it is held) on the app
 * scope. A convergence closes the open session, which completes only once the shell leaves
 * composition, so nothing starts one from the background: a request waits for the foreground.
 * Requests coalesce to the lowest winner, and a cycle asks again on every run, so after a
 * convergence that did not complete nothing is retried until the next foreground or [retryNow]; for
 * a failure that is not held the transition host offers its own Retry meanwhile. While [newerApp]
 * names the winner, only [retryNow] tries again: a foreground cannot change what an app too old for
 * the files can read, until a listing ([listed]) shows that one of them is gone.
 */
internal class DatasetConvergenceTrigger(
    private val converge: (DatasetId) -> Deferred<Boolean?>,
    private val foreground: AppForeground,
    scope: CoroutineScope,
    private val newerApp: StateFlow<DatasetId?> = MutableStateFlow(null),
    private val onListing: (List<SyncFile>) -> Unit = {},
) : ConvergenceCheck {
  private val pending = MutableStateFlow<DatasetId?>(null)
  private val retries = MutableStateFlow(0)

  // The retry count when a convergence last ran; only [serve] touches it.
  private var attemptedAt = 0

  init {
    scope.launch { serve() }
  }

  override fun requested(winner: DatasetId) {
    pending.update { lowest -> if (lowest == null || winner < lowest) winner else lowest }
  }

  override fun needsNewerApp(winner: DatasetId): Boolean = newerApp.value == winner

  override fun listed(files: List<SyncFile>) {
    val held = newerApp.value
    onListing(files)
    // A convergence that stopped on the hold waits for a retry; the cleared hold is one.
    if (held != null && newerApp.value == null) retryNow()
  }

  /** Lets a convergence that did not complete run again at the next request: Back up now. */
  fun retryNow() {
    retries.update { it + 1 }
  }

  private suspend fun serve() {
    while (true) {
      pending.filterNotNull().first()
      foreground.isForeground.first { it }
      val winner = pending.getAndUpdate { null }
      if (winner != null && !isFutile(winner)) {
        attemptedAt = retries.value
        if (converge(winner).await() != true) awaitRetryWindow()
      }
    }
  }

  // Files that need a newer app stay unreadable until the app is updated, which restarts the
  // process: only a person's Back up now tries again before that.
  private fun isFutile(winner: DatasetId): Boolean =
      newerApp.value == winner && retries.value == attemptedAt

  private suspend fun awaitRetryWindow() {
    val asked = retries.value
    merge(
            foreground.isForeground.dropWhile { it }.dropWhile { !it },
            retries.dropWhile { it == asked },
        )
        .first()
  }
}

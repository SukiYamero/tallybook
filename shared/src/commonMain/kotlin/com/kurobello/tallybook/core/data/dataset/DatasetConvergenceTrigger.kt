package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ConvergenceCheck
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Turns the requests of sync cycles that found a lower dataset's files into a [DatasetConvergence]
 * run ([converge], whose result is `null` when it failed) on the app scope. A convergence closes
 * the open session, which completes only once the shell leaves composition, so nothing starts one
 * from the background: a request waits for the foreground. Requests coalesce to the lowest winner,
 * and a cycle asks again on every run, so after a failed convergence nothing is retried until the
 * next foreground; the transition host offers its own Retry meanwhile.
 */
internal class DatasetConvergenceTrigger(
    private val converge: (DatasetId) -> Deferred<Unit?>,
    private val foreground: AppForeground,
    scope: CoroutineScope,
) : ConvergenceCheck {
  private val pending = MutableStateFlow<DatasetId?>(null)

  init {
    scope.launch { serve() }
  }

  override fun requested(winner: DatasetId) {
    pending.update { lowest -> if (lowest == null || winner < lowest) winner else lowest }
  }

  private suspend fun serve() {
    while (true) {
      pending.filterNotNull().first()
      foreground.isForeground.first { it }
      val winner = pending.getAndUpdate { null } ?: continue
      if (converge(winner).await() == null) awaitNextForeground()
    }
  }

  private suspend fun awaitNextForeground() {
    foreground.isForeground.first { !it }
    foreground.isForeground.first { it }
  }
}

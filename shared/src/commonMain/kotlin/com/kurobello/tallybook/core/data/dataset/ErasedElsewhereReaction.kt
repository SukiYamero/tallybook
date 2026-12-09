package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private class Request(val ids: Set<DatasetId>, val device: String?, val ownsGate: Boolean)

/**
 * The receiver of a sync cycle's "another device erased this account": it stops the account's
 * session and persists the intent, and nothing else. A cycle cannot do the erase (closing its own
 * session joins the cycle, and a close completes only in the foreground), so the work itself is the
 * selection's: the record change this writes makes [DatasetTransitions] finish the reaction the
 * next time the app is in the foreground, through [ErasedElsewhereFinisher].
 */
class ErasedElsewhereReaction
internal constructor(
    private val retained: RetainedDatasetRepository,
    private val gate: ErasureGate,
    private val finisher: ErasedElsewhereFinisher,
    private val transitions: DatasetTransitions,
    scope: CoroutineScope,
) : ErasedElsewhereSink {
  // Requests of one burst merge into one write: the ids add up and the first device name stays.
  private val pending = MutableStateFlow<Map<Dataset.Google, Request>>(emptyMap())
  private val wake = Channel<Unit>(Channel.CONFLATED)

  // Collected on the app scope: the cycle that asks is about to end, and its session may close
  // before the write does.
  init {
    scope.launch { wake.consumeEach { drain() } }
  }

  /** One signal per failed reaction, for the snackbar that offers [retry]. */
  val failures: Flow<Unit>
    get() = finisher.failures

  /** Finishes the reaction again after a failure; the intent on the record is what it runs from. */
  fun retry() = transitions.reselect()

  // The gate is held before the write, not after: the write itself wakes the selection, which may
  // finish and release it before this call returns, and a gate held late would outlive its record.
  override fun requested(owner: Dataset.Google, namedIds: Set<DatasetId>, device: String?) {
    val alreadyHeld = gate.isHeld(owner.subject)
    gate.hold(owner.subject)
    pending.update { current ->
      val earlier = current[owner]
      current +
          (owner to
              Request(
                  ids = earlier?.ids.orEmpty() + namedIds,
                  device = earlier?.device ?: device,
                  ownsGate = earlier?.ownsGate ?: !alreadyHeld,
              ))
    }
    wake.trySend(Unit)
  }

  private suspend fun drain() {
    pending.getAndUpdate { emptyMap() }.forEach { (owner, request) -> write(owner, request) }
  }

  // A failed write is reported by the repository and the next cycle asks again; a request that no
  // longer applies is dropped. Either leaves the gate as it was found, so a dataset that is not
  // being erased is not locked.
  private suspend fun write(owner: Dataset.Google, request: Request) {
    val outcome = retained.markErasedElsewhere(owner.subject, request.ids, request.device)
    val marked = outcome is DataOutcome.Success && outcome.data == ErasedElsewhereMark.Marked
    if (!marked && request.ownsGate) gate.release(owner.subject)
  }
}

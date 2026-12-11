package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Thrown inside a transition when [dataset] could not be opened. */
internal class OpenFailure(val dataset: Dataset, error: DataError) :
    Exception("Could not open $dataset", error)

/**
 * Runs transitions one at a time and owns their published [state]. [selection] and every call to
 * [run] belong to the holder of [operations].
 */
internal class TransitionRunner(
    private val datasets: ActiveDatasetController,
    private val scope: CoroutineScope,
) {
  val state: StateFlow<TransitionState>
    field = MutableStateFlow<TransitionState>(TransitionState.Idle(null))

  val operations = Mutex()

  var selection: StartupSelection? = null
    private set

  fun settle(chosen: StartupSelection) {
    selection = chosen
    state.update { if (it is TransitionState.Idle) TransitionState.Idle(chosen) else it }
  }

  /**
   * Publishes `Working` while [block] runs. A failure runs its cleanups, reopens the guest dataset
   * when none is open, publishes `Failed` with a retry that runs [retry], and returns `null`. A
   * kind that does not [showsFailureScreen] publishes `Idle` instead: its caller reports the
   * failure and starts the retry itself, so no blocking state is left behind.
   */
  suspend fun <T> run(
      kind: TransitionKind,
      retry: suspend TransitionScope.() -> Any?,
      block: suspend TransitionScope.() -> T,
  ): T? {
    val run = Run(kind)
    state.value = TransitionState.Working(kind)
    return runCatching { run.block() }
        .fold(
            onSuccess = { result ->
              state.value = TransitionState.Idle(selection)
              result
            },
            onFailure = { error ->
              withContext(NonCancellable) { rollback(run, error) }
              if (error is CancellationException) {
                state.value = TransitionState.Idle(selection)
                throw error
              }
              state.value =
                  if (kind.showsFailureScreen) failed(kind, retry)
                  else TransitionState.Idle(selection)
              null
            },
        )
  }

  private suspend fun rollback(run: Run, error: Throwable) {
    run.cleanups.asReversed().forEach { cleanup -> runCatching { cleanup() } }
    // A failed guest open already was the attempt to reach the guest dataset.
    val guestOpenFailed = (error as? OpenFailure)?.dataset == Dataset.Guest
    if (!guestOpenFailed && datasets.active.value !is ActiveDataset.Open) {
      runCatching { datasets.ensureOpen(Dataset.Guest) }
    }
  }

  private fun failed(
      kind: TransitionKind,
      retry: suspend TransitionScope.() -> Any?,
  ): TransitionState.Failed {
    lateinit var failed: TransitionState.Failed
    failed =
        TransitionState.Failed(kind) {
          // A second tap on a retry that already started finds the state changed and does nothing.
          if (state.compareAndSet(failed, TransitionState.Working(kind))) {
            scope.launch { operations.withLock { run(kind, retry, retry) } }
          }
        }
    return failed
  }

  private inner class Run(private val kind: TransitionKind) : TransitionScope {
    val cleanups = mutableListOf<suspend () -> Unit>()

    override fun reportProgress(fraction: Float?) {
      val progress = fraction?.coerceIn(0f, 1f)
      state.update {
        if (it is TransitionState.Working && it.kind == kind) it.copy(progress = progress) else it
      }
    }

    override fun onFailure(cleanup: suspend () -> Unit) {
      cleanups += cleanup
    }
  }
}

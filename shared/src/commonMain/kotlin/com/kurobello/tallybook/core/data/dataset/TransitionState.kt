package com.kurobello.tallybook.core.data.dataset

/** Selects the progress and error copy; one entry per kind of work that can switch datasets. */
enum class TransitionKind {
  Startup,
  Switch,
  SignOut,
}

sealed interface TransitionState {
  /** Nothing is switching; [selection] is the last startup selection, `null` before the first. */
  data class Idle(val selection: StartupSelection?) : TransitionState

  /** [progress] is a 0..1 fraction, or `null` when the work cannot say. It has no timeout. */
  data class Working(val kind: TransitionKind, val progress: Float? = null) : TransitionState

  /** The guest dataset is open again when it could be; [retry] runs the same work once more. */
  data class Failed(val kind: TransitionKind, val retry: () -> Unit) : TransitionState
}

interface TransitionScope {
  fun reportProgress(fraction: Float?)

  /**
   * Registers [cleanup] to run, newest first, if the transition fails or is cancelled; it runs
   * before the guest dataset is reopened.
   */
  fun onFailure(cleanup: suspend () -> Unit)
}

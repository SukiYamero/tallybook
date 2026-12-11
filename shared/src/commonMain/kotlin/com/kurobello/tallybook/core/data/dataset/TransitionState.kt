package com.kurobello.tallybook.core.data.dataset

/** Selects the progress and error copy; one entry per kind of work that can switch datasets. */
enum class TransitionKind {
  Startup,
  Switch,
  SignOut,

  /** Reads the account's Drive and the guest data to decide what to offer; nothing changes. */
  AssociationInspect,

  /** Opens a Google dataset that holds only predefined data. */
  AssociationCreate,

  /** Moves this device's data into a new Google dataset. */
  AssociationMove,

  /** Merges the guest data into the open Google dataset. */
  AssociationMerge,

  /** Deletes the retained Google dataset from this phone after its backups disappeared (D3). */
  EraseGoogleData,

  /** Adopts the account's existing dataset and merges this phone's guest data into it. */
  AssociationJoin,

  /** Folds this phone's dataset into the account's lower-ID dataset after a two-copies race. */
  Converge,

  /** Replaces the local rows with Drive's copy after the person chose it. */
  WholeCopyReplace,

  /** Erases the guest data of this phone, offline. */
  EraseGuest,

  /** Erases one Google account's data from this phone and from its Drive. */
  EraseGoogleAccount,

  /** Erases this phone's data of an account that another device erased; it draws no progress. */
  ErasedElsewhere,
}

/**
 * Whether the caller draws all of the kind's progress and failure, so the host shows no blocking
 * screen for it and a failure leaves the state idle: the guest erase runs from a dialog that stays
 * open, and the reaction to an erase made elsewhere reports a failure through a snackbar.
 */
internal val TransitionKind.ownsItsProgress: Boolean
  get() = this == TransitionKind.EraseGuest || this == TransitionKind.ErasedElsewhere

/**
 * Whether a failure of the kind leaves the blocking [TransitionState.Failed] screen with a Retry.
 * The Google erasure reports its failure through a snackbar instead, and its retry is a person's
 * tap on it, so its host draws progress while it runs and nothing after it fails.
 */
internal val TransitionKind.showsFailureScreen: Boolean
  get() = !ownsItsProgress && this != TransitionKind.EraseGoogleAccount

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

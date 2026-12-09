package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * The app-level owner of dataset switching: startup, link and record changes, sign-out and any work
 * that must outlive a session. It runs on [scope], never on a ViewModel or the shell, so closing a
 * session cannot cancel the operation that closed it, and one lock serializes every transition.
 *
 * A close completes only when the shell leaves composition, and the window recomposer is paused
 * while the Activity is stopped. [TransitionState.Working] therefore has no timeout, and nothing
 * that runs in the background starts a close or a switch: a link or record change seen while the
 * app is in the background is applied at the next foreground.
 */
class DatasetTransitions(
    private val datasets: ActiveDatasetController,
    private val accountLinks: AccountLinkRepository,
    private val sources: StartupSources,
    private val foreground: AppForeground,
    private val scope: CoroutineScope,
    private val recovery: StartupRecovery = StartupRecovery.None,
) {
  private val runner = TransitionRunner(datasets, scope)
  private val started = MutableStateFlow(false)
  private val reselections = Channel<Unit>(Channel.CONFLATED)
  private val retryRequested = MutableStateFlow(false)

  // Only touched under the runner's lock.
  private var startupDone = false

  val state: StateFlow<TransitionState>
    get() = runner.state

  /** Idempotent: the Activity composes it on every start over a live process. */
  fun start() {
    if (started.compareAndSet(expect = false, update = true)) scope.launch { observeChanges() }
  }

  /**
   * Re-runs startup selection, for the user's retry of an unreadable account. When the error is a
   * retained dataset whose file is gone, the retry first forgets exactly that record: selection can
   * never recover from it otherwise, the guest data and every other account's record are untouched
   * and the account link stays, so the association offer follows.
   */
  fun retrySelection() {
    retryRequested.value = true
    reselections.trySend(Unit)
  }

  /**
   * Signs out through the account link; the change it causes switches the dataset. A sign-out an
   * erasure still owed is then done, so its flag is cleared.
   */
  fun signOut(): Job =
      runTransition(TransitionKind.SignOut) {
        val outcome = accountLinks.signOut()
        if (outcome is DataOutcome.Failure) throw outcome.error
        sources.retained.clearSignOutPending()
      }

  /**
   * Runs [block] on the app-level scope, publishing [TransitionState.Working] meanwhile. A failure
   * runs the cleanups registered by [block], reopens the guest dataset when none is open and
   * publishes [TransitionState.Failed]; the result is then `null`.
   */
  fun <T> runTransition(
      kind: TransitionKind,
      block: suspend TransitionScope.() -> T,
  ): Deferred<T?> = scope.async { runner.operations.withLock { runner.run(kind, block, block) } }

  private suspend fun observeChanges() {
    val changes =
        combine(
            accountLinks.link.distinctUntilChanged(),
            sources.retained.state.distinctUntilChanged(),
            sources.localAccess.enabled.distinctUntilChanged(),
        ) { _, _, _ ->
        }
    merge(changes, reselections.receiveAsFlow()).conflate().collect { applyInForeground() }
  }

  private suspend fun applyInForeground() {
    while (true) {
      foreground.isForeground.first { it }
      // The app may have left the foreground while this waited for the lock behind a transition.
      val applied =
          runner.operations.withLock {
            val inForeground = foreground.isForeground.value
            if (inForeground) applyLocked()
            inForeground
          }
      if (applied) return
    }
  }

  /**
   * Runs [block] while no transition runs, without publishing any state: for background work that
   * must not interleave with an open or a close but is not itself a transition.
   */
  internal suspend fun <T> exclusively(block: suspend () -> T): T =
      runner.operations.withLock { block() }

  private suspend fun applyLocked() {
    if (!startupDone) {
      val startup: suspend TransitionScope.() -> Unit = {
        recovery.recover(this)
        applySelection(known = null)
        startupDone = true
      }
      runner.run(TransitionKind.Startup, startup, startup)
      return
    }
    if (retryRequested.compareAndSet(expect = true, update = false))
        sources.forgetRetainedWithoutFile(state.value)
    val chosen = select()
    val target = chosen.dataset()
    val session = (datasets.active.value as? ActiveDataset.Open)?.session
    if (session != null && session.dataset == target && session.access == chosen.access()) {
      runner.settle(chosen)
    } else {
      val signsOut =
          session?.dataset is Dataset.Google &&
              session.access == DatasetAccess.Linked &&
              (target == Dataset.Guest || target == session.dataset)
      val kind = if (signsOut) TransitionKind.SignOut else TransitionKind.Switch
      runner.run(kind, { applySelection(known = null) }, { applySelection(known = chosen) })
    }
  }

  private suspend fun applySelection(known: StartupSelection?) {
    val chosen = known ?: select()
    val target = chosen.dataset()
    datasets
        .ensureOpen(target, chosen.access())
        .fold(onSuccess = {}, onFailure = { throw OpenFailure(target, it) })
    runner.settle(chosen)
  }

  private suspend fun select(): StartupSelection {
    val link = accountLinks.link.first()
    val store = sources.retained.state.first()
    val signOutPending = sources.retained.signOutPending.first()
    sources.mirrorLastActive(link, store)
    sources.forgetStaleSignOut(link, signOutPending)
    // The setting is read only while signed out, so a broken one never blocks a linked device.
    val localAccess =
        if (link.accountLink() == AccountLink.Guest) sources.localAccess.enabled.first()
        else DataOutcome.Success(false)
    val withoutGuestData =
        selectStartup(link, store, false, localAccess, signOutPending, sources.googleFileExists)
    val linkedOpen =
        withoutGuestData is StartupSelection.OpenGoogle &&
            withoutGuestData.access == DatasetAccess.Linked
    if (!linkedOpen) return withoutGuestData
    // A failed read is already reported by the source and only decides the merge offer, so it
    // never blocks opening the Google dataset.
    val guestHasUserData = sources.guestUserData.hasUserData().fold({ it }, { false })
    return selectStartup(
        link,
        store,
        guestHasUserData,
        localAccess,
        signOutPending,
        sources.googleFileExists,
    )
  }
}

/**
 * `last` mirrors the linked account: it is that account while it has a record and empty otherwise,
 * so the setting later reopens exactly the account that was active, and an account linked without a
 * dataset never makes a sign-out open another account's data. A failed write is reported by the
 * repository and never delays the open.
 */
private suspend fun StartupSources.mirrorLastActive(
    link: DataOutcome<AccountLink>,
    store: DataOutcome<RetainedState>,
) {
  val subject = (link.accountLink() as? AccountLink.Google)?.account?.subject
  val state = (store as? DataOutcome.Success)?.data
  if (subject != null && state != null) {
    val mirrored = subject.takeIf { state.recordOf(it) != null }
    if (state.lastActive != mirrored) retained.setLastActive(mirrored)
  }
}

/**
 * A sign-out that an erasure owed is stale once the link is no longer that account's: the person
 * signed out, or into another account, and must never be signed out of that one. A failed clear
 * leaves the flag and is reported by the repository.
 */
private suspend fun StartupSources.forgetStaleSignOut(
    link: DataOutcome<AccountLink>,
    signOutPending: DataOutcome<String?>,
) {
  val owed = (signOutPending as? DataOutcome.Success)?.data ?: return
  val current = link.accountLink() ?: return
  if ((current as? AccountLink.Google)?.account?.subject != owed) retained.clearSignOutPending()
}

private suspend fun StartupSources.forgetRetainedWithoutFile(state: TransitionState) {
  val current = (state as? TransitionState.Idle)?.selection as? StartupSelection.GuestWithError
  val missing = current?.reason as? DataError.RetainedDatasetFileMissing ?: return
  // Both are read again: the file may have reappeared and the record may have changed or been
  // marked since the selection that reported it.
  val record =
      (retained.state.first() as? DataOutcome.Success)
          ?.data
          ?.recordOf(missing.dataset.subject)
          ?.takeIf { it.dataset == missing.dataset && !it.googleErasePending }
  // A failed clear leaves the record, and the selection that follows reports the same error.
  if (record != null && !googleFileExists(record.dataset)) {
    retained.clear(record.dataset.subject, ClearAuthority.LocalErase)
  }
}

private fun DataOutcome<AccountLink>.accountLink(): AccountLink? =
    (this as? DataOutcome.Success)?.data

private fun StartupSelection.dataset(): Dataset =
    when (this) {
      is StartupSelection.OpenGoogle -> dataset
      is StartupSelection.OpenGuest,
      is StartupSelection.ErasePending,
      is StartupSelection.GuestWithError -> Dataset.Guest
    }

private fun StartupSelection.access(): DatasetAccess =
    when (this) {
      is StartupSelection.OpenGoogle -> access
      is StartupSelection.OpenGuest,
      is StartupSelection.ErasePending,
      is StartupSelection.GuestWithError -> DatasetAccess.Linked
    }

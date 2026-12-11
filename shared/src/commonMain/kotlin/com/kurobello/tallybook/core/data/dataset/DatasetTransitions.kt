package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
@Suppress("TooManyFunctions", "LongParameterList") // One entry per kind of transition.
class DatasetTransitions
internal constructor(
    private val datasets: ActiveDatasetController,
    private val accountLinks: AccountLinkRepository,
    private val sources: StartupSources,
    private val foreground: AppForeground,
    private val scope: CoroutineScope,
    private val stuckJoins: UpdateRequiredLedger,
    private val recovery: StartupRecovery = StartupRecovery.None,
    private val erasedElsewhere: ErasedElsewhereFinisher? = null,
    private val owedSignOut: OwedSignOut = OwedSignOut(sources.retained, accountLinks),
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
    if (started.compareAndSet(expect = false, update = true)) {
      scope.launch { observeChanges() }
      scope.launch { sweepStuckJoins() }
    }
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
   * Re-runs the selection without forgetting anything, for the retry of the reaction to an erase
   * made elsewhere: while the intent is still on the record, the selection finishes it again.
   */
  internal fun reselect() {
    reselections.trySend(Unit)
  }

  /**
   * Signs out through the account link; the change it causes switches the dataset. A sign-out an
   * erasure still owed is then done, so its flag is cleared. While the linked account holds a guest
   * claim the sign-out is refused and nothing changes, because new guest data would mix with the
   * safety copy. The result is `null` when the transition failed.
   */
  fun signOut(): Deferred<SignOutResult?> = scope.async {
    runner.operations.withLock {
      signOutRefusal()?.let {
        return@withLock SignOutResult.Refused(it)
      }
      // The Failed screen's Retry runs this same block, so a claim that appeared since is
      // checked again and never signed out over.
      val signOut: suspend TransitionScope.() -> SignOutResult = {
        val refusal = signOutRefusal()
        if (refusal != null) {
          SignOutResult.Refused(refusal)
        } else {
          linkedSubject()?.let { stuckJoins.forget(it) }
          val outcome = accountLinks.signOut()
          if (outcome is DataOutcome.Failure) throw outcome.error
          owedSignOut.finish()
          SignOutResult.SignedOut
        }
      }
      runner.run(TransitionKind.SignOut, signOut, signOut)
    }
  }

  private suspend fun linkedSubject(): String? =
      ((accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google)
          ?.account
          ?.subject

  // The stuck-join entry of an account the person left is not theirs to keep: it would pin a Drive
  // dataset and its file IDs to an account that no longer signs in on this phone. Sweeping from the
  // link itself, at start and on every change, also covers a kill after the link cleared and a
  // forget that failed, which a forget at the moment of leaving cannot.
  private suspend fun sweepStuckJoins() {
    accountLinks.link
        .filterIsInstance<DataOutcome.Success<AccountLink>>()
        .map { (it.data as? AccountLink.Google)?.account?.subject }
        .distinctUntilChanged()
        .collect { linked -> stuckJoins.forgetExcept(linked) }
  }

  // An unreadable link or store refuses too: a refusal loses nothing, a sign-out over an
  // unverified migration can.
  private suspend fun signOutRefusal(): SignOutRefusal? =
      when (val link = accountLinks.link.first()) {
        is DataOutcome.Failure -> SignOutRefusal.StorageUnreadable
        is DataOutcome.Success ->
            (link.data as? AccountLink.Google)?.let { claimRefusal(it.account.subject) }
      }

  private suspend fun claimRefusal(subject: String): SignOutRefusal? =
      when (val store = sources.retained.state.first()) {
        is DataOutcome.Failure -> SignOutRefusal.StorageUnreadable
        is DataOutcome.Success ->
            SignOutRefusal.MigrationPending.takeIf {
              store.data.recordOf(subject)?.guestClaim == GuestClaim.Moved
            }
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
            // A new sign-in clears the owed flag without changing the link when it is the same
            // account's, and that alone ends the window.
            sources.retained.signOutPending.distinctUntilChanged(),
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
      // Startup only opens the guest for an intent that recovery could not finish; the reaction
      // itself runs as its own transition, which draws no blocking screen.
      if (erasedElsewhere != null && runner.selection is StartupSelection.FinishErasedElsewhere) {
        reselections.trySend(Unit)
      }
      return
    }
    if (retryRequested.compareAndSet(expect = true, update = false))
        sources.forgetRetainedWithoutFile(state.value)
    val chosen = select()
    if (chosen is StartupSelection.FinishErasedElsewhere && erasedElsewhere != null) {
      finishErasedElsewhere(erasedElsewhere, chosen)
      return
    }
    val target = chosen.dataset()
    val session = (datasets.active.value as? ActiveDataset.Open)?.session
    if (session != null && session.dataset == target) {
      runner.settle(chosen)
    } else {
      val signsOut = session?.dataset is Dataset.Google && target == Dataset.Guest
      val kind = if (signsOut) TransitionKind.SignOut else TransitionKind.Switch
      runner.run(kind, { applySelection(known = null) }, { applySelection(known = chosen) })
    }
  }

  // Entered only for a selection that names an intent, so a no-op never publishes a state. The
  // selection is settled first: a failure then leaves it idle on the intent, not on the dataset
  // that was open before.
  private suspend fun finishErasedElsewhere(
      finisher: ErasedElsewhereFinisher,
      chosen: StartupSelection.FinishErasedElsewhere,
  ) {
    val finish: suspend TransitionScope.() -> Unit = {
      runner.settle(chosen)
      finisher.finish(chosen.record.dataset.subject)
      applySelection(known = null)
    }
    runner.run(TransitionKind.ErasedElsewhere, finish, finish)
  }

  private suspend fun applySelection(known: StartupSelection?) {
    val chosen = known ?: select()
    val target = chosen.dataset()
    datasets.ensureOpen(target).fold(onSuccess = {}, onFailure = { throw OpenFailure(target, it) })
    if (chosen is StartupSelection.OpenGoogle) recovery.finishConvergence(chosen.dataset)
    runner.settle(chosen)
  }

  private suspend fun select(): StartupSelection {
    val link = accountLinks.link.first()
    val store = sources.retained.state.first()
    val signOutPending = sources.retained.signOutPending.first()
    sources.forgetStaleSignOut(link, signOutPending)
    val withoutGuestData =
        selectStartup(link, store, false, signOutPending, sources.googleFileExists)
    if (withoutGuestData !is StartupSelection.OpenGoogle) return withoutGuestData
    return selectStartup(
        link,
        store,
        sources.guestHasUserData(),
        signOutPending,
        sources.googleFileExists,
    )
  }
}

// A failed read is already reported by the source and only decides the merge offer, so it never
// blocks opening the Google dataset.
private suspend fun StartupSources.guestHasUserData(): Boolean =
    guestUserData.hasUserData().fold({ it }, { false })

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
          ?.takeIf { it.dataset == missing.dataset && !it.eraseLocked }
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
      is StartupSelection.FinishErasedElsewhere,
      is StartupSelection.GuestWithError -> Dataset.Guest
    }

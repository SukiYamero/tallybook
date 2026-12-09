package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private sealed interface HostRetry {
  data object None : HostRetry

  /** The run failed and the host shows its retry screen. */
  data class Failed(val owner: Dataset.Google) : HostRetry

  /** The host's retry is running. */
  data class Running(val owner: Dataset.Google) : HostRetry
}

private data class PendingProblem(val id: DatasetId, val problem: ErasureProblem)

/** What the pending sheet holds back: entries the person postponed and the last failed retry. */
private data class PendingHolds(
    val postponed: Set<DatasetId> = emptySet(),
    val problem: PendingProblem? = null,
)

/**
 * The states of the Google erasure and of an unfinished one, with no screen attached. It lives
 * outside the session scope: the erasure closes the session it was started from, and its progress
 * and failure are drawn by the transition host.
 *
 * Everything that touches Google or Drive starts from a person's action and runs through the
 * dataset transitions. A completed erasure signs out by itself, so [ErasureStep.Done] navigates
 * nowhere. There is no way to abandon an unfinished erasure: it is finished or it stays pending.
 */
@Suppress("TooManyFunctions") // One entry per action of the flow, plus the pending sheet.
internal class ErasureViewModel(
    private val gateway: ErasureGateway,
    private val foreground: AppForeground,
    scope: CoroutineScope? = null,
) : ViewModel(), ErasureActions, ErasureEntry {

  private val coroutineScope = scope ?: viewModelScope
  private val step = MutableStateFlow<ErasureStep>(ErasureStep.Idle)
  private val holds = MutableStateFlow(PendingHolds())
  private var hostRetry: HostRetry = HostRetry.None

  // The preflight, the authentication and the erasure: at most one runs, so a tap fires once.
  private var work: Job? = null
  private var refresh: Job? = null

  // Idle only: the selection that is current while a transition runs is not known yet.
  private val selection: StateFlow<StartupSelection?> =
      gateway.transition
          .filterIsInstance<TransitionState.Idle>()
          .map { it.selection }
          .stateIn(coroutineScope, SharingStarted.Eagerly, null)

  override val pending: StateFlow<List<PendingErase>> =
      combine(gateway.markedOwners, gateway.linkedSubject, selection) { owners, linked, selection ->
            val active = (selection as? StartupSelection.ErasePending)?.dataset?.subject
            owners.map { PendingErase(it, it.subject == linked, it.subject == active) }
          }
          .stateIn(coroutineScope, SharingStarted.Eagerly, emptyList())

  val uiState: StateFlow<ErasureUiState> =
      combine(step, holds, pending, foreground.isForeground, gateway.transition) {
              step,
              holds,
              pending,
              isForeground,
              transition ->
            ErasureUiState(step, sheetOf(step, holds, pending, isForeground, transition))
          }
          .stateIn(coroutineScope, SharingStarted.Eagerly, ErasureUiState())

  init {
    coroutineScope.launch {
      foreground.isForeground
          .filter { !it }
          .collect { holds.update { it.copy(postponed = emptySet()) } }
    }
    coroutineScope.launch {
      pending.collect { entries ->
        val ids = entries.mapTo(mutableSetOf()) { it.owner.id }
        holds.update { held ->
          held.copy(
              postponed = held.postponed intersect ids,
              problem = held.problem?.takeIf { it.id in ids },
          )
        }
      }
    }
    coroutineScope.launch { gateway.online.distinctUntilChanged().collect { refreshExplain() } }
    coroutineScope.launch { gateway.transition.collect { observeHostRetry(it) } }
  }

  override fun start() {
    if (step.value != ErasureStep.Idle || isBusy()) return
    work = coroutineScope.launch { step.value = preflightStep() }
  }

  override fun continueToFinal() {
    val current = step.value as? ErasureStep.Explain ?: return
    if (!current.canContinue || isBusy()) return
    refresh?.cancel()
    step.value = ErasureStep.ConfirmFinal(current.copy(problem = null))
  }

  override fun cancel() {
    when (val current = step.value) {
      is ErasureStep.Explain -> {
        refresh?.cancel()
        step.value = ErasureStep.Idle
      }
      is ErasureStep.ConfirmFinal -> step.value = current.explain
      else -> Unit
    }
  }

  override fun dismissResult() {
    if (step.value is ErasureStep.Done) step.value = ErasureStep.Idle
  }

  override fun confirm() {
    val current = step.value as? ErasureStep.ConfirmFinal ?: return
    val owner = current.explain.owner ?: return
    step.value = ErasureStep.Authenticating
    work = coroutineScope.launch {
      when (val result = gateway.reauthenticate(owner)) {
        is GoogleAccessResult.Failure ->
            step.value = current.explain.copy(problem = result.error.toProblem())
        is GoogleAccessResult.Success -> eraseIfUnchanged(current.explain, owner)
      }
    }
  }

  override fun retry() {
    if (step.value != ErasureStep.Idle || isBusy()) return
    val entry = pending.value.firstOrNull { it.ownerSignedIn } ?: return
    // A tap from Profile after "Ahora no" brings the sheet back, so a failure is never silent.
    holds.update { it.copy(postponed = it.postponed - entry.owner.id, problem = null) }
    step.value = ErasureStep.Authenticating
    work = coroutineScope.launch {
      when (val result = gateway.reauthenticate(entry.owner)) {
        is GoogleAccessResult.Failure -> {
          result.error.toProblem()?.let { problem ->
            holds.update { it.copy(problem = PendingProblem(entry.owner.id, problem)) }
          }
          step.value = ErasureStep.Idle
        }
        is GoogleAccessResult.Success ->
            // Erasing acts on the linked account, which must still be the one that proved it.
            if (gateway.linkedSubject.first() == entry.owner.subject) {
              erase(entry.owner)
            } else {
              step.value = ErasureStep.Idle
            }
      }
    }
  }

  override fun signInAsOwner() {
    val entry = signInTarget()?.takeIf { step.value == ErasureStep.Idle && !isBusy() } ?: return
    // Signing out is the way to sign in with the owner: the welcome screen offers every account.
    // The sheet stays closed until the next foreground.
    holds.update { it.copy(postponed = it.postponed + entry.owner.id) }
    work = coroutineScope.launch { gateway.signOutLinkedAccount() }
  }

  override fun notNow() {
    val shown = currentSheet() ?: return
    holds.update { it.copy(postponed = it.postponed + shown.entry.owner.id, problem = null) }
  }

  /**
   * The person confirmed what [confirmed] lists, so the erasure runs only if the preflight still
   * lists exactly that: anything else returns to the confirmation with what it says now.
   */
  private suspend fun eraseIfUnchanged(confirmed: ErasureStep.Explain, owner: Dataset.Google) {
    val fresh = gateway.preflight()
    if (fresh is ErasePreflight.Ready && fresh.owner == owner && fresh.facts == confirmed.facts) {
      erase(owner)
    } else {
      step.value = fresh.toStep().withEmail(gateway.linkedEmail())
    }
  }

  private suspend fun erase(owner: Dataset.Google) {
    step.value = ErasureStep.Running
    val outcome = gateway.erase().await()
    if (outcome is ErasureOutcome.Incomplete) {
      holds.update { it.copy(postponed = it.postponed - owner.id, problem = null) }
    }
    // A failed run is the host's retry screen: its retry resumes the erasure without this flow.
    if (outcome == null) hostRetry = HostRetry.Failed(owner)
    val message = outcome?.message()
    step.value = if (message != null) ErasureStep.Done(message) else ErasureStep.Idle
  }

  // The host's retry of a failed run is not seen by [erase]. When it ends with the account signed
  // out and no marker left, the erasure did complete, and the person still gets its message.
  private suspend fun observeHostRetry(state: TransitionState) {
    val failed = hostRetry as? HostRetry.Failed
    val running = hostRetry as? HostRetry.Running
    when {
      failed != null &&
          state is TransitionState.Working &&
          state.kind == TransitionKind.EraseGoogleAccount ->
          hostRetry = HostRetry.Running(failed.owner)
      running != null && state is TransitionState.Idle -> {
        hostRetry = HostRetry.None
        val owner = running.owner
        val erased =
            owner !in gateway.markedOwners.first() && gateway.linkedSubject.first() != owner.subject
        if (erased && step.value == ErasureStep.Idle) {
          step.value = ErasureStep.Done(ErasureMessage.Erased)
        }
      }
    }
  }

  // Offline is re-read while the confirmation is open: the preflight reads nothing offline, so its
  // facts are only known once the phone is back online.
  private fun refreshExplain() {
    val current = step.value as? ErasureStep.Explain ?: return
    refresh?.cancel()
    refresh = coroutineScope.launch {
      val next = preflightStep()
      if (step.value == current) step.value = next
    }
  }

  private suspend fun preflightStep(): ErasureStep =
      gateway.preflight().toStep().withEmail(gateway.linkedEmail())

  private fun signInTarget(): PendingErase? =
      currentSheet()?.entry?.takeIf { !it.ownerSignedIn }
          ?: pending.value.firstOrNull { !it.ownerSignedIn }

  private fun currentSheet(): PendingSheet? =
      sheetOf(
          step.value,
          holds.value,
          pending.value,
          foreground.isForeground.value,
          gateway.transition.value,
      )

  private fun isBusy(): Boolean = work?.isActive == true
}

// Once per foreground for every pending entry, one sheet at a time; it never shows over another
// flow, a running transition or its failure dialog.
private fun sheetOf(
    step: ErasureStep,
    holds: PendingHolds,
    pending: List<PendingErase>,
    isForeground: Boolean,
    transition: TransitionState,
): PendingSheet? {
  val idle = isForeground && step == ErasureStep.Idle && transition is TransitionState.Idle
  val entry = pending.firstOrNull { it.owner.id !in holds.postponed }
  return if (idle && entry != null) {
    PendingSheet(entry, holds.problem?.takeIf { it.id == entry.owner.id }?.problem)
  } else {
    null
  }
}

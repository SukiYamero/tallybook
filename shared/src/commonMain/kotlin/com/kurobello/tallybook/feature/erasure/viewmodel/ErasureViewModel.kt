package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The two questions of the Google erasure and the work they start, with no screen attached. It
 * lives outside the session scope: the erasure closes the session it was started from, and the
 * final question stays up, busy, until the work ends. The progress itself is drawn by the
 * transition host.
 *
 * Everything that touches Google or Drive starts from a person's tap and runs through the dataset
 * transitions. A completed erasure signs out by itself, so there is nothing to show afterwards, and
 * an interrupted one is resumed by the app (see `PendingErasureResumer`), so there is nothing to
 * ask. Failures reach the person as [effects].
 */
internal class ErasureViewModel(
    private val gateway: ErasureGateway,
    scope: CoroutineScope? = null,
) : ViewModel(), ErasureActions, ErasureEntry {

  private val coroutineScope = scope ?: viewModelScope
  private val effectChannel = Channel<ErasureEffect>(Channel.BUFFERED)

  // The preflight, the authentication and the erasure: at most one runs, so a tap fires once.
  private var work: Job? = null

  val step: StateFlow<ErasureStep>
    field = MutableStateFlow<ErasureStep>(ErasureStep.Idle)

  val effects: Flow<ErasureEffect> = effectChannel.receiveAsFlow()

  // Offline until the platform says otherwise: a destructive action is never offered on a guess.
  override val available: StateFlow<Boolean> =
      gateway.online
          .distinctUntilChanged()
          .stateIn(coroutineScope, SharingStarted.Eagerly, initialValue = false)

  // Null until the stores are read, so the entry is never offered on a guess.
  private val owner: StateFlow<Dataset.Google?> =
      gateway.owner.stateIn(coroutineScope, SharingStarted.Eagerly, initialValue = null)

  override val offered: StateFlow<Boolean> =
      owner.map { it != null }.stateIn(coroutineScope, SharingStarted.Eagerly, initialValue = false)

  init {
    coroutineScope.launch { gateway.resumeFailures.collect { emit(ErasureEffect.ResumeFailed) } }
    // A link or session change (a reaction, a resume, a sign-in elsewhere) makes the questions of
    // the account they were opened for meaningless; the running work is not theirs to close.
    coroutineScope.launch { owner.collect { linked -> step.update { it.forAccount(linked) } } }
  }

  override fun start() {
    if (!available.value || step.value != ErasureStep.Idle || isBusy()) return
    work = coroutineScope.launch {
      when (val preflight = gateway.preflight()) {
        is ErasePreflight.Ready -> step.value = ErasureStep.ConfirmFirst(preflight.owner)
        else -> preflight.blocked()?.let { emit(ErasureEffect.Refused(it)) }
      }
    }
  }

  override fun continueToFinal() {
    val current = step.value as? ErasureStep.ConfirmFirst ?: return
    step.value = ErasureStep.ConfirmFinal(current.owner)
  }

  override fun cancel() {
    if (step.value is ErasureStep.ConfirmFirst || step.value is ErasureStep.ConfirmFinal) {
      step.value = ErasureStep.Idle
    }
  }

  override fun confirm() {
    val current = step.value as? ErasureStep.ConfirmFinal ?: return
    // Google's account chooser cannot succeed offline, and the connection can drop after dialog 1
    // opened.
    if (!available.value) {
      step.value = current.forAccount(owner.value)
      emit(ErasureEffect.Refused(ErasureMessage.Offline))
      return
    }
    step.value = ErasureStep.Authenticating
    work = coroutineScope.launch {
      when (val result = gateway.reauthenticate(current.owner)) {
        is GoogleAccessResult.Failure -> {
          step.value = current.forAccount(owner.value)
          result.error.toProblem()?.let { emit(ErasureEffect.Problem(it)) }
        }
        is GoogleAccessResult.Success -> eraseIfUnchanged(current)
      }
    }
  }

  override fun retryResume() = gateway.retryResume()

  /**
   * The person confirmed the erasure of [confirmed]'s account, so it runs only if the preflight
   * still names that account: anything else closes the questions and says why.
   */
  private suspend fun eraseIfUnchanged(confirmed: ErasureStep.ConfirmFinal) {
    val fresh = gateway.preflight()
    if (fresh is ErasePreflight.Ready && fresh.owner == confirmed.owner) {
      erase(confirmed)
    } else {
      step.value = ErasureStep.Idle
      val message =
          when (fresh) {
            // Ready for a different account: the link changed since the confirmation.
            is ErasePreflight.Ready -> ErasureMessage.NotSignedInAsOwner
            ErasePreflight.ErasedElsewhere -> null
            ErasePreflight.NotSignedInAsOwner,
            ErasePreflight.NoRetained,
            ErasePreflight.LocalStorage -> fresh.blocked()
          }
      message?.let { emit(ErasureEffect.Refused(it)) }
    }
  }

  private suspend fun erase(confirmed: ErasureStep.ConfirmFinal) {
    step.value = ErasureStep.Running
    val outcome = gateway.erase().await()
    if (outcome == null) {
      // A run that failed after the marker was written is finished by the app, which shows its own
      // progress at once: asking the final question again would put an enabled button over it.
      if ((gateway.preflight() as? ErasePreflight.Ready)?.marked == true) {
        step.value = ErasureStep.Idle
      } else {
        step.value = confirmed.forAccount(owner.value)
        emit(ErasureEffect.EraseFailed)
      }
    } else {
      step.value = ErasureStep.Idle
      outcome.effect()?.let(::emit)
    }
  }

  private fun emit(effect: ErasureEffect) {
    effectChannel.trySend(effect)
  }

  private fun isBusy(): Boolean = work?.isActive == true
}

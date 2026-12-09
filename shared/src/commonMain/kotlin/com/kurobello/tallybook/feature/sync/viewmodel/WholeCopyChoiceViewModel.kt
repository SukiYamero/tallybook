package com.kurobello.tallybook.feature.sync.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.choice.ChoicePreviewResult
import com.kurobello.tallybook.core.data.sync.choice.ChoiceResult
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Turns the persisted `choice_required` pause into the whole-copy choice. It lives outside the
 * session scope, like the D3 sheet: replacing this phone's copy renews the session the choice was
 * opened from, and the replacement's progress and failure are drawn by the transition host.
 *
 * The sheet opens once per foreground while the pause holds; "Ahora no" holds only until the next
 * foreground, and [onOpen] shows the choice again on demand. A status that leaves the pause (the
 * other phone resolved it, or an action here did) closes it.
 */
// One method per sheet action and the Profile entry; the state itself is a few flows.
@Suppress("TooManyFunctions")
internal class WholeCopyChoiceViewModel(
    private val gateway: WholeCopyChoiceGateway,
    foreground: AppForeground,
    scope: CoroutineScope? = null,
) : ViewModel(), WholeCopyChoiceActions, WholeCopyChoiceEntry {

  private val coroutineScope = scope ?: viewModelScope
  private val step = MutableStateFlow<WholeCopyStep?>(null)
  private val required = MutableStateFlow(false)
  private val acting = MutableStateFlow(false)
  private var shownThisForeground = false
  private var previewJob: Job? = null

  override val isAvailable: StateFlow<Boolean> = required

  val uiState: StateFlow<WholeCopyChoiceUiState> =
      combine(step, acting, gateway.transition) { step, acting, transition ->
            WholeCopyChoiceUiState(
                step,
                isWorking = acting || transition is TransitionState.Working,
            )
          }
          .stateIn(coroutineScope, SharingStarted.Eagerly, WholeCopyChoiceUiState())

  init {
    coroutineScope.launch {
      combine(foreground.isForeground, gateway.status, ::Pair).collect { (isForeground, status) ->
        onConditions(isForeground, status.choiceAnswer())
      }
    }
  }

  override fun onKeepThisPhone() {
    val current = step.value
    val allowed =
        current is WholeCopyStep.Compare ||
            (current is WholeCopyStep.Problem && current.problem.offersKeep)
    if (allowed) act(gateway::keepThisPhone)
  }

  override fun onAskUseDrive() {
    val current = step.value
    if (current is WholeCopyStep.Compare && current.comparison.drive != null && !isBusy()) {
      step.value = WholeCopyStep.ConfirmDrive(current.comparison)
    }
  }

  override fun onConfirmUseDrive() {
    if (step.value is WholeCopyStep.ConfirmDrive) act(gateway::useDriveCopy)
  }

  override fun onCancelUseDrive() {
    val current = step.value
    if (current is WholeCopyStep.ConfirmDrive && !isBusy()) {
      step.value = WholeCopyStep.Compare(current.comparison)
    }
  }

  override fun onRetry() {
    val current = step.value
    if (current is WholeCopyStep.Problem && current.problem.canRetry && !isBusy()) loadPreview()
  }

  override fun onNotNow() {
    if (isBusy()) return
    previewJob?.cancel()
    step.value = null
  }

  override fun onOpen() {
    if (required.value && step.value == null) loadPreview()
  }

  private fun isBusy(): Boolean =
      acting.value || gateway.transition.value is TransitionState.Working

  private fun loadPreview() {
    previewJob?.cancel()
    step.value = WholeCopyStep.Loading
    previewJob = coroutineScope.launch {
      val loaded = gateway.preview().toStep()
      if (step.value == WholeCopyStep.Loading) step.value = loaded
    }
  }

  // A second tap before the transition publishes its own Working state is ignored too.
  private fun act(action: suspend () -> ChoiceResult) {
    if (isBusy()) return
    acting.value = true
    coroutineScope.launch {
      try {
        settle(action())
      } finally {
        acting.value = false
      }
    }
  }

  private fun settle(result: ChoiceResult) {
    when (result) {
      ChoiceResult.Done -> {
        required.value = false
        step.value = null
      }
      ChoiceResult.CannotProtect -> showProblem(ChoiceProblem.CannotProtect)
      ChoiceResult.DriveUnreadable -> showProblem(ChoiceProblem.DriveUnreadable)
      is ChoiceResult.Failed -> showProblem(result.retryable.toProblem())
    }
  }

  // Nothing changed on a failure, so the pause still holds; if it ended meanwhile there is nothing
  // left to ask.
  private fun showProblem(problem: ChoiceProblem) {
    if (required.value) step.value = WholeCopyStep.Problem(problem)
  }

  private fun onConditions(isForeground: Boolean, answer: ChoiceAnswer) {
    when (answer) {
      ChoiceAnswer.Required -> required.value = true
      ChoiceAnswer.Unknown -> Unit
      ChoiceAnswer.Cleared -> {
        required.value = false
        previewJob?.cancel()
        step.value = null
      }
    }
    if (!isForeground) {
      shownThisForeground = false
    } else if (required.value && !shownThisForeground) {
      shownThisForeground = true
      if (step.value == null) loadPreview()
    }
  }
}

private fun ChoicePreviewResult.toStep(): WholeCopyStep =
    when (this) {
      is ChoicePreviewResult.Loaded -> WholeCopyStep.Compare(preview.toComparison())
      ChoicePreviewResult.DriveUnreadable -> WholeCopyStep.Problem(ChoiceProblem.DriveUnreadable)
      is ChoicePreviewResult.Failed -> WholeCopyStep.Problem(retryable.toProblem())
    }

private fun Boolean.toProblem(): ChoiceProblem =
    if (this) ChoiceProblem.Failed else ChoiceProblem.Unavailable

private enum class ChoiceAnswer {
  Required,
  Unknown,
  Cleared,
}

// A foreground cycle clears the pause and lists again, so the status passes through BackingUp (and
// can end in a failure) before it settles; those say nothing about whether the pause is over.
private fun SyncStatus?.choiceAnswer(): ChoiceAnswer =
    when (this) {
      SyncStatus.ChoiceRequired -> ChoiceAnswer.Required
      SyncStatus.BackingUp,
      SyncStatus.Offline,
      SyncStatus.ConsentRequired,
      is SyncStatus.Failed -> ChoiceAnswer.Unknown
      else -> ChoiceAnswer.Cleared
    }

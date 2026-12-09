package com.kurobello.tallybook.feature.sync.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.LocalEraseRefusal
import com.kurobello.tallybook.core.data.dataset.LocalEraseResult
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Turns the persisted `backups_missing` pause into the D3 choice (decision D3). It lives outside
 * the session scope, like the association sheet: erasing closes the session the choice was opened
 * from, and the erase's progress and failure are drawn by the transition host.
 *
 * The sheet opens once per foreground while the backups are reported missing; "No por ahora" holds
 * only until the next foreground, and [onOpen] shows the choice again on demand.
 */
internal class BackupsMissingViewModel(
    private val gateway: BackupsMissingGateway,
    foreground: AppForeground,
    scope: CoroutineScope? = null,
) : ViewModel(), BackupsMissingActions, BackupsMissingEntry {

  private val coroutineScope = scope ?: viewModelScope
  private val step = MutableStateFlow<BackupsMissingStep?>(null)
  private val missing = MutableStateFlow(false)
  private val eraseRefusal = MutableStateFlow<LocalEraseRefusal?>(null)
  private var shownThisForeground = false

  override val isAvailable: StateFlow<Boolean> = missing

  val uiState: StateFlow<BackupsMissingUiState> =
      combine(step, gateway.transition, eraseRefusal) { step, transition, refusal ->
            BackupsMissingUiState(
                step,
                isWorking = transition is TransitionState.Working,
                eraseRefusal = refusal,
            )
          }
          .stateIn(coroutineScope, SharingStarted.Eagerly, BackupsMissingUiState())

  init {
    coroutineScope.launch {
      combine(foreground.isForeground, gateway.status, ::Pair).collect { (isForeground, status) ->
        onConditions(isForeground, status.backupsAnswer())
      }
    }
  }

  override fun onBackUpAgain() {
    if (!canAct(BackupsMissingStep.Choice)) return
    step.value = null
    eraseRefusal.value = null
    coroutineScope.launch { gateway.backUpAgain() }
  }

  override fun onNotNow() {
    if (!isWorking()) {
      step.value = null
      eraseRefusal.value = null
    }
  }

  override fun onAskErase() {
    if (canAct(BackupsMissingStep.Choice)) step.value = BackupsMissingStep.ConfirmErase
  }

  override fun onConfirmErase() {
    if (!canAct(BackupsMissingStep.ConfirmErase)) return
    step.value = null
    coroutineScope.launch {
      val result = gateway.erase().await()
      if (result is LocalEraseResult.Refused) {
        eraseRefusal.value = result.reason
        step.value = BackupsMissingStep.Choice
      }
    }
  }

  override fun onCancelErase() {
    if (step.value == BackupsMissingStep.ConfirmErase) step.value = BackupsMissingStep.Choice
  }

  override fun onOpen() {
    if (missing.value && step.value == null) step.value = BackupsMissingStep.Choice
  }

  private fun canAct(from: BackupsMissingStep): Boolean = step.value == from && !isWorking()

  private fun isWorking(): Boolean = gateway.transition.value is TransitionState.Working

  private fun onConditions(isForeground: Boolean, answer: BackupsAnswer) {
    when (answer) {
      BackupsAnswer.Missing -> missing.value = true
      BackupsAnswer.Unknown -> Unit
      BackupsAnswer.Present -> {
        missing.value = false
        step.value = null
      }
    }
    if (!isForeground) {
      shownThisForeground = false
    } else if (missing.value && !shownThisForeground) {
      shownThisForeground = true
      if (step.value == null) step.value = BackupsMissingStep.Choice
    }
  }
}

private enum class BackupsAnswer {
  Missing,
  Unknown,
  Present,
}

// A foreground cycle clears the pause and lists again, so the status passes through BackingUp (and
// can end in a failure) before it settles; those say nothing about whether the backups are back.
private fun SyncStatus?.backupsAnswer(): BackupsAnswer =
    when (this) {
      SyncStatus.BackupsMissing -> BackupsAnswer.Missing
      SyncStatus.BackingUp,
      SyncStatus.Offline,
      SyncStatus.ConsentRequired,
      is SyncStatus.Failed -> BackupsAnswer.Unknown
      else -> BackupsAnswer.Present
    }

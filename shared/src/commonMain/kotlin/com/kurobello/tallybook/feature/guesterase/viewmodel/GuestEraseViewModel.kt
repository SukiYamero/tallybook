package com.kurobello.tallybook.feature.guesterase.viewmodel

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What a screen inside a session needs to ask the person to confirm erasing the guest data. */
@Stable
internal interface GuestEraseEntry {
  fun onOpenGuestErase()
}

internal object NoGuestErase : GuestEraseEntry {
  override fun onOpenGuestErase() = Unit
}

internal interface GuestEraseActions {
  fun onConfirm()

  fun onDismiss()
}

internal data class GuestEraseUiState(
    val isConfirming: Boolean = false,
    val isErasing: Boolean = false,
)

internal sealed interface GuestEraseEffect {
  data object Failed : GuestEraseEffect
}

/**
 * The confirmation of the guest erase, outside the session: the erase closes the guest session,
 * which would take a dialog hosted by Profile with it, and the dialog is the person's only view of
 * the work. While it runs both actions are off and the dialog cannot be dismissed. Success leaves
 * the dialog closed (the app is then at the welcome screen); a failure keeps it open for a retry
 * and sends [GuestEraseEffect.Failed] once.
 */
internal class GuestEraseViewModel(
    private val erase: () -> Deferred<Unit?>,
    scope: CoroutineScope? = null,
) : ViewModel(), GuestEraseEntry, GuestEraseActions {

  private val coroutineScope = scope ?: viewModelScope
  private val effectChannel = Channel<GuestEraseEffect>(Channel.BUFFERED)

  val effects: Flow<GuestEraseEffect> = effectChannel.receiveAsFlow()

  val uiState: StateFlow<GuestEraseUiState>
    field = MutableStateFlow(GuestEraseUiState())

  override fun onOpenGuestErase() {
    uiState.update { if (it.isErasing) it else it.copy(isConfirming = true) }
  }

  override fun onDismiss() {
    uiState.update { if (it.isErasing) it else it.copy(isConfirming = false) }
  }

  override fun onConfirm() {
    val previous = uiState.getAndUpdate {
      if (it.isConfirming && !it.isErasing) it.copy(isErasing = true) else it
    }
    if (!previous.isConfirming || previous.isErasing) return
    // The work runs on the app scope: closing the guest session must not cancel it.
    val erasure = erase()
    coroutineScope.launch {
      val erased =
          try {
            erasure.await() != null
          } catch (error: CancellationException) {
            uiState.update { it.copy(isErasing = false) }
            throw error
          }
      if (erased) {
        uiState.value = GuestEraseUiState()
      } else {
        uiState.update { it.copy(isErasing = false) }
        effectChannel.trySend(GuestEraseEffect.Failed)
      }
    }
  }
}

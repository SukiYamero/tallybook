package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The notice that another device erased the account's data; [device] is `null` when unnamed. */
internal data class NoticeUiState(val device: String?) {
  // The name is the person's own and never goes to a log or a report.
  override fun toString(): String = "NoticeUiState"
}

internal interface NoticeActions {
  fun onUnderstood()
}

/**
 * The dialog the person sees on the welcome screen after another device erased their data. It stays
 * until they confirm, across a restart, because the notice is persisted with the clear. A failed
 * read shows nothing and the next collection reads again; a failed acknowledge keeps the dialog up
 * for another tap.
 */
internal class ErasedElsewhereNoticeViewModel(
    private val retained: RetainedDatasetRepository,
    scope: CoroutineScope? = null,
) : ViewModel(), NoticeActions {

  private val coroutineScope = scope ?: viewModelScope
  private val acknowledging = MutableStateFlow(false)

  val uiState: StateFlow<NoticeUiState?> =
      retained.erasedElsewhereNotice
          .map { outcome ->
            (outcome as? DataOutcome.Success)?.data?.let { NoticeUiState(it.device) }
          }
          .stateIn(coroutineScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), null)

  override fun onUnderstood() {
    if (!acknowledging.compareAndSet(expect = false, update = true)) return
    coroutineScope.launch {
      try {
        retained.acknowledgeErasedElsewhere()
      } finally {
        acknowledging.value = false
      }
    }
  }

  private companion object {
    const val STOP_TIMEOUT_MILLIS = 5_000L
  }
}

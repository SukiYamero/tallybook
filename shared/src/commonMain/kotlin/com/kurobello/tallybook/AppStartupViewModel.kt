package com.kurobello.tallybook

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.map
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

class AppStartupViewModel(
    private val datasets: ActiveDatasetController,
    private val accountLinks: AccountLinkRepository,
    scope: CoroutineScope? = null,
) : ViewModel(), AppStartupActions {

  private val coroutineScope = scope ?: viewModelScope
  private val initializationMutex = Mutex()
  private var stateJob: Job? = null

  val uiState: StateFlow<AppStartupUiState>
    field = MutableStateFlow<AppStartupUiState>(AppStartupUiState.Initializing)

  init {
    initialize()
  }

  override fun onRetry() {
    initialize()
  }

  private fun initialize() {
    if (!initializationMutex.tryLock()) return
    uiState.value = AppStartupUiState.Initializing
    coroutineScope.launch {
      try {
        when (openGuest()) {
          is DataOutcome.Success -> observeState()
          is DataOutcome.Failure -> uiState.value = AppStartupUiState.Error
        }
      } finally {
        initializationMutex.unlock()
      }
    }
  }

  // The guest session outlives this ViewModel: a new Activity over a live process reuses it, since
  // reopening would close the database the global repositories still hold.
  private suspend fun openGuest(): DataOutcome<Unit> {
    val current = datasets.active.value
    if (current is ActiveDataset.Open && current.session.dataset == Dataset.Guest) {
      return DataOutcome.Success(Unit)
    }
    return datasets.open(Dataset.Guest).map {}
  }

  // Stays subscribed so finishing onboarding opens the shell and an epoch bump replaces it; the
  // link never returns to Undecided.
  private fun observeState() {
    if (stateJob != null) return
    stateJob = coroutineScope.launch {
      combine(
              accountLinks.link.map { it.requiresOnboarding() }.distinctUntilChanged(),
              datasets.active,
          ) { onboarding, active ->
            when {
              onboarding -> AppStartupUiState.Onboarding
              active is ActiveDataset.Open -> AppStartupUiState.Ready(active.session.key)
              else -> AppStartupUiState.Initializing
            }
          }
          .collect { uiState.value = it }
    }
  }

  // An unreadable link opens the local shell: guest use must never be blocked by account storage.
  private fun DataOutcome<AccountLink>.requiresOnboarding(): Boolean =
      accountLinks.googleAvailable && this is DataOutcome.Success && data == AccountLink.Undecided
}

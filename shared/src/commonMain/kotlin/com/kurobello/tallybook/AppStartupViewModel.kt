package com.kurobello.tallybook

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

class AppStartupViewModel(
    private val bootstrapper: LocalDataBootstrapper,
    private val accountLinks: AccountLinkRepository,
    scope: CoroutineScope? = null,
) : ViewModel(), AppStartupActions {

  private val coroutineScope = scope ?: viewModelScope
  private val initializationMutex = Mutex()
  private var accountLinkJob: Job? = null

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
        when (bootstrapper.initialize()) {
          is DataOutcome.Success -> observeAccountLink()
          is DataOutcome.Failure -> uiState.value = AppStartupUiState.Error
        }
      } finally {
        initializationMutex.unlock()
      }
    }
  }

  // Stays subscribed so finishing onboarding opens the shell; the link never returns to Undecided.
  private fun observeAccountLink() {
    if (accountLinkJob != null) return
    accountLinkJob = coroutineScope.launch {
      accountLinks.link
          .map { it.requiresOnboarding() }
          .distinctUntilChanged()
          .collect { onboarding ->
            uiState.value =
                if (onboarding) AppStartupUiState.Onboarding else AppStartupUiState.Ready
          }
    }
  }

  // An unreadable link opens the local shell: guest use must never be blocked by account storage.
  private fun DataOutcome<AccountLink>.requiresOnboarding(): Boolean =
      accountLinks.googleAvailable && this is DataOutcome.Success && data == AccountLink.Undecided
}

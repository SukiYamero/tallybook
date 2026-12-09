package com.kurobello.tallybook

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Decides what the window shows above the dataset: onboarding, a loading frame or the shell of the
 * open session. Opening and switching datasets belongs to `DatasetTransitions`.
 */
class AppStartupViewModel(
    datasets: ActiveDatasetController,
    private val accountLinks: AccountLinkRepository,
    scope: CoroutineScope? = null,
) : ViewModel() {

  val uiState: StateFlow<AppStartupUiState> =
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
          .stateIn(scope ?: viewModelScope, SharingStarted.Eagerly, AppStartupUiState.Initializing)

  // An unreadable link opens the local shell: guest use must never be blocked by account storage.
  private fun DataOutcome<AccountLink>.requiresOnboarding(): Boolean =
      accountLinks.googleAvailable && this is DataOutcome.Success && data == AccountLink.Undecided
}

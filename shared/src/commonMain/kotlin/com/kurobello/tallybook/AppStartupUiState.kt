package com.kurobello.tallybook

import com.kurobello.tallybook.core.data.dataset.SessionKey

sealed interface AppStartupUiState {
  data object Initializing : AppStartupUiState

  /** First launch: the person chooses Google or guest before the shell opens. */
  data object Onboarding : AppStartupUiState

  /** The shell for the open session [sessionKey]; a new key replaces the shell. */
  data class Ready(val sessionKey: SessionKey) : AppStartupUiState

  data object Error : AppStartupUiState
}

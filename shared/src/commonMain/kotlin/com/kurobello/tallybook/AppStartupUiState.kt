package com.kurobello.tallybook

sealed interface AppStartupUiState {
  data object Initializing : AppStartupUiState

  /** First launch: the person chooses Google or guest before the shell opens. */
  data object Onboarding : AppStartupUiState

  data object Ready : AppStartupUiState

  data object Error : AppStartupUiState
}

package com.kurobello.tallybook.feature.driveprobe.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.network.google.DriveProbeReport
import com.kurobello.tallybook.core.network.google.DriveProbeRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

internal data class DriveProbeUiState(
    val hasAccount: Boolean = false,
    val isRunning: Boolean = false,
    val report: DriveProbeReport? = null,
    val error: GoogleAccessError? = null,
) {
  val canRun: Boolean
    get() = hasAccount && !isRunning
}

internal interface DriveProbeActions {
  fun onRun()
}

internal class DriveProbeViewModel(
    accountLinks: AccountLinkRepository,
    private val runner: DriveProbeRunner,
    scope: CoroutineScope? = null,
) : ViewModel(), DriveProbeActions {

  private val coroutineScope = scope ?: viewModelScope
  private var account: GoogleAccount? = null

  val uiState: StateFlow<DriveProbeUiState>
    field = MutableStateFlow(DriveProbeUiState())

  init {
    accountLinks.link
        .onEach { outcome ->
          val link = (outcome as? DataOutcome.Success)?.data
          account = (link as? AccountLink.Google)?.account
          uiState.value = uiState.value.copy(hasAccount = account != null)
        }
        .launchIn(coroutineScope)
  }

  override fun onRun() {
    val linked = account ?: return
    if (!uiState.value.canRun) return
    uiState.value = uiState.value.copy(isRunning = true, report = null, error = null)
    coroutineScope.launch {
      try {
        uiState.value =
            when (val result = runner.run(linked)) {
              is GoogleAccessResult.Success ->
                  uiState.value.copy(isRunning = false, report = result.value)
              is GoogleAccessResult.Failure ->
                  uiState.value.copy(isRunning = false, error = result.error)
            }
      } finally {
        if (uiState.value.isRunning) uiState.value = uiState.value.copy(isRunning = false)
      }
    }
  }
}

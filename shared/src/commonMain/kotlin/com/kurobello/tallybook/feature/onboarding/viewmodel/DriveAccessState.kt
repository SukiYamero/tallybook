package com.kurobello.tallybook.feature.onboarding.viewmodel

import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccount

// The notice is told before Drive is linked: linking is what lets the association start. An
// unreadable store stops here instead of skipping a notice the person is owed.
internal suspend fun RetainedDatasetRepository.driveAccessFor(
    account: GoogleAccount,
    closesOnBack: Boolean = false,
): OnboardingUiState =
    when (val pending = eraseCompletedNoticePending(account.subject)) {
      is DataOutcome.Success ->
          OnboardingUiState.DriveAccess(
              account,
              eraseNoticePending = pending.data,
              closesOnBack = closesOnBack,
          )
      is DataOutcome.Failure -> OnboardingUiState.Welcome(error = GoogleAccessError.LocalStorage)
    }

// The refusal explains what to do, and that depends on the phone right now.
internal suspend fun NetworkMonitor.refusalFor(error: GoogleAccessError): GoogleAccessError =
    if (error == GoogleAccessError.MigrationPending && !currentlyAvailable()) {
      GoogleAccessError.MigrationPendingOffline
    } else {
      error
    }

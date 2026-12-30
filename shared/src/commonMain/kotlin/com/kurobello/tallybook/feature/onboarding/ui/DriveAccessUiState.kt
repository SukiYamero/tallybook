package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.runtime.Immutable
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingTask

@Immutable
internal data class DriveAccessUiState(
    val email: String,
    val task: OnboardingTask? = null,
    val error: String? = null,
) {
  val isBusy: Boolean
    get() = task != null

  val isConnecting: Boolean
    get() = task == OnboardingTask.ConnectingDrive

  // The email identifies a person and must not reach logs through the data-class default.
  override fun toString(): String = "DriveAccessUiState(task=$task)"
}

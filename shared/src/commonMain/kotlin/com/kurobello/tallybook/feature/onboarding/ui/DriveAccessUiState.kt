package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.runtime.Immutable

@Immutable
internal data class DriveAccessUiState(
    val isBusy: Boolean = false,
    val accountEmail: String? = null,
    val error: String? = null,
)

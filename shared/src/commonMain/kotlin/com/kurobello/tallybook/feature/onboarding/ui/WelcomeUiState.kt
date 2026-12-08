package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.runtime.Immutable

@Immutable
internal data class WelcomeUiState(
    val isBusy: Boolean = false,
    val error: String? = null,
    val offersGuest: Boolean = true,
)

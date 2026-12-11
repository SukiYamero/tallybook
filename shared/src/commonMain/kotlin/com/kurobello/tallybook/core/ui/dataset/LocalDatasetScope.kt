package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.runtime.staticCompositionLocalOf
import org.koin.core.scope.Scope

/** The open dataset session's Koin scope; provided by the shell and constant for its lifetime. */
val LocalDatasetScope =
    staticCompositionLocalOf<Scope> { error("No dataset session is open in this composition") }

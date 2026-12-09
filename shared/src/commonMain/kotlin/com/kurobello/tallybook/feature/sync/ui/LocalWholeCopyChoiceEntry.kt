package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.kurobello.tallybook.feature.sync.viewmodel.NoWholeCopyChoice
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceEntry

/**
 * The app-level entry for screens inside a dataset session (Profile): the ViewModel lives in the
 * window, not in a navigation entry, so it is handed down instead of being resolved again.
 */
internal val LocalWholeCopyChoiceEntry =
    staticCompositionLocalOf<WholeCopyChoiceEntry> { NoWholeCopyChoice }

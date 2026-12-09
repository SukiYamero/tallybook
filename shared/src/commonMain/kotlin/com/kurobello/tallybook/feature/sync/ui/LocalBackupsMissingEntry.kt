package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingEntry
import com.kurobello.tallybook.feature.sync.viewmodel.NoBackupsMissing

/**
 * The app-level entry for screens inside a dataset session (Profile): the ViewModel lives in the
 * window, not in a navigation entry, so it is handed down instead of being resolved again.
 */
internal val LocalBackupsMissingEntry =
    staticCompositionLocalOf<BackupsMissingEntry> { NoBackupsMissing }

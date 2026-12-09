package com.kurobello.tallybook.feature.sync.viewmodel

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What a screen needs to let the person reopen the choice they closed with "No por ahora". */
@Stable
internal interface BackupsMissingEntry {
  /** Whether this device's backups are currently reported missing. */
  val isAvailable: StateFlow<Boolean>

  /** Shows the choice again; does nothing while the backups are not missing. */
  fun onOpen()
}

internal object NoBackupsMissing : BackupsMissingEntry {
  override val isAvailable: StateFlow<Boolean> = MutableStateFlow(false)

  override fun onOpen() = Unit
}

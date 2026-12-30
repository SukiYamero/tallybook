package com.kurobello.tallybook

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.asksFinal
import com.kurobello.tallybook.feature.erasure.viewmodel.asksFirst
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceViewModel
import org.koin.compose.viewmodel.koinViewModel

/** Resolves the same app-level view models whose sheets [App] draws above the shell. */
@Composable
internal fun isCoveredByAppModal(transition: TransitionState): Boolean {
  val association =
      koinViewModel<AssociationViewModel>().uiState.collectAsStateWithLifecycle().value
  val backups = koinViewModel<BackupsMissingViewModel>().uiState.collectAsStateWithLifecycle().value
  val choice = koinViewModel<WholeCopyChoiceViewModel>().uiState.collectAsStateWithLifecycle().value
  val erasure by koinViewModel<ErasureViewModel>().step.collectAsStateWithLifecycle()
  val guestErase = koinViewModel<GuestEraseViewModel>().uiState.collectAsStateWithLifecycle().value
  return transition !is TransitionState.Idle ||
      association.isSheetVisible ||
      backups.isSheetVisible ||
      backups.isConfirmingErase ||
      choice.isSheetVisible ||
      choice.isConfirmingDrive ||
      erasure.asksFirst ||
      erasure.asksFinal ||
      guestErase.isConfirming
}

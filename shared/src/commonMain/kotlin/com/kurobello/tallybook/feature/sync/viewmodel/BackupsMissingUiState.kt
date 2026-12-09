package com.kurobello.tallybook.feature.sync.viewmodel

import com.kurobello.tallybook.core.data.dataset.LocalEraseRefusal

/** Where the person is in the D3 choice. */
internal enum class BackupsMissingStep {
  /** "Volver a respaldar", "No por ahora" or "Borrar de este teléfono". */
  Choice,

  /** The second question before erasing; cancelling it returns to [Choice]. */
  ConfirmErase,
}

/**
 * [isWorking]: a dataset transition is running, so its own screen covers the sheet. [eraseRefusal]:
 * why the last erase changed nothing, or `null` when it was not refused.
 */
internal data class BackupsMissingUiState(
    val step: BackupsMissingStep? = null,
    val isWorking: Boolean = false,
    val eraseRefusal: LocalEraseRefusal? = null,
) {
  val isSheetVisible: Boolean
    get() = step != null && !isWorking

  val isConfirmingErase: Boolean
    get() = step == BackupsMissingStep.ConfirmErase && !isWorking
}

package com.kurobello.tallybook.feature.sync.viewmodel

/** Where the person is in the D3 choice. */
internal enum class BackupsMissingStep {
  /** "Volver a respaldar", "No por ahora" or "Borrar de este teléfono". */
  Choice,

  /** The second question before erasing; cancelling it returns to [Choice]. */
  ConfirmErase,
}

/** [isWorking]: a dataset transition is running, so its own screen covers the sheet. */
internal data class BackupsMissingUiState(
    val step: BackupsMissingStep? = null,
    val isWorking: Boolean = false,
) {
  val isSheetVisible: Boolean
    get() = step != null && !isWorking

  val isConfirmingErase: Boolean
    get() = step == BackupsMissingStep.ConfirmErase && !isWorking
}

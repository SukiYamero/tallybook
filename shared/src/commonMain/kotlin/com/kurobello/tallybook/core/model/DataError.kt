package com.kurobello.tallybook.core.model

/**
 * Domain errors. The repository is the only layer that catches platform exceptions and translates
 * them here; ViewModel and UI consume `DataOutcome`, never a raw exception.
 */
sealed class DataError(message: String, cause: Throwable? = null) : Exception(message, cause) {

  class InvalidInput(message: String) : DataError(message)

  class Local(cause: Throwable) : DataError("Error de almacenamiento local", cause)

  /** The retained store refuses the change: another dataset, record or guest claim holds it. */
  class RetainedDatasetConflict :
      DataError("The retained Google datasets conflict with this change")

  /** A retained Google dataset names a database file that is not on this device. */
  class RetainedDatasetFileMissing : DataError("The retained Google dataset file is missing")

  /** A Google dataset still in its association `building` phase cannot be opened as a session. */
  class DatasetBuilding : DataError("The Google dataset is still being built")

  class Unknown(cause: Throwable) : DataError("Error inesperado", cause)
}

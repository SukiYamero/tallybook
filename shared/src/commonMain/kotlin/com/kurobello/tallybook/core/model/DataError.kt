package com.kurobello.tallybook.core.model

/**
 * Domain errors. The repository is the only layer that catches platform exceptions and translates
 * them here; ViewModel and UI consume `DataOutcome`, never a raw exception.
 */
sealed class DataError(message: String, cause: Throwable? = null) : Exception(message, cause) {

  class InvalidInput(message: String) : DataError(message)

  class Local(cause: Throwable) : DataError("Error de almacenamiento local", cause)

  /** The single retained Google dataset slot already belongs to a different dataset. */
  class RetainedDatasetConflict : DataError("Another Google dataset is already retained")

  /** A retained Google dataset names a database file that is not on this device. */
  class RetainedDatasetFileMissing : DataError("The retained Google dataset file is missing")

  class Unknown(cause: Throwable) : DataError("Error inesperado", cause)
}

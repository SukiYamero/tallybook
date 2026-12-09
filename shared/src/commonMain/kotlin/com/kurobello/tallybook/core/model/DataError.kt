package com.kurobello.tallybook.core.model

import com.kurobello.tallybook.core.model.dataset.Dataset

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

  /**
   * The retained Google [dataset] names a database file that is not on this device. The message
   * stays fixed: a report of it must not carry a dataset ID.
   */
  class RetainedDatasetFileMissing(val dataset: Dataset.Google) :
      DataError("The retained Google dataset file is missing") {
    override fun equals(other: Any?): Boolean =
        other is RetainedDatasetFileMissing && other.dataset == dataset

    override fun hashCode(): Int = dataset.hashCode()
  }

  /**
   * The store of retained datasets cannot be read, which locks every account's dataset on this
   * phone, not only one of them.
   */
  class RetainedStoreUnreadable(val error: DataError) :
      DataError("The retained Google datasets cannot be read", error) {
    override fun equals(other: Any?): Boolean =
        other is RetainedStoreUnreadable && other.error == error

    override fun hashCode(): Int = error.hashCode()
  }

  /**
   * The account's Google erasure is unfinished, so its dataset cannot be opened, changed or cleared
   * except by finishing that erasure. The message stays fixed: a report of it must not carry a
   * subject or dataset ID.
   */
  class ErasePendingException : DataError("The Google erasure of this account is unfinished")

  /** A Google dataset still in its association `building` phase cannot be opened as a session. */
  class DatasetBuilding : DataError("The Google dataset is still being built")

  class Unknown(cause: Throwable) : DataError("Error inesperado", cause)
}

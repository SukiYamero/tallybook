package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataOperation

/** Hears about storage writes and failures; carries only the operation, never a stored value. */
interface DataFailureReporter {
  fun onWrite(operation: DataOperation)

  fun onFailure(operation: DataOperation, cause: Throwable)

  companion object {
    val None: DataFailureReporter =
        object : DataFailureReporter {
          override fun onWrite(operation: DataOperation) = Unit

          override fun onFailure(operation: DataOperation, cause: Throwable) = Unit
        }
  }
}

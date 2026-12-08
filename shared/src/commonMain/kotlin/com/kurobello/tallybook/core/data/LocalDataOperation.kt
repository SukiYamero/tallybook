package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.OperationKind
import com.kurobello.tallybook.core.model.fold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

// SQLDelight exposes different storage exception types on each platform, so commonMain cannot catch
// a narrower portable type at this repository boundary.
@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> runLocalDataOperation(
    dispatcher: CoroutineDispatcher,
    failures: DataFailureReporter,
    operation: DataOperation,
    block: () -> T,
): DataOutcome<T> =
    withContext(dispatcher) {
      if (operation.kind == OperationKind.WRITE) failures.onWrite(operation)
      try {
        DataOutcome.Success(block())
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        failures.onFailure(operation, error)
        DataOutcome.Failure(DataError.Local(error))
      }
    }

/** Joins a storage outcome with the domain outcome decided inside the same transaction. */
internal fun <T> DataOutcome<DataOutcome<T>>.flatten(): DataOutcome<T> =
    fold(onSuccess = { it }, onFailure = { DataOutcome.Failure(it) })

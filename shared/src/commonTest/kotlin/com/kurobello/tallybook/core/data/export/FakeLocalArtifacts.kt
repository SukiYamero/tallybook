package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome

internal class FakeLocalArtifacts : LocalArtifacts {
  var failing = false

  /** How many times the exports were asked to be cleared. */
  var clears = 0
    private set

  override suspend fun clearExports(): DataOutcome<Unit> {
    clears++
    return if (failing) DataOutcome.Failure(DataError.Local(IllegalStateException("exports")))
    else DataOutcome.Success(Unit)
  }
}

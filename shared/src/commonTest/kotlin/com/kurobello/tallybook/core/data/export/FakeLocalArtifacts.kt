package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome

internal class FakeLocalArtifacts : LocalArtifacts {
  var failing = false

  /** How many times the exports were asked to be cleared. */
  var clears = 0
    private set

  /** The owner of every clear, in order. */
  val clearedOwners = mutableListOf<ExportOwner>()

  override suspend fun clearExports(owner: ExportOwner): DataOutcome<Unit> {
    clears++
    clearedOwners += owner
    return if (failing) DataOutcome.Failure(DataError.Local(IllegalStateException("exports")))
    else DataOutcome.Success(Unit)
  }
}

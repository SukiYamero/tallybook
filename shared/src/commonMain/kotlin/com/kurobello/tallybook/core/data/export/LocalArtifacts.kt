package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.model.DataOutcome

/** The files the app leaves on the phone outside any dataset's database. */
interface LocalArtifacts {
  /**
   * Deletes the CSV export written for the share sheet. The file is not tagged by dataset or
   * account, so it is always cleared whole; a copy the person already shared is outside the app.
   * Nothing to delete is a success.
   */
  suspend fun clearExports(): DataOutcome<Unit>
}

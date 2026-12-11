package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.model.DataOutcome

/** The files the app leaves on the phone outside any dataset's database. */
interface LocalArtifacts {
  /**
   * Deletes the CSV exports written for the share sheet by [owner]'s datasets and no one else's. A
   * [ExportOwner.Guest] clear also removes the exports an earlier build wrote without an owner,
   * which were all the guest's; a copy the person already shared is outside the app. Nothing to
   * delete is a success.
   */
  suspend fun clearExports(owner: ExportOwner): DataOutcome<Unit>
}

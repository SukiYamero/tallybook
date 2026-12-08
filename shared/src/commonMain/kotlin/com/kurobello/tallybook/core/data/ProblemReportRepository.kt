package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReportCount
import kotlinx.datetime.LocalDate

/** Per-device record of the feedback handed over today; never backed up, never synced. */
interface ProblemReportRepository {
  suspend fun count(): DataOutcome<ProblemReportCount?>

  /** Adds one to [today]'s count, starting over when the stored count belongs to another day. */
  suspend fun recordSent(today: LocalDate): DataOutcome<Unit>
}

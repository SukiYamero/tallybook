package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.model.ProblemReport

/** Platform destination for reports; the common service has already applied dedupe. */
interface ErrorReportSink {
  /** Turning reporting off must also drop anything still queued. */
  fun setEnabled(enabled: Boolean)

  fun breadcrumb(message: String)

  fun capture(failure: ReportedFailure)

  /** Returns whether the report was handed off for delivery. */
  suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean

  companion object {
    val None: ErrorReportSink =
        object : ErrorReportSink {
          override fun setEnabled(enabled: Boolean) = Unit

          override fun breadcrumb(message: String) = Unit

          override fun capture(failure: ReportedFailure) = Unit

          override suspend fun sendFeedback(
              feedback: ProblemReport,
              includeContext: Boolean,
          ): Boolean = false
        }
  }
}

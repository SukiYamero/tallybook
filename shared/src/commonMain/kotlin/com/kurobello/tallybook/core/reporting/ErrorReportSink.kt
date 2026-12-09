package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.model.ProblemReport

/**
 * Platform destination for reports; the common service has already applied the consent switch and
 * dedupe.
 */
interface ErrorReportSink {
  /** False when nothing can leave the device, so asking the person to write a report is moot. */
  val canSendFeedback: Boolean

  /**
   * Returns once the platform SDK reflects [enabled], so events sent afterwards are not dropped.
   * Turning reporting off must also drop anything still queued.
   */
  suspend fun setEnabled(enabled: Boolean)

  fun breadcrumb(message: String)

  fun capture(failure: ReportedFailure)

  /** [key] names the signal; [tags] hold only enum names, bucket labels and small integers. */
  fun captureEvent(key: String, tags: Map<String, String>)

  /** Returns whether the report was handed off for delivery. */
  suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean

  companion object {
    val None: ErrorReportSink =
        object : ErrorReportSink {
          override val canSendFeedback: Boolean = false

          override suspend fun setEnabled(enabled: Boolean) = Unit

          override fun breadcrumb(message: String) = Unit

          override fun capture(failure: ReportedFailure) = Unit

          override fun captureEvent(key: String, tags: Map<String, String>) = Unit

          override suspend fun sendFeedback(
              feedback: ProblemReport,
              includeContext: Boolean,
          ): Boolean = false
        }
  }
}

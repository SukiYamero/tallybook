package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry

/** Where the debug tools write; a line carries counts, phases and codes only. */
internal fun interface SyncDebugLog {
  fun line(text: String)

  companion object {
    val None = SyncDebugLog {}
  }
}

/** Logcat on Android, the console on iOS. */
internal expect fun platformSyncDebugLog(): SyncDebugLog

/**
 * Writes every breadcrumb and event of the real telemetry to [log] before passing it on, so the
 * lines hold exactly what telemetry is allowed to carry.
 */
internal class LoggingSyncTelemetry(
    private val delegate: SyncTelemetry,
    private val log: SyncDebugLog,
    private val controls: SyncDebugControls,
) : SyncTelemetry {
  override fun event(report: SyncReport) {
    val tags = report.tags().entries.joinToString(" ") { "${it.key}=${it.value}" }
    log.line("sync:event:${report.key.key} $tags".trimEnd())
    delegate.event(report)
  }

  override fun breadcrumb(crumb: SyncBreadcrumb) {
    when (crumb) {
      is SyncBreadcrumb.CompactionStart -> controls.compactionStarted()
      is SyncBreadcrumb.CycleEnd -> controls.cycleEnded()
      else -> Unit
    }
    log.line(crumb.message())
    delegate.breadcrumb(crumb)
  }
}

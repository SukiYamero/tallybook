package com.kurobello.tallybook.core.reporting

import io.sentry.SentryEvent
import io.sentry.SpanContext
import io.sentry.protocol.App
import io.sentry.protocol.Device
import io.sentry.protocol.Gpu
import io.sentry.protocol.OperatingSystem
import io.sentry.protocol.SentryRuntime
import io.sentry.protocol.User

internal const val OPERATION_TAG = "operation"
internal const val PROBLEM_REPORT_TAG = "problem_report"
internal const val APP_BREADCRUMB_CATEGORY = "tallybook"

/**
 * Reduces an event to what the SDK collects about the device and what the app adds on purpose.
 * Storage exception messages can quote SQL with user values and platform messages can carry file
 * paths, so no exception message survives; the type and stack frames do.
 */
internal object ReportScrub {
  private val sdkContexts =
      setOf(
          App.TYPE,
          Device.TYPE,
          OperatingSystem.TYPE,
          SentryRuntime.TYPE,
          Gpu.TYPE,
          SpanContext.TYPE,
      )

  fun scrub(event: SentryEvent): SentryEvent = event.apply {
    val operation = getTag(OPERATION_TAG)
    exceptions?.forEach { exception ->
      exception.value = operation
      exception.mechanism?.description = null
    }
    if (!isProblemReport()) message = null
    request = null
    user = user?.id?.let { sentryInstallId -> User().apply { id = sentryInstallId } }
    extras = null
    breadcrumbs = breadcrumbs?.filter { it.category == APP_BREADCRUMB_CATEGORY }
    contexts.keys().toList().filterNot { it in sdkContexts }.forEach(contexts::remove)
    contexts.device?.dropVolatileState()
  }
}

private fun Device.dropVolatileState() {
  batteryLevel = null
  isCharging = null
  batteryTemperature = null
  freeMemory = null
  freeStorage = null
  externalFreeStorage = null
  bootTime = null
  isLowMemory = null
}

/** Problem reports carry only a fixed message of the app's own; the person's text travels apart. */
internal fun SentryEvent.isProblemReport(): Boolean = getTag(PROBLEM_REPORT_TAG) == true.toString()

package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.model.ProblemReport
import io.sentry.ISerializer
import io.sentry.SentryEvent
import io.sentry.SentryItemType
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroidOptions
import io.sentry.kotlin.multiplatform.Sentry
import io.sentry.kotlin.multiplatform.SentryLevel
import io.sentry.kotlin.multiplatform.protocol.Breadcrumb
import io.sentry.kotlin.multiplatform.protocol.SentryId
import io.sentry.kotlin.multiplatform.protocol.UserFeedback
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Sends reports through the Sentry SDK. The SDK starts on the first [setEnabled] so events it
 * replays from disk (native crashes, ANRs of an earlier run) meet the stored choice, not an unknown
 * one; nothing it does may surface as an app failure.
 */
internal class SentryErrorReportSink(
    private val config: ErrorReportingConfig,
    private val ioDispatcher: CoroutineDispatcher,
) : ErrorReportSink {

  @Volatile private var enabled = false
  @Volatile private var options: SentryOptions? = null
  private val started = AtomicBoolean(false)

  override val canSendFeedback: Boolean = true

  override suspend fun setEnabled(enabled: Boolean) {
    this.enabled = enabled
    withContext(ioDispatcher) {
      guarded {
        // The first start purges inside the options callback when the switch is off.
        if (started.compareAndSet(false, true)) start() else if (!enabled) discardPending()
      }
    }
  }

  override fun breadcrumb(message: String) = guarded {
    Sentry.addBreadcrumb(Breadcrumb(message = message, category = APP_BREADCRUMB_CATEGORY))
  }

  override fun capture(failure: ReportedFailure) = guarded {
    val operation = failure.operation
    Sentry.captureException(failure.cause) { scope ->
      scope.setTag(OPERATION_TAG, operation.key)
      scope.setTag(KIND_TAG, operation.kind.name.lowercase())
      scope.setTag(CRITICAL_TAG, operation.critical.toString())
    }
  }

  override fun captureEvent(key: String, tags: Map<String, String>) = guarded {
    Sentry.captureMessage(key) { scope ->
      scope.level = SentryLevel.WARNING
      tags.forEach { (name, value) -> scope.setTag(name, value) }
    }
  }

  @Suppress("TooGenericExceptionCaught") // A failing SDK must not surface as an app failure.
  override suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean): Boolean =
      try {
        withContext(ioDispatcher) { send(feedback, includeContext) }
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (_: Throwable) {
        false
      }

  private fun send(feedback: ProblemReport, includeContext: Boolean): Boolean {
    // The SDK starts only once the consent preference resolves; a report sent before that must
    // still go out, and the options callback keeps purging when the switch is off.
    if (!Sentry.isEnabled() && started.compareAndSet(false, true)) start()
    if (!Sentry.isEnabled()) return false
    val eventId =
        Sentry.captureMessage(PROBLEM_REPORT_MESSAGE) { scope ->
          scope.setTag(PROBLEM_REPORT_TAG, true.toString())
          if (!includeContext) scope.setTag(WITHOUT_CONTEXT_TAG, true.toString())
        }
    // The KMP id wraps the platform id, and only their string forms agree on "empty".
    val accepted = eventId.toString() != SentryId.EMPTY_ID.toString()
    if (accepted) {
      Sentry.captureUserFeedback(
          UserFeedback(eventId).apply {
            comments = feedback.message
            email = feedback.email
          }
      )
    }
    return accepted
  }

  private fun start() {
    Sentry.initWithPlatformOptions { platformOptions ->
      platformOptions.applySinkOptions(config, isEnabled = { enabled })
      options = platformOptions
    }
  }

  private fun discardPending() {
    Sentry.configureScope { it.clearBreadcrumbs() }
    val options = options ?: return
    val cacheDir = options.cacheDirPath ?: return
    discardCachedReports(File(cacheDir), options.serializer)
  }

  @Suppress("TooGenericExceptionCaught") // A failing SDK must not surface as an app failure.
  private inline fun guarded(block: () -> Unit) {
    try {
      block()
    } catch (_: Throwable) {}
  }

  private companion object {
    const val KIND_TAG = "kind"
    const val CRITICAL_TAG = "critical"
    const val PROBLEM_REPORT_MESSAGE = "Problem report"
  }
}

private const val WITHOUT_CONTEXT_TAG = "without_context"
private const val ENVELOPE_FILE_SUFFIX = ".envelope"

internal fun SentryAndroidOptions.applySinkOptions(
    config: ErrorReportingConfig,
    isEnabled: () -> Boolean,
) {
  applyReportPolicy(config, isEnabled)
  isAttachScreenshot = false
  isAttachViewHierarchy = false
  // The cached-envelope integration registers after this callback and resends from disk without
  // beforeSend, so reports cached while the switch was on must be gone before it runs.
  if (!isEnabled()) cacheDirPath?.let { discardCachedReports(File(it), serializer) }
}

internal fun SentryOptions.applyReportPolicy(
    config: ErrorReportingConfig,
    isEnabled: () -> Boolean,
) {
  dsn = config.dsn
  environment = config.environment
  release = config.release
  // PII stays off by leaving both the deprecated sendDefaultPii (false) and dataCollection
  // untouched: setting any dataCollection field turns every unset one to its collecting default.
  tracesSampleRate = null
  sessionReplay.sessionSampleRate = null
  sessionReplay.onErrorSampleRate = null
  logs.isEnabled = false
  metrics.isEnabled = false
  // Sessions and client reports would keep reaching Sentry after the person opts out.
  isEnableAutoSessionTracking = false
  isSendClientReports = false
  setBeforeBreadcrumb { breadcrumb, _ ->
    breadcrumb.takeIf { it.category == APP_BREADCRUMB_CATEGORY }
  }
  setBeforeSend { event, _ -> admit(event, isEnabled()) }
}

/**
 * The SDK captures crashes on its own, so consent is enforced here too, not only upstream. A
 * problem report is the person's explicit act and passes either way.
 */
private fun admit(event: SentryEvent, enabled: Boolean): SentryEvent? {
  if (!event.isProblemReport() && !enabled) return null
  if (event.getTag(WITHOUT_CONTEXT_TAG) != null) {
    event.breadcrumbs = null
    event.removeTag(WITHOUT_CONTEXT_TAG)
  }
  return ReportScrub.scrub(event)
}

/** Deletes every report waiting on disk for delivery except problem reports. */
internal fun discardCachedReports(directory: File, serializer: ISerializer) {
  directory
      .walkTopDown()
      .filter { it.isFile && it.name.endsWith(ENVELOPE_FILE_SUFFIX) }
      .filterNot { it.holdsOnlyProblemReport(serializer) }
      .forEach { it.delete() }
}

/** An unreadable envelope counts as a report to discard. */
private fun File.holdsOnlyProblemReport(serializer: ISerializer): Boolean =
    runCatching {
          val envelope = inputStream().buffered().use(serializer::deserializeEnvelope)
          envelope != null &&
              envelope.items.all { item ->
                when (item.header.type) {
                  SentryItemType.UserFeedback -> true
                  SentryItemType.Event -> item.getEvent(serializer)?.isProblemReport() == true
                  else -> false
                }
              }
        }
        .getOrDefault(false)

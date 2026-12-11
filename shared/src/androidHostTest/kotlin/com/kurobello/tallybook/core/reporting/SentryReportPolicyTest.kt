package com.kurobello.tallybook.core.reporting

import android.database.sqlite.SQLiteConstraintException
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.JsonSerializer
import io.sentry.Sentry
import io.sentry.SentryEnvelope
import io.sentry.SentryEnvelopeItem
import io.sentry.SentryEvent
import io.sentry.SentryItemType
import io.sentry.SentryOptions
import io.sentry.UserFeedback
import io.sentry.android.core.SentryAndroidOptions
import io.sentry.protocol.Message
import io.sentry.protocol.SentryId
import io.sentry.transport.ITransport
import io.sentry.transport.RateLimiter
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs the options the sink installs through the real SDK pipeline up to the transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SentryReportPolicyTest {

  private val transport = RecordingTransport()
  private val serializer = JsonSerializer(SentryOptions())
  private var enabled = true

  @AfterTest fun closeSdk() = Sentry.close()

  @Test
  fun `a failure while reports are on arrives scrubbed with its tags and app breadcrumbs only`() {
    start()
    Sentry.addBreadcrumb(appBreadcrumb("movimiento.create"))
    Sentry.addBreadcrumb(Breadcrumb("tapped Almuerzo").apply { category = "ui.click" })

    Sentry.captureException(SQLiteConstraintException("INSERT ... 'Almuerzo' 12345.67")) { scope ->
      scope.setTag(OPERATION_TAG, "movimiento.create")
      scope.setTag("critical", "true")
    }

    val event = transport.singleEvent()
    assertFalse("Almuerzo" in transport.json(), transport.json())
    assertFalse("12345.67" in transport.json(), transport.json())
    assertEquals("SQLiteConstraintException", event.exceptions?.single()?.type)
    assertEquals("movimiento.create", event.exceptions?.single()?.value)
    assertEquals("true", event.getTag("critical"))
    assertEquals(listOf("movimiento.create"), event.breadcrumbs?.map { it.message })
  }

  @Test
  fun `a crash while reports are off never reaches the transport`() {
    enabled = false
    start()

    Sentry.captureException(IllegalStateException("Almuerzo"))

    assertTrue(transport.envelopes.isEmpty())
  }

  @Test
  fun `a problem report without context passes while reports are off and carries no breadcrumbs`() {
    enabled = false
    start()
    Sentry.addBreadcrumb(appBreadcrumb("screen:home"))

    Sentry.captureMessage("Problem report") { scope ->
      scope.setTag(PROBLEM_REPORT_TAG, "true")
      scope.setTag("without_context", "true")
    }

    val event = transport.singleEvent()
    assertEquals("Problem report", event.message?.formatted)
    assertTrue(event.breadcrumbs.isNullOrEmpty())
    assertEquals("true", event.getTag(PROBLEM_REPORT_TAG))
    assertNull(event.getTag("without_context"))
  }

  @Test
  fun `a sync event while reports are on arrives with its key allow-listed tags and sync breadcrumbs`() {
    start()
    Sentry.addBreadcrumb(appBreadcrumb("sync:cycle.start"))
    Sentry.addBreadcrumb(Breadcrumb("1AbC_driveFileId").apply { category = "http" })

    Sentry.captureMessage("sync.compaction.aborted") { scope ->
      scope.setTag("reason", "outbox_changed")
      scope.setTag("count.files", "4")
      scope.setTag("subject", "109876543210987654321")
      scope.setTag("step", "ada@example.com")
    }

    val event = transport.singleEvent()
    assertEquals("sync.compaction.aborted", event.message?.formatted)
    assertEquals(
        mapOf("reason" to "outbox_changed", "count.files" to "4"),
        event.tags?.filterKeys { it in setOf("reason", "count.files", "subject", "step") },
    )
    assertEquals(listOf("sync:cycle.start"), event.breadcrumbs?.map { it.message })
    assertFalse("ada@example.com" in transport.json(), transport.json())
    assertFalse("109876543210987654321" in transport.json(), transport.json())
  }

  @Test
  fun `a sync event while reports are off never reaches the transport`() {
    enabled = false
    start()

    Sentry.captureMessage("sync.drive.full") { scope -> scope.setTag("reason", "unknown") }

    assertTrue(transport.envelopes.isEmpty())
  }

  @Test
  fun `discarding cached reports keeps only problem reports`() {
    val directory = createTempDirectory("sentry-cache-").toFile()
    try {
      val failure =
          directory.writeEnvelope("failure", SentryEnvelope.from(serializer, event(), null))
      val outbox = directory.resolve("outbox").apply { mkdirs() }
      val nativeCrash =
          outbox.writeEnvelope("crash", SentryEnvelope.from(serializer, event(), null))
      val report =
          directory.writeEnvelope(
              "report",
              SentryEnvelope.from(serializer, event(PROBLEM_REPORT_TAG to "true"), null),
          )
      val feedback = directory.writeEnvelope("feedback", userFeedbackEnvelope())
      val unreadable = directory.resolve("broken.envelope").apply { writeText("not an envelope") }

      discardCachedReports(directory, serializer)

      assertFalse(failure.exists())
      assertFalse(nativeCrash.exists())
      assertFalse(unreadable.exists())
      assertTrue(report.exists())
      assertTrue(feedback.exists())
    } finally {
      directory.deleteRecursively()
    }
  }

  @Test
  fun `starting while reports are off purges cached reports inside the options callback`() {
    withCachedReports { options, failure, report ->
      options.applySinkOptions(CONFIG, isEnabled = { false })

      assertFalse(failure.exists())
      assertTrue(report.exists())
    }
  }

  @Test
  fun `starting while reports are on keeps cached reports`() {
    withCachedReports { options, failure, report ->
      options.applySinkOptions(CONFIG, isEnabled = { true })

      assertTrue(failure.exists())
      assertTrue(report.exists())
    }
  }

  /** The SDK keeps envelopes under a per-DSN folder of the cache directory it is given. */
  private fun withCachedReports(
      block: (options: SentryAndroidOptions, failure: File, report: File) -> Unit
  ) {
    val base = createTempDirectory("sentry-cache-").toFile()
    try {
      val options = SentryAndroidOptions().apply { cacheDirPath = base.path }
      val withDsn = SentryAndroidOptions().apply { cacheDirPath = base.path }
      withDsn.dsn = CONFIG.dsn
      val directory = File(withDsn.cacheDirPath!!).apply { mkdirs() }
      block(
          options,
          directory.writeEnvelope("failure", SentryEnvelope.from(serializer, event(), null)),
          directory.writeEnvelope(
              "report",
              SentryEnvelope.from(serializer, event(PROBLEM_REPORT_TAG to "true"), null),
          ),
      )
    } finally {
      base.deleteRecursively()
    }
  }

  private fun start() {
    Sentry.init { options: SentryOptions ->
      options.applyReportPolicy(CONFIG, isEnabled = { enabled })
      options.isEnableUncaughtExceptionHandler = false
      options.isEnableShutdownHook = false
      options.setTransportFactory { _, _ -> transport }
    }
  }

  private fun appBreadcrumb(message: String) =
      Breadcrumb(message).apply { category = APP_BREADCRUMB_CATEGORY }

  private fun event(vararg tags: Pair<String, String>) =
      SentryEvent().apply {
        message = Message().apply { formatted = "Almuerzo" }
        tags.forEach { (key, value) -> setTag(key, value) }
      }

  // user_report is what the KMP feedback API emits on Android in the pinned SDK version.
  @Suppress("DEPRECATION")
  private fun userFeedbackEnvelope(): SentryEnvelope {
    val eventId = SentryId()
    val item =
        SentryEnvelopeItem.fromUserFeedback(
            serializer,
            UserFeedback(eventId).apply { comments = "Almuerzo" },
        )
    return SentryEnvelope(eventId, null, item)
  }

  private fun File.writeEnvelope(name: String, envelope: SentryEnvelope): File =
      resolve("$name.envelope").apply { outputStream().use { serializer.serialize(envelope, it) } }

  private inner class RecordingTransport : ITransport {
    val envelopes = CopyOnWriteArrayList<SentryEnvelope>()

    fun singleEvent(): SentryEvent =
        envelopes
            .flatMap { it.items }
            .single { it.header.type == SentryItemType.Event }
            .getEvent(serializer)!!

    fun json(): String = envelopes.joinToString { envelope ->
      ByteArrayOutputStream().also { serializer.serialize(envelope, it) }.toString()
    }

    override fun send(envelope: SentryEnvelope, hint: Hint) {
      envelopes += envelope
    }

    override fun flush(timeoutMillis: Long) = Unit

    override fun getRateLimiter(): RateLimiter? = null

    override fun close(isRestarting: Boolean) = Unit

    override fun close() = Unit
  }
}

private val CONFIG =
    ErrorReportingConfig(
        dsn = "https://key@o0.ingest.sentry.io/0",
        environment = "development",
        enabled = true,
        release = "test@1.0+1",
    )

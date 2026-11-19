package com.kurobello.tallybook.core.reporting

import android.database.sqlite.SQLiteConstraintException
import io.sentry.JsonSerializer
import io.sentry.SentryEvent
import io.sentry.SentryExceptionFactory
import io.sentry.SentryOptions
import io.sentry.SentryStackTraceFactory
import io.sentry.protocol.Message
import io.sentry.protocol.Request
import io.sentry.protocol.SentryId
import io.sentry.protocol.User
import java.io.StringWriter
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReportScrubTest {

  private val options = SentryOptions()

  @Test
  fun `a storage message with a monto and a título leaves neither`() {
    val cause = SQLiteConstraintException("INSERT ... 'Almuerzo' 12345")
    val event = eventFrom(IllegalStateException("monto 12345 for Almuerzo", cause))
    event.setTag(OPERATION_TAG, "movimiento.create")

    val scrubbed = ReportScrub.scrub(event)

    val json = serialize(scrubbed)
    assertFalse("Almuerzo" in json, json)
    assertFalse("12345" in json, json)
    val exceptions = scrubbed.exceptions.orEmpty()
    assertEquals(
        setOf("IllegalStateException", "SQLiteConstraintException"),
        exceptions.map { it.type }.toSet(),
    )
    assertTrue(exceptions.all { it.value == "movimiento.create" })
    assertTrue(exceptions.all { !it.stacktrace?.frames.isNullOrEmpty() })
  }

  @Test
  fun `message request extras user details and app contexts are removed`() {
    val event = eventFrom(SQLiteConstraintException("Almuerzo"))
    event.message = Message().apply { formatted = "Almuerzo" }
    event.request = Request().apply { url = "content://Almuerzo" }
    event.setExtra("titulo", "Almuerzo")
    event.user =
        User().apply {
          id = "sentry-install-id"
          email = "persona@example.com"
          username = "Almuerzo"
        }
    event.contexts["tallybook"] = mapOf("titulo" to "Almuerzo")

    val scrubbed = ReportScrub.scrub(event)

    assertNull(scrubbed.message)
    assertNull(scrubbed.request)
    assertTrue(scrubbed.extras.isNullOrEmpty())
    assertEquals("sentry-install-id", scrubbed.user?.id)
    assertNull(scrubbed.user?.email)
    assertFalse(scrubbed.contexts.containsKey("tallybook"))
    assertFalse("Almuerzo" in serialize(scrubbed))
  }

  private fun eventFrom(throwable: Throwable): SentryEvent =
      SentryEvent(throwable).apply {
        eventId = SentryId("0".repeat(SENTRY_ID_LENGTH))
        timestamp = Date(0)
        exceptions =
            SentryExceptionFactory(SentryStackTraceFactory(options)).getSentryExceptions(throwable)
      }

  private fun serialize(event: SentryEvent): String =
      StringWriter().also { JsonSerializer(options).serialize(event, it) }.toString()

  private companion object {
    const val SENTRY_ID_LENGTH = 32
  }
}

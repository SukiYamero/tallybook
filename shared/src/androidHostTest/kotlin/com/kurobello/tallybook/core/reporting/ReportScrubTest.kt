package com.kurobello.tallybook.core.reporting

import android.database.sqlite.SQLiteConstraintException
import io.sentry.JsonSerializer
import io.sentry.SentryEvent
import io.sentry.SentryExceptionFactory
import io.sentry.SentryOptions
import io.sentry.SentryStackTraceFactory
import io.sentry.protocol.Device
import io.sentry.protocol.Message
import io.sentry.protocol.Request
import io.sentry.protocol.SentryId
import io.sentry.protocol.User
import java.io.StringWriter
import java.util.Date
import java.util.TimeZone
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

  @Test
  fun `volatile device state is dropped and stable traits survive`() {
    val event = eventFrom(SQLiteConstraintException("x"))
    event.contexts.setDevice(
        Device().apply {
          model = "Pixel"
          family = "Pixel"
          manufacturer = "Google"
          brand = "google"
          archs = arrayOf("arm64-v8a")
          memorySize = MEMORY_SIZE
          storageSize = STORAGE_SIZE
          screenDensity = SCREEN_DENSITY
          locale = "es_AR"
          timezone = TimeZone.getTimeZone("America/Argentina/Buenos_Aires")
          batteryLevel = BATTERY_LEVEL
          isCharging = true
          batteryTemperature = BATTERY_TEMPERATURE
          freeMemory = MEMORY_SIZE / 2
          freeStorage = STORAGE_SIZE / 2
          externalFreeStorage = STORAGE_SIZE / 2
          bootTime = Date(1)
          isLowMemory = true
        }
    )

    val device = ReportScrub.scrub(event).contexts.device!!

    assertNull(device.batteryLevel)
    assertNull(device.isCharging)
    assertNull(device.batteryTemperature)
    assertNull(device.freeMemory)
    assertNull(device.freeStorage)
    assertNull(device.externalFreeStorage)
    assertNull(device.bootTime)
    assertNull(device.isLowMemory)
    assertEquals("Pixel", device.model)
    assertEquals("Pixel", device.family)
    assertEquals("Google", device.manufacturer)
    assertEquals("google", device.brand)
    assertEquals(listOf("arm64-v8a"), device.archs?.toList())
    assertEquals(MEMORY_SIZE, device.memorySize)
    assertEquals(STORAGE_SIZE, device.storageSize)
    assertEquals(SCREEN_DENSITY, device.screenDensity)
    assertEquals("es_AR", device.locale)
    assertEquals("America/Argentina/Buenos_Aires", device.timezone?.id)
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
    const val MEMORY_SIZE = 8_000_000_000L
    const val STORAGE_SIZE = 128_000_000_000L
    const val SCREEN_DENSITY = 2.75f
    const val BATTERY_LEVEL = 80f
    const val BATTERY_TEMPERATURE = 30f
  }
}

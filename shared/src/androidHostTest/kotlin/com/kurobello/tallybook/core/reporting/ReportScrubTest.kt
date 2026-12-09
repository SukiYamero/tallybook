package com.kurobello.tallybook.core.reporting

import android.database.sqlite.SQLiteConstraintException
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStep
import io.sentry.Breadcrumb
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
  fun `a known sync key survives as the message and an unknown message is dropped`() {
    SyncEventKey.entries.forEach { key ->
      val scrubbed = ReportScrub.scrub(syncEvent(key.key))
      assertEquals(key.key, scrubbed.message?.formatted)
    }

    assertNull(ReportScrub.scrub(syncEvent("sync.compaction.hashMismatch ada@example.com")).message)
    assertNull(ReportScrub.scrub(syncEvent("sync.unknown")).message)
    assertNull(ReportScrub.scrub(syncEvent("Almuerzo")).message)
  }

  @Test
  fun `a problem report keeps its fixed message`() {
    val event = syncEvent("Problem report").apply { setTag(PROBLEM_REPORT_TAG, "true") }

    assertEquals("Problem report", ReportScrub.scrub(event).message?.formatted)
  }

  @Test
  fun `every allow-listed sync tag survives on a sync event`() {
    val event = syncEvent(SyncEventKey.HASH_MISMATCH.key)
    val allowed =
        mapOf(
            "reason" to "digest_mismatch",
            "step" to "compact",
            "size" to "<256KiB",
            "duration" to "≥2min",
            "formatVersion" to "1",
            "schemaVersion" to "15",
        ) + SyncCountKey.entries.associate { "count.${it.code}" to "100000" }
    allowed.forEach(event::setTag)

    assertEquals(allowed, ReportScrub.scrub(event).tags)
  }

  @Test
  fun `the stage 3 reason codes, step and counts survive on a sync event`() {
    val event = syncEvent(SyncEventKey.FILE_UNREADABLE.key)
    val allowed =
        mapOf(
            "reason" to SyncReasonCode.FUTURE_STAMP.code,
            "step" to SyncStep.APPLY.code,
            "count.applied" to "5",
            "count.quarantined" to "2",
            "count.repaired" to "1",
        )
    allowed.forEach(event::setTag)

    assertEquals(allowed, ReportScrub.scrub(event).tags)

    val owner = syncEvent(SyncEventKey.FILE_UNREADABLE.key)
    owner.setTag("reason", SyncReasonCode.WRONG_OWNER.code)
    assertEquals(mapOf("reason" to "wrong_owner"), ReportScrub.scrub(owner).tags)
  }

  @Test
  fun `the too large reason survives on an unreadable file event`() {
    val event = syncEvent(SyncEventKey.FILE_UNREADABLE.key)
    val allowed =
        mapOf(
            "reason" to SyncReasonCode.TOO_LARGE.code,
            "step" to SyncStep.APPLY.code,
            "count.quarantined" to "1",
        )
    allowed.forEach(event::setTag)

    assertEquals(allowed, ReportScrub.scrub(event).tags)
  }

  @Test
  fun `the erase incomplete event keeps its reason, step and counts`() {
    val event = syncEvent(SyncEventKey.ERASE_INCOMPLETE.key)
    val allowed =
        mapOf(
            "reason" to SyncReasonCode.STILL_LISTED.code,
            "step" to SyncStep.ERASE_VERIFY.code,
            "count.files" to "12",
            "count.deleted" to "11",
            "count.pending" to "1",
        )
    allowed.forEach(event::setTag)

    val scrubbed = ReportScrub.scrub(event)

    assertEquals(allowed, scrubbed.tags)
    assertEquals("sync.erase.incomplete", scrubbed.message?.formatted)
  }

  @Test
  fun `the erase marker events keep their keys, reasons and counts`() {
    listOf(SyncEventKey.ERASE_MARKER_UNREADABLE, SyncEventKey.ERASE_STRAY_REMOVED).forEach { key ->
      val event = syncEvent(key.key)
      val allowed =
          mapOf(
              "reason" to SyncReasonCode.MARKER_INVALID.code,
              "count.markers" to "2",
              "count.deleted" to "3",
          )
      allowed.forEach(event::setTag)

      val scrubbed = ReportScrub.scrub(event)

      assertEquals(allowed, scrubbed.tags)
      assertEquals(key.key, scrubbed.message?.formatted)
    }
  }

  @Test
  fun `a non allow-listed tag key is dropped from a sync event`() {
    val event = syncEvent(SyncEventKey.DRIVE_FULL.key)
    event.setTag("reason", "unknown")
    listOf(
            "subject",
            "email",
            "fileId",
            "operation",
            "count.",
            "count.email",
            "Reason",
            "count.files.x",
        )
        .forEach { event.setTag(it, "unknown") }

    assertEquals(mapOf("reason" to "unknown"), ReportScrub.scrub(event).tags)
  }

  @Test
  fun `a tag value outside the allowed shape is dropped from a sync event`() {
    val event = syncEvent(SyncEventKey.DRIVE_FULL.key)
    event.setTag("reason", "unknown")
    event.setTag("step", "a".repeat(33))
    event.setTag("size", "ada@example.com")
    event.setTag("duration", "")
    event.setTag("count.files", "12 files")
    event.setTag("schemaVersion", "1AbC/driveFileId")

    assertEquals(mapOf("reason" to "unknown"), ReportScrub.scrub(event).tags)
  }

  @Test
  fun `a value of exactly 32 allowed characters survives`() {
    val event = syncEvent(SyncEventKey.DRIVE_FULL.key)
    event.setTag("reason", "a".repeat(32))

    assertEquals(mapOf("reason" to "a".repeat(32)), ReportScrub.scrub(event).tags)
  }

  @Test
  fun `sync tags on an event that is not a sync event are left to the existing policy`() {
    val event = syncEvent("Almuerzo")
    event.setTag("reason", "unknown")

    val scrubbed = ReportScrub.scrub(event)

    assertNull(scrubbed.message)
    assertEquals(mapOf("reason" to "unknown"), scrubbed.tags)
  }

  @Test
  fun `a sync event keeps only the app's own breadcrumbs`() {
    val event = syncEvent(SyncEventKey.DRIVE_FULL.key)
    event.addBreadcrumb(Breadcrumb("sync:cycle.start").apply { category = APP_BREADCRUMB_CATEGORY })
    event.addBreadcrumb(Breadcrumb("1AbC_driveFileId").apply { category = "http" })

    assertEquals(
        listOf("sync:cycle.start"),
        ReportScrub.scrub(event).breadcrumbs?.map { it.message },
    )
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

  private fun syncEvent(message: String): SentryEvent =
      SentryEvent().apply { this.message = Message().apply { formatted = message } }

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

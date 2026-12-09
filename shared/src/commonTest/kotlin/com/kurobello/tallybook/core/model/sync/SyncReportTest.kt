package com.kurobello.tallybook.core.model.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class SyncReportTest {

  private val tagValue = Regex("[A-Za-z0-9_.<≥]{1,32}")
  private val breadcrumbGrammar = Regex("sync:[a-z]+(\\.[a-z]+)?(:[a-z_]+(=[0-9]{1,6})?)*")

  private fun assertAllowedTags(tags: Map<String, String>) {
    val allowedCountKeys = SyncCountKey.entries.map { SyncTagKeys.COUNT_PREFIX + it.code }
    tags.forEach { (name, value) ->
      assertTrue(name in SyncTagKeys.fixed || name in allowedCountKeys, "tag key $name")
      assertTrue(tagValue.matches(value), "tag value $value for $name")
    }
  }

  @Test
  fun everyEnumCodeIsATagSafeValue() {
    val codes =
        SyncEventKey.entries.map { it.key } +
            SyncReasonCode.entries.map { it.code } +
            SyncStep.entries.map { it.code } +
            SyncCountKey.entries.map { it.code } +
            SyncOutcome.entries.map { it.code } +
            SyncPause.entries.map { it.code } +
            SizeBucket.entries.map { it.label } +
            DurationBucket.entries.map { it.label }
    codes.forEach { assertTrue(tagValue.matches(it), it) }
  }

  @Test
  fun everyCombinationOfFieldsAtItsExtremeYieldsOnlyAllowedTags() {
    val extremes = mapOf(Int.MAX_VALUE to Int.MIN_VALUE, 0 to -1, 1 to Int.MAX_VALUE)
    var checked = 0
    SyncEventKey.entries.forEach { key ->
      extremes.forEach { (high, low) ->
        (SyncReasonCode.entries + null).forEach { reason ->
          (SyncStep.entries + null).forEach { step ->
            (SizeBucket.entries + null).forEach { size ->
              (DurationBucket.entries + null).forEach { duration ->
                val report =
                    SyncReport(
                        key = key,
                        reason = reason,
                        step = step,
                        counts =
                            SyncCountKey.entries.associateWith {
                              if (it.ordinal % 2 == 0) high else low
                            },
                        sizeBucket = size,
                        durationBucket = duration,
                        formatVersion = high,
                        schemaVersion = low,
                    )
                assertAllowedTags(report.tags())
                checked++
              }
            }
          }
        }
      }
    }
    assertTrue(checked > 0)
  }

  @Test
  fun countsAndVersionsAreClampedToSmallIntegers() {
    val tags =
        SyncReport(
                SyncEventKey.REPEATED_FAILURE,
                counts =
                    mapOf(
                        SyncCountKey.FILES to Int.MAX_VALUE,
                        SyncCountKey.DELETED to Int.MIN_VALUE,
                    ),
                formatVersion = Int.MAX_VALUE,
                schemaVersion = Int.MIN_VALUE,
            )
            .tags()

    assertEquals("100000", tags["count.files"])
    assertEquals("0", tags["count.deleted"])
    assertEquals("999", tags["formatVersion"])
    assertEquals("0", tags["schemaVersion"])
  }

  @Test
  fun anEmptyReportHasNoTagsAndAFullOneHasEachKeyOnce() {
    assertEquals(emptyMap(), SyncReport(SyncEventKey.DRIVE_FULL).tags())

    val full =
        SyncReport(
                SyncEventKey.HASH_MISMATCH,
                reason = SyncReasonCode.DIGEST_MISMATCH,
                step = SyncStep.COMPACT,
                counts = mapOf(SyncCountKey.CHANGE_FILES to 3),
                sizeBucket = SizeBucket.UNDER_2_MIB,
                durationBucket = DurationBucket.UNDER_30_S,
                formatVersion = 1,
                schemaVersion = 15,
            )
            .tags()

    assertEquals(
        mapOf(
            "reason" to "digest_mismatch",
            "step" to "compact",
            "count.change_files" to "3",
            "size" to "<2MiB",
            "duration" to "<30s",
            "formatVersion" to "1",
            "schemaVersion" to "15",
        ),
        full,
    )
  }

  @Test
  fun sizeBucketsSplitAtTheirBoundaries() {
    val kib = 1024L
    val mib = kib * kib
    assertEquals(SizeBucket.UNDER_256_KIB, SizeBucket.of(0))
    assertEquals(SizeBucket.UNDER_256_KIB, SizeBucket.of(256 * kib - 1))
    assertEquals(SizeBucket.UNDER_1_MIB, SizeBucket.of(256 * kib))
    assertEquals(SizeBucket.UNDER_2_MIB, SizeBucket.of(mib))
    assertEquals(SizeBucket.UNDER_4_MIB, SizeBucket.of(2 * mib))
    assertEquals(SizeBucket.UNDER_5_MIB, SizeBucket.of(4 * mib))
    assertEquals(SizeBucket.FROM_5_MIB, SizeBucket.of(5 * mib))
    assertEquals(SizeBucket.FROM_5_MIB, SizeBucket.of(Long.MAX_VALUE))
  }

  @Test
  fun durationBucketsSplitAtTheirBoundaries() {
    assertEquals(DurationBucket.UNDER_1_S, DurationBucket.of(999.milliseconds))
    assertEquals(DurationBucket.UNDER_5_S, DurationBucket.of(1.seconds))
    assertEquals(DurationBucket.UNDER_30_S, DurationBucket.of(5.seconds))
    assertEquals(DurationBucket.UNDER_2_MIN, DurationBucket.of(30.seconds))
    assertEquals(DurationBucket.FROM_2_MIN, DurationBucket.of(2.minutes))
  }

  @Test
  fun breadcrumbMessagesFollowAFixedGrammarEvenAtExtremeCounts() {
    val crumbs =
        listOf(
            SyncBreadcrumb.CycleStart,
            SyncBreadcrumb.CompactionVerified,
            SyncBreadcrumb.Join,
            SyncBreadcrumb.Converge,
            SyncBreadcrumb.CleanupSuperseded,
            SyncBreadcrumb.ErasedElsewhere,
        ) +
            SyncStep.entries.flatMap { step ->
              SyncOutcome.entries.map { SyncBreadcrumb.CycleEnd(step, it) }
            } +
            SyncPause.entries.map(SyncBreadcrumb::Pause) +
            listOf(Int.MAX_VALUE, Int.MIN_VALUE, 0, 7).flatMap {
              listOf(
                  SyncBreadcrumb.CompactionStart(it),
                  SyncBreadcrumb.Cleanup(it, it),
                  SyncBreadcrumb.Apply(it),
                  SyncBreadcrumb.ApplyDone(it, it),
              )
            }

    crumbs.forEach { assertTrue(breadcrumbGrammar.matches(it.message()), it.message()) }
    assertEquals("sync:apply:files=3", SyncBreadcrumb.Apply(3).message())
    assertEquals("sync:apply:files=0", SyncBreadcrumb.Apply(-1).message())
    assertEquals("sync:apply.done:applied=4:repaired=0", SyncBreadcrumb.ApplyDone(4, -2).message())
    assertEquals("sync:join", SyncBreadcrumb.Join.message())
    assertEquals("sync:converge", SyncBreadcrumb.Converge.message())
    assertEquals("sync:erased.elsewhere", SyncBreadcrumb.ErasedElsewhere.message())
    assertEquals("sync:cleanup.superseded", SyncBreadcrumb.CleanupSuperseded.message())
    assertEquals("sync:cleanup:deleted=7:pending=0", SyncBreadcrumb.Cleanup(7, -3).message())
    assertEquals(
        "sync:pause:backups_missing",
        SyncBreadcrumb.Pause(SyncPause.BackupsMissing).message(),
    )
  }

  @Test
  fun theStage3VocabularyKeepsItsWireCodes() {
    assertEquals("future_stamp", SyncReasonCode.FUTURE_STAMP.code)
    assertEquals("wrong_owner", SyncReasonCode.WRONG_OWNER.code)
    assertEquals("apply", SyncStep.APPLY.code)
    assertEquals("applied", SyncCountKey.APPLIED.code)
    assertEquals("quarantined", SyncCountKey.QUARANTINED.code)
    assertEquals("repaired", SyncCountKey.REPAIRED.code)

    val tags =
        SyncReport(
                SyncEventKey.FILE_UNREADABLE,
                reason = SyncReasonCode.FUTURE_STAMP,
                step = SyncStep.APPLY,
                counts = mapOf(SyncCountKey.QUARANTINED to 2, SyncCountKey.APPLIED to 5),
            )
            .tags()
    assertEquals(
        mapOf(
            "reason" to "future_stamp",
            "step" to "apply",
            "count.quarantined" to "2",
            "count.applied" to "5",
        ),
        tags,
    )
  }

  @Test
  fun theEraseMarkerVocabularyKeepsItsWireCodes() {
    assertEquals("sync.erase.markerUnreadable", SyncEventKey.ERASE_MARKER_UNREADABLE.key)
    assertEquals("sync.erase.strayRemoved", SyncEventKey.ERASE_STRAY_REMOVED.key)
    assertEquals("marker_missing", SyncReasonCode.MARKER_MISSING.code)
    assertEquals("marker_invalid", SyncReasonCode.MARKER_INVALID.code)
    assertEquals("drive_full", SyncReasonCode.DRIVE_FULL.code)
    assertEquals("target_erased", SyncReasonCode.TARGET_ERASED.code)
    assertEquals("markers", SyncCountKey.MARKERS.code)

    val tags =
        SyncReport(
                SyncEventKey.ERASE_MARKER_UNREADABLE,
                reason = SyncReasonCode.MARKER_INVALID,
                counts = mapOf(SyncCountKey.MARKERS to 2),
            )
            .tags()
    assertEquals(mapOf("reason" to "marker_invalid", "count.markers" to "2"), tags)
  }

  @Test
  fun everyStatusMapsToAnOutcomeWithoutItsFreeText() {
    val statuses =
        listOf(
            SyncStatus.UpToDate(Instant.fromEpochSeconds(0)),
            SyncStatus.Pending,
            SyncStatus.BackingUp,
            SyncStatus.Converging,
            SyncStatus.ConvergenceBlocked,
            SyncStatus.ConsentRequired,
            SyncStatus.Offline,
            SyncStatus.Failed("ada@example.com 1AbC", retryable = true),
            SyncStatus.Failed("ada@example.com 1AbC", retryable = false),
            SyncStatus.UpdateRequired,
            SyncStatus.ChoiceRequired,
            SyncStatus.BackupsMissing,
            SyncStatus.TooLarge,
            SyncStatus.CouldNotVerify,
            SyncStatus.SomeFilesUnreadable(3),
            SyncStatus.CheckDate,
            SyncStatus.DriveFull,
            SyncStatus.ErasedElsewhere,
        )

    val outcomes = statuses.map { it.toOutcome() }

    assertEquals(SyncOutcome.entries.toSet(), outcomes.toSet())
    outcomes.forEach { assertTrue(tagValue.matches(it.code)) }
  }

  @Test
  fun eventKeysResolveFromTheirWireKeyOnly() {
    SyncEventKey.entries.forEach { assertEquals(it, SyncEventKey.fromKey(it.key)) }
    assertNull(SyncEventKey.fromKey("Problem report"))
    assertNull(SyncEventKey.fromKey("sync.unknown"))
    assertNull(SyncEventKey.fromKey(null))
  }
}

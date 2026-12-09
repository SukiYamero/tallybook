package com.kurobello.tallybook.core.model.sync

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Names a sync signal worth telling the team about; [key] is the event message and never changes
 * once shipped.
 */
enum class SyncEventKey(val key: String) {
  HASH_MISMATCH("sync.compaction.hashMismatch"),
  COMPACTION_ABORTED("sync.compaction.aborted"),
  MERGE_INVARIANT("sync.merge.invariant"),
  UPLOAD_VERIFY_FAILED("sync.upload.verifyFailed"),
  FILE_UNREADABLE("sync.file.unreadable"),
  NEWER_FORMAT("sync.file.newerFormat"),
  BASE_SIZE_2MIB("sync.base.size2MiB"),
  BASE_SIZE_4MIB("sync.base.size4MiB"),
  REPEATED_FAILURE("sync.failure.repeated"),
  DRIVE_FULL("sync.drive.full"),
  ERASE_INCOMPLETE("sync.erase.incomplete"),
  ERASE_MARKER_UNREADABLE("sync.erase.markerUnreadable"),
  ERASE_STRAY_REMOVED("sync.erase.strayRemoved");

  companion object {
    fun fromKey(key: String?): SyncEventKey? = entries.firstOrNull { it.key == key }
  }
}

/** Why a signal fired, or which verification branch it came from; [code] is a tag value. */
enum class SyncReasonCode(val code: String) {
  MD5_CHECKSUM("md5_checksum"),
  SHA256_CHECKSUM("sha256_checksum"),
  DOWNLOAD_DIGEST("download_digest"),
  DIGEST_MISMATCH("digest_mismatch"),
  DOWNLOAD_MISSING("download_missing"),
  FUTURE_STAMP("future_stamp"),
  WRONG_OWNER("wrong_owner"),
  DECODE_FAILED("decode_failed"),
  TOO_LARGE("too_large"),
  OUTBOX_CHANGED("outbox_changed"),
  VERIFY_FAILED("verify_failed"),
  PERMISSION_DENIED("permission_denied"),
  CONFIGURATION("configuration"),
  NOT_RESTORABLE("not_restorable"),
  STILL_LISTED("still_listed"),
  MARKER_MISSING("marker_missing"),
  MARKER_INVALID("marker_invalid"),
  DRIVE_FULL("drive_full"),
  TARGET_ERASED("target_erased"),
  UNKNOWN("unknown"),
}

/** A stage of a sync cycle; [code] is a tag value and a breadcrumb segment. */
enum class SyncStep(val code: String) {
  TOKEN("token"),
  RECONCILE("reconcile"),
  LIST("list"),
  ANALYZE("analyze"),
  CAPTURE("capture"),
  ENCODE("encode"),
  UPLOAD("upload"),
  VERIFY("verify"),
  COMPACT("compact"),
  CLEANUP("cleanup"),
  APPLY("apply"),
  ERASE_LIST("erase_list"),
  ERASE_DELETE("erase_delete"),
  ERASE_VERIFY("erase_verify"),
  ERASE_LOCAL("erase_local"),
}

/** What a count measures; its tag key is `count.<code>`. */
enum class SyncCountKey(val code: String) {
  FILES("files"),
  CHANGE_FILES("change_files"),
  DELETED("deleted"),
  PENDING("pending"),
  FAILURE_STREAK("failure_streak"),
  APPLIED("applied"),
  QUARANTINED("quarantined"),
  REPAIRED("repaired"),
  MARKERS("markers"),
}

private const val KIB_256 = 256L * 1024
private const val MIB_1 = 1024L * 1024
private const val MIB_2 = 2 * MIB_1
private const val MIB_4 = 4 * MIB_1
private const val MIB_5 = 5 * MIB_1

/** Stored size of a sync file, coarse enough to say nothing about its content. */
enum class SizeBucket(val label: String) {
  UNDER_256_KIB("<256KiB"),
  UNDER_1_MIB("<1MiB"),
  UNDER_2_MIB("<2MiB"),
  UNDER_4_MIB("<4MiB"),
  UNDER_5_MIB("<5MiB"),
  FROM_5_MIB("≥5MiB");

  companion object {
    fun of(bytes: Long): SizeBucket =
        when {
          bytes < KIB_256 -> UNDER_256_KIB
          bytes < MIB_1 -> UNDER_1_MIB
          bytes < MIB_2 -> UNDER_2_MIB
          bytes < MIB_4 -> UNDER_4_MIB
          bytes < MIB_5 -> UNDER_5_MIB
          else -> FROM_5_MIB
        }
  }
}

/** How long a sync operation took, in ranges. */
enum class DurationBucket(val label: String) {
  UNDER_1_S("<1s"),
  UNDER_5_S("<5s"),
  UNDER_30_S("<30s"),
  UNDER_2_MIN("<2min"),
  FROM_2_MIN("≥2min");

  companion object {
    fun of(duration: Duration): DurationBucket =
        when {
          duration < 1.seconds -> UNDER_1_S
          duration < 5.seconds -> UNDER_5_S
          duration < 30.seconds -> UNDER_30_S
          duration < 2.minutes -> UNDER_2_MIN
          else -> FROM_2_MIN
        }
  }
}

/** Where a cycle ended, as a closed set: [SyncStatus.Failed.reason] is free text and stays out. */
enum class SyncOutcome(val code: String) {
  UP_TO_DATE("up_to_date"),
  PENDING("pending"),
  BACKING_UP("backing_up"),
  CONVERGING("converging"),
  CONVERGENCE_BLOCKED("convergence_blocked"),
  CONSENT_REQUIRED("consent_required"),
  OFFLINE("offline"),
  FAILED_RETRYABLE("failed_retryable"),
  FAILED("failed"),
  UPDATE_REQUIRED("update_required"),
  CHOICE_REQUIRED("choice_required"),
  BACKUPS_MISSING("backups_missing"),
  TOO_LARGE("too_large"),
  COULD_NOT_VERIFY("could_not_verify"),
  SOME_FILES_UNREADABLE("some_files_unreadable"),
  CHECK_DATE("check_date"),
  DRIVE_FULL("drive_full"),
  ERASED_ELSEWHERE("erased_elsewhere"),
}

private val outcomes: Map<SyncStatus, SyncOutcome> =
    mapOf(
        SyncStatus.Pending to SyncOutcome.PENDING,
        SyncStatus.BackingUp to SyncOutcome.BACKING_UP,
        SyncStatus.Converging to SyncOutcome.CONVERGING,
        SyncStatus.ConvergenceBlocked to SyncOutcome.CONVERGENCE_BLOCKED,
        SyncStatus.ConsentRequired to SyncOutcome.CONSENT_REQUIRED,
        SyncStatus.Offline to SyncOutcome.OFFLINE,
        SyncStatus.UpdateRequired to SyncOutcome.UPDATE_REQUIRED,
        SyncStatus.ChoiceRequired to SyncOutcome.CHOICE_REQUIRED,
        SyncStatus.BackupsMissing to SyncOutcome.BACKUPS_MISSING,
        SyncStatus.TooLarge to SyncOutcome.TOO_LARGE,
        SyncStatus.CouldNotVerify to SyncOutcome.COULD_NOT_VERIFY,
        SyncStatus.CheckDate to SyncOutcome.CHECK_DATE,
        SyncStatus.DriveFull to SyncOutcome.DRIVE_FULL,
        SyncStatus.ErasedElsewhere to SyncOutcome.ERASED_ELSEWHERE,
    )

/** The statuses that carry data are not in the table: the count never reaches telemetry. */
fun SyncStatus.toOutcome(): SyncOutcome =
    when (this) {
      is SyncStatus.UpToDate -> SyncOutcome.UP_TO_DATE
      is SyncStatus.SomeFilesUnreadable -> SyncOutcome.SOME_FILES_UNREADABLE
      is SyncStatus.Failed -> failedOutcome(retryable)
      else -> outcomes.getValue(this)
    }

private fun failedOutcome(retryable: Boolean) =
    if (retryable) SyncOutcome.FAILED_RETRYABLE else SyncOutcome.FAILED

/** Tag keys a [SyncReport] can produce; the Android scrub allow-lists exactly these. */
object SyncTagKeys {
  const val REASON = "reason"
  const val STEP = "step"
  const val SIZE = "size"
  const val DURATION = "duration"
  const val FORMAT_VERSION = "formatVersion"
  const val SCHEMA_VERSION = "schemaVersion"
  const val COUNT_PREFIX = "count."

  val fixed: Set<String> = setOf(REASON, STEP, SIZE, DURATION, FORMAT_VERSION, SCHEMA_VERSION)
}

private const val MAX_COUNT = 100_000
private const val MAX_VERSION = 999

private fun Int.boundedCount(): Int = coerceIn(0, MAX_COUNT)

/**
 * One data-safety signal. Every field is an enum, a bucket or an [Int], so a report cannot carry
 * row content, amounts, names, emails, subjects, tokens or Drive file IDs.
 */
data class SyncReport(
    val key: SyncEventKey,
    val reason: SyncReasonCode? = null,
    val step: SyncStep? = null,
    val counts: Map<SyncCountKey, Int> = emptyMap(),
    val sizeBucket: SizeBucket? = null,
    val durationBucket: DurationBucket? = null,
    val formatVersion: Int? = null,
    val schemaVersion: Int? = null,
) {
  /** Counts and versions are clamped so a corrupt value cannot become a long or negative tag. */
  fun tags(): Map<String, String> = buildMap {
    reason?.let { put(SyncTagKeys.REASON, it.code) }
    step?.let { put(SyncTagKeys.STEP, it.code) }
    counts.forEach { (countKey, value) ->
      put(SyncTagKeys.COUNT_PREFIX + countKey.code, value.boundedCount().toString())
    }
    sizeBucket?.let { put(SyncTagKeys.SIZE, it.label) }
    durationBucket?.let { put(SyncTagKeys.DURATION, it.label) }
    formatVersion?.let { put(SyncTagKeys.FORMAT_VERSION, it.coerceIn(0, MAX_VERSION).toString()) }
    schemaVersion?.let { put(SyncTagKeys.SCHEMA_VERSION, it.coerceIn(0, MAX_VERSION).toString()) }
  }
}

/** A step of the sync story that only travels with an event; [message] follows a fixed grammar. */
sealed interface SyncBreadcrumb {
  fun message(): String

  data object CycleStart : SyncBreadcrumb {
    override fun message() = "sync:cycle.start"
  }

  data class CycleEnd(val step: SyncStep, val outcome: SyncOutcome) : SyncBreadcrumb {
    override fun message() = "sync:cycle.end:${step.code}:${outcome.code}"
  }

  data class CompactionStart(val files: Int) : SyncBreadcrumb {
    override fun message() = "sync:compaction.start:files=${files.boundedCount()}"
  }

  data object CompactionVerified : SyncBreadcrumb {
    override fun message() = "sync:compaction.verified"
  }

  data class Cleanup(val deleted: Int, val pending: Int) : SyncBreadcrumb {
    override fun message() =
        "sync:cleanup:deleted=${deleted.boundedCount()}:pending=${pending.boundedCount()}"
  }

  data object CleanupSuperseded : SyncBreadcrumb {
    override fun message() = "sync:cleanup.superseded"
  }

  data class Apply(val files: Int) : SyncBreadcrumb {
    override fun message() = "sync:apply:files=${files.boundedCount()}"
  }

  data class ApplyDone(val applied: Int, val repaired: Int) : SyncBreadcrumb {
    override fun message() =
        "sync:apply.done:applied=${applied.boundedCount()}:repaired=${repaired.boundedCount()}"
  }

  data object Join : SyncBreadcrumb {
    override fun message() = "sync:join"
  }

  data object Converge : SyncBreadcrumb {
    override fun message() = "sync:converge"
  }

  data class Erase(val step: SyncStep) : SyncBreadcrumb {
    override fun message() = "sync:erase:${step.code}"
  }

  data object ErasedElsewhere : SyncBreadcrumb {
    override fun message() = "sync:erased.elsewhere"
  }

  data class Pause(val reason: SyncPause) : SyncBreadcrumb {
    override fun message() = "sync:pause:${reason.code}"
  }
}

/** Where sync code reports; it never throws and sends nothing the person switched off. */
interface SyncTelemetry {
  fun event(report: SyncReport)

  fun breadcrumb(crumb: SyncBreadcrumb)

  companion object {
    val None: SyncTelemetry =
        object : SyncTelemetry {
          override fun event(report: SyncReport) = Unit

          override fun breadcrumb(crumb: SyncBreadcrumb) = Unit
        }
  }
}

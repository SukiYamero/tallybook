package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import kotlin.time.Instant

/**
 * The kind of a stored sync file. [wireName] is the envelope `kind` and Drive's `tallybookKind`.
 */
enum class SyncFileKind {
  Base,
  Change;

  val wireName: String
    get() = name.lowercase()

  companion object {
    fun fromWireName(value: String): SyncFileKind? = entries.firstOrNull { it.wireName == value }
  }
}

/** Digests and size of a stored file's bytes. */
data class Digests(val sha256: String, val md5: String, val size: Long)

/**
 * What a capture read in one transaction: the aggregates to publish and the outbox keys they came
 * from.
 */
data class CapturedContent(
    val aggregates: List<SyncAggregate>,
    val outboxKeys: Map<AggregateKey, ChangeStamp>,
)

/**
 * The canonical hash of the non-`SEED` content and how many keys the outbox held when it was read.
 */
data class LocalHash(val hash: String, val outboxSize: Int)

/** Where a dataset's backup stands; the UI maps it to text, so nothing here is user-facing copy. */
sealed interface SyncStatus {
  data class UpToDate(val lastBackupAt: Instant) : SyncStatus

  data object Pending : SyncStatus

  data object BackingUp : SyncStatus

  /**
   * This dataset lost the two-copies race and a convergence into the winner is requested. Never
   * persisted: the next cycle derives it again.
   */
  data object Converging : SyncStatus

  /**
   * A lower dataset exists that this device cannot converge into (its files are unreadable, of
   * another owner or too large for this app), so this dataset is backed up to its own files. Never
   * persisted beyond the convergence marker: each cycle derives it again.
   */
  data object ConvergenceBlocked : SyncStatus

  data object ConsentRequired : SyncStatus

  data object Offline : SyncStatus

  /**
   * [reason] is a stable diagnostic code, safe to report; [retryable] says whether Back up now may
   * help.
   */
  data class Failed(val reason: String, val retryable: Boolean) : SyncStatus

  data object UpdateRequired : SyncStatus

  data object ChoiceRequired : SyncStatus

  data object BackupsMissing : SyncStatus

  data object TooLarge : SyncStatus

  data object CouldNotVerify : SyncStatus

  /**
   * Everything this device holds is backed up, but [count] files of other devices could not be read
   * (and are not covered by a base this device applied): they are set aside, never deleted, and a
   * session open or Back up now fetches them again.
   */
  data class SomeFilesUnreadable(val count: Int) : SyncStatus

  data object CheckDate : SyncStatus

  data object DriveFull : SyncStatus

  /**
   * An erase marker names this dataset: another device of the account erased it. The cycle stopped
   * before it applied or published anything and asked for the local erase. Never persisted.
   */
  data object ErasedElsewhere : SyncStatus
}

/** A persisted step of a sync operation, where tests and debug tools can kill or delay the run. */
sealed interface SyncCheckpoint {
  data object AfterStage : SyncCheckpoint

  data object AfterCreate : SyncCheckpoint

  data object AfterAcknowledge : SyncCheckpoint

  data object AfterStagedDelete : SyncCheckpoint

  data object AfterCleanupDelete : SyncCheckpoint

  /** Every file of an apply step is downloaded and decoded; nothing is written yet. */
  data object AfterApplyFetch : SyncCheckpoint

  /** An apply transaction has committed. */
  data object AfterApply : SyncCheckpoint

  data class AssociationStep(val step: Int) : SyncCheckpoint

  /** A persisted step of an account erasure; build it through [ErasureSteps]. */
  data class ErasureStep(val step: Int) : SyncCheckpoint
}

/** Production code calls [reached] after each persisted step; the default does nothing. */
fun interface SyncCheckpoints {
  suspend fun reached(point: SyncCheckpoint)

  companion object {
    val None: SyncCheckpoints = SyncCheckpoints {}
  }
}

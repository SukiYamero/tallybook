package com.kurobello.tallybook.feature.profile.viewmodel

import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow

/** Google's page for reviewing what fills a Drive and deleting files from it. */
internal const val GOOGLE_STORAGE_URL = "https://one.google.com/storage/management"

/** The open Google session's backup, narrow enough to fake; a guest session has none. */
internal interface ProfileBackupSource {
  val status: Flow<SyncStatus>

  suspend fun backUpNow()
}

/** [beforeBackUpNow] runs first: it lets a held convergence retry on the cycle that follows. */
internal class CoordinatorBackupSource(
    private val coordinator: SyncCoordinator,
    private val beforeBackUpNow: () -> Unit = {},
) : ProfileBackupSource {
  override val status: Flow<SyncStatus>
    get() = coordinator.status

  override suspend fun backUpNow() {
    beforeBackUpNow()
    coordinator.backUpNow()
  }
}

internal interface BackupActions {
  fun onBackUpNow()

  fun onReconnect()

  fun onFreeUpSpace()

  fun onOpenStore()
}

internal enum class BackupMessage(val needsAttention: Boolean) {
  UP_TO_DATE(false),
  PENDING(false),
  BACKING_UP(false),
  CONVERGING(false),
  CONVERGENCE_BLOCKED(true),
  OFFLINE(false),
  CONSENT_REQUIRED(true),
  FAILED(true),
  UPDATE_REQUIRED(true),
  CHOICE_REQUIRED(true),
  BACKUPS_MISSING(true),
  TOO_LARGE(true),
  COULD_NOT_VERIFY(true),
  SOME_FILES_UNREADABLE(true),
  CHECK_DATE(true),
  DRIVE_FULL(true),
  ERASED_ELSEWHERE(false),
}

internal enum class BackupAction {
  BACK_UP_NOW,
  RETRY,
  RECONNECT,
  FREE_UP_SPACE,
  SHOW_BACKUPS_MISSING,
  SHOW_CHOICE,
  OPEN_STORE,
}

/** [count] is the number the message states, for the messages that state one. */
internal data class BackupLine(
    val message: BackupMessage,
    val actions: List<BackupAction>,
    val count: Int = 0,
)

private val singletonLines: Map<SyncStatus, BackupLine> =
    mapOf(
        SyncStatus.Pending to BackupLine(BackupMessage.PENDING, listOf(BackupAction.BACK_UP_NOW)),
        SyncStatus.BackingUp to
            BackupLine(BackupMessage.BACKING_UP, listOf(BackupAction.BACK_UP_NOW)),
        SyncStatus.Converging to BackupLine(BackupMessage.CONVERGING, emptyList()),
        SyncStatus.ConvergenceBlocked to
            BackupLine(BackupMessage.CONVERGENCE_BLOCKED, listOf(BackupAction.BACK_UP_NOW)),
        SyncStatus.Offline to BackupLine(BackupMessage.OFFLINE, listOf(BackupAction.BACK_UP_NOW)),
        SyncStatus.ConsentRequired to
            BackupLine(BackupMessage.CONSENT_REQUIRED, listOf(BackupAction.RECONNECT)),
        SyncStatus.ChoiceRequired to
            BackupLine(BackupMessage.CHOICE_REQUIRED, listOf(BackupAction.SHOW_CHOICE)),
        SyncStatus.BackupsMissing to
            BackupLine(BackupMessage.BACKUPS_MISSING, listOf(BackupAction.SHOW_BACKUPS_MISSING)),
        SyncStatus.TooLarge to
            BackupLine(BackupMessage.TOO_LARGE, listOf(BackupAction.BACK_UP_NOW)),
        SyncStatus.CouldNotVerify to
            BackupLine(BackupMessage.COULD_NOT_VERIFY, listOf(BackupAction.RETRY)),
        SyncStatus.CheckDate to
            BackupLine(BackupMessage.CHECK_DATE, listOf(BackupAction.BACK_UP_NOW)),
        SyncStatus.DriveFull to
            BackupLine(
                BackupMessage.DRIVE_FULL,
                listOf(BackupAction.FREE_UP_SPACE, BackupAction.BACK_UP_NOW),
            ),
        SyncStatus.ErasedElsewhere to BackupLine(BackupMessage.ERASED_ELSEWHERE, emptyList()),
    )

// The statuses that carry data, or whose actions depend on the platform, are built here; every
// other
// one is a singleton in the table, which the ViewModel test walks so a new status cannot go
// unmapped.
internal fun SyncStatus.toBackupLine(canOpenStore: Boolean = false): BackupLine =
    when (this) {
      SyncStatus.UpdateRequired ->
          BackupLine(
              BackupMessage.UPDATE_REQUIRED,
              if (canOpenStore) listOf(BackupAction.OPEN_STORE) else emptyList(),
          )
      is SyncStatus.UpToDate ->
          BackupLine(BackupMessage.UP_TO_DATE, listOf(BackupAction.BACK_UP_NOW))
      is SyncStatus.SomeFilesUnreadable ->
          BackupLine(BackupMessage.SOME_FILES_UNREADABLE, listOf(BackupAction.BACK_UP_NOW), count)
      is SyncStatus.Failed ->
          BackupLine(
              BackupMessage.FAILED,
              if (retryable) listOf(BackupAction.RETRY) else emptyList(),
          )
      else -> singletonLines.getValue(this)
    }

/**
 * What Profile knows about the backup. [status] is `null` while no Google session backs this
 * dataset up (a guest, even one linked to Google). [isRequesting] covers the span between a tap and
 * the coordinator's own `BackingUp`, so a second tap cannot start a second call.
 */
internal data class ProfileBackup(
    val status: SyncStatus? = null,
    val isRequesting: Boolean = false,
    val isReconnecting: Boolean = false,
    val reconnectError: GoogleAccessError? = null,
    val canOpenStore: Boolean = false,
) {
  val line: BackupLine?
    get() = status?.toBackupLine(canOpenStore)

  val lastBackupAt: Instant?
    get() = (status as? SyncStatus.UpToDate)?.lastBackupAt

  val isBusy: Boolean
    get() = status == SyncStatus.BackingUp || isRequesting || isReconnecting

  fun isEnabled(action: BackupAction): Boolean =
      when (action) {
        BackupAction.BACK_UP_NOW,
        BackupAction.RETRY,
        BackupAction.RECONNECT -> !isBusy
        BackupAction.FREE_UP_SPACE,
        BackupAction.SHOW_BACKUPS_MISSING,
        BackupAction.SHOW_CHOICE,
        BackupAction.OPEN_STORE -> true
      }
}

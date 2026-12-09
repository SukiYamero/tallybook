package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import com.kurobello.tallybook.feature.profile.viewmodel.BackupAction
import com.kurobello.tallybook.feature.profile.viewmodel.BackupLine
import com.kurobello.tallybook.feature.profile.viewmodel.BackupMessage
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.choice_profile_action
import tallybook.shared.generated.resources.profile_backup_action_back_up_now
import tallybook.shared.generated.resources.profile_backup_action_free_up_space
import tallybook.shared.generated.resources.profile_backup_action_reconnect
import tallybook.shared.generated.resources.profile_backup_action_show_options
import tallybook.shared.generated.resources.profile_backup_backing_up
import tallybook.shared.generated.resources.profile_backup_backups_missing
import tallybook.shared.generated.resources.profile_backup_check_date
import tallybook.shared.generated.resources.profile_backup_choice_required
import tallybook.shared.generated.resources.profile_backup_consent_required
import tallybook.shared.generated.resources.profile_backup_convergence_blocked
import tallybook.shared.generated.resources.profile_backup_converging
import tallybook.shared.generated.resources.profile_backup_could_not_verify
import tallybook.shared.generated.resources.profile_backup_drive_full
import tallybook.shared.generated.resources.profile_backup_erased_elsewhere
import tallybook.shared.generated.resources.profile_backup_failed
import tallybook.shared.generated.resources.profile_backup_offline
import tallybook.shared.generated.resources.profile_backup_pending
import tallybook.shared.generated.resources.profile_backup_some_files_unreadable
import tallybook.shared.generated.resources.profile_backup_too_large
import tallybook.shared.generated.resources.profile_backup_up_to_date_days
import tallybook.shared.generated.resources.profile_backup_up_to_date_hours
import tallybook.shared.generated.resources.profile_backup_up_to_date_minutes
import tallybook.shared.generated.resources.profile_backup_up_to_date_now
import tallybook.shared.generated.resources.profile_backup_update_action
import tallybook.shared.generated.resources.profile_backup_update_required
import tallybook.shared.generated.resources.retry

/** Every message that does not carry the age of the last backup. */
internal val backupMessageStrings: Map<BackupMessage, StringResource> =
    mapOf(
        BackupMessage.PENDING to Res.string.profile_backup_pending,
        BackupMessage.BACKING_UP to Res.string.profile_backup_backing_up,
        BackupMessage.CONVERGING to Res.string.profile_backup_converging,
        BackupMessage.CONVERGENCE_BLOCKED to Res.string.profile_backup_convergence_blocked,
        BackupMessage.OFFLINE to Res.string.profile_backup_offline,
        BackupMessage.CONSENT_REQUIRED to Res.string.profile_backup_consent_required,
        BackupMessage.FAILED to Res.string.profile_backup_failed,
        BackupMessage.UPDATE_REQUIRED to Res.string.profile_backup_update_required,
        BackupMessage.CHOICE_REQUIRED to Res.string.profile_backup_choice_required,
        BackupMessage.BACKUPS_MISSING to Res.string.profile_backup_backups_missing,
        BackupMessage.TOO_LARGE to Res.string.profile_backup_too_large,
        BackupMessage.COULD_NOT_VERIFY to Res.string.profile_backup_could_not_verify,
        BackupMessage.CHECK_DATE to Res.string.profile_backup_check_date,
        BackupMessage.DRIVE_FULL to Res.string.profile_backup_drive_full,
        BackupMessage.ERASED_ELSEWHERE to Res.string.profile_backup_erased_elsewhere,
    )

internal val backupActionLabels: Map<BackupAction, StringResource> =
    mapOf(
        BackupAction.BACK_UP_NOW to Res.string.profile_backup_action_back_up_now,
        BackupAction.RETRY to Res.string.retry,
        BackupAction.RECONNECT to Res.string.profile_backup_action_reconnect,
        BackupAction.FREE_UP_SPACE to Res.string.profile_backup_action_free_up_space,
        BackupAction.SHOW_BACKUPS_MISSING to Res.string.profile_backup_action_show_options,
        BackupAction.SHOW_CHOICE to Res.string.choice_profile_action,
        BackupAction.OPEN_STORE to Res.string.profile_backup_update_action,
    )

internal sealed interface BackupAge {
  data object JustNow : BackupAge

  data class Minutes(val count: Int) : BackupAge

  data class Hours(val count: Int) : BackupAge

  data class Days(val count: Int) : BackupAge
}

/**
 * A last backup that reads as in the future (a moved clock) is "just now", never a negative age.
 */
internal fun backupAge(lastBackupAt: Instant, now: Instant): BackupAge {
  val elapsed = now - lastBackupAt
  return when {
    elapsed < 1.minutes -> BackupAge.JustNow
    elapsed < 1.hours -> BackupAge.Minutes(elapsed.inWholeMinutes.toInt())
    elapsed < 1.days -> BackupAge.Hours(elapsed.inWholeHours.toInt())
    else -> BackupAge.Days(elapsed.inWholeDays.toInt())
  }
}

@Composable
internal fun backupMessageText(line: BackupLine, lastBackupAt: Instant?, now: Instant): String =
    when (line.message) {
      BackupMessage.SOME_FILES_UNREADABLE ->
          pluralStringResource(
              Res.plurals.profile_backup_some_files_unreadable,
              line.count,
              line.count,
          )
      BackupMessage.UP_TO_DATE -> upToDateText(lastBackupAt, now)
      else -> stringResource(backupMessageStrings.getValue(line.message))
    }

@Composable
private fun upToDateText(lastBackupAt: Instant?, now: Instant): String =
    when (val age = lastBackupAt?.let { backupAge(it, now) } ?: BackupAge.JustNow) {
      BackupAge.JustNow -> stringResource(Res.string.profile_backup_up_to_date_now)
      is BackupAge.Minutes ->
          stringResource(Res.string.profile_backup_up_to_date_minutes, age.count)
      is BackupAge.Hours -> stringResource(Res.string.profile_backup_up_to_date_hours, age.count)
      is BackupAge.Days ->
          pluralStringResource(Res.plurals.profile_backup_up_to_date_days, age.count, age.count)
    }

package com.kurobello.tallybook.feature.profile.viewmodel

import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.ui.feedback.ManagementOutcome

internal data class ProfileUiState(
    val preferences: ProfilePreferences = ProfilePreferences.Loading,
    val sheet: ProfileSheet? = null,
    val pendingWrite: ProfileSetting? = null,
    val failedWrite: ProfileSetting? = null,
    val export: ProfileExport = ProfileExport.IDLE,
    val appVersion: String = "",
    val problemReport: ProblemReportForm = ProblemReportForm(),
    val canReportProblem: Boolean = false,
    val account: ProfileAccount = ProfileAccount.Loading,
    val backup: ProfileBackup = ProfileBackup(),
    val localAccess: LocalAccessSetting = LocalAccessSetting.Loading,
) {
  val canEdit: Boolean
    get() = preferences is ProfilePreferences.Ready && pendingWrite == null

  val stored: ProfileSettings?
    get() = (preferences as? ProfilePreferences.Ready)?.value

  /**
   * An unread choice shows as off, as [com.kurobello.tallybook.core.reporting.ErrorReporting]
   * treats it.
   */
  val errorReportsEnabled: Boolean
    get() = stored?.device?.errorReportsEnabled == true
}

internal sealed interface ProfilePreferences {
  data object Loading : ProfilePreferences

  data class Ready(val value: ProfileSettings) : ProfilePreferences

  data object Unavailable : ProfilePreferences
}

/** The stored settings the screen edits: the dataset currency beside the device preferences. */
internal data class ProfileSettings(val monedaPrincipal: Moneda, val device: AppPreferences)

internal enum class ProfileSetting {
  CURRENCY,
  LANGUAGE,
  THEME,
  ERROR_REPORTS,
}

internal enum class ProfileSheetKind {
  CURRENCY,
  LANGUAGE,
  PROBLEM_REPORT,
}

internal sealed interface ProfileEffect {
  data class Feedback(val outcome: ManagementOutcome) : ProfileEffect

  data class OpenUri(val uri: String, val fallbackUri: String? = null) : ProfileEffect
}

/**
 * A closing sheet keeps the shell modal-owned until its hide animation reports completion.
 * [openedWith] lets it keep rendering, and so finish hiding, after the stored preferences become
 * unavailable.
 */
internal data class ProfileSheet(
    val kind: ProfileSheetKind,
    val openedWith: ProfileSettings,
    val isClosing: Boolean = false,
)

internal enum class ProfileExport {
  IDLE,
  EXPORTING,
  FAILED,
}

internal sealed interface ProfileAccount {
  data object Loading : ProfileAccount

  data class Guest(val canLink: Boolean) : ProfileAccount

  data class Google(
      val email: String,
      val isSigningOut: Boolean = false,
      val signOutFailed: Boolean = false,
  ) : ProfileAccount

  /** A Google dataset open and editable with nobody signed in; the device keeps no email. */
  data class SignedOut(val canSignIn: Boolean) : ProfileAccount
}

/**
 * The device setting that keeps the account's data open after signing out. [Ready.enabled] is only
 * ever the stored value: a write in flight or failed leaves it as it was.
 */
internal sealed interface LocalAccessSetting {
  data object Loading : LocalAccessSetting

  data class Ready(
      val enabled: Boolean,
      val isSaving: Boolean = false,
      val saveFailed: Boolean = false,
  ) : LocalAccessSetting

  data object Unavailable : LocalAccessSetting
}

package com.kurobello.tallybook.feature.profile.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.CivilToday
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.ProblemReportRepository
import com.kurobello.tallybook.core.data.StoreLink
import com.kurobello.tallybook.core.data.TimeZoneProvider
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.LocalAccessRepository
import com.kurobello.tallybook.core.data.export.MovimientoCsvLabels
import com.kurobello.tallybook.core.data.export.MovimientoExportSharer
import com.kurobello.tallybook.core.data.export.MovimientoExportSource
import com.kurobello.tallybook.core.data.export.buildMovimientoCsv
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ProblemReport
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.canSendProblemReport
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackKind
import com.kurobello.tallybook.core.ui.feedback.ManagementOutcome
import com.kurobello.tallybook.core.ui.feedback.ManagementSubject
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.toLocalDateTime

internal interface ProblemReportActions {
  fun onProblemReportMessageChanged(message: String)

  fun onProblemReportEmailChanged(email: String)

  fun onProblemReportEmailLeft()

  fun onSendProblemReport()
}

internal interface LocalAccessActions {
  fun onLocalAccessChanged(enabled: Boolean)
}

internal interface ProfileActions : ProblemReportActions, BackupActions, LocalAccessActions {
  fun onOpenSheet(kind: ProfileSheetKind): Boolean

  fun onDismissSheet()

  fun onSheetHidden()

  fun onSelectCurrency(moneda: Moneda)

  fun onSelectLanguage(appLocale: AppLocale?)

  fun onSelectTheme(themeMode: ThemeMode)

  fun onErrorReportsChanged(enabled: Boolean)

  fun onExport(labels: MovimientoCsvLabels)

  fun onRetry()

  fun onSignOut()
}

internal class ProfileExportDependencies(
    val source: MovimientoExportSource,
    val sharer: MovimientoExportSharer,
    val clock: Clock,
    val timeZoneProvider: TimeZoneProvider,
)

internal class ProfileProblemReportDependencies(
    val repository: ProblemReportRepository,
    val today: CivilToday,
    val canSend: Boolean,
    val send: suspend (ProblemReport) -> Boolean,
)

@Suppress("TooManyFunctions", "LongParameterList")
@OptIn(ExperimentalCoroutinesApi::class)
internal class ProfileViewModel(
    private val preferencesRepository: AppPreferencesRepository,
    private val monedaPrincipal: MonedaPrincipalRepository,
    private val export: ProfileExportDependencies,
    private val problemReport: ProfileProblemReportDependencies,
    appInfo: AppInfo,
    private val accountLinks: AccountLinkRepository,
    private val access: DatasetAccess,
    private val localAccess: LocalAccessRepository,
    private val computationDispatcher: CoroutineDispatcher,
    private val backupSource: ProfileBackupSource? = null,
    private val storeLink: StoreLink? = null,
    scope: CoroutineScope? = null,
) : ViewModel(), ProfileActions {

  private val coroutineScope = scope ?: viewModelScope
  private val retryRequests = MutableStateFlow(0L)
  private var pendingOutcome: ManagementOutcome? = null
  private var linkedAccount: GoogleAccount? = null
  private val effectChannel = Channel<ProfileEffect>(Channel.BUFFERED)

  val effects: Flow<ProfileEffect> = effectChannel.receiveAsFlow()

  val uiState: StateFlow<ProfileUiState>
    field =
        MutableStateFlow(
            ProfileUiState(
                appVersion = appInfo.versionName(),
                canReportProblem = problemReport.canSend,
                backup = ProfileBackup(canOpenStore = storeUri() != null),
            )
        )

  init {
    coroutineScope.launch {
      accountLinks.link.collect { link ->
        linkedAccount = ((link as? DataOutcome.Success)?.data as? AccountLink.Google)?.account
        uiState.update {
          it.copy(account = link.toProfileAccount(access, accountLinks.googleAvailable))
        }
      }
    }
    coroutineScope.launch {
      retryRequests
          .flatMapLatest {
            localAccess.enabled.onStart {
              uiState.update { it.copy(localAccess = LocalAccessSetting.Loading) }
            }
          }
          .collect { outcome ->
            uiState.update { it.copy(localAccess = it.localAccess.after(outcome)) }
          }
    }
    backupSource?.let { source ->
      coroutineScope.launch {
        source.status.collect { status ->
          uiState.update { it.copy(backup = it.backup.copy(status = status)) }
        }
      }
    }
    coroutineScope.launch {
      retryRequests
          .flatMapLatest {
            combine(preferencesRepository.preferences, monedaPrincipal.monedaPrincipal) {
                    preferences,
                    moneda ->
                  toProfilePreferences(preferences, moneda)
                }
                .onStart { emit(ProfilePreferences.Loading) }
          }
          .collect { preferences ->
            uiState.update {
              it.copy(
                  preferences = preferences,
                  sheet =
                      if (preferences is ProfilePreferences.Ready) it.sheet
                      else it.sheet?.copy(isClosing = true),
              )
            }
          }
    }
  }

  override fun onOpenSheet(kind: ProfileSheetKind): Boolean {
    val current = uiState.value
    val stored = current.stored
    val blocked =
        current.sheet != null ||
            (kind == ProfileSheetKind.PROBLEM_REPORT && !current.canReportProblem)
    if (!current.canEdit || blocked || stored == null) return false
    uiState.update {
      it.copy(sheet = ProfileSheet(kind, stored), problemReport = ProblemReportForm())
    }
    if (kind == ProfileSheetKind.PROBLEM_REPORT) checkProblemReportLimit()
    return true
  }

  override fun onDismissSheet() {
    uiState.update {
      if (it.problemReport.isSending) it else it.copy(sheet = it.sheet?.copy(isClosing = true))
    }
  }

  override fun onSheetHidden() {
    if (uiState.value.sheet?.isClosing != true) return
    uiState.update { it.copy(sheet = null) }
    pendingOutcome?.let { effectChannel.trySend(ProfileEffect.Feedback(it)) }
    pendingOutcome = null
  }

  override fun onSelectCurrency(moneda: Moneda) {
    val stored = selectFromSheet(ProfileSheetKind.CURRENCY) ?: return
    if (moneda == stored.monedaPrincipal) return
    write(ProfileSetting.CURRENCY) { monedaPrincipal.set(moneda) }
  }

  override fun onSelectLanguage(appLocale: AppLocale?) {
    val stored = selectFromSheet(ProfileSheetKind.LANGUAGE) ?: return
    if (appLocale == stored.device.appLocale) return
    write(ProfileSetting.LANGUAGE) { preferencesRepository.setAppLocale(appLocale) }
  }

  override fun onSelectTheme(themeMode: ThemeMode) {
    val current = uiState.value
    val stored = current.stored
    if (!current.canEdit || current.sheet != null || stored == null) return
    if (themeMode == stored.device.themeMode) return
    write(ProfileSetting.THEME) { preferencesRepository.setThemeMode(themeMode) }
  }

  override fun onErrorReportsChanged(enabled: Boolean) {
    val current = uiState.value
    val stored = current.stored
    if (!current.canEdit || current.sheet != null || stored == null) return
    if (enabled == stored.device.errorReportsEnabled) return
    write(ProfileSetting.ERROR_REPORTS) { preferencesRepository.setErrorReportsEnabled(enabled) }
  }

  override fun onLocalAccessChanged(enabled: Boolean) {
    val current = uiState.value
    val setting = current.localAccess as? LocalAccessSetting.Ready ?: return
    val hasToggle =
        current.account is ProfileAccount.Google || current.account is ProfileAccount.SignedOut
    if (!hasToggle || setting.isSaving || setting.enabled == enabled) return
    updateLocalAccess { it.copy(isSaving = true, saveFailed = false) }
    coroutineScope.launch {
      val failed = localAccess.set(enabled) is DataOutcome.Failure
      updateLocalAccess { it.copy(isSaving = false, saveFailed = failed) }
    }
  }

  override fun onProblemReportMessageChanged(message: String) {
    updateProblemReport { it.copy(message = message, isMessageEdited = true, sendFailed = false) }
  }

  override fun onProblemReportEmailChanged(email: String) {
    updateProblemReport { it.copy(email = email, sendFailed = false) }
  }

  override fun onProblemReportEmailLeft() {
    updateProblemReport { it.copy(isEmailTouched = true) }
  }

  override fun onSendProblemReport() {
    val current = uiState.value
    val isOpen = current.sheet?.let { it.kind == ProfileSheetKind.PROBLEM_REPORT && !it.isClosing }
    val form = current.problemReport
    if (isOpen != true) return
    if (!form.canSend) {
      updateProblemReport { it.copy(isEmailTouched = true) }
      return
    }
    updateProblemReport { it.copy(isSending = true, sendFailed = false) }
    coroutineScope.launch {
      val today = problemReport.today.date()
      val report = ProblemReport(form.trimmedMessage, form.email.trim().ifEmpty { null })
      if (problemReport.send(report)) {
        // A failed write only loses the day's count; the report is already on its way.
        problemReport.repository.recordSent(today)
        finishProblemReport(
            ManagementOutcome(ManagementSubject.ProblemReport, ManagementFeedbackKind.Sent)
        )
      } else {
        updateProblemReport { it.copy(isSending = false, sendFailed = true) }
      }
    }
  }

  override fun onExport(labels: MovimientoCsvLabels) {
    if (uiState.value.export == ProfileExport.EXPORTING) return
    uiState.update { it.copy(export = ProfileExport.EXPORTING) }
    coroutineScope.launch {
      val shared = shareCsv(labels)
      uiState.update {
        it.copy(
            export = if (shared is DataOutcome.Success) ProfileExport.IDLE else ProfileExport.FAILED
        )
      }
    }
  }

  override fun onRetry() {
    retryRequests.update { it + 1 }
  }

  override fun onSignOut() {
    val account = uiState.value.account as? ProfileAccount.Google ?: return
    if (account.isSigningOut) return
    uiState.update { it.copy(account = account.copy(isSigningOut = true, signOutFailed = false)) }
    coroutineScope.launch {
      if (accountLinks.signOut() is DataOutcome.Failure) {
        uiState.update {
          val current = it.account as? ProfileAccount.Google ?: return@update it
          it.copy(account = current.copy(isSigningOut = false, signOutFailed = true))
        }
      }
    }
  }

  override fun onBackUpNow() {
    val source = backupSource ?: return
    if (uiState.value.backup.isBusy) return
    updateBackup { it.copy(isRequesting = true) }
    coroutineScope.launch {
      try {
        source.backUpNow()
      } finally {
        updateBackup { it.copy(isRequesting = false) }
      }
    }
  }

  override fun onReconnect() {
    val source = backupSource
    val account = linkedAccount
    if (source == null || account == null || uiState.value.backup.isBusy) return
    updateBackup { it.copy(isReconnecting = true, reconnectError = null) }
    coroutineScope.launch {
      try {
        when (val result = accountLinks.connectDrive(account)) {
          is GoogleAccessResult.Success -> source.backUpNow()
          is GoogleAccessResult.Failure ->
              updateBackup {
                it.copy(
                    reconnectError = result.error.takeIf { e -> e != GoogleAccessError.Cancelled }
                )
              }
        }
      } finally {
        updateBackup { it.copy(isReconnecting = false) }
      }
    }
  }

  override fun onFreeUpSpace() {
    effectChannel.trySend(ProfileEffect.OpenUri(GOOGLE_STORAGE_URL))
  }

  override fun onOpenStore() {
    val uri = storeUri() ?: return
    val fallback = storeLink?.webUri()?.takeIf { it != uri }
    effectChannel.trySend(ProfileEffect.OpenUri(uri, fallback))
  }

  private fun storeUri(): String? = storeLink?.let { it.detailsUri() ?: it.webUri() }

  private fun updateBackup(change: (ProfileBackup) -> ProfileBackup) {
    uiState.update { it.copy(backup = change(it.backup)) }
  }

  private fun updateLocalAccess(change: (LocalAccessSetting.Ready) -> LocalAccessSetting.Ready) {
    uiState.update { state ->
      val setting = state.localAccess as? LocalAccessSetting.Ready ?: return@update state
      state.copy(localAccess = change(setting))
    }
  }

  private fun updateProblemReport(change: (ProblemReportForm) -> ProblemReportForm) {
    uiState.update { it.copy(problemReport = change(it.problemReport)) }
  }

  private fun checkProblemReportLimit() {
    coroutineScope.launch {
      val today = problemReport.today.date()
      // A storage error must not stop the person from reporting, which is when they most need to.
      val availability =
          when (val outcome = problemReport.repository.count()) {
            is DataOutcome.Success ->
                if (canSendProblemReport(outcome.data, today)) ProblemReportAvailability.OPEN
                else ProblemReportAvailability.LIMIT_REACHED
            is DataOutcome.Failure -> ProblemReportAvailability.OPEN
          }
      updateProblemReport { it.copy(availability = availability) }
    }
  }

  private fun finishProblemReport(outcome: ManagementOutcome) {
    updateProblemReport { it.copy(isSending = false) }
    if (uiState.value.sheet == null) {
      effectChannel.trySend(ProfileEffect.Feedback(outcome))
      return
    }
    pendingOutcome = outcome
    uiState.update { it.copy(sheet = it.sheet?.copy(isClosing = true)) }
  }

  /** Closes the open sheet of [kind] and returns the stored values the selection compares with. */
  private fun selectFromSheet(kind: ProfileSheetKind): ProfileSettings? {
    val current = uiState.value
    val sheet = current.sheet?.takeIf { it.kind == kind && !it.isClosing }
    if (sheet == null || !current.canEdit) return null
    uiState.update { it.copy(sheet = sheet.copy(isClosing = true), failedWrite = null) }
    return current.stored
  }

  private fun write(setting: ProfileSetting, operation: suspend () -> DataOutcome<Unit>) {
    uiState.update { it.copy(pendingWrite = setting, failedWrite = null) }
    coroutineScope.launch {
      val failed = operation() is DataOutcome.Failure
      uiState.update { it.copy(pendingWrite = null, failedWrite = if (failed) setting else null) }
    }
  }

  private suspend fun shareCsv(labels: MovimientoCsvLabels): DataOutcome<Unit> =
      export.source.read().andThen { content ->
        val csv = withContext(computationDispatcher) { buildMovimientoCsv(content, labels) }
        val today = export.clock.now().toLocalDateTime(export.timeZoneProvider.current()).date
        export.sharer.share("tallybook-$today.csv", csv)
      }
}

private fun toProfilePreferences(
    device: DataOutcome<AppPreferencesState>,
    moneda: DataOutcome<Moneda?>,
): ProfilePreferences {
  val state = (device as? DataOutcome.Success)?.data as? AppPreferencesState.Ready
  val primary = (moneda as? DataOutcome.Success)?.data
  return if (state == null || primary == null) ProfilePreferences.Unavailable
  else ProfilePreferences.Ready(ProfileSettings(primary, state.value))
}

private fun LocalAccessSetting.after(outcome: DataOutcome<Boolean>): LocalAccessSetting =
    when (outcome) {
      is DataOutcome.Success ->
          (this as? LocalAccessSetting.Ready)?.copy(enabled = outcome.data)
              ?: LocalAccessSetting.Ready(outcome.data)
      is DataOutcome.Failure -> LocalAccessSetting.Unavailable
    }

// An unreadable link reads as guest, as startup treats it, unless the open session itself proves a
// Google dataset is open with nobody signed in.
private fun DataOutcome<AccountLink>.toProfileAccount(
    access: DatasetAccess,
    googleAvailable: Boolean,
): ProfileAccount =
    when (val link = (this as? DataOutcome.Success)?.data) {
      is AccountLink.Google -> ProfileAccount.Google(link.account.email)
      AccountLink.Guest,
      AccountLink.Undecided,
      null ->
          if (access == DatasetAccess.SignedOut) ProfileAccount.SignedOut(googleAvailable)
          else ProfileAccount.Guest(canLink = googleAvailable)
    }

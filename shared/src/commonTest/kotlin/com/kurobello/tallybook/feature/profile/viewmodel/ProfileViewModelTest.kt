package com.kurobello.tallybook.feature.profile.viewmodel

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CivilToday
import com.kurobello.tallybook.core.data.FakeCuentaRepository
import com.kurobello.tallybook.core.data.FakeEtiquetaRepository
import com.kurobello.tallybook.core.data.FakeMonedaPrincipalRepository
import com.kurobello.tallybook.core.data.FakeTransferenciaRepository
import com.kurobello.tallybook.core.data.MonedaPrincipalRepository
import com.kurobello.tallybook.core.data.MovimientoRepository
import com.kurobello.tallybook.core.data.ProblemReportRepository
import com.kurobello.tallybook.core.data.UnsupportedCategoriaRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.export.MovimientoCsvLabels
import com.kurobello.tallybook.core.data.export.MovimientoExportSharer
import com.kurobello.tallybook.core.data.export.RepositoryExportSource
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.CuentaSelection
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Etiqueta
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoChanges
import com.kurobello.tallybook.core.model.MovimientoDateRange
import com.kurobello.tallybook.core.model.PROBLEM_REPORT_MESSAGE_MAX
import com.kurobello.tallybook.core.model.ProblemReport
import com.kurobello.tallybook.core.model.ProblemReportCount
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.TipoCuenta
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.Transferencia
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackKind
import com.kurobello.tallybook.core.ui.feedback.ManagementOutcome
import com.kurobello.tallybook.core.ui.feedback.ManagementSubject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileViewModelTest {
  @Test
  fun accountCardFollowsTheStoredLinkAndSignOutReturnsToGuest() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), accountLinks = links)
    runCurrent()
    assertEquals(ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email), vm.uiState.value.account)

    vm.onSignOut()
    runCurrent()

    assertEquals(ProfileAccount.Guest(canLink = true), vm.uiState.value.account)
  }

  @Test
  fun failedSignOutKeepsTheAccountAndShowsTheError() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    links.signOutResult = { DataOutcome.Failure(DataError.Local(IllegalStateException())) }
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), accountLinks = links)
    runCurrent()

    vm.onSignOut()
    runCurrent()

    assertEquals(
        ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email, signOutFailed = true),
        vm.uiState.value.account,
    )
  }

  @Test
  fun selectingAnotherCurrencyPersistsItAndRendersTheStoredValue() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.COP))
    val monedas = FakeMonedaPrincipalRepository(Moneda.COP)
    val vm = profileViewModel(preferences, monedaPrincipal = monedas)
    runCurrent()
    assertEquals(Moneda.COP, vm.uiState.value.stored?.monedaPrincipal)
    assertEquals("2.1.0", vm.uiState.value.appVersion)

    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    assertFalse(vm.onOpenSheet(ProfileSheetKind.LANGUAGE))
    vm.onSelectLanguage(AppLocale.EN)
    vm.onSelectCurrency(Moneda.USD)
    assertEquals(
        ProfileSheet(ProfileSheetKind.CURRENCY, AppPreferences(Moneda.COP), isClosing = true),
        vm.uiState.value.sheet,
    )
    assertEquals(ProfileSetting.CURRENCY, vm.uiState.value.pendingWrite)
    assertFalse(vm.uiState.value.canEdit)
    runCurrent()

    assertEquals(Moneda.USD, monedas.stored)
    assertTrue(preferences.writes.isEmpty())
    assertEquals(Moneda.USD, vm.uiState.value.stored?.monedaPrincipal)
    assertNull(vm.uiState.value.pendingWrite)
    vm.onSheetHidden()
    assertNull(vm.uiState.value.sheet)
  }

  @Test
  fun languageAndThemeSelectionsPersistOnlyRealChanges() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.MXN, ThemeMode.SYSTEM, AppLocale.ES))
    val vm = profileViewModel(preferences)
    runCurrent()
    vm.onSelectTheme(ThemeMode.SYSTEM)
    vm.onOpenSheet(ProfileSheetKind.LANGUAGE)
    vm.onSelectLanguage(AppLocale.ES)
    vm.onSheetHidden()
    runCurrent()
    assertTrue(preferences.writes.isEmpty())

    vm.onSelectTheme(ThemeMode.DARK)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.LANGUAGE)
    vm.onSelectLanguage(null)
    runCurrent()
    assertEquals(listOf<Any?>(ThemeMode.DARK, null), preferences.writes)
    assertEquals(AppPreferences(Moneda.MXN, ThemeMode.DARK, null), vm.uiState.value.stored)
  }

  @Test
  fun pendingWriteBlocksEditsAndFailureIsShownOnTheFailedSettingOnly() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.COP))
    val pending = CompletableDeferred<DataOutcome<Unit>>()
    preferences.nextWrite = pending
    val vm = profileViewModel(preferences)
    runCurrent()
    vm.onSelectTheme(ThemeMode.LIGHT)
    assertFalse(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    vm.onSelectTheme(ThemeMode.DARK)
    runCurrent()
    assertEquals(listOf<Any?>(ThemeMode.LIGHT), preferences.writes)

    pending.complete(DataOutcome.Failure(DataError.Local(IllegalStateException())))
    runCurrent()
    assertEquals(ProfileSetting.THEME, vm.uiState.value.failedWrite)
    assertEquals(ThemeMode.SYSTEM, vm.uiState.value.stored?.themeMode)

    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    vm.onSelectCurrency(Moneda.COP)
    assertNull(vm.uiState.value.failedWrite)
  }

  @Test
  fun errorReportsSwitchReflectsPreference() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.COP, errorReportsEnabled = false))
    val vm = profileViewModel(preferences)
    runCurrent()
    assertFalse(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun errorReportsSwitchShowsOffUntilThePreferenceIsRead() = runTest {
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)))
    assertEquals(ProfilePreferences.Loading, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.errorReportsEnabled)
    runCurrent()
    assertTrue(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun errorReportsSwitchShowsOffWhenThePreferenceCannotBeRead() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.COP)).apply { failNextRead = true }
    val vm = profileViewModel(preferences)
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun togglingErrorReportsWritesPreference() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.COP))
    val vm = profileViewModel(preferences)
    runCurrent()
    vm.onErrorReportsChanged(true)
    runCurrent()
    assertTrue(preferences.writes.isEmpty())

    vm.onErrorReportsChanged(false)
    runCurrent()
    assertEquals(listOf<Any?>(false), preferences.writes)
    assertFalse(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun failedErrorReportsWriteKeepsPreviousValue() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.COP))
    preferences.nextWrite =
        CompletableDeferred(DataOutcome.Failure(DataError.Local(IllegalStateException())))
    val vm = profileViewModel(preferences)
    runCurrent()
    vm.onErrorReportsChanged(false)
    runCurrent()
    assertEquals(ProfileSetting.ERROR_REPORTS, vm.uiState.value.failedWrite)
    assertTrue(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun readFailureClosesTheSheetAndBlocksEditsUntilRetrySucceeds() = runTest {
    val preferences = FakePreferences(AppPreferences(Moneda.BRL))
    val vm = profileViewModel(preferences)
    runCurrent()
    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    preferences.failNextRead = true
    vm.onRetry()
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertEquals(
        ProfileSheet(ProfileSheetKind.CURRENCY, AppPreferences(Moneda.BRL), isClosing = true),
        vm.uiState.value.sheet,
    )
    vm.onSheetHidden()
    assertFalse(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    vm.onSelectTheme(ThemeMode.DARK)
    assertTrue(preferences.writes.isEmpty())

    vm.onRetry()
    runCurrent()
    assertEquals(Moneda.BRL, vm.uiState.value.stored?.monedaPrincipal)
    assertTrue(vm.uiState.value.canEdit)
  }

  @Test
  fun aMissingCurrencyIsUnavailable() = runTest {
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences(Moneda.COP)),
            monedaPrincipal = FakeMonedaPrincipalRepository(null),
        )
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.canEdit)
  }

  @Test
  fun anUnreadableCurrencyIsUnavailableUntilItCanBeRead() = runTest {
    val monedas = UnreadableMonedaPrincipal()
    val vm =
        profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), monedaPrincipal = monedas)
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.canEdit)

    monedas.readable.value = true
    runCurrent()
    assertEquals(Moneda.COP, vm.uiState.value.stored?.monedaPrincipal)
  }

  @Test
  fun aFailedCurrencyWriteIsShownOnTheCurrencyAndKeepsTheStoredValue() = runTest {
    val monedas = RejectingSetMonedaPrincipal(FakeMonedaPrincipalRepository(Moneda.COP))
    val vm =
        profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), monedaPrincipal = monedas)
    runCurrent()
    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    vm.onSelectCurrency(Moneda.USD)
    runCurrent()
    assertEquals(ProfileSetting.CURRENCY, vm.uiState.value.failedWrite)
    assertEquals(Moneda.COP, vm.uiState.value.stored?.monedaPrincipal)
  }

  @Test
  fun exportSharesADatedCsvAndReportsReadOrShareFailures() = runTest {
    val movimientos = ProfileFakeMovimientos()
    val sharer = FakeSharer()
    val etiquetas =
        FakeEtiquetaRepository(
            listOf(Etiqueta("empresa", "Empresa", Instant.parse("2026-10-01T00:00:00Z")))
        )
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences(Moneda.COP)),
            movimientos,
            sharer,
            etiquetas,
        )
    runCurrent()

    vm.onExport(LABELS)
    assertEquals(ProfileExport.EXPORTING, vm.uiState.value.export)
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.IDLE, vm.uiState.value.export)
    val (fileName, csv) = sharer.shared.single()
    assertEquals("tallybook-2026-10-15.csv", fileName)
    assertTrue(
        csv.contains("2026-10-14,Gasto,Comida,Comida,Empresa,café,,12.50,COP,Caja,Efectivo,,,"),
        csv,
    )

    sharer.result = DataOutcome.Failure(DataError.Unknown(IllegalStateException()))
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)

    etiquetas.failure = DataError.Local(IllegalStateException())
    sharer.result = DataOutcome.Success(Unit)
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)

    etiquetas.failure = null
    movimientos.result = DataOutcome.Failure(DataError.Local(IllegalStateException()))
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)
    assertEquals(1, sharer.shared.size)
  }

  @Test
  fun exportAddsLiveTransfersWithTheirAccountsAndLeavesDeletedOnesOut() = runTest {
    val sharer = FakeSharer()
    val cuentas = FakeCuentaRepository(listOf(CAJA, NEQUI))
    val transferencias =
        FakeTransferenciaRepository(
            cuentas,
            initial = listOf(transferencia("kept", "Retiro"), transferencia("gone", "Borrada")),
        )
    transferencias.deleteAndCapture("gone")
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences(Moneda.COP)),
            sharer = sharer,
            cuentas = cuentas,
            transferencias = transferencias,
        )
    runCurrent()

    vm.onExport(LABELS)
    runCurrent()

    val csv = sharer.shared.single().second
    assertTrue(
        csv.contains(
            "2026-10-13,Transferencia entre cuentas,,,,,Retiro,20000.00,COP,Nequi,,Caja,20000.00,COP"
        ),
        csv,
    )
    assertFalse(csv.contains("Borrada"), csv)
  }

  @Test
  fun exportFailsWithoutSharingWhenAccountsOrTransfersCannotBeRead() = runTest {
    val sharer = FakeSharer()
    val cuentas = FakeCuentaRepository(listOf(CAJA, NEQUI))
    val transferencias = FakeTransferenciaRepository(cuentas)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences(Moneda.COP)),
            sharer = sharer,
            cuentas = cuentas,
            transferencias = transferencias,
        )
    runCurrent()

    transferencias.failure = DataError.Local(IllegalStateException())
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)

    transferencias.failure = null
    cuentas.failure = DataError.Local(IllegalStateException())
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)
    assertTrue(sharer.shared.isEmpty())
  }

  @Test
  fun problemReportIsOfferedWhenTheSinkCanSend() = runTest {
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), canSendReports = true)
    runCurrent()

    assertTrue(vm.uiState.value.canReportProblem)
    assertTrue(vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT))
  }

  @Test
  fun problemReportIsHiddenWhenTheSinkCannotSend() = runTest {
    val reports = FakeProblemReports()
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences(Moneda.COP)),
            reports = reports,
            canSendReports = false,
        )
    runCurrent()

    assertFalse(vm.uiState.value.canReportProblem)
    assertFalse(vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT))
    assertNull(vm.uiState.value.sheet)
    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
  }

  @Test
  fun emptyMessageCannotBeSent() = runTest {
    val reports = FakeProblemReports()
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()

    vm.onProblemReportMessageChanged("   \n ")
    assertFalse(vm.uiState.value.problemReport.canSend)
    assertEquals(
        ProblemReportMessageError.BLANK,
        vm.uiState.value.problemReport.visibleMessageError,
    )
    vm.onSendProblemReport()
    runCurrent()

    assertTrue(reports.sender.sent.isEmpty())
    assertEquals(false, vm.uiState.value.sheet?.isClosing)
  }

  @Test
  fun overLongMessageRejected() = runTest {
    val reports = FakeProblemReports()
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()

    vm.onProblemReportMessageChanged("a".repeat(PROBLEM_REPORT_MESSAGE_MAX + 1))
    assertEquals(ProblemReportMessageError.TOO_LONG, vm.uiState.value.problemReport.messageError)
    vm.onSendProblemReport()
    runCurrent()
    assertTrue(reports.sender.sent.isEmpty())

    vm.onProblemReportMessageChanged("  " + "a".repeat(PROBLEM_REPORT_MESSAGE_MAX) + "  ")
    assertNull(vm.uiState.value.problemReport.messageError)
    assertTrue(vm.uiState.value.problemReport.canSend)
  }

  @Test
  fun invalidEmailRejectedBlankAllowed() = runTest {
    val reports = FakeProblemReports()
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("Something broke")

    vm.onProblemReportEmailChanged("ana@")
    assertFalse(vm.uiState.value.problemReport.canSend)
    assertFalse(vm.uiState.value.problemReport.isEmailValid)
    vm.onSendProblemReport()
    runCurrent()
    assertTrue(reports.sender.sent.isEmpty())

    vm.onProblemReportEmailChanged("")
    assertTrue(vm.uiState.value.problemReport.canSend)
    vm.onProblemReportEmailChanged("ana@example.com")
    assertTrue(vm.uiState.value.problemReport.canSend)
  }

  @Test
  fun invalidEmailErrorShowsOnlyAfterLeavingTheField() = runTest {
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)))
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()

    vm.onProblemReportEmailChanged("a")
    assertFalse(vm.uiState.value.problemReport.showsEmailError)
    vm.onProblemReportEmailLeft()
    assertTrue(vm.uiState.value.problemReport.showsEmailError)
    vm.onProblemReportEmailChanged("ana@example.com")
    assertFalse(vm.uiState.value.problemReport.showsEmailError)
  }

  @Test
  fun invalidEmailErrorShowsAfterASendAttempt() = runTest {
    val reports = FakeProblemReports()
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("Something broke")
    vm.onProblemReportEmailChanged("ana@")
    assertFalse(vm.uiState.value.problemReport.showsEmailError)

    vm.onSendProblemReport()
    runCurrent()

    assertTrue(vm.uiState.value.problemReport.showsEmailError)
    assertTrue(reports.sender.sent.isEmpty())
  }

  @Test
  fun sendRecordsCountAndQueuesConfirmation() = runTest {
    val reports = FakeProblemReports()
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("  The export hangs  ")
    vm.onProblemReportEmailChanged("  ana@example.com ")

    vm.onSendProblemReport()
    assertTrue(vm.uiState.value.problemReport.isSending)
    runCurrent()

    assertEquals(
        listOf(ProblemReport("The export hangs", "ana@example.com")),
        reports.sender.sent,
    )
    assertEquals(listOf(LocalDate(2026, 10, 15)), reports.recorded)
    assertEquals(true, vm.uiState.value.sheet?.isClosing)
    assertTrue(effects.isEmpty(), "the confirmation waits for the sheet to hide")

    vm.onSheetHidden()
    runCurrent()
    assertNull(vm.uiState.value.sheet)
    assertEquals(
        listOf<ProfileEffect>(
            ProfileEffect.Feedback(
                ManagementOutcome(ManagementSubject.ProblemReport, ManagementFeedbackKind.Sent)
            )
        ),
        effects,
    )
  }

  @Test
  fun blankEmailGoesOutAsNull() = runTest {
    val reports = FakeProblemReports()
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("It crashed")
    vm.onProblemReportEmailChanged("   ")

    vm.onSendProblemReport()
    runCurrent()

    assertEquals(listOf(ProblemReport("It crashed", null)), reports.sender.sent)
  }

  @Test
  fun limitReachedDisablesSendAndShowsLine() = runTest {
    val reports =
        FakeProblemReports(DataOutcome.Success(ProblemReportCount(LocalDate(2026, 10, 15), 2)))
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    assertEquals(ProblemReportAvailability.CHECKING, vm.uiState.value.problemReport.availability)
    runCurrent()

    vm.onProblemReportMessageChanged("One more thing")
    assertEquals(
        ProblemReportAvailability.LIMIT_REACHED,
        vm.uiState.value.problemReport.availability,
    )
    assertFalse(vm.uiState.value.problemReport.canSend)
    vm.onSendProblemReport()
    runCurrent()
    assertTrue(reports.sender.sent.isEmpty())
    assertTrue(reports.recorded.isEmpty())
  }

  @Test
  fun yesterdaysFullCountDoesNotBlockToday() = runTest {
    val reports =
        FakeProblemReports(DataOutcome.Success(ProblemReportCount(LocalDate(2026, 10, 14), 2)))
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()

    assertEquals(ProblemReportAvailability.OPEN, vm.uiState.value.problemReport.availability)
  }

  @Test
  fun unreadableCounterStillAllowsSendingAndRecordsAfterwards() = runTest {
    val reports = FakeProblemReports(DataOutcome.Failure(DataError.Local(IllegalStateException())))
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    assertEquals(ProblemReportAvailability.OPEN, vm.uiState.value.problemReport.availability)
    vm.onProblemReportMessageChanged("Cannot save")

    vm.onSendProblemReport()
    runCurrent()

    assertEquals(1, reports.sender.sent.size)
    assertEquals(listOf(LocalDate(2026, 10, 15)), reports.recorded)
  }

  @Test
  fun sinkFailureKeepsSheetOpenAndRecordsNothing() = runTest {
    val reports = FakeProblemReports()
    reports.sender.result = false
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("It froze")

    vm.onSendProblemReport()
    runCurrent()

    assertTrue(vm.uiState.value.problemReport.sendFailed)
    assertFalse(vm.uiState.value.problemReport.isSending)
    assertEquals(false, vm.uiState.value.sheet?.isClosing)
    assertEquals("It froze", vm.uiState.value.problemReport.message)
    assertTrue(reports.recorded.isEmpty())
    assertTrue(effects.isEmpty())

    reports.sender.result = true
    vm.onSendProblemReport()
    runCurrent()
    assertEquals(listOf(LocalDate(2026, 10, 15)), reports.recorded)
  }

  @Test
  fun sheetCannotBeDismissedWhileSending() = runTest {
    val reports = FakeProblemReports()
    val gate = CompletableDeferred<Boolean>()
    reports.sender.gate = gate
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("Slow network")
    vm.onSendProblemReport()
    runCurrent()

    vm.onDismissSheet()
    assertEquals(false, vm.uiState.value.sheet?.isClosing)
    vm.onSendProblemReport()
    runCurrent()
    assertEquals(1, reports.sender.sent.size)

    gate.complete(true)
    runCurrent()
    assertEquals(true, vm.uiState.value.sheet?.isClosing)
  }

  @Test
  fun reopeningTheSheetStartsWithAnEmptyForm() = runTest {
    val vm = profileViewModel(FakePreferences(AppPreferences(Moneda.COP)))
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()
    vm.onProblemReportMessageChanged("Draft")
    vm.onDismissSheet()
    vm.onSheetHidden()

    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()

    assertEquals("", vm.uiState.value.problemReport.message)
    assertEquals(ProblemReportAvailability.OPEN, vm.uiState.value.problemReport.availability)
  }
}

private val LABELS =
    MovimientoCsvLabels(
        dateHeader = "Fecha",
        typeHeader = "Tipo",
        categoryHeader = "Categoría",
        parentCategoryHeader = "Categoría principal",
        tagsHeader = "Tags",
        titleHeader = "Título",
        descriptionHeader = "Descripción",
        amountHeader = "Monto",
        currencyHeader = "Moneda",
        expenseLabel = "Gasto",
        incomeLabel = "Ingreso",
        accountHeader = "Cuenta",
        medioHeader = "Medio",
        destinationAccountHeader = "Cuenta destino",
        destinationAmountHeader = "Monto destino",
        destinationCurrencyHeader = "Moneda destino",
        transferLabel = "Transferencia entre cuentas",
        medioLabels =
            MedioPago.entries.associateWith {
              it.name.lowercase().replaceFirstChar(Char::uppercase)
            },
    )

private val CAJA =
    Cuenta(
        id = Cuenta.defaultCashId(Moneda.COP),
        nombre = "Caja",
        tipo = TipoCuenta.EFECTIVO,
        saldoInicial = Money(0, Moneda.COP),
        diaCorte = null,
        archivada = false,
        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        color = TipoCuenta.EFECTIVO.defaultColor,
    )
private val NEQUI = CAJA.copy(id = "nequi", nombre = "Nequi", tipo = TipoCuenta.BANCO)

private fun transferencia(id: String, descripcion: String) =
    Transferencia(
        id = id,
        cuentaOrigenId = NEQUI.id,
        cuentaDestinoId = CAJA.id,
        montoOrigen = Money(2_000_000, Moneda.COP),
        montoDestino = Money(2_000_000, Moneda.COP),
        fecha = LocalDate(2026, 10, 13),
        descripcion = descripcion,
        createdAt = Instant.parse("2026-10-13T12:00:00Z"),
    )

private fun TestScope.profileViewModel(
    preferences: FakePreferences,
    movimientos: ProfileFakeMovimientos = ProfileFakeMovimientos(),
    sharer: FakeSharer = FakeSharer(),
    etiquetas: FakeEtiquetaRepository = FakeEtiquetaRepository(),
    cuentas: FakeCuentaRepository = FakeCuentaRepository(listOf(CAJA, NEQUI)),
    transferencias: FakeTransferenciaRepository = FakeTransferenciaRepository(cuentas),
    reports: FakeProblemReports = FakeProblemReports(),
    canSendReports: Boolean = true,
    accountLinks: FakeAccountLinkRepository = FakeAccountLinkRepository(),
    monedaPrincipal: MonedaPrincipalRepository =
        FakeMonedaPrincipalRepository(preferences.initialMoneda),
): ProfileViewModel {
  val clock =
      object : Clock {
        override fun now() = Instant.parse("2026-10-15T15:00:00Z")
      }
  return ProfileViewModel(
      preferencesRepository = preferences,
      monedaPrincipal = monedaPrincipal,
      export =
          ProfileExportDependencies(
              source =
                  RepositoryExportSource(
                      movimientos = movimientos,
                      transferencias = transferencias,
                      cuentas = cuentas,
                      categorias = ProfileFakeCategorias,
                      etiquetas = etiquetas,
                  ),
              sharer = sharer,
              clock = clock,
              timeZoneProvider = { TimeZone.UTC },
          ),
      problemReport =
          ProfileProblemReportDependencies(
              repository = reports,
              today = CivilToday(clock) { TimeZone.UTC },
              canSend = canSendReports,
              send = reports.sender::send,
          ),
      appInfo = { "2.1.0" },
      accountLinks = accountLinks,
      computationDispatcher = StandardTestDispatcher(testScheduler),
      scope = backgroundScope,
  )
}

private class FakeProblemSender {
  val sent = mutableListOf<ProblemReport>()
  var result = true
  var gate: CompletableDeferred<Boolean>? = null

  suspend fun send(report: ProblemReport): Boolean {
    sent += report
    return gate?.await() ?: result
  }
}

private class FakeProblemReports(
    var count: DataOutcome<ProblemReportCount?> = DataOutcome.Success(null)
) : ProblemReportRepository {
  val sender = FakeProblemSender()
  val recorded = mutableListOf<LocalDate>()

  override suspend fun count() = count

  override suspend fun recordSent(today: LocalDate): DataOutcome<Unit> {
    recorded += today
    return DataOutcome.Success(Unit)
  }
}

private class UnreadableMonedaPrincipal : MonedaPrincipalRepository {
  val readable = MutableStateFlow(false)

  override val monedaPrincipal: Flow<DataOutcome<Moneda?>> = readable.map {
    if (it) DataOutcome.Success(Moneda.COP)
    else DataOutcome.Failure(DataError.Local(IllegalStateException()))
  }

  override suspend fun initialize(initial: suspend () -> Moneda): DataOutcome<Unit> =
      error("Not used by the profile")

  override suspend fun set(moneda: Moneda): DataOutcome<Unit> = error("Not used by the profile")
}

private class RejectingSetMonedaPrincipal(private val delegate: MonedaPrincipalRepository) :
    MonedaPrincipalRepository by delegate {
  override suspend fun set(moneda: Moneda): DataOutcome<Unit> =
      DataOutcome.Failure(DataError.Local(IllegalStateException()))
}

private class FakePreferences(initial: AppPreferences?) : AppPreferencesRepository {
  private val stored = MutableStateFlow(initial)
  val initialMoneda: Moneda? = initial?.monedaPrincipal
  val writes = mutableListOf<Any?>()
  var nextWrite: CompletableDeferred<DataOutcome<Unit>>? = null
  var failNextRead = false

  override val preferences: Flow<DataOutcome<AppPreferencesState>> = flow {
    if (failNextRead) {
      failNextRead = false
      emit(DataOutcome.Failure(DataError.Local(IllegalStateException())))
      return@flow
    }
    stored.collect { value ->
      emit(
          DataOutcome.Success(
              if (value == null) AppPreferencesState.Uninitialized
              else AppPreferencesState.Ready(value)
          )
      )
    }
  }

  override suspend fun initialize(monedaPrincipal: Moneda): DataOutcome<Unit> =
      DataOutcome.Success(Unit)

  override suspend fun setMonedaPrincipal(moneda: Moneda): DataOutcome<Unit> =
      error("The currency is written through MonedaPrincipalRepository")

  override suspend fun setThemeMode(themeMode: ThemeMode) =
      write(themeMode) { it.copy(themeMode = themeMode) }

  override suspend fun setErrorReportsEnabled(enabled: Boolean): DataOutcome<Unit> =
      write(enabled) { it.copy(errorReportsEnabled = enabled) }

  override suspend fun setAppLocale(appLocale: AppLocale?) =
      write(appLocale) { it.copy(appLocale = appLocale) }

  private suspend fun write(
      value: Any?,
      change: (AppPreferences) -> AppPreferences,
  ): DataOutcome<Unit> {
    writes += value
    val outcome = nextWrite?.also { nextWrite = null }?.await() ?: DataOutcome.Success(Unit)
    if (outcome is DataOutcome.Success) stored.value = stored.value?.let(change)
    return outcome
  }
}

internal class ProfileFakeMovimientos : MovimientoRepository {
  override suspend fun defaultSelection(
      primary: Moneda,
      tipo: TipoMovimiento,
      medio: MedioPago?,
  ): DataOutcome<CuentaSelection?> = error("Default selections are not expected in this fixture")

  var result: DataOutcome<List<Movimiento>> =
      DataOutcome.Success(
          listOf(
              Movimiento(
                  id = "m1",
                  tipo = TipoMovimiento.GASTO,
                  monto = Money(1250, Moneda.COP),
                  fecha = LocalDate(2026, 10, 14),
                  categoriaId = "cat_comida",
                  titulo = "café",
                  descripcion = null,
                  createdAt = Instant.parse("2026-10-14T12:00:00Z"),
                  cuentaId = Cuenta.defaultCashId(Moneda.COP),
                  medio = MedioPago.EFECTIVO,
                  etiquetaIds = listOf("empresa"),
              )
          )
      )

  override suspend fun getAll(): DataOutcome<List<Movimiento>> = result

  override fun observeRecent(moneda: Moneda, limit: Int) = unused()

  override fun observeSummary(moneda: Moneda, range: MovimientoDateRange) = unused()

  override fun observeCategoryHistory(limit: Int) = unused()

  override suspend fun insert(movimiento: Movimiento) = unused()

  override suspend fun insertAll(movimientos: List<Movimiento>) = unused()

  override suspend fun getById(id: String) = unused()

  override suspend fun update(id: String, changes: MovimientoChanges) = unused()

  override suspend fun deleteAndCapture(id: String) = unused()

  override suspend fun restoreDeleted(movimiento: Movimiento) = unused()
}

internal object ProfileFakeCategorias : CategoriaRepository by UnsupportedCategoriaRepository {
  override suspend fun getAll(): DataOutcome<List<Categoria>> =
      DataOutcome.Success(
          listOf(
              Categoria(
                  id = "cat_comida",
                  nombre = "Comida",
                  padreId = null,
                  icono = CategoryIcon.entries.first(),
                  color = CategoryTint.entries.first(),
              )
          )
      )

  override fun observeAll() = unused()

  override suspend fun ensureSeeded(categorias: List<Categoria>) = unused()

  override suspend fun localizeSeeded(categorias: List<Categoria>) = unused()
}

private fun unused(): Nothing = throw UnsupportedOperationException("Not used by Profile")

private class FakeSharer : MovimientoExportSharer {
  val shared = mutableListOf<Pair<String, String>>()
  var result: DataOutcome<Unit> = DataOutcome.Success(Unit)

  override suspend fun share(fileName: String, csv: String): DataOutcome<Unit> {
    if (result is DataOutcome.Success) shared += fileName to csv
    return result
  }
}

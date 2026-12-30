package com.kurobello.tallybook.feature.profile.viewmodel

import androidx.compose.ui.platform.UriHandler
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
import com.kurobello.tallybook.core.data.StoreLink
import com.kurobello.tallybook.core.data.UnsupportedCategoriaRepository
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.dataset.SignOutRefusal
import com.kurobello.tallybook.core.data.dataset.SignOutResult
import com.kurobello.tallybook.core.data.export.ExportDestination
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.MovimientoCsvLabels
import com.kurobello.tallybook.core.data.export.MovimientoExporter
import com.kurobello.tallybook.core.data.export.RepositoryExportSource
import com.kurobello.tallybook.core.data.platform.FakeNetworkMonitor
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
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
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackKind
import com.kurobello.tallybook.core.ui.feedback.ManagementOutcome
import com.kurobello.tallybook.core.ui.feedback.ManagementSubject
import com.kurobello.tallybook.feature.profile.ui.BackupAge
import com.kurobello.tallybook.feature.profile.ui.backupActionLabels
import com.kurobello.tallybook.feature.profile.ui.backupAge
import com.kurobello.tallybook.feature.profile.ui.backupMessageStrings
import com.kurobello.tallybook.feature.profile.ui.collectProfileEffects
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), accountLinks = links)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), accountLinks = links)
    runCurrent()

    vm.onSignOut()
    runCurrent()

    assertEquals(
        ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email, signOutFailed = true),
        vm.uiState.value.account,
    )
  }

  @Test
  fun aRefusedSignOutOffersTheOfflineMessageAndTheLinkStays() = runTest {
    val refused = refusedSignOut()
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = refused.links,
            network = FakeNetworkMonitor(false),
            signOut = refused.signOut,
        )
    runCurrent()
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }

    vm.onSignOut()
    runCurrent()

    assertEquals(
        listOf<ProfileEffect>(
            ProfileEffect.Feedback(
                ManagementOutcome(
                    ManagementSubject.SignOut,
                    ManagementFeedbackKind.SignOutBlockedOffline,
                )
            )
        ),
        effects,
    )
    assertEquals(ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email), vm.uiState.value.account)
    assertEquals(0, refused.links.signOutCalls)
    assertNull(vm.uiState.value.sheet)
  }

  @Test
  fun aRefusedSignOutOnlineOffersTheOtherCauseMessage() = runTest {
    val refused = refusedSignOut()
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = refused.links,
            network = FakeNetworkMonitor(true),
            signOut = refused.signOut,
        )
    runCurrent()
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }

    vm.onSignOut()
    runCurrent()

    assertEquals(
        listOf<ProfileEffect>(
            ProfileEffect.Feedback(
                ManagementOutcome(
                    ManagementSubject.SignOut,
                    ManagementFeedbackKind.SignOutBlockedPending,
                )
            )
        ),
        effects,
    )
  }

  @Test
  fun theMessageFollowsTheNetworkAtTheTapOfEachAttempt() = runTest {
    val refused = refusedSignOut()
    val network = FakeNetworkMonitor(false)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = refused.links,
            network = network,
            signOut = refused.signOut,
        )
    runCurrent()
    val kinds = mutableListOf<ManagementFeedbackKind>()
    backgroundScope.launch {
      vm.effects.collect { kinds += ((it as ProfileEffect.Feedback).outcome.kind) }
    }

    vm.onSignOut()
    runCurrent()
    network.state.value = true
    vm.onSignOut()
    runCurrent()

    assertEquals(
        listOf(
            ManagementFeedbackKind.SignOutBlockedOffline,
            ManagementFeedbackKind.SignOutBlockedPending,
        ),
        kinds,
    )
  }

  @Test
  fun aTransientFirstEmissionOfOfflineDoesNotChooseTheOfflineMessage() = runTest {
    val refused = refusedSignOut()
    val flickering =
        object : NetworkMonitor {
          override val available: Flow<Boolean> = flowOf(false, true)

          override suspend fun currentlyAvailable(): Boolean = true
        }
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = refused.links,
            network = flickering,
            signOut = refused.signOut,
        )
    runCurrent()
    val kinds = mutableListOf<ManagementFeedbackKind>()
    backgroundScope.launch {
      vm.effects.collect { kinds += ((it as ProfileEffect.Feedback).outcome.kind) }
    }

    vm.onSignOut()
    runCurrent()

    assertEquals(listOf(ManagementFeedbackKind.SignOutBlockedPending), kinds)
  }

  @Test
  fun aRefusedSignOutAsksForOneBackUpNowPerTapAndShowsNoFailure() = runTest {
    val refused = refusedSignOut()
    val source = FakeBackupSource(SyncStatus.Pending)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = refused.links,
            backupSource = source,
            signOut = refused.signOut,
        )
    runCurrent()

    vm.onSignOut()
    runCurrent()
    assertEquals(1, source.calls)
    vm.onSignOut()
    runCurrent()

    assertEquals(2, source.calls)
    assertEquals(2, refused.attempts)
    assertEquals(ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email), vm.uiState.value.account)
  }

  @Test
  fun aSignOutThatIsNotRefusedAsksForNoBackUp() = runTest {
    val source = FakeBackupSource(SyncStatus.Pending)
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = links,
            backupSource = source,
        )
    runCurrent()

    vm.onSignOut()
    runCurrent()

    assertEquals(0, source.calls)
    assertEquals(1, links.signOutCalls)
  }

  @Test
  fun aFailedSignOutTransitionShowsTheErrorAndNoLockMessage() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = links,
            signOut = ProfileSignOut { null },
        )
    runCurrent()
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }

    vm.onSignOut()
    runCurrent()

    assertEquals(emptyList(), effects)
    assertEquals(
        ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email, signOutFailed = true),
        vm.uiState.value.account,
    )
  }

  @Test
  fun aSignOutRefusedByUnreadableStorageShowsTheSignOutErrorAndNoLockMessage() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val source = FakeBackupSource(SyncStatus.Pending)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = links,
            network = FakeNetworkMonitor(false),
            signOut = ProfileSignOut { SignOutResult.Refused(SignOutRefusal.StorageUnreadable) },
            backupSource = source,
        )
    runCurrent()
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }

    vm.onSignOut()
    runCurrent()

    assertEquals(emptyList(), effects)
    assertEquals(0, source.calls)
    assertEquals(
        ProfileAccount.Google(TEST_GOOGLE_ACCOUNT.email, signOutFailed = true),
        vm.uiState.value.account,
    )
  }

  @Test
  fun selectingAnotherCurrencyPersistsItAndRendersTheStoredValue() = runTest {
    val preferences = FakePreferences(AppPreferences())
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
        ProfileSheet(
            ProfileSheetKind.CURRENCY,
            ProfileSettings(Moneda.COP, AppPreferences()),
            isClosing = true,
        ),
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
    val preferences = FakePreferences(AppPreferences(ThemeMode.SYSTEM, AppLocale.ES))
    val vm =
        profileViewModel(preferences, monedaPrincipal = FakeMonedaPrincipalRepository(Moneda.MXN))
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
    assertEquals(
        ProfileSettings(Moneda.MXN, AppPreferences(ThemeMode.DARK, null)),
        vm.uiState.value.stored,
    )
  }

  @Test
  fun pendingWriteBlocksEditsAndFailureIsShownOnTheFailedSettingOnly() = runTest {
    val preferences = FakePreferences(AppPreferences())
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
    assertEquals(ThemeMode.SYSTEM, vm.uiState.value.stored?.device?.themeMode)

    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    vm.onSelectCurrency(Moneda.COP)
    assertNull(vm.uiState.value.failedWrite)
  }

  @Test
  fun errorReportsSwitchReflectsPreference() = runTest {
    val preferences = FakePreferences(AppPreferences(errorReportsEnabled = false))
    val vm = profileViewModel(preferences)
    runCurrent()
    assertFalse(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun errorReportsSwitchShowsOffUntilThePreferenceIsRead() = runTest {
    val vm = profileViewModel(FakePreferences(AppPreferences()))
    assertEquals(ProfilePreferences.Loading, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.errorReportsEnabled)
    runCurrent()
    assertTrue(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun errorReportsSwitchShowsOffWhenThePreferenceCannotBeRead() = runTest {
    val preferences = FakePreferences(AppPreferences()).apply { failNextRead = true }
    val vm = profileViewModel(preferences)
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.errorReportsEnabled)
  }

  @Test
  fun togglingErrorReportsWritesPreference() = runTest {
    val preferences = FakePreferences(AppPreferences())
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
    val preferences = FakePreferences(AppPreferences())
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
    val preferences = FakePreferences(AppPreferences())
    val vm =
        profileViewModel(preferences, monedaPrincipal = FakeMonedaPrincipalRepository(Moneda.BRL))
    runCurrent()
    assertTrue(vm.onOpenSheet(ProfileSheetKind.CURRENCY))
    preferences.failNextRead = true
    vm.onRetry()
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertEquals(
        ProfileSheet(
            ProfileSheetKind.CURRENCY,
            ProfileSettings(Moneda.BRL, AppPreferences()),
            isClosing = true,
        ),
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
            FakePreferences(AppPreferences()),
            monedaPrincipal = FakeMonedaPrincipalRepository(null),
        )
    runCurrent()
    assertEquals(ProfilePreferences.Unavailable, vm.uiState.value.preferences)
    assertFalse(vm.uiState.value.canEdit)
  }

  @Test
  fun anUnreadableCurrencyIsUnavailableUntilItCanBeRead() = runTest {
    val monedas = UnreadableMonedaPrincipal()
    val vm = profileViewModel(FakePreferences(AppPreferences()), monedaPrincipal = monedas)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), monedaPrincipal = monedas)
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
    val exporter = FakeExporter()
    val etiquetas =
        FakeEtiquetaRepository(
            listOf(Etiqueta("empresa", "Empresa", Instant.parse("2026-10-01T00:00:00Z")))
        )
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            movimientos,
            exporter,
            etiquetas,
        )
    runCurrent()

    vm.onExport(LABELS)
    assertEquals(ProfileExport.EXPORTING, vm.uiState.value.export)
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.IDLE, vm.uiState.value.export)
    val (fileName, csv) = exporter.exported.single()
    assertEquals("tallybook-2026-10-15.csv", fileName)
    assertTrue(
        csv.contains("2026-10-14,Gasto,Comida,Comida,Empresa,café,,12.50,COP,Caja,Efectivo,,,"),
        csv,
    )

    exporter.result = DataOutcome.Failure(DataError.Unknown(IllegalStateException()))
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)

    etiquetas.failure = DataError.Local(IllegalStateException())
    exporter.result = DataOutcome.Success(ExportDestination.DOWNLOADS)
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)

    etiquetas.failure = null
    movimientos.result = DataOutcome.Failure(DataError.Local(IllegalStateException()))
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)
    assertEquals(1, exporter.exported.size)
  }

  @Test
  fun onlyAFileSavedToDownloadsAnnouncesItself() = runTest {
    val exporter = FakeExporter()
    val vm = profileViewModel(FakePreferences(AppPreferences()), exporter = exporter)
    runCurrent()
    val effects = mutableListOf<ProfileEffect>()
    backgroundScope.launch { vm.effects.collect { effects += it } }

    exporter.result = DataOutcome.Success(ExportDestination.SHARE_SHEET)
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.IDLE, vm.uiState.value.export)
    exporter.result = DataOutcome.Failure(DataError.Unknown(IllegalStateException()))
    vm.onExport(LABELS)
    runCurrent()
    assertEquals(ProfileExport.FAILED, vm.uiState.value.export)
    assertEquals(emptyList(), effects)

    exporter.result = DataOutcome.Success(ExportDestination.DOWNLOADS)
    vm.onExport(LABELS)
    runCurrent()

    assertEquals(ProfileExport.IDLE, vm.uiState.value.export)
    assertEquals(
        listOf<ProfileEffect>(
            ProfileEffect.Feedback(
                ManagementOutcome(
                    ManagementSubject.Export,
                    ManagementFeedbackKind.SavedToDownloads,
                )
            )
        ),
        effects,
    )
  }

  @Test
  fun theExportSeparatorsFollowTheDeviceDecimalSeparator() = runTest {
    val exporter = FakeExporter()
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            exporter = exporter,
            decimalSeparator = ',',
        )
    runCurrent()

    vm.onExport(LABELS)
    runCurrent()

    val csv = exporter.exported.single().second
    assertTrue(csv.contains(";12,50;COP;"), csv)
  }

  @Test
  fun exportIsWrittenUnderTheOwnerOfTheOpenDataset() = runTest {
    val exporter = FakeExporter()
    val owner: ExportOwner = ExportOwner.Account("subject-a")
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            exporter = exporter,
            exportOwner = owner,
        )
    runCurrent()

    vm.onExport(LABELS)
    runCurrent()

    assertEquals(listOf(owner), exporter.owners)
  }

  @Test
  fun exportAddsLiveTransfersWithTheirAccountsAndLeavesDeletedOnesOut() = runTest {
    val exporter = FakeExporter()
    val cuentas = FakeCuentaRepository(listOf(CAJA, NEQUI))
    val transferencias =
        FakeTransferenciaRepository(
            cuentas,
            initial = listOf(transferencia("kept", "Retiro"), transferencia("gone", "Borrada")),
        )
    transferencias.deleteAndCapture("gone")
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            exporter = exporter,
            cuentas = cuentas,
            transferencias = transferencias,
        )
    runCurrent()

    vm.onExport(LABELS)
    runCurrent()

    val csv = exporter.exported.single().second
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
    val exporter = FakeExporter()
    val cuentas = FakeCuentaRepository(listOf(CAJA, NEQUI))
    val transferencias = FakeTransferenciaRepository(cuentas)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            exporter = exporter,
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
    assertTrue(exporter.exported.isEmpty())
  }

  @Test
  fun problemReportIsOfferedWhenTheSinkCanSend() = runTest {
    val vm = profileViewModel(FakePreferences(AppPreferences()), canSendReports = true)
    runCurrent()

    assertTrue(vm.uiState.value.canReportProblem)
    assertTrue(vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT))
  }

  @Test
  fun problemReportIsHiddenWhenTheSinkCannotSend() = runTest {
    val reports = FakeProblemReports()
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()))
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
    runCurrent()
    vm.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
    runCurrent()

    assertEquals(ProblemReportAvailability.OPEN, vm.uiState.value.problemReport.availability)
  }

  @Test
  fun unreadableCounterStillAllowsSendingAndRecordsAfterwards() = runTest {
    val reports = FakeProblemReports(DataOutcome.Failure(DataError.Local(IllegalStateException())))
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()), reports = reports)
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
    val vm = profileViewModel(FakePreferences(AppPreferences()))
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

  @Test
  fun everySyncStatusMapsToItsMessageAndActions() = runTest {
    val source = FakeBackupSource()
    val vm = profileViewModel(FakePreferences(AppPreferences()), backupSource = source)
    val expected =
        listOf(
            SyncStatus.UpToDate(Instant.parse("2026-10-15T14:00:00Z")) to
                BackupLine(BackupMessage.UP_TO_DATE, emptyList()),
            SyncStatus.Pending to BackupLine(BackupMessage.PENDING, emptyList()),
            SyncStatus.BackingUp to BackupLine(BackupMessage.BACKING_UP, emptyList()),
            SyncStatus.Converging to BackupLine(BackupMessage.CONVERGING, emptyList()),
            SyncStatus.ConvergenceBlocked to
                BackupLine(BackupMessage.CONVERGENCE_BLOCKED, listOf(BackupAction.RETRY)),
            SyncStatus.ConsentRequired to
                BackupLine(BackupMessage.CONSENT_REQUIRED, listOf(BackupAction.RECONNECT)),
            SyncStatus.Failed("upload", retryable = true) to
                BackupLine(BackupMessage.FAILED, listOf(BackupAction.RETRY)),
            SyncStatus.Failed("local", retryable = false) to
                BackupLine(BackupMessage.FAILED, emptyList()),
            SyncStatus.Offline to BackupLine(BackupMessage.OFFLINE, emptyList()),
            SyncStatus.UpdateRequired to BackupLine(BackupMessage.UPDATE_REQUIRED, emptyList()),
            SyncStatus.ChoiceRequired to
                BackupLine(BackupMessage.CHOICE_REQUIRED, listOf(BackupAction.SHOW_CHOICE)),
            SyncStatus.BackupsMissing to
                BackupLine(
                    BackupMessage.BACKUPS_MISSING,
                    listOf(BackupAction.SHOW_BACKUPS_MISSING),
                ),
            SyncStatus.TooLarge to BackupLine(BackupMessage.TOO_LARGE, listOf(BackupAction.RETRY)),
            SyncStatus.CouldNotVerify to
                BackupLine(BackupMessage.COULD_NOT_VERIFY, listOf(BackupAction.RETRY)),
            SyncStatus.SomeFilesUnreadable(2) to
                BackupLine(
                    BackupMessage.SOME_FILES_UNREADABLE,
                    listOf(BackupAction.RETRY),
                    count = 2,
                ),
            SyncStatus.CheckDate to BackupLine(BackupMessage.CHECK_DATE, emptyList()),
            SyncStatus.DriveFull to
                BackupLine(
                    BackupMessage.DRIVE_FULL,
                    listOf(BackupAction.FREE_UP_SPACE),
                ),
            SyncStatus.ErasedElsewhere to BackupLine(BackupMessage.ERASED_ELSEWHERE, emptyList()),
        )

    expected.forEach { (status, line) ->
      source.status.value = status
      runCurrent()
      assertEquals(line, vm.uiState.value.backup.line, "$status")
    }
  }

  @Test
  fun driveFullOpensGoogleStoragePageThroughTheUriHandler() = runTest {
    val source = FakeBackupSource(SyncStatus.DriveFull)
    val vm = profileViewModel(FakePreferences(AppPreferences()), backupSource = source)
    runCurrent()
    val opened = mutableListOf<String>()
    val handler =
        object : UriHandler {
          override fun openUri(uri: String) {
            opened += uri
          }
        }

    vm.onFreeUpSpace()
    vm.effects.take(1).collectProfileEffects(handler) {}

    assertEquals(listOf("https://one.google.com/storage/management"), opened)
  }

  @Test
  fun updateRequiredOffersTheStoreOnlyWhenThereIsAStorePage() = runTest {
    val source = FakeBackupSource(SyncStatus.UpdateRequired)
    val withStore =
        profileViewModel(
            FakePreferences(AppPreferences()),
            backupSource = source,
            storeLink = FakeStoreLink(details = "market://details?id=app"),
        )
    val withoutStore =
        profileViewModel(
            FakePreferences(AppPreferences()),
            backupSource = source,
            storeLink = FakeStoreLink(details = null),
        )
    runCurrent()

    assertEquals(
        BackupLine(BackupMessage.UPDATE_REQUIRED, listOf(BackupAction.OPEN_STORE)),
        withStore.uiState.value.backup.line,
    )
    assertEquals(
        BackupLine(BackupMessage.UPDATE_REQUIRED, emptyList()),
        withoutStore.uiState.value.backup.line,
    )
    assertTrue(withStore.uiState.value.backup.isEnabled(BackupAction.OPEN_STORE))
  }

  @Test
  fun openStoreTriesTheStoreAppOnceAndTheWebPageOnlyAfterItFails() = runTest {
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            backupSource = FakeBackupSource(SyncStatus.UpdateRequired),
            storeLink = FakeStoreLink(details = "market://details?id=app", web = "https://web/app"),
        )
    runCurrent()

    val opened = mutableListOf<String>()
    vm.onOpenStore()
    vm.effects.take(1).collectProfileEffects(RecordingUriHandler(opened)) {}
    assertEquals(listOf("market://details?id=app"), opened)

    opened.clear()
    vm.onOpenStore()
    vm.effects.take(1).collectProfileEffects(
        RecordingUriHandler(opened, failing = setOf("market://details?id=app"))
    ) {}
    assertEquals(listOf("market://details?id=app", "https://web/app"), opened)
  }

  @Test
  fun openStoreWithNoStorePageDoesNothing() = runTest {
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            backupSource = FakeBackupSource(SyncStatus.UpdateRequired),
            storeLink = FakeStoreLink(details = null),
        )
    runCurrent()
    val opened = mutableListOf<String>()

    vm.onOpenStore()
    vm.onFreeUpSpace()
    vm.effects.take(1).collectProfileEffects(RecordingUriHandler(opened)) {}

    assertEquals(listOf(GOOGLE_STORAGE_URL), opened)
  }

  @Test
  fun backUpNowFiresOncePerTapAndStaysDisabledWhileItRuns() = runTest {
    val source = FakeBackupSource(SyncStatus.Pending)
    val vm = profileViewModel(FakePreferences(AppPreferences()), backupSource = source)
    runCurrent()
    val gate = CompletableDeferred<Unit>()
    source.gate = gate

    vm.onBackUpNow()
    vm.onBackUpNow()
    runCurrent()

    assertEquals(1, source.calls)
    assertFalse(vm.uiState.value.backup.isEnabled(BackupAction.RETRY))
    gate.complete(Unit)
    runCurrent()
    assertTrue(vm.uiState.value.backup.isEnabled(BackupAction.RETRY))
    vm.onBackUpNow()
    runCurrent()
    assertEquals(2, source.calls)
  }

  @Test
  fun backUpNowIsIgnoredWhileTheCoordinatorIsBackingUp() = runTest {
    val source = FakeBackupSource(SyncStatus.BackingUp)
    val vm = profileViewModel(FakePreferences(AppPreferences()), backupSource = source)
    runCurrent()

    vm.onBackUpNow()
    runCurrent()

    assertEquals(0, source.calls)
    assertFalse(vm.uiState.value.backup.isEnabled(BackupAction.RETRY))
  }

  @Test
  fun reconnectAuthorizesOnceFromTheTapThenBacksUp() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val gate = CompletableDeferred<GoogleAccessResult<GoogleAccount>>()
    links.connectResult = { gate.await() }
    val source = FakeBackupSource(SyncStatus.ConsentRequired)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = links,
            backupSource = source,
        )
    runCurrent()

    vm.onReconnect()
    vm.onReconnect()
    runCurrent()
    assertEquals(listOf(TEST_GOOGLE_ACCOUNT), links.connectedAccounts)
    assertEquals(0, source.calls)
    assertFalse(vm.uiState.value.backup.isEnabled(BackupAction.RECONNECT))

    gate.complete(GoogleAccessResult.Success(TEST_GOOGLE_ACCOUNT))
    runCurrent()

    assertEquals(1, source.calls)
    assertEquals(ProfileBackup(status = SyncStatus.ConsentRequired), vm.uiState.value.backup)
  }

  @Test
  fun failedReconnectShowsTheErrorAndDoesNotBackUp() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.Network) }
    val source = FakeBackupSource(SyncStatus.ConsentRequired)
    val vm =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = links,
            backupSource = source,
        )
    runCurrent()

    vm.onReconnect()
    runCurrent()
    assertEquals(GoogleAccessError.Network, vm.uiState.value.backup.reconnectError)
    assertEquals(0, source.calls)

    links.connectResult = { GoogleAccessResult.Failure(GoogleAccessError.Cancelled) }
    vm.onReconnect()
    runCurrent()
    assertNull(vm.uiState.value.backup.reconnectError)
    assertEquals(0, source.calls)
  }

  @Test
  fun aSessionWithoutCoordinatorShowsNoBackupAndIgnoresTheActions() = runTest {
    val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    val vm = profileViewModel(FakePreferences(AppPreferences()), accountLinks = links)
    runCurrent()

    vm.onBackUpNow()
    vm.onReconnect()
    runCurrent()

    assertEquals(ProfileBackup(), vm.uiState.value.backup)
    assertNull(vm.uiState.value.backup.line)
    assertTrue(links.connectedAccounts.isEmpty())
  }

  @Test
  fun guestEraseIsOfferedOnlyInTheGuestSession() = runTest {
    val googleSession = profileViewModel(FakePreferences(AppPreferences()))
    // A Google link with the guest open: the dataset decides, not the link.
    val guestSession =
        profileViewModel(
            FakePreferences(AppPreferences()),
            accountLinks = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT)),
            guestEraseOffered = flowOf(true),
        )
    runCurrent()

    assertFalse(googleSession.uiState.value.guestErase.isOffered)
    assertTrue(guestSession.uiState.value.guestErase.isOffered)
  }

  @Test
  fun guestEraseFollowsWhetherTheGuestHoldsAnAccountsData() = runTest {
    val offered = MutableStateFlow(true)
    val vm = profileViewModel(FakePreferences(AppPreferences()), guestEraseOffered = offered)
    runCurrent()
    assertTrue(vm.uiState.value.guestErase.isOffered)

    offered.value = false
    runCurrent()
    assertFalse(vm.uiState.value.guestErase.isOffered)

    offered.value = true
    runCurrent()
    assertTrue(vm.uiState.value.guestErase.isOffered)
  }

  @Test
  fun relativeBackupAgeFollowsTheElapsedTime() {
    val at = Instant.parse("2026-10-15T12:00:00Z")
    assertEquals(BackupAge.JustNow, backupAge(at, at - 5.minutes))
    assertEquals(BackupAge.JustNow, backupAge(at, at + 59.seconds))
    assertEquals(BackupAge.Minutes(1), backupAge(at, at + 1.minutes))
    assertEquals(BackupAge.Minutes(59), backupAge(at, at + 59.minutes + 59.seconds))
    assertEquals(BackupAge.Hours(1), backupAge(at, at + 1.hours))
    assertEquals(BackupAge.Hours(23), backupAge(at, at + 23.hours + 59.minutes))
    assertEquals(BackupAge.Days(1), backupAge(at, at + 1.days))
    assertEquals(BackupAge.Days(40), backupAge(at, at + 40.days))
  }

  @Test
  fun everyMessageAndActionHasItsText() {
    assertEquals(
        BackupMessage.entries.toSet() -
            setOf(BackupMessage.UP_TO_DATE, BackupMessage.SOME_FILES_UNREADABLE),
        backupMessageStrings.keys,
    )
    assertEquals(BackupAction.entries.toSet(), backupActionLabels.keys)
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
    exporter: FakeExporter = FakeExporter(),
    etiquetas: FakeEtiquetaRepository = FakeEtiquetaRepository(),
    cuentas: FakeCuentaRepository = FakeCuentaRepository(listOf(CAJA, NEQUI)),
    transferencias: FakeTransferenciaRepository = FakeTransferenciaRepository(cuentas),
    reports: FakeProblemReports = FakeProblemReports(),
    canSendReports: Boolean = true,
    accountLinks: FakeAccountLinkRepository = FakeAccountLinkRepository(),
    monedaPrincipal: MonedaPrincipalRepository = FakeMonedaPrincipalRepository(Moneda.COP),
    backupSource: ProfileBackupSource? = null,
    storeLink: StoreLink? = null,
    exportOwner: ExportOwner = ExportOwner.Guest,
    decimalSeparator: Char = '.',
    guestEraseOffered: Flow<Boolean> = flowOf(false),
    network: NetworkMonitor = FakeNetworkMonitor(true),
    signOut: ProfileSignOut = ProfileSignOut {
      if (accountLinks.signOut() is DataOutcome.Success) SignOutResult.SignedOut else null
    },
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
              owner = exportOwner,
              source =
                  RepositoryExportSource(
                      movimientos = movimientos,
                      transferencias = transferencias,
                      cuentas = cuentas,
                      categorias = ProfileFakeCategorias,
                      etiquetas = etiquetas,
                  ),
              exporter = exporter,
              decimalSeparator = { decimalSeparator },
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
      signOut = signOut,
      network = network,
      computationDispatcher = StandardTestDispatcher(testScheduler),
      backupSource = backupSource,
      storeLink = storeLink,
      guestEraseOffered = guestEraseOffered,
      scope = backgroundScope,
  )
}

private class FakeStoreLink(private val details: String?, private val web: String? = null) :
    StoreLink {
  override fun detailsUri() = details

  override fun webUri() = web
}

private class RecordingUriHandler(
    private val opened: MutableList<String>,
    private val failing: Set<String> = emptySet(),
) : UriHandler {
  override fun openUri(uri: String) {
    opened += uri
    require(uri !in failing) { "Can't open $uri" }
  }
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

private class FakePreferences(initial: AppPreferences) : AppPreferencesRepository {
  private val stored = MutableStateFlow(initial)
  val writes = mutableListOf<Any?>()
  var nextWrite: CompletableDeferred<DataOutcome<Unit>>? = null
  var failNextRead = false

  override val preferences: Flow<DataOutcome<AppPreferencesState>> = flow {
    if (failNextRead) {
      failNextRead = false
      emit(DataOutcome.Failure(DataError.Local(IllegalStateException())))
      return@flow
    }
    stored.collect { value -> emit(DataOutcome.Success(AppPreferencesState.Ready(value))) }
  }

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
    if (outcome is DataOutcome.Success) stored.value = change(stored.value)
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

private class FakeExporter : MovimientoExporter {
  val exported = mutableListOf<Pair<String, String>>()
  val owners = mutableListOf<ExportOwner>()
  var result: DataOutcome<ExportDestination> = DataOutcome.Success(ExportDestination.DOWNLOADS)

  override suspend fun export(
      owner: ExportOwner,
      fileName: String,
      csv: String,
  ): DataOutcome<ExportDestination> {
    owners += owner
    if (result is DataOutcome.Success) exported += fileName to csv
    return result
  }
}

private class FakeBackupSource(initial: SyncStatus = SyncStatus.Pending) : ProfileBackupSource {
  override val status = MutableStateFlow(initial)
  var calls = 0
  var gate: CompletableDeferred<Unit>? = null

  override suspend fun backUpNow() {
    calls++
    gate?.await()
  }
}

private class RefusedSignOut {
  val links = FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
  var attempts = 0
    private set

  val signOut = ProfileSignOut {
    attempts++
    SignOutResult.Refused(SignOutRefusal.MigrationPending)
  }
}

private fun refusedSignOut() = RefusedSignOut()

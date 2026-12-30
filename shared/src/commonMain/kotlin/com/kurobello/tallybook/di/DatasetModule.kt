package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.OwnerReauthentication
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspector
import com.kurobello.tallybook.core.data.dataset.AssociationStorage
import com.kurobello.tallybook.core.data.dataset.BaseSizeCheck
import com.kurobello.tallybook.core.data.dataset.DatabaseGuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.DatasetAssociation
import com.kurobello.tallybook.core.data.dataset.DatasetConvergence
import com.kurobello.tallybook.core.data.dataset.DatasetConvergenceTrigger
import com.kurobello.tallybook.core.data.dataset.DatasetIdFactory
import com.kurobello.tallybook.core.data.dataset.DatasetJoin
import com.kurobello.tallybook.core.data.dataset.DatasetRecovery
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.DeviceOrphanReportLedger
import com.kurobello.tallybook.core.data.dataset.DeviceUpdateRequiredLedger
import com.kurobello.tallybook.core.data.dataset.DriveConnectedNotice
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereFinisher
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereReaction
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereSink
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.ErasureOpenPolicy
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.dataset.GoogleDataErasure
import com.kurobello.tallybook.core.data.dataset.GuestDataWipe
import com.kurobello.tallybook.core.data.dataset.GuestEraseCheck
import com.kurobello.tallybook.core.data.dataset.GuestEraseTrigger
import com.kurobello.tallybook.core.data.dataset.GuestEraser
import com.kurobello.tallybook.core.data.dataset.GuestErasure
import com.kurobello.tallybook.core.data.dataset.GuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.OrphanReportLedger
import com.kurobello.tallybook.core.data.dataset.OwedCredentialClear
import com.kurobello.tallybook.core.data.dataset.OwedGuestErase
import com.kurobello.tallybook.core.data.dataset.OwedSignOut
import com.kurobello.tallybook.core.data.dataset.PendingErasureResumer
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetEraser
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
import com.kurobello.tallybook.core.data.dataset.SessionForegroundRelay
import com.kurobello.tallybook.core.data.dataset.StartupRecovery
import com.kurobello.tallybook.core.data.dataset.StartupSources
import com.kurobello.tallybook.core.data.dataset.UpdateRequiredLedger
import com.kurobello.tallybook.core.data.dataset.effectiveLink
import com.kurobello.tallybook.core.data.sync.DriveErasure
import com.kurobello.tallybook.core.data.sync.EraseMarkerReportGate
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.reporting.OrphanReporter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.map
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module

val datasetModule = module {
  single { ErasureGate() }
  single { EraseMarkerReportGate() }
  single {
    ActiveDatasetController(
        koin = getKoin(),
        ioDispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        openPolicy = ErasureOpenPolicy(retained = get(), gate = get()),
    )
  }
  single<RetainedDatasetRepository> {
    RetainedDatasetRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        failures = get(),
    )
  }
  single<GuestUserDataSource> {
    DatabaseGuestUserDataSource(
        datasets = get(),
        driverFactory = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
  single<DatasetIdFactory> { DatasetIdFactory.Random }
  single { AppForeground() }
  single { SessionForegroundRelay(get(), get(), get(named(ScopeQualifier.APPLICATION))) }
  single { VerifiedDriveTokens(client = get(), links = get(), userInfo = get()) }
  single {
    AssociationStorage(
        datasets = get(),
        driverFactory = get(),
        installation = get(),
        dispatcher = get<CoroutineDispatcher>(named(DispatcherQualifier.IO)),
        failures = get(),
    )
  }
  single { GuestEraser(retained = get(), datasets = get(), storage = get(), failures = get()) }
  single { OwedSignOut(retained = get(), accountLinks = get(), failures = get()) }
  single { OwedCredentialClear(retained = get(), accountLinks = get(), failures = get()) }
  single {
    ErasedElsewhereFinisher(
        retained = get(),
        accountLinks = get(),
        datasets = get(),
        eraser = { get() },
        owedSignOut = get(),
        gate = get(),
        reporter = get(),
        checkpoints = get(),
    )
  }
  single<OrphanReportLedger> {
    DeviceOrphanReportLedger(deviceDataStore = get(named(PreferencesFile.DEVICE)), failures = get())
  }
  single<UpdateRequiredLedger> {
    DeviceUpdateRequiredLedger(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        build = { get<AppInfo>().buildId() },
        failures = get(),
    )
  }
  single<OrphanReporter> { get<ErrorReporting>() }
  single {
    GuestDataWipe(
        storage = get(),
        retained = get(),
        artifacts = { get() },
        accountLinks = get(),
    )
  }
  single<StartupRecovery> {
    OwedGuestErase(
        retained = get(),
        wipe = get(),
        failures = get(),
        next =
            DatasetRecovery(
                retained = get(),
                storage = get(),
                eraser = get(),
                ledger = get(),
                reporter = get(),
                accountLinks = get(),
                failures = get(),
                owedSignOut = get(),
                owedCredentialClear = get(),
                erasedElsewhere = get(),
                guestCopyEraser = { get() },
            ),
    )
  }
  single {
    DatasetTransitions(
        datasets = get(),
        accountLinks = get(),
        sources =
            StartupSources(
                retained = get(),
                googleFileExists = get<DatabaseDriverFactory>()::exists,
                guestUserData = get(),
            ),
        foreground = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
        recovery = get(),
        erasedElsewhere = get(),
        owedSignOut = get(),
        stuckJoins = get(),
    )
  }
  single {
    ErasedElsewhereReaction(
        retained = get(),
        gate = get(),
        finisher = get(),
        transitions = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
    )
  }
  single {
    val datasets = get<ActiveDatasetController>()
    DriveConnectedNotice(
        link =
            effectiveLink(
                get<AccountLinkRepository>().link,
                get<RetainedDatasetRepository>().signOutPending,
            ),
        openDataset = datasets.active.map { (it as? ActiveDataset.Open)?.session?.dataset },
        transition = get<DatasetTransitions>().state,
    )
  }
  single<ErasedElsewhereSink> { get<ErasedElsewhereReaction>() }
  single<GuestEraseCheck> {
    GuestEraseTrigger(
        transitions = get(),
        eraser = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
    )
  }
  single {
    val io = get<CoroutineDispatcher>(named(DispatcherQualifier.IO))
    val installation = get<InstallationIdRepository>()
    val storage = get<AssociationStorage>()
    val driveFor = ownerDrives()
    DatasetAssociation(
        transitions = get(),
        datasets = get(),
        accountLinks = get(),
        retained = get(),
        inspector =
            AssociationInspector(
                accountLinks = get(),
                retained = get(),
                guestUserData = get(),
                driveFor = driveFor,
                storage = storage,
                ids = get(),
                sizeCheck =
                    BaseSizeCheck(
                        codec = SyncCodec(),
                        installation = installation,
                        clock = get(),
                        dispatcher = io,
                    ),
                stuckJoins = get(),
            ),
        storage = storage,
        changeClock = get(),
        joiner =
            DatasetJoin(
                datasets = get(),
                retained = get(),
                storage = storage,
                changeClock = get(),
                driveFor = driveFor,
                codec = SyncCodec(),
                checkpoints = get(),
                telemetry = get(),
                failures = get(),
            ),
        checkpoints = get(),
        ids = get(),
        stuckJoins = get(),
    )
  }
  single {
    DatasetConvergence(
        transitions = get(),
        datasets = get(),
        retained = get(),
        storage = get(),
        changeClock = get(),
        driveFor = ownerDrives(),
        codec = SyncCodec(),
        checkpoints = get(),
        telemetry = get(),
        failures = get(),
        erasedElsewhere = get(),
    )
  }
  single {
    DatasetConvergenceTrigger(
        converge = get<DatasetConvergence>()::converge,
        foreground = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
        newerApp = get<DatasetConvergence>().newerApp::winner,
        onListing = get<DatasetConvergence>().newerApp::listed,
    )
  }
  single {
    RetainedDatasetEraser(
        datasets = get(),
        retained = get(),
        storage = get(),
        artifacts = get(),
        protectedCopies = get(),
        gate = get(),
    )
  }
  single {
    GoogleDataErasure(
        transitions = get(),
        datasets = get(),
        eraser = get(),
        retained = get(),
    )
  }
  single {
    GoogleAccountErasure(
        transitions = get(),
        datasets = get(),
        retained = get(),
        accountLinks = get(),
        eraser = get(),
        storage = get(),
        gate = get(),
        checkpoints = get(),
        owedSignOut = get(),
        deviceModel = get(),
        ownerProof = { owner -> get<OwnerReauthentication>().confirm(owner) },
        driveFor = ownerDrives(),
        erasureFor = { drive -> DriveErasure(drive, telemetry = get(), checkpoints = get()) },
        owedCredentialClear = get(),
    )
  }
  single {
    PendingErasureResumer(
        erasure = get(),
        transitions = get(),
        retained = get(),
        accountLinks = get(),
        network = get(),
        foreground = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
        reporter = get(),
        clock = get(),
    )
  }
  single { GuestErasure(transitions = get(), datasets = get(), retained = get(), wipe = get()) }
}

// Resolved per call: iOS has no Drive remote and never reaches a Google owner.
private fun Scope.ownerDrives(): (Dataset.Google) -> OwnerDrive = { owner ->
  OwnerDrive(
      owner = owner,
      tokens = get(),
      remote = get(),
      telemetry = get(),
      markerReports = get(),
  )
}

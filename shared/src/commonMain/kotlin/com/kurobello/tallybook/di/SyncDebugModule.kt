package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.debug.AccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.DebugCompactionTuning
import com.kurobello.tallybook.core.data.sync.debug.DebugSyncCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.DeviceAccountStoreReset
import com.kurobello.tallybook.core.data.sync.debug.GoogleSyncToolsBackend
import com.kurobello.tallybook.core.data.sync.debug.LinkedAccountDriveTools
import com.kurobello.tallybook.core.data.sync.debug.LocalReadout
import com.kurobello.tallybook.core.data.sync.debug.LoggingSyncTelemetry
import com.kurobello.tallybook.core.data.sync.debug.PoisonFiles
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugLog
import com.kurobello.tallybook.core.data.sync.debug.platformSyncDebugLog
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createRaw
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsViewModel
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module

/**
 * Everything the Sync tools screen needs, bound only when the platform entry says development tools
 * are on. It replaces the release no-ops of [syncHooksModule] with the debug checkpoints and
 * tuning, and logs the sync telemetry; [appModules] alone never contains any of it.
 */
internal val syncDebugModule = module {
  single { SyncDebugControls() }
  single<SyncDebugLog> { platformSyncDebugLog() }
  single<SyncTelemetry> {
    LoggingSyncTelemetry(delegate = get<ErrorReporting>(), log = get(), controls = get())
  }
  single<SyncCheckpoints> { DebugSyncCheckpoints(controls = get(), log = get()) }
  single<CompactionTuning> { DebugCompactionTuning(controls = get()) }
  single { DeviceAccountStoreReset(deviceDataStore = get(named(PreferencesFile.DEVICE))) }
  single<AccountDriveTools> {
    LinkedAccountDriveTools(
        links = get(),
        signOutPending = get<RetainedDatasetRepository>().signOutPending,
        // Resolved per call: iOS has no Drive remote and never reaches a Google link.
        driveFor = { owner ->
          OwnerDrive(
              owner = owner,
              tokens = get(),
              remote = get(),
              telemetry = get(),
              markerReports = get(),
          )
        },
    )
  }
  scope(datasetScopeQualifier) {
    scoped {
      LocalReadout(
          localStore = get(),
          database = get(),
          dispatcher = get(named(DispatcherQualifier.IO)),
          node = get<InstallationIdRepository>()::nodeId,
      )
    }
    scoped {
      val transport = get<GoogleApiTransport>()
      PoisonFiles(
          drive = get(),
          codec = get(),
          rawCreate = { grant, id, properties, bytes ->
            transport.createRaw(grant, id, properties, bytes)
          },
      )
    }
    viewModel {
      SyncToolsViewModel(
          backend =
              if (syncsToDrive()) {
                GoogleSyncToolsBackend(
                    coordinator = get(),
                    stateStore = get(),
                    drive = get(),
                    inspector = get(),
                    readout = get(),
                    poison = get(),
                )
              } else {
                null
              },
          controls = get(),
          log = get(),
          discardUnreadableAccountStore = get<DeviceAccountStoreReset>()::discardIfUnreadable,
          accountDrive = get(),
      )
    }
  }
}

/** The modules of an app run; the debug sync tools join only when [developmentToolsEnabled]. */
internal fun appModulesFor(developmentToolsEnabled: Boolean): List<Module> =
    if (developmentToolsEnabled) appModules + syncDebugModule else appModules

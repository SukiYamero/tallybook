package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.LocalDataBootstrapper
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetConvergenceTrigger
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.SessionLifecycleListener
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.data.dataset.sessionJobsQualifier
import com.kurobello.tallybook.core.data.maxStoredChangeStamp
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.CompactionFold
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.CompactionUpload
import com.kurobello.tallybook.core.data.sync.ConvergenceCheck
import com.kurobello.tallybook.core.data.sync.CycleApply
import com.kurobello.tallybook.core.data.sync.CycleChecks
import com.kurobello.tallybook.core.data.sync.CycleContext
import com.kurobello.tallybook.core.data.sync.CycleControl
import com.kurobello.tallybook.core.data.sync.CycleMaintenance
import com.kurobello.tallybook.core.data.sync.CyclePublisher
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.PublicationPreparer
import com.kurobello.tallybook.core.data.sync.SyncApplier
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncCompactor
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncCycle
import com.kurobello.tallybook.core.data.sync.SyncFileFetcher
import com.kurobello.tallybook.core.data.sync.SyncRepairs
import com.kurobello.tallybook.core.data.sync.SyncReporting
import com.kurobello.tallybook.core.data.sync.SyncSession
import com.kurobello.tallybook.core.data.sync.SyncSources
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.UploadVerifier
import com.kurobello.tallybook.core.data.sync.choice.CopyProtector
import com.kurobello.tallybook.core.data.sync.choice.DriveCopyReader
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.SessionChoiceHost
import com.kurobello.tallybook.core.data.sync.choice.WholeCopyChoice
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope
import org.koin.dsl.module

private val syncLifecycleQualifier = named("SyncLifecycle")

/**
 * The seams a debug build replaces (see [syncDebugModule]); a release build keeps these, which do
 * nothing and change no threshold.
 */
internal val syncHooksModule = module {
  single<SyncCheckpoints> { SyncCheckpoints.None }
  single<CompactionTuning> { CompactionTuning.Default }
}

/**
 * The publish cycle and its coordinator, bound to the open dataset. Only a Google dataset opened
 * `Linked` has a coordinator: the lifecycle listener of a guest or signed-out session does nothing,
 * and nothing here resolves for it (resolving builds, so every consumer checks the access first).
 * Bindings that need the Drive remote or Google client exist where the platform has them. The
 * verified tokens are app-level (see `datasetModule`): the association needs them while no Google
 * session is open.
 */
val syncScopeModule = module {
  scope(datasetScopeQualifier) {
    scoped {
      UploadVerifier(
          remote = get(),
          stateStore = get(),
          telemetry = get(),
          checkpoints = get(),
          clock = get(),
      )
    }
    scoped { OwnerDrive(owner = googleOwner(get()), tokens = get(), remote = get()) }
    scoped {
      val session = get<SyncSession>()
      CycleContext(
          stateStore = get(),
          telemetry = get(),
          checkpoints = get(),
          clock = get(),
          sessionIsCurrent = session::isCurrent,
      )
    }
    scoped {
      PublicationPreparer(
          owner = googleOwner(get()),
          localStore = get(),
          stateStore = get(),
          codec = get(),
          node = get<InstallationIdRepository>()::nodeId,
          clock = get(),
      )
    }
    scoped<ConvergenceCheck> { get<DatasetConvergenceTrigger>() }
    scoped { ListingInspector(drive = get(), context = get(), convergence = get()) }
    scoped { SyncFileFetcher(drive = get(), codec = get()) }
    scoped {
      SyncApplier(
          fetcher = get(),
          localStore = get(),
          stateStore = get(),
          clock = get(),
          checkpoints = get(),
          telemetry = get(),
          failures = get(),
          repairs = SyncRepairs::run,
      )
    }
    scoped { CycleApply(drive = get(), applier = get(), inspector = get(), context = get()) }
    scoped { CycleChecks(drive = get(), clockGuard = get(), verifier = get(), context = get()) }
    scoped { CyclePublisher(drive = get(), preparer = get(), verifier = get(), context = get()) }
    scoped { CycleMaintenance(drive = get(), inspector = get(), context = get(), tuning = get()) }
    scoped {
      SyncCompactor(
          drive = get(),
          inspector = get(),
          fold =
              CompactionFold(
                  drive = get(),
                  codec = get(),
                  localStore = get(),
                  context = get(),
                  tuning = get(),
              ),
          upload = CompactionUpload(preparer = get(), publisher = get(), context = get()),
          context = get(),
      )
    }
    scoped {
      // The compactor is built over the context, so the context learns of it afterwards.
      get<CycleContext>().compaction = get<SyncCompactor>()
      SyncCycle(
          checks = get(),
          inspector = get(),
          apply = get(),
          publisher = get(),
          maintenance = get(),
          context = get(),
      )
    }
    scoped {
      val controller = get<ActiveDatasetController>()
      val scope = this
      SyncSession(
          jobs = get(sessionJobsQualifier),
          subject = googleOwner(get()).subject,
          gate = get(),
          openEpoch = { controller.openEpoch(scope) },
      )
    }
    scoped {
      SyncCoordinator(
          cycle = get(),
          stateStore = get(),
          sources =
              SyncSources(
                  connectivity = get<NetworkMonitor>().available,
                  changes = get<SyncStateStore>().changes(),
              ),
          session = get(),
          clock = get(),
          reporting = SyncReporting(telemetry = get(), failures = get()),
          guestErase = get(),
      )
    }
    scoped<CycleControl> { get<SyncCoordinator>() }
    scoped { wholeCopyChoice(this) }
    scoped<SessionLifecycleListener>(syncLifecycleQualifier) {
      if (syncsToDrive()) get<SyncCoordinator>() else SessionLifecycleListener.None
    }
  }
}

/** Whether this dataset scope has a sync coordinator; asking never builds one. */
internal fun Scope.syncsToDrive(): Boolean =
    get<Dataset>() is Dataset.Google && get<DatasetAccess>() == DatasetAccess.Linked

private fun googleOwner(dataset: Dataset): Dataset.Google =
    checkNotNull(dataset as? Dataset.Google) { "Only a Google dataset syncs" }

private fun wholeCopyChoice(scope: Scope): WholeCopyChoice =
    with(scope) {
      val io = get<CoroutineDispatcher>(named(DispatcherQualifier.IO))
      val accountLinks = get<AccountLinkRepository>()
      WholeCopyChoice(
          // Display only; a signed-out dataset has no linked account to name.
          email = {
            ((accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google)
                ?.account
                ?.email
                .orEmpty()
          },
          reader =
              DriveCopyReader(get<OwnerDrive>(), get<SyncFileFetcher>(), get<ListingInspector>()),
          stateStore = get(),
          localStore = get(),
          protector =
              CopyProtector(
                  owner = googleOwner(get()),
                  codec = SyncCodec(),
                  store = get<ProtectedCopyStore>(),
                  installation = get<InstallationIdRepository>(),
                  clock = get(),
                  dispatcher = io,
                  failures = get(),
              ),
          host =
              SessionChoiceHost(
                  transitions = get<DatasetTransitions>(),
                  datasets = get<ActiveDatasetController>(),
                  control = get<CycleControl>(),
                  session = get<SyncSession>(),
              ),
          changeClock = get(),
          storedMax = { get<TallybookDatabase>().maxStoredChangeStamp(io) },
          reseed = get<LocalDataBootstrapper>()::initialize,
          clock = get(),
          failures = get(),
      )
    }

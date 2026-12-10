package com.kurobello.tallybook.di

import com.kurobello.tallybook.AppDisplayViewModel
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.dataset.GuestErasure
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import com.kurobello.tallybook.feature.association.viewmodel.DatasetAssociationGateway
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasedElsewhereNoticeViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.SessionErasureGateway
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseViewModel
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.SessionBackupsMissingGateway
import com.kurobello.tallybook.feature.sync.viewmodel.SessionWholeCopyChoiceGateway
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

internal val viewModelModule = module {
  viewModel {
    AppStartupViewModel(
        datasets = get(),
        accountLinks = get(),
        signOutPending = get<RetainedDatasetRepository>().signOutPending,
    )
  }
  viewModel { GuestEraseViewModel(erase = get<GuestErasure>()::erase) }
  viewModel { ErasedElsewhereNoticeViewModel(retained = get()) }
  viewModel { parameters ->
    OnboardingViewModel(
        entry = parameters.get(),
        accountLinks = get(),
        retained = get(),
        online = get<NetworkMonitor>().available,
    )
  }
  viewModel {
    AssociationViewModel(
        gateway = DatasetAssociationGateway(transitions = get(), association = get()),
        foreground = get(),
        storeLink = get(),
    )
  }
  viewModel {
    BackupsMissingViewModel(
        gateway =
            SessionBackupsMissingGateway(
                datasets = get(),
                transitions = get(),
                erasure = get(),
            ),
        foreground = get(),
    )
  }
  viewModel {
    ErasureViewModel(
        gateway =
            SessionErasureGateway(
                erasure = get(),
                reauthentication = get(),
                resumer = get(),
                network = get(),
            )
    )
  }
  viewModel {
    WholeCopyChoiceViewModel(
        gateway = SessionWholeCopyChoiceGateway(datasets = get(), transitions = get()),
        foreground = get(),
    )
  }
  viewModel { AppDisplayViewModel(preferencesRepository = get()) }
}

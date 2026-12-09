package com.kurobello.tallybook.di

import com.kurobello.tallybook.AppDisplayViewModel
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import com.kurobello.tallybook.feature.association.viewmodel.DatasetAssociationGateway
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.SessionBackupsMissingGateway
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

internal val viewModelModule = module {
  viewModel { AppStartupViewModel(datasets = get(), accountLinks = get()) }
  viewModel { parameters -> OnboardingViewModel(entry = parameters.get(), accountLinks = get()) }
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
  viewModel { AppDisplayViewModel(preferencesRepository = get()) }
}

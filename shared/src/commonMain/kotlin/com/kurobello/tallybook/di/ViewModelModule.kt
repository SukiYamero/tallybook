package com.kurobello.tallybook.di

import com.kurobello.tallybook.AppDisplayViewModel
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

internal val viewModelModule = module {
  viewModel { AppStartupViewModel(datasets = get(), accountLinks = get()) }
  viewModel { parameters -> OnboardingViewModel(entry = parameters.get(), accountLinks = get()) }
  viewModel {
    AppDisplayViewModel(
        preferencesRepository = get(),
        categoriaRepository = inject(),
        categorySeedProvider = get(),
    )
  }
}

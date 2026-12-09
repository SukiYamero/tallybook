package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.AccountLinkRepositoryImpl
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

/** Binds the platform `GoogleAccessClient` and `DriveAccessVerifier`. */
internal expect val googleAccessModule: Module

val accountLinkModule = module {
  includes(googleAccessModule)
  single<AccountLinkRepository> {
    AccountLinkRepositoryImpl(
        deviceDataStore = get(named(PreferencesFile.DEVICE)),
        client = get(),
        verifier = get(),
        retainedDatasets = get(),
        failures = get(),
    )
  }
}

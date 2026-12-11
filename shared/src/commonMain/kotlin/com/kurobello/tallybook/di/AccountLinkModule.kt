package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.AccountLinkRepositoryImpl
import com.kurobello.tallybook.core.data.auth.OwnerReauthentication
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
        failures = get(),
    )
  }
  factory { OwnerReauthentication(client = get(), verifier = get()) }
}

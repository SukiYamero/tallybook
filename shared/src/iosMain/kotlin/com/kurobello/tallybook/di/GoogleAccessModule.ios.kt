package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import org.koin.core.module.Module
import org.koin.dsl.module

// Google access on iOS is a later increment; an unavailable client keeps the app guest-only.
internal actual val googleAccessModule: Module = module {
  single<GoogleAccessClient> { GoogleAccessClient.Unsupported }
  single<DriveAccessVerifier> {
    DriveAccessVerifier { _, _ -> GoogleAccessResult.Failure(GoogleAccessError.Unavailable) }
  }
}

package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.auth.AndroidGoogleAccessClient
import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.network.google.DriveSyncRemote
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.GoogleDriveAccessVerifier
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.android.Android
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

/** The OAuth web client ID is public build configuration; blank reports a missing setup. */
data class GoogleAccessConfig(val webClientId: String)

internal actual val googleAccessModule: Module = module {
  single<GoogleAccessClient> {
    AndroidGoogleAccessClient(
        context = androidContext(),
        webClientId = getOrNull<GoogleAccessConfig>()?.webClientId.orEmpty(),
        mainDispatcher = get(named(DispatcherQualifier.MAIN)),
        network = get(),
    )
  }
  single<DriveAccessVerifier> {
    GoogleDriveAccessVerifier(createGoogleHttpClient(Android.create()))
  }
  single { GoogleApiTransport(createGoogleHttpClient(Android.create())) }
  single<SyncRemote> {
    DriveSyncRemote(createGoogleHttpClient(Android.create()), SYNC_FILE_FORMAT_VERSION)
  }
}

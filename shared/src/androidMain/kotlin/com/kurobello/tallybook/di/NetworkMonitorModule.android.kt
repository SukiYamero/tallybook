package com.kurobello.tallybook.di

import android.net.ConnectivityManager
import com.kurobello.tallybook.core.data.platform.AndroidNetworkMonitor
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module

internal actual val networkMonitorModule: Module = module {
  single<NetworkMonitor> {
    AndroidNetworkMonitor(
        checkNotNull(androidContext().getSystemService(ConnectivityManager::class.java))
    )
  }
}

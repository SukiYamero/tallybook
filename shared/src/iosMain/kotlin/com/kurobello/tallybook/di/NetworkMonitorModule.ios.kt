package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.platform.IosNetworkMonitor
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import org.koin.core.module.Module
import org.koin.dsl.module

internal actual val networkMonitorModule: Module = module {
  single<NetworkMonitor> { IosNetworkMonitor() }
}

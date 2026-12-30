package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.export.DeviceDecimalSeparatorProvider
import com.kurobello.tallybook.core.data.export.IosDeviceDecimalSeparatorProvider
import com.kurobello.tallybook.core.data.export.IosLocalArtifacts
import com.kurobello.tallybook.core.data.export.IosMovimientoExporter
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.export.MovimientoExporter
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

internal actual val exportModule: Module = module {
  single<DeviceDecimalSeparatorProvider> { IosDeviceDecimalSeparatorProvider() }
  single<MovimientoExporter> {
    IosMovimientoExporter(
        ioDispatcher = get(named(DispatcherQualifier.IO)),
        mainDispatcher = get(named(DispatcherQualifier.MAIN)),
        failures = get(),
    )
  }
  single<LocalArtifacts> {
    IosLocalArtifacts(ioDispatcher = get(named(DispatcherQualifier.IO)), failures = get())
  }
}

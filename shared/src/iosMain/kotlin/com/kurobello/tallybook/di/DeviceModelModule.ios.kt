package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.platform.DeviceModel
import com.kurobello.tallybook.core.data.platform.IosDeviceModel
import org.koin.core.module.Module
import org.koin.dsl.module

internal actual val deviceModelModule: Module = module { single<DeviceModel> { IosDeviceModel() } }

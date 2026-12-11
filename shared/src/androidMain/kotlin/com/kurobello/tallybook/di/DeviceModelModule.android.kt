package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.platform.AndroidDeviceModel
import com.kurobello.tallybook.core.data.platform.DeviceModel
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module

internal actual val deviceModelModule: Module = module {
  single<DeviceModel> { AndroidDeviceModel(androidContext().contentResolver) }
}

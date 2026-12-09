package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.StoreLink
import org.koin.core.module.Module
import org.koin.dsl.module
import platform.Foundation.NSBundle

actual val appInfoModule: Module = module {
  single<AppInfo> {
    AppInfo {
      NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: ""
    }
  }
  single<StoreLink> {
    object : StoreLink {
      override fun detailsUri(): String? = null
    }
  }
}

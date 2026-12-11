package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.StoreLink
import org.koin.core.module.Module
import org.koin.dsl.module
import platform.Foundation.NSBundle

actual val appInfoModule: Module = module {
  single<AppInfo> {
    object : AppInfo {
      override fun versionName(): String = bundleString("CFBundleShortVersionString")

      override fun buildId(): String = "${versionName()}+${bundleString("CFBundleVersion")}"
    }
  }
  single<StoreLink> {
    object : StoreLink {
      override fun detailsUri(): String? = null
    }
  }
}

private fun bundleString(key: String): String =
    NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String ?: ""

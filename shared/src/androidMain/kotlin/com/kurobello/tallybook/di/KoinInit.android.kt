package com.kurobello.tallybook.di

import android.content.Context
import com.kurobello.tallybook.core.reporting.ErrorReportingConfig
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

fun initKoinAndroid(
    context: Context,
    config: ErrorReportingConfig,
    googleAccess: GoogleAccessConfig,
    developmentToolsEnabled: Boolean = false,
) {
  initKoin(developmentToolsEnabled) {
    androidContext(context)
    modules(
        module {
          single { config }
          single { googleAccess }
        }
    )
  }
}

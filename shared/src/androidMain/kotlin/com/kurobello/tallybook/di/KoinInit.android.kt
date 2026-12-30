package com.kurobello.tallybook.di

import android.content.Context
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.followProcess
import com.kurobello.tallybook.core.reporting.ErrorReportingConfig
import com.kurobello.tallybook.core.ui.devtools.DevelopmentTools
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import org.koin.mp.KoinPlatform

fun initKoinAndroid(
    context: Context,
    config: ErrorReportingConfig,
    googleAccess: GoogleAccessConfig,
    developmentTools: DevelopmentTools? = null,
) {
  initKoin(developmentTools) {
    androidContext(context)
    modules(
        module {
          single { config }
          single { googleAccess }
        }
    )
  }
  KoinPlatform.getKoin().get<AppForeground>().followProcess()
}

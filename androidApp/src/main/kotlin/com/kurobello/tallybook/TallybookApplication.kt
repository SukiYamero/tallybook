package com.kurobello.tallybook

import android.app.Application
import com.kurobello.tallybook.core.reporting.ErrorReportingConfig
import com.kurobello.tallybook.di.GoogleAccessConfig
import com.kurobello.tallybook.di.initKoinAndroid

class TallybookApplication : Application() {

  override fun onCreate() {
    super.onCreate()
    initKoinAndroid(
        this,
        ErrorReportingConfig(
            dsn = BuildConfig.SENTRY_DSN,
            environment = BuildConfig.SENTRY_ENVIRONMENT,
            enabled = BuildConfig.SENTRY_ENABLED,
            release =
                "${BuildConfig.APPLICATION_ID}@${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}",
        ),
        GoogleAccessConfig(webClientId = BuildConfig.GOOGLE_WEB_CLIENT_ID),
        developmentToolsEnabled = BuildConfig.DEBUG,
    )
  }
}

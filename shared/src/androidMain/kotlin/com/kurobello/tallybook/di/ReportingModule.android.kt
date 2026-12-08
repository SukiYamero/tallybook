package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.reporting.ErrorReportSink
import com.kurobello.tallybook.core.reporting.ErrorReportingConfig
import com.kurobello.tallybook.core.reporting.SentryErrorReportSink
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

/** Without a registered [ErrorReportingConfig] (tests, previews) reporting stays off. */
actual val errorReportSinkModule: Module = module {
  single<ErrorReportSink> {
    val config = getOrNull<ErrorReportingConfig>()
    if (config != null && config.enabled && config.dsn.isNotBlank()) {
      SentryErrorReportSink(config, ioDispatcher = get(named(DispatcherQualifier.IO)))
    } else {
      ErrorReportSink.None
    }
  }
}

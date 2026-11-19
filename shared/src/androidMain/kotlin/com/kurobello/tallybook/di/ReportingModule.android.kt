package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.reporting.ErrorReportSink
import org.koin.core.module.Module
import org.koin.dsl.module

actual val errorReportSinkModule: Module = module {
  single<ErrorReportSink> { ErrorReportSink.None }
}

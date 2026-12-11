package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.reporting.ErrorReporting
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module

expect val errorReportSinkModule: Module

/** Qualifier of the process-lifetime scope for work that must outlive any screen. */
enum class ScopeQualifier {
  APPLICATION
}

val reportingModule = module {
  includes(errorReportSinkModule)
  single(named(ScopeQualifier.APPLICATION)) {
    CoroutineScope(SupervisorJob() + get<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)))
  }
  single {
    ErrorReporting(
        sink = get(),
        preferences = get(),
        scope = get(named(ScopeQualifier.APPLICATION)),
    )
  }
  single<DataFailureReporter> { get<ErrorReporting>() }
  single<SyncTelemetry> { get<ErrorReporting>() }
}

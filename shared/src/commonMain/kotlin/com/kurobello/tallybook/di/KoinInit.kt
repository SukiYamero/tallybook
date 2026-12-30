package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.ui.devtools.DevelopmentTools
import org.koin.core.KoinApplication
import org.koin.core.context.startKoin
import org.koin.core.module.Module
import org.koin.mp.KoinPlatform

// GlobalContext itself is declared per-platform in Koin, not in commonMain — KoinPlatform is the
// multiplatform-safe accessor for the default context.
internal fun initKoin(
    developmentTools: DevelopmentTools? = null,
    appDeclaration: KoinApplication.() -> Unit = {},
) {
  if (KoinPlatform.getKoinOrNull() != null) return
  startKoin {
    appDeclaration()
    modules(appModulesFor(developmentTools))
  }
}

internal fun appModulesFor(developmentTools: DevelopmentTools?): List<Module> =
    appModules + developmentTools?.koinModules.orEmpty()

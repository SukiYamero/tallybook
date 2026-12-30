package com.kurobello.tallybook.core.ui.devtools

import androidx.compose.runtime.Composable
import org.koin.core.module.Module

internal const val SYNC_TOOLS_TITLE = "Sync tools"

/** Opaque to the platform entries, which only choose whether a build carries the tools. */
abstract class DevelopmentTools internal constructor() {
  internal abstract val koinModules: List<Module>

  @Composable internal abstract fun Catalog()

  @Composable internal abstract fun SyncTools()
}

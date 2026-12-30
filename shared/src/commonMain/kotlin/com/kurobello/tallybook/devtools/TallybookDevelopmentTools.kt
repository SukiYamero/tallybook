package com.kurobello.tallybook.devtools

import androidx.compose.runtime.Composable
import com.kurobello.tallybook.core.ui.catalog.UiCatalogRoute
import com.kurobello.tallybook.core.ui.devtools.DevelopmentTools
import com.kurobello.tallybook.di.syncDebugModule
import com.kurobello.tallybook.feature.synctools.ui.SyncToolsRoute
import org.koin.core.module.Module

/**
 * The only link from production sources to the development tools: an Android release build never
 * names it, so shrinking drops everything behind it.
 */
object TallybookDevelopmentTools : DevelopmentTools() {
  override val koinModules: List<Module> = listOf(syncDebugModule)

  @Composable override fun Catalog() = UiCatalogRoute()

  @Composable override fun SyncTools() = SyncToolsRoute()
}

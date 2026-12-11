package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.AppInfo
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.dataset.DatasetConvergence
import com.kurobello.tallybook.core.data.dataset.DatasetConvergenceTrigger
import com.kurobello.tallybook.core.data.dataset.DeviceUpdateRequiredLedger
import com.kurobello.tallybook.core.data.dataset.TargetFiles
import com.kurobello.tallybook.core.data.dataset.UpdateRequiredLedger
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import org.koin.dsl.module

class UpdateRequiredBindingsTest {
  @Test
  fun `the graph resolves the stuck-join ledger as the device one`() = withApplication { koin ->
    assertIs<DeviceUpdateRequiredLedger>(koin.get<UpdateRequiredLedger>())
  }

  @Test
  fun `the convergence trigger hears the listings of the cycles`() = withApplication { koin ->
    val winner = checkNotNull(DatasetId.parse("0a0a0a0a-0a0a"))
    val convergence = koin.get<DatasetConvergence>()
    convergence.newerApp.hold(winner, TargetFiles(setOf("base-1"), setOf("base-1")))
    assertEquals(winner, convergence.newerApp.winner())

    koin.get<DatasetConvergenceTrigger>().listed(emptyList())

    assertNull(convergence.newerApp.winner())
  }

  private fun withApplication(block: (org.koin.core.Koin) -> Unit) {
    val directory = createTempDirectory("tallybook-update-required-bindings-")
    val application =
        datasetApplication(
            directory,
            overrides = listOf(module { single<AppInfo> { AppInfo { "1.0.0" } } }),
        )
    try {
      block(application.koin)
    } finally {
      application.koin.get<PreferencesDataStoreFactory>().close()
      application.close()
      directory.toFile().deleteRecursively()
    }
  }
}

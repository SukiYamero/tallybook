package com.kurobello.tallybook.core.ui.resources

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncStringsHostTest {

  // Compose resources fall back to the default locale, so a missing key would still resolve.
  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeys() {
    val defaultKeys = resourceKeys("values")
    assertTrue("sync_backups_missing_erase_confirm_action" in defaultKeys)
    LOCALE_FOLDERS.forEach { folder -> assertEquals(defaultKeys, resourceKeys(folder), folder) }
  }

  @Test
  fun theD3EraseRefusalStringsExistInNoLocale() {
    (listOf("values") + LOCALE_FOLDERS).forEach { folder ->
      val keys = resourceKeys(folder)
      assertTrue("sync_backups_missing_erase_refused" !in keys, folder)
      assertTrue("sync_backups_missing_erase_unchecked" !in keys, folder)
    }
  }

  private fun resourceKeys(folder: String): Set<String> =
      RESOURCE_NAME.findAll(File(RESOURCES_DIR, "$folder/sync_strings.xml").readText())
          .map { it.groupValues[1] }
          .toSet()

  private companion object {
    const val RESOURCES_DIR = "src/commonMain/composeResources"
    val LOCALE_FOLDERS = listOf("values-en", "values-es-rAR", "values-pt-rBR")
    val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")
  }
}

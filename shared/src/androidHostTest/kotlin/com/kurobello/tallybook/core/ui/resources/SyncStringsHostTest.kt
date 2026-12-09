package com.kurobello.tallybook.core.ui.resources

import com.kurobello.tallybook.core.data.dataset.LocalEraseRefusal
import com.kurobello.tallybook.feature.sync.ui.eraseRefusalCopy
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.sync_backups_missing_erase_refused
import tallybook.shared.generated.resources.sync_backups_missing_erase_unchecked

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncStringsHostTest {

  // Compose resources fall back to the default locale, so a missing key would still resolve.
  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeys() {
    val defaultKeys = resourceKeys("values")
    assertTrue("sync_backups_missing_erase_unchecked" in defaultKeys)
    LOCALE_FOLDERS.forEach { folder -> assertEquals(defaultKeys, resourceKeys(folder), folder) }
  }

  @Test
  fun everyRefusalHasItsOwnCopy() {
    assertEquals(LocalEraseRefusal.entries.toSet(), eraseRefusalCopy.keys)
    assertEquals(LocalEraseRefusal.entries.size, eraseRefusalCopy.values.toSet().size)
  }

  @Test
  fun theUncheckedRefusalReadsDifferentlyFromTheDivergedOneInEveryLocale() = runBlocking {
    val original = Locale.getDefault()
    try {
      LOCALE_TAGS.forEach { tag ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        val refused = getString(Res.string.sync_backups_missing_erase_refused)
        val unchecked = getString(Res.string.sync_backups_missing_erase_unchecked)
        assertTrue(unchecked.isNotBlank(), tag)
        assertNotEquals(refused, unchecked, tag)
      }
    } finally {
      Locale.setDefault(original)
    }
  }

  private fun resourceKeys(folder: String): Set<String> =
      RESOURCE_NAME.findAll(File(RESOURCES_DIR, "$folder/sync_strings.xml").readText())
          .map { it.groupValues[1] }
          .toSet()

  private companion object {
    const val RESOURCES_DIR = "src/commonMain/composeResources"
    val LOCALE_FOLDERS = listOf("values-en", "values-es-rAR", "values-pt-rBR")
    val LOCALE_TAGS = listOf("es", "en", "es-AR", "pt-BR")
    val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")
  }
}

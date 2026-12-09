package com.kurobello.tallybook.core.ui.resources

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssociationStringsHostTest {

  // Compose resources fall back to the default locale, so a missing key would still resolve.
  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeys() {
    val defaultKeys = resourceKeys("values")
    LOCALE_FOLDERS.forEach { folder -> assertEquals(defaultKeys, resourceKeys(folder), folder) }
  }

  @Test
  fun theJoinSheetHasItsCopyInEveryLocaleAndTheOldPlaceholderIsGone() {
    (listOf("values") + LOCALE_FOLDERS).forEach { folder ->
      val keys = resourceKeys(folder)
      JOIN_KEYS.forEach { key -> assertTrue(key in keys, "$folder $key") }
      assertFalse(keys.any { it.startsWith("association_backups_found") }, folder)
    }
  }

  @Test
  fun theJoinBodyCarriesTheEmailPlaceholderInEveryLocale() {
    (listOf("values") + LOCALE_FOLDERS).forEach { folder ->
      val text = File(RESOURCES_DIR, "$folder/association_strings.xml").readText()
      val body = Regex("""name="association_join_body">([^<]*)<""").find(text)
      assertTrue(body != null && "%1\$s" in body.groupValues[1], folder)
    }
  }

  private fun resourceKeys(folder: String): Set<String> =
      RESOURCE_NAME.findAll(File(RESOURCES_DIR, "$folder/association_strings.xml").readText())
          .map { it.groupValues[1] }
          .toSet()

  private companion object {
    const val RESOURCES_DIR = "src/commonMain/composeResources"
    val LOCALE_FOLDERS = listOf("values-en", "values-es-rAR", "values-pt-rBR")
    val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")
    val JOIN_KEYS =
        listOf(
            "association_join_title",
            "association_join_body",
            "association_join_confirm",
            "association_update_required_title",
            "association_update_required_body",
            "association_unreadable_title",
            "association_unreadable_body",
        )
  }
}

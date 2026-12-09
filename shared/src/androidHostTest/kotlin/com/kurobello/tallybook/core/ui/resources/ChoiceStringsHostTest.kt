package com.kurobello.tallybook.core.ui.resources

import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.choice_confirm_body
import tallybook.shared.generated.resources.choice_keep
import tallybook.shared.generated.resources.choice_use_drive

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChoiceStringsHostTest {

  // Compose resources fall back to the default locale, so a missing key would still resolve.
  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeys() {
    val defaultKeys = resourceKeys("values")
    assertTrue(defaultKeys.isNotEmpty())
    LOCALE_FOLDERS.forEach { folder -> assertEquals(defaultKeys, resourceKeys(folder), folder) }
  }

  // The honest note is two facts, and each must survive translation: the previous copy stays
  // inside the app, and the person cannot open or recover it.
  @Test
  fun theConfirmationKeepsBothFactsInEveryLocale() = runBlocking {
    val original = Locale.getDefault()
    try {
      CONFIRMATION_FACTS.forEach { (tag, facts) ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        val body = getString(Res.string.choice_confirm_body)
        facts.forEach { fact -> assertTrue(fact in body, "$tag is missing \"$fact\": $body") }
      }
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun theTwoActionsReadDifferentlyInEveryLocale() = runBlocking {
    val original = Locale.getDefault()
    try {
      CONFIRMATION_FACTS.keys.forEach { tag ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        val keep = getString(Res.string.choice_keep)
        val useDrive = getString(Res.string.choice_use_drive)
        assertTrue(keep.isNotBlank() && useDrive.isNotBlank() && keep != useDrive, tag)
      }
    } finally {
      Locale.setDefault(original)
    }
  }

  private fun resourceKeys(folder: String): Set<String> =
      RESOURCE_NAME.findAll(File(RESOURCES_DIR, "$folder/choice_strings.xml").readText())
          .map { it.groupValues[1] }
          .toSet()

  private companion object {
    const val RESOURCES_DIR = "src/commonMain/composeResources"
    val LOCALE_FOLDERS = listOf("values-en", "values-es-rAR", "values-pt-rBR")
    val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")
    val CONFIRMATION_FACTS: Map<String, List<String>> =
        mapOf(
            "es-CO" to
                listOf("reemplazarán", "dentro de la app", "no podrás abrirla ni recuperarla"),
            "es-AR" to
                listOf("reemplazarán", "dentro de la app", "no vas a poder abrirla ni recuperarla"),
            "en-US" to listOf("replaced", "inside the app", "won’t be able to open or recover it"),
            "pt-BR" to
                listOf("substituídos", "dentro do app", "não poderá abri-la nem recuperá-la"),
        )
  }
}

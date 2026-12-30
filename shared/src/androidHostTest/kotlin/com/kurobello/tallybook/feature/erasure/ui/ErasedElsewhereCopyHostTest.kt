package com.kurobello.tallybook.feature.erasure.ui

import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erase_completed_body
import tallybook.shared.generated.resources.erased_elsewhere_body
import tallybook.shared.generated.resources.erased_elsewhere_body_unnamed
import tallybook.shared.generated.resources.erased_elsewhere_ok
import tallybook.shared.generated.resources.erased_elsewhere_title

private val LOCALES = listOf("es-CO", "es-AR", "en-US", "pt-BR")
private val FOLDERS = listOf("values", "values-en", "values-es-rAR", "values-pt-rBR")
private val PLAIN_KEYS: List<StringResource> =
    listOf(
        Res.string.erased_elsewhere_title,
        Res.string.erased_elsewhere_body_unnamed,
        Res.string.erased_elsewhere_ok,
        Res.string.erase_completed_body,
    )
private val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ErasedElsewhereCopyHostTest {
  private fun inEveryLocale(block: suspend (tag: String) -> Unit) = runBlocking {
    val original = Locale.getDefault()
    try {
      LOCALES.forEach { tag ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        block(tag)
      }
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun everyKeyResolvesInEveryLocale() = inEveryLocale { tag ->
    PLAIN_KEYS.forEach { assertTrue(getString(it).isNotBlank(), "$tag ${it.key}") }
    assertTrue(getString(Res.string.erased_elsewhere_body, "X").isNotBlank(), tag)
  }

  @Test
  fun theBodyCarriesTheDeviceNameAndTheUnnamedOneDoesNot() = inEveryLocale { tag ->
    assertTrue("Pixel 8" in getString(Res.string.erased_elsewhere_body, "Pixel 8"), tag)
    assertFalse("%" in getString(Res.string.erased_elsewhere_body_unnamed), tag)
  }

  @Test
  fun theApprovedSpanishCopyIsExact() = runBlocking {
    val original = Locale.getDefault()
    try {
      listOf("es-CO", "es-AR").forEach { tag ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        assertEquals("Tus datos fueron borrados", getString(Res.string.erased_elsewhere_title))
        assertEquals(
            "Se borraron desde tu otro dispositivo (Pixel 8).",
            getString(Res.string.erased_elsewhere_body, "Pixel 8"),
        )
        assertEquals(
            "Se borraron desde otro de tus dispositivos.",
            getString(Res.string.erased_elsewhere_body_unnamed),
        )
        assertEquals("Entendido", getString(Res.string.erased_elsewhere_ok))
        assertEquals(
            "Terminamos de borrar tus datos de este teléfono y de tu Google Drive.",
            getString(Res.string.erase_completed_body),
        )
      }
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeys() {
    val defaults = keysOf("values")
    FOLDERS.forEach { assertEquals(defaults, keysOf(it), it) }
  }

  private fun keysOf(folder: String): Set<String> =
      RESOURCE_NAME.findAll(
              File("src/commonMain/composeResources/$folder/erased_elsewhere_strings.xml")
                  .readText()
          )
          .map { it.groupValues[1] }
          .toSet()
}

package com.kurobello.tallybook.core.ui.resources

import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.feature.profile.ui.nameResource
import java.util.Locale
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.profile_error_reports
import tallybook.shared.generated.resources.profile_export_body
import tallybook.shared.generated.resources.profile_local_body
import tallybook.shared.generated.resources.profile_theme_dark

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProfileResourcesHostTest {
  @Test
  fun everyCurrencyHasADistinctLocalizedNameInEverySupportedLocale() = runBlocking {
    val original = Locale.getDefault()
    try {
      val dollar =
          mapOf(
              "es-CO" to "Dólar estadounidense",
              "es-AR" to "Dólar estadounidense",
              "en-US" to "US dollar",
              "pt-BR" to "Dólar americano",
          )
      dollar.forEach { (locale, expected) ->
        Locale.setDefault(Locale.forLanguageTag(locale))
        val names = Moneda.entries.map { getString(it.nameResource()) }
        assertEquals(Moneda.entries.size, names.toSet().size, locale)
        assertEquals(expected, getString(Moneda.USD.nameResource()), locale)
      }
      Locale.setDefault(Locale.forLanguageTag("es-AR"))
      assertEquals(
          "Obtené una copia de tus movimientos para abrirla en una hoja de cálculo.",
          getString(Res.string.profile_export_body),
      )
      Locale.setDefault(Locale.forLanguageTag("pt-BR"))
      assertEquals("Escuro", getString(Res.string.profile_theme_dark))
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun errorReportsCopyAndLocalCardBodyExistInEverySupportedLocale() = runBlocking {
    val original = Locale.getDefault()
    try {
      val expected =
          mapOf(
              "es-CO" to
                  ("Tus movimientos se guardan en este dispositivo." to
                      "Enviar reportes de errores"),
              "es-AR" to
                  ("Tus movimientos se guardan en este dispositivo." to
                      "Enviar reportes de errores"),
              "en-US" to ("Your movements are stored on this device." to "Send error reports"),
              "pt-BR" to
                  ("Suas movimentações ficam salvas neste dispositivo." to
                      "Enviar relatórios de erros"),
          )
      expected.forEach { (locale, copy) ->
        Locale.setDefault(Locale.forLanguageTag(locale))
        assertEquals(copy.first, getString(Res.string.profile_local_body), locale)
        assertEquals(copy.second, getString(Res.string.profile_error_reports), locale)
      }
    } finally {
      Locale.setDefault(original)
    }
  }
}

package com.kurobello.tallybook.core.ui.resources

import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.dataset_failed_converge_title
import tallybook.shared.generated.resources.dataset_failed_join_title
import tallybook.shared.generated.resources.dataset_failed_whole_copy_title
import tallybook.shared.generated.resources.dataset_working_converge
import tallybook.shared.generated.resources.dataset_working_join
import tallybook.shared.generated.resources.dataset_working_whole_copy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransitionResourcesHostTest {
  private val joinCopy: List<StringResource> =
      listOf(
          Res.string.dataset_working_join,
          Res.string.dataset_failed_join_title,
          Res.string.dataset_working_converge,
          Res.string.dataset_failed_converge_title,
          Res.string.dataset_working_whole_copy,
          Res.string.dataset_failed_whole_copy_title,
      )

  @Test
  fun everyNewTransitionMessageExistsInEveryLocaleAndEachLanguageReadsDifferently() = runBlocking {
    val original = Locale.getDefault()
    try {
      val byLocale =
          listOf("es-CO", "es-AR", "en-US", "pt-BR").associateWith { tag ->
            Locale.setDefault(Locale.forLanguageTag(tag))
            joinCopy.map { getString(it) }
          }
      byLocale.forEach { (tag, messages) ->
        messages.forEach { assertTrue(it.isNotBlank(), tag) }
        assertEquals(joinCopy.size, messages.toSet().size, tag)
      }
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("en-US"))
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("pt-BR"))
      assertEquals(
          "Uniendo tu teléfono con tu cuenta. Lo que registraste sigue guardado en este teléfono.",
          byLocale.getValue("es-AR").first(),
      )
    } finally {
      Locale.setDefault(original)
    }
  }
}

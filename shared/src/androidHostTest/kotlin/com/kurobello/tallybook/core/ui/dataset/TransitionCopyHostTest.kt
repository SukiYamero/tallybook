package com.kurobello.tallybook.core.ui.dataset

import com.kurobello.tallybook.core.data.dataset.TransitionKind
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// The guest erase draws its own progress and failure in its dialog; the reaction to an erase made
// elsewhere draws no progress and reports a failure through a snackbar.
private val OWN_PROGRESS = setOf(TransitionKind.EraseGuest, TransitionKind.ErasedElsewhere)
// The Google erase draws its progress but reports a failure through a snackbar, never a screen.
private val NO_FAILURE_SCREEN = setOf(TransitionKind.EraseGoogleAccount)
private val LOADING_ONLY = setOf(TransitionKind.Startup, TransitionKind.AssociationInspect)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TransitionCopyHostTest {
  @Test
  fun everyTransitionKindResolvesItsCopyInEveryLocale() = runBlocking {
    val original = Locale.getDefault()
    try {
      listOf("es-CO", "es-AR", "en-US", "pt-BR").forEach { tag ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        TransitionKind.entries.forEach { kind ->
          if (kind in OWN_PROGRESS) {
            assertNull(failedTitle(kind), "$tag $kind")
            assertNull(failedBody(kind), "$tag $kind")
            assertNull(workingMessage(kind), "$tag $kind")
            return@forEach
          }
          if (kind in NO_FAILURE_SCREEN) {
            assertNull(failedTitle(kind), "$tag $kind")
            assertNull(failedBody(kind), "$tag $kind")
          } else {
            assertTrue(getString(checkNotNull(failedTitle(kind))).isNotBlank(), "$tag $kind title")
            assertTrue(getString(checkNotNull(failedBody(kind))).isNotBlank(), "$tag $kind body")
          }
          val working = workingMessage(kind)
          if (kind in LOADING_ONLY) {
            assertNull(working, "$tag $kind")
          } else {
            assertTrue(getString(checkNotNull(working) { "$tag $kind" }).isNotBlank(), "$tag $kind")
          }
        }
      }
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun theErasureKindsReadDifferentlyInEachLanguage() = runBlocking {
    val original = Locale.getDefault()
    try {
      val byLocale =
          listOf("es-CO", "es-AR", "en-US", "pt-BR").associateWith { tag ->
            Locale.setDefault(Locale.forLanguageTag(tag))
            listOf(TransitionKind.EraseGoogleAccount).flatMap {
              listOfNotNull(workingMessage(it), failedTitle(it), failedBody(it)).map { copy ->
                getString(copy)
              }
            }
          }
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("en-US"))
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("pt-BR"))
      assertEquals(
          "Estamos borrando tus datos de este teléfono y de tu Google Drive.",
          byLocale.getValue("es-AR").last(),
      )
    } finally {
      Locale.setDefault(original)
    }
  }
}

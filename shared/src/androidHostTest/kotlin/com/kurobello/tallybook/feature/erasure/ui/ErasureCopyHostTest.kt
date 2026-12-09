package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureEffect
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureProblem
import com.kurobello.tallybook.feature.erasure.viewmodel.blocked
import com.kurobello.tallybook.feature.erasure.viewmodel.effect
import com.kurobello.tallybook.feature.erasure.viewmodel.toProblem
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erased_elsewhere_failed
import tallybook.shared.generated.resources.erasure_confirm_body
import tallybook.shared.generated.resources.erasure_confirm_continue
import tallybook.shared.generated.resources.erasure_confirm_title
import tallybook.shared.generated.resources.erasure_explain_offline
import tallybook.shared.generated.resources.erasure_final_confirm
import tallybook.shared.generated.resources.erasure_final_title
import tallybook.shared.generated.resources.erasure_google_working
import tallybook.shared.generated.resources.erasure_message_could_not_start
import tallybook.shared.generated.resources.erasure_no_retained
import tallybook.shared.generated.resources.erasure_not_signed_in
import tallybook.shared.generated.resources.erasure_problem_cleanup_pending
import tallybook.shared.generated.resources.erasure_problem_wrong_account
import tallybook.shared.generated.resources.erasure_profile_action
import tallybook.shared.generated.resources.erasure_requires_connection

private val LOCALES = listOf("es-CO", "es-AR", "en-US", "pt-BR")

private val PLAIN_KEYS: List<StringResource> =
    listOf(
        Res.string.erasure_profile_action,
        Res.string.erasure_requires_connection,
        Res.string.erasure_confirm_title,
        Res.string.erasure_confirm_body,
        Res.string.erasure_confirm_continue,
        Res.string.erasure_final_title,
        Res.string.erasure_final_confirm,
        Res.string.erasure_google_working,
        Res.string.erased_elsewhere_failed,
        Res.string.erasure_explain_offline,
        Res.string.erasure_not_signed_in,
        Res.string.erasure_no_retained,
        Res.string.erasure_problem_wrong_account,
        Res.string.erasure_problem_cleanup_pending,
        Res.string.erasure_message_could_not_start,
    )

private val EVERY_ACCESS_ERROR = GoogleAccessError.entries
private val EVERY_REFUSAL =
    listOf(
        ErasureRefusal.NoRetained,
        ErasureRefusal.NotSignedInAsOwner,
        ErasureRefusal.Offline,
        ErasureRefusal.LocalStorage,
        ErasureRefusal.TooManyDatasets,
    ) + EVERY_ACCESS_ERROR.map(ErasureRefusal::DriveUnavailable)
private val EVERY_PREFLIGHT =
    listOf(
        ErasePreflight.NotSignedInAsOwner,
        ErasePreflight.NoRetained,
        ErasePreflight.LocalStorage,
    )

private const val RESOURCES_DIR = "src/commonMain/composeResources"
private val FOLDERS = listOf("values", "values-en", "values-es-rAR", "values-pt-rBR")
private val RESOURCE_NAME = Regex("""<(?:string|plurals|string-array) name="([^"]+)"""")

// Only `erasure_explain_offline` survives from the explanation sheet: the refusal snackbar uses it.
private val REMOVED_PREFIXES =
    listOf(
        "erasure_explain_",
        "erasure_done_",
        "erasure_pending_",
        "erasure_final_message",
        "erasure_final_guest_data",
        "erasure_profile_pending",
        "erasure_google_failed_",
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ErasureCopyHostTest {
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
  fun everyStringResolvesInEveryLocale() = inEveryLocale { tag ->
    PLAIN_KEYS.forEach { assertTrue(getString(it).isNotBlank(), "$tag ${it.key}") }
  }

  @Test
  fun theApprovedSpanishCopyIsExact() = runBlocking {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("es-CO"))
      assertEquals("Borrar datos", getString(Res.string.erasure_profile_action))
      assertEquals(
          "Requiere conexión a internet",
          getString(Res.string.erasure_requires_connection),
      )
      assertEquals(
          "¿Borrar tus datos de Drive y de este teléfono?",
          getString(Res.string.erasure_confirm_title),
      )
      assertEquals(
          "Vamos a eliminar tus movimientos, cuentas y categorías, y las copias de seguridad que guardamos.",
          getString(Res.string.erasure_confirm_body),
      )
      assertEquals("Continuar", getString(Res.string.erasure_confirm_continue))
      assertEquals(
          "Esta acción no se puede deshacer. ¿Estás seguro?",
          getString(Res.string.erasure_final_title),
      )
      assertEquals("Borrar", getString(Res.string.erasure_final_confirm))
      assertEquals(
          "No pudimos terminar de borrar tus datos. Inténtalo de nuevo.",
          getString(Res.string.erased_elsewhere_failed),
      )
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun everyEffectRefusalProblemAndBlockHasItsString() = inEveryLocale { tag ->
    EVERY_REFUSAL.forEach { refusal ->
      val effect = assertNotNull(ErasureOutcome.Refused(refusal).effect(), "$refusal")
      assertTrue(getString(effect.text()).isNotBlank(), "$tag $refusal")
    }
    EVERY_ACCESS_ERROR.forEach { error ->
      val problem = error.toProblem() ?: return@forEach
      assertTrue(getString(ErasureEffect.Problem(problem).text()).isNotBlank(), "$tag $error")
    }
    EVERY_PREFLIGHT.forEach {
      val message = assertNotNull(it.blocked(), "$it")
      assertTrue(getString(message.text()).isNotBlank(), "$tag $it")
    }
    listOf(ErasureEffect.EraseFailed, ErasureEffect.ResumeFailed).forEach {
      assertTrue(getString(it.text()).isNotBlank(), "$tag $it")
    }
  }

  @Test
  fun tooManyDatasetsIsTheCouldNotStartMessage() {
    assertEquals(
        ErasureEffect.Refused(ErasureMessage.CouldNotStart),
        ErasureOutcome.Refused(ErasureRefusal.TooManyDatasets).effect(),
    )
  }

  @Test
  fun anErasureThatCompletedOrIsInterruptedHasNoMessage() {
    assertNull(ErasureOutcome.Erased.effect())
    assertNull(ErasureOutcome.Incomplete(DriveErasureReason.Offline).effect())
    assertNull(ErasePreflight.Ready(A_DATASET).blocked())
  }

  @Test
  fun theEraseFailureIsTheSameSentenceOnEveryPath() = inEveryLocale { tag ->
    val reaction = getString(Res.string.erased_elsewhere_failed)
    assertEquals(reaction, getString(ErasureEffect.EraseFailed.text()), tag)
    assertEquals(reaction, getString(ErasureEffect.ResumeFailed.text()), tag)
  }

  @Test
  fun aCleanupPendingCheckIsRetryableAndNeverTheWrongAccount() = inEveryLocale { tag ->
    val problem = GoogleAccessError.CleanupPending.toProblem()
    assertEquals(ErasureProblem.Retryable(GoogleAccessError.CleanupPending), problem)
    assertNotEquals(
        getString(ErasureProblem.WrongAccount.text()),
        getString(assertNotNull(problem).text()),
        tag,
    )
  }

  // Compose resources fall back to the default locale, so a missing or leftover key would still
  // resolve; the files themselves are the evidence.
  @Test
  fun everyLocaleDeclaresExactlyTheDefaultKeysAndNoneOfTheRemovedSheets() {
    val defaultKeys = keysOf("values")
    assertTrue("erasure_requires_connection" in defaultKeys)
    FOLDERS.forEach { folder ->
      val keys = keysOf(folder)
      assertEquals(defaultKeys, keys, folder)
      val leftovers = keys.filter { key ->
        REMOVED_PREFIXES.any { key.startsWith(it) } && key != "erasure_explain_offline"
      }
      assertEquals(emptyList(), leftovers, folder)
    }
  }

  private fun keysOf(folder: String): Set<String> =
      RESOURCE_NAME.findAll(File(RESOURCES_DIR, "$folder/erasure_strings.xml").readText())
          .map { it.groupValues[1] }
          .toSet()
}

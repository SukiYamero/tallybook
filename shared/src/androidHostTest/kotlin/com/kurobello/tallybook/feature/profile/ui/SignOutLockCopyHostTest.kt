package com.kurobello.tallybook.feature.profile.ui

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedback
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackKind
import com.kurobello.tallybook.core.ui.feedback.ManagementSubject
import com.kurobello.tallybook.core.ui.feedback.presentation
import com.kurobello.tallybook.feature.onboarding.ui.googleAccessErrorStrings
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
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
import tallybook.shared.generated.resources.sign_out_blocked_migration
import tallybook.shared.generated.resources.sign_out_blocked_migration_pending

private val LOCALES = listOf("es-CO", "es-AR", "en-US", "pt-BR")

private val LOCK_KEYS: List<StringResource> =
    listOf(
        Res.string.sign_out_blocked_migration,
        Res.string.sign_out_blocked_migration_pending,
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SignOutLockCopyHostTest {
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
  fun bothMessagesResolveInEveryLocaleAndDiffer() = inEveryLocale { tag ->
    val texts = LOCK_KEYS.map { getString(it) }

    texts.forEach { assertTrue(it.isNotBlank(), tag) }
    assertNotEquals(texts[0], texts[1], tag)
  }

  @Test
  fun theApprovedSpanishCopyIsExactAndVoseoIsUsedInArgentina() = runBlocking {
    val original = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("es-CO"))
      assertEquals(
          "Conéctate a internet para terminar de pasar tus datos a tu cuenta. Después podrás cerrar sesión.",
          getString(Res.string.sign_out_blocked_migration),
      )
      assertEquals(
          "Todavía no terminamos de pasar tus datos a tu cuenta. Revisa el respaldo en Perfil; después podrás cerrar sesión.",
          getString(Res.string.sign_out_blocked_migration_pending),
      )
      Locale.setDefault(Locale.forLanguageTag("es-AR"))
      assertEquals(
          "Conectate a internet para terminar de pasar tus datos a tu cuenta. Después vas a poder cerrar sesión.",
          getString(Res.string.sign_out_blocked_migration),
      )
      assertEquals(
          "Todavía no terminamos de pasar tus datos a tu cuenta. Revisá el respaldo en Perfil; después vas a poder cerrar sesión.",
          getString(Res.string.sign_out_blocked_migration_pending),
      )
    } finally {
      Locale.setDefault(original)
    }
  }

  @Test
  fun eachRefusalKindIsAWarningSnackbarWithItsOwnMessageAndNoAction() {
    val expected =
        mapOf(
            ManagementFeedbackKind.SignOutBlockedOffline to Res.string.sign_out_blocked_migration,
            ManagementFeedbackKind.SignOutBlockedPending to
                Res.string.sign_out_blocked_migration_pending,
        )

    expected.forEach { (kind, message) ->
      val presentation =
          ManagementFeedback(token = 1, subject = ManagementSubject.SignOut, kind = kind)
              .presentation()

      assertEquals(message, presentation.message, kind.name)
      assertNull(presentation.action, kind.name)
      assertNull(presentation.budget, kind.name)
      assertEquals(TallybookSnackbarStatus.Warning, presentation.status, kind.name)
      assertEquals(TallybookSnackbarDuration.Short, presentation.duration, kind.name)
    }
  }

  @Test
  fun aSwitchRefusedByTheLockUsesTheSameMessagePerCauseAsTheSignOut() {
    assertEquals(
        Res.string.sign_out_blocked_migration_pending,
        googleAccessErrorStrings.getValue(GoogleAccessError.MigrationPending),
    )
    assertEquals(
        Res.string.sign_out_blocked_migration,
        googleAccessErrorStrings.getValue(GoogleAccessError.MigrationPendingOffline),
    )
  }
}

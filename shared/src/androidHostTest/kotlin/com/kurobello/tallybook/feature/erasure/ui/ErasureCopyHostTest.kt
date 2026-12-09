package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureBlock
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureProblem
import com.kurobello.tallybook.feature.erasure.viewmodel.message
import com.kurobello.tallybook.feature.erasure.viewmodel.toProblem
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
import tallybook.shared.generated.resources.erasure_done_message
import tallybook.shared.generated.resources.erasure_done_open_permissions
import tallybook.shared.generated.resources.erasure_done_permission_note
import tallybook.shared.generated.resources.erasure_done_title
import tallybook.shared.generated.resources.erasure_explain_continue
import tallybook.shared.generated.resources.erasure_explain_deletes
import tallybook.shared.generated.resources.erasure_explain_deletes_no_email
import tallybook.shared.generated.resources.erasure_explain_guest_copy
import tallybook.shared.generated.resources.erasure_explain_guest_copy_diverged
import tallybook.shared.generated.resources.erasure_explain_guest_copy_unknown
import tallybook.shared.generated.resources.erasure_explain_offline
import tallybook.shared.generated.resources.erasure_explain_other_phones
import tallybook.shared.generated.resources.erasure_explain_protected
import tallybook.shared.generated.resources.erasure_explain_shared_files
import tallybook.shared.generated.resources.erasure_explain_title
import tallybook.shared.generated.resources.erasure_explain_untouched
import tallybook.shared.generated.resources.erasure_final_confirm
import tallybook.shared.generated.resources.erasure_final_guest_data
import tallybook.shared.generated.resources.erasure_final_message
import tallybook.shared.generated.resources.erasure_message_could_not_start
import tallybook.shared.generated.resources.erasure_no_retained
import tallybook.shared.generated.resources.erasure_not_signed_in
import tallybook.shared.generated.resources.erasure_pending_body
import tallybook.shared.generated.resources.erasure_pending_not_now
import tallybook.shared.generated.resources.erasure_pending_other_body
import tallybook.shared.generated.resources.erasure_pending_sign_in
import tallybook.shared.generated.resources.erasure_pending_title
import tallybook.shared.generated.resources.erasure_problem_cleanup_pending
import tallybook.shared.generated.resources.erasure_problem_wrong_account
import tallybook.shared.generated.resources.erasure_profile_action
import tallybook.shared.generated.resources.erasure_profile_pending
import tallybook.shared.generated.resources.sync_backups_missing_title

private val LOCALES = listOf("es-CO", "es-AR", "en-US", "pt-BR")

// Every key task16 adds: each must resolve, with its argument where it takes one, in every locale.
private val PLAIN_KEYS: List<StringResource> =
    listOf(
        Res.string.erasure_profile_action,
        Res.string.erasure_profile_pending,
        Res.string.erasure_explain_title,
        Res.string.erasure_explain_deletes_no_email,
        Res.string.erasure_explain_untouched,
        Res.string.erasure_explain_protected,
        Res.string.erasure_explain_guest_copy,
        Res.string.erasure_explain_guest_copy_diverged,
        Res.string.erasure_explain_guest_copy_unknown,
        Res.string.erasure_explain_shared_files,
        Res.string.erasure_explain_offline,
        Res.string.erasure_explain_continue,
        Res.string.erasure_final_message,
        Res.string.erasure_final_guest_data,
        Res.string.erasure_final_confirm,
        Res.string.erasure_not_signed_in,
        Res.string.erasure_no_retained,
        Res.string.erasure_problem_wrong_account,
        Res.string.erasure_problem_cleanup_pending,
        Res.string.erasure_message_could_not_start,
        Res.string.erasure_done_title,
        Res.string.erasure_done_permission_note,
        Res.string.erasure_done_open_permissions,
        Res.string.erasure_pending_title,
        Res.string.erasure_pending_body,
        Res.string.erasure_pending_other_body,
        Res.string.erasure_pending_sign_in,
        Res.string.erasure_pending_not_now,
    )

private val EVERY_ACCESS_ERROR = GoogleAccessError.entries
private val EVERY_REFUSAL =
    listOf(
        ErasureRefusal.NoRetained,
        ErasureRefusal.NotSignedInAsOwner,
        ErasureRefusal.Offline,
        ErasureRefusal.LocalStorage,
    ) + EVERY_ACCESS_ERROR.map(ErasureRefusal::DriveUnavailable)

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
  fun everyNewStringResolvesInEveryLocale() = inEveryLocale { tag ->
    PLAIN_KEYS.forEach { assertTrue(getString(it).isNotBlank(), "$tag ${it.key}") }
    val title = getString(Res.string.sync_backups_missing_title)
    assertTrue(
        getString(Res.string.erasure_explain_deletes, "a@example.com").contains("a@example.com")
    )
    assertTrue(getString(Res.string.erasure_explain_other_phones, title).isNotBlank(), tag)
    assertTrue(getString(Res.string.erasure_done_message, title).isNotBlank(), tag)
  }

  @Test
  fun everyOutcomeRefusalProblemAndBlockHasItsString() = inEveryLocale { tag ->
    assertNull(ErasureOutcome.Incomplete(DriveErasureReason.Offline).message(), tag)
    assertEquals(ErasureMessage.Erased, ErasureOutcome.Erased.message())
    assertNull(ErasureMessage.Erased.copy())
    EVERY_REFUSAL.forEach { refusal ->
      val message = assertNotNull(ErasureOutcome.Refused(refusal).message(), "$refusal")
      val copy = assertNotNull(message.copy(), "$refusal")
      assertTrue(getString(copy).isNotBlank(), "$tag $refusal")
    }
    EVERY_ACCESS_ERROR.forEach { error ->
      val problem = error.toProblem() ?: return@forEach
      assertTrue(getString(problem.copy()).isNotBlank(), "$tag $error")
    }
    ErasureBlock.entries.forEach {
      assertTrue(getString(blockCopy.getValue(it)).isNotBlank(), "$tag $it")
    }
    assertTrue(getString(ErasureProblem.WrongAccount.copy()).isNotBlank(), tag)
  }

  @Test
  fun aCleanupPendingCheckIsRetryableAndNeverTheWrongAccount() = inEveryLocale { tag ->
    val problem = GoogleAccessError.CleanupPending.toProblem()
    assertEquals(ErasureProblem.Retryable(GoogleAccessError.CleanupPending), problem)
    assertNotEquals(
        getString(ErasureProblem.WrongAccount.copy()),
        getString(assertNotNull(problem).copy()),
        tag,
    )
  }

  @Test
  fun theConfirmationAndTheCompletionBothSayOtherPhonesKeepTheirCopyUnderTheD3Title() =
      inEveryLocale { tag ->
        val title = getString(Res.string.sync_backups_missing_title)
        val confirmation = getString(Res.string.erasure_explain_other_phones, title)
        val completion = getString(Res.string.erasure_done_message, title)

        assertTrue(confirmation.contains(title), "$tag confirmation: $confirmation")
        assertTrue(completion.contains(title), "$tag completion: $completion")
        assertTrue(
            getString(Res.string.erasure_explain_untouched).isNotBlank(),
            "$tag other accounts line",
        )
      }

  @Test
  fun theSpanishVariantsAndTheOtherLanguagesReadDifferently() = runBlocking {
    val original = Locale.getDefault()
    try {
      val title = "T"
      val byLocale = LOCALES.associateWith { tag ->
        Locale.setDefault(Locale.forLanguageTag(tag))
        getString(Res.string.erasure_explain_other_phones, title)
      }
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("es-AR"))
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("en-US"))
      assertNotEquals(byLocale.getValue("es-CO"), byLocale.getValue("pt-BR"))
    } finally {
      Locale.setDefault(original)
    }
  }
}

package com.kurobello.tallybook.feature.sync.viewmodel

import com.kurobello.tallybook.core.data.sync.choice.ChoicePreview
import com.kurobello.tallybook.core.data.sync.choice.CopyPreview
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** How long ago a copy was captured, in the unit the card shows. */
internal sealed interface CopyAge {
  data object JustNow : CopyAge

  data class Minutes(val count: Int) : CopyAge

  data class Hours(val count: Int) : CopyAge

  data class Days(val count: Int) : CopyAge
}

/** A moved clock can put a copy in the future; it reads as "now", never as a negative age. */
internal fun copyAge(capturedAt: Instant, reference: Instant): CopyAge {
  val elapsed = reference - capturedAt
  return when {
    elapsed < 1.minutes -> CopyAge.JustNow
    elapsed < 1.hours -> CopyAge.Minutes(elapsed.inWholeMinutes.toInt())
    elapsed < 1.days -> CopyAge.Hours(elapsed.inWholeHours.toInt())
    else -> CopyAge.Days(elapsed.inWholeDays.toInt())
  }
}

/** One complete copy as its card shows it. [device] is the masked label of the writing phone. */
internal data class CopyCard(
    val age: CopyAge,
    val device: String?,
    val counts: AssociationCounts,
    val currencies: List<String>,
) {
  // The label identifies an installation, which no log should carry.
  override fun toString(): String = "CopyCard(counts=$counts, currencies=${currencies.size})"
}

/** [drive] is `null` when no file of Drive's copy can be read. */
internal data class CopyComparison(val thisPhone: CopyCard, val drive: CopyCard?)

internal fun ChoicePreview.toComparison(): CopyComparison {
  val reference = thisPhone.capturedAt
  return CopyComparison(thisPhone = thisPhone.toCard(reference), drive = drive?.toCard(reference))
}

// This phone's copy is captured at the reference instant itself, so it always reads as "now".
private fun CopyPreview.toCard(reference: Instant?): CopyCard =
    CopyCard(
        age =
            if (capturedAt != null && reference != null) copyAge(capturedAt, reference)
            else CopyAge.JustNow,
        device = sourceDevice,
        counts = counts,
        currencies = currencies.map { it.name }.sorted(),
    )

/** What went wrong; in every case the data is unchanged. */
internal enum class ChoiceProblem(val canRetry: Boolean, val offersKeep: Boolean) {
  /** This phone's copy could not be kept inside the app first. */
  CannotProtect(canRetry = true, offersKeep = true),

  /** A file of Drive's copy could not be read; keeping this phone's copy needs none of them. */
  DriveUnreadable(canRetry = true, offersKeep = true),
  Failed(canRetry = true, offersKeep = false),

  /** Retrying cannot help: the session this choice belonged to is gone. */
  Unavailable(canRetry = false, offersKeep = false),
}

/** Where the person is in the whole-copy choice. */
internal sealed interface WholeCopyStep {
  data object Loading : WholeCopyStep

  data class Compare(val comparison: CopyComparison) : WholeCopyStep

  /** The second question before replacing; the comparison stays behind it. */
  data class ConfirmDrive(val comparison: CopyComparison) : WholeCopyStep

  data class Problem(val problem: ChoiceProblem) : WholeCopyStep
}

/** [isWorking]: the replacement transition is running, so its own screen covers the sheet. */
internal data class WholeCopyChoiceUiState(
    val step: WholeCopyStep? = null,
    val isWorking: Boolean = false,
) {
  val isSheetVisible: Boolean
    get() = step != null && !isWorking

  val isConfirmingDrive: Boolean
    get() = step is WholeCopyStep.ConfirmDrive && !isWorking
}

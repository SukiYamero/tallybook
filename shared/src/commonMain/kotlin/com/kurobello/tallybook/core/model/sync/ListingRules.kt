package com.kurobello.tallybook.core.model.sync

internal fun SyncFile.requiresNewerApp(maxFormatVersion: Int): Boolean =
    when (this) {
      is SyncFile.Unrecognized -> kindValue != ACCESS_CHECK_KIND
      is SyncFile.Recognized -> formatVersion > maxFormatVersion
      is SyncFile.Unreadable -> false
    }

internal fun ListingInput.updateRequired(): ListingDecision? {
  val fileIds = files.filter { it.requiresNewerApp(maxFormatVersion) }.map { it.fileId }
  return if (fileIds.isEmpty()) null else ListingDecision.UpdateRequired(fileIds)
}

internal fun ListingInput.convergeTo(): ListingDecision? {
  val lowest = unappliedForeignDatasets().minOrNull()
  return lowest?.takeIf { it < datasetId }?.let(ListingDecision::ConvergeTo)
}

/** A file whose kind is unknown is treated as a base: pausing is the safe side. */
internal fun SyncFile.Unreadable.isBase(): Boolean = kind != SyncFileKind.Change

internal fun ListingInput.choiceRequired(): ListingDecision? {
  val bases = ownBases()
  val reason =
      when {
        files.any { it is SyncFile.Unreadable && it.isBase() } ||
            bases.any { quarantined[it.fileId].blocksAsUnreadable() } -> ChoiceReason.UnreadableBase
        bases.any { quarantined[it.fileId] == QuarantineReason.WrongOwner } ->
            ChoiceReason.OtherOwner
        else -> null
      }
  return reason?.let(ListingDecision::ChoiceRequired)
}

/** A pending future stamp is released by the listing step and never a choice; see step 0. */
private fun QuarantineReason?.blocksAsUnreadable(): Boolean =
    this != null && this != QuarantineReason.WrongOwner && this != QuarantineReason.FutureStamp

internal fun ListingInput.confirmBasesMissing(): ListingDecision? =
    if (!hasBase() && lastKnownBases.isNotEmpty()) {
      ListingDecision.ConfirmBasesMissing(lastKnownBases)
    } else {
      null
    }

/** The manifest names only what this database applied, so it never claims a file of [toApply]. */
internal fun ListingInput.needsFirstBase(): ListingDecision? =
    if (hasBase()) {
      null
    } else {
      ListingDecision.NeedsFirstBase(
          manifest = liveOwnFiles().map { it.fileId }.filter { it in applied },
          toApply = toApply(),
      )
    }

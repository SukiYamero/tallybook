package com.kurobello.tallybook.core.model.sync

private fun SyncFile.requiresNewerApp(maxFormatVersion: Int): Boolean =
    when (this) {
      is SyncFile.Unrecognized -> kindValue != ACCESS_CHECK_KIND
      is SyncFile.Recognized -> formatVersion > maxFormatVersion
      is SyncFile.Unreadable -> false
    }

internal fun ListingInput.updateRequired(): ListingDecision? {
  val fileIds = files.filter { it.requiresNewerApp(maxFormatVersion) }.map { it.fileId }
  return if (fileIds.isEmpty()) null else ListingDecision.UpdateRequired(fileIds)
}

/** A file whose kind is unknown is treated as a base: pausing is the safe side. */
internal fun SyncFile.Unreadable.isBase(): Boolean = kind != SyncFileKind.Change

internal fun ListingInput.choiceRequired(): ListingDecision? {
  val reason =
      when {
        files.any { it is SyncFile.Recognized && it.datasetId != datasetId } ->
            ChoiceReason.OtherDataset
        files.any { it is SyncFile.Unreadable && it.isBase() } ||
            ownBases().any { it.fileId in quarantined } -> ChoiceReason.UnreadableBase
        else -> null
      }
  return reason?.let(ListingDecision::ChoiceRequired)
}

internal fun ListingInput.confirmBasesMissing(): ListingDecision? =
    if (!hasBase() && lastKnownBases.isNotEmpty()) {
      ListingDecision.ConfirmBasesMissing(lastKnownBases)
    } else {
      null
    }

internal fun ListingInput.notYetMergeable(): ListingDecision? =
    if (unapplied().isEmpty()) null
    else ListingDecision.ChoiceRequired(ChoiceReason.NotYetMergeable)

/** Another device's file is never claimed: the manifest names only what this database applied. */
internal fun ListingInput.needsFirstBase(): ListingDecision? =
    if (hasBase()) {
      null
    } else {
      ListingDecision.NeedsFirstBase(ownFiles().map { it.fileId }.filter { it in applied })
    }

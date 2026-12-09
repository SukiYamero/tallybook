package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId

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

internal fun ListingInput.convergeTo(): ListingDecision? =
    lowerDataset()?.takeIf { it != heldWinner }?.let(ListingDecision::ConvergeTo)

/**
 * The lower dataset whose convergence is held and still listed, to be retried while this dataset
 * goes on with its own files. A lower dataset below the held one is not held: it wins the
 * convergence instead.
 */
internal fun ListingInput.heldConvergence(): DatasetId? =
    lowerDataset()?.takeIf { it == heldWinner }

private fun ListingInput.lowerDataset(): DatasetId? =
    unappliedForeignDatasets().minOrNull()?.takeIf { it < datasetId }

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

/**
 * What this device could not read and still needs: unreadable listed changes, and quarantined
 * dataset files (pending future stamps included) this database has not applied, neither itself nor
 * through the manifest of a base it applied: such a file's rows are already here, so it blocks
 * neither a compaction nor the status.
 */
internal fun ListingInput.unreadableChanges(): List<String> {
  val held = applied.toHashSet().apply { knownManifests.values.forEach(::addAll) }
  return files.mapNotNull { file ->
    when {
      file is SyncFile.Unreadable && !file.isBase() -> file.fileId
      file is SyncFile.Recognized &&
          file.datasetId == datasetId &&
          file.fileId in quarantined &&
          file.fileId !in held -> file.fileId
      else -> null
    }
  }
}

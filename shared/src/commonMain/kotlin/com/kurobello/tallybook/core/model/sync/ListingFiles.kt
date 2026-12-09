package com.kurobello.tallybook.core.model.sync

internal fun ListingInput.ownFiles(): List<SyncFile.Recognized> =
    files.filterIsInstance<SyncFile.Recognized>().filter { it.datasetId == datasetId }

internal fun ListingInput.ownBases(): List<SyncFile.Recognized> =
    ownFiles().filter { it.kind == SyncFileKind.Base }

/** The staged file is already on its way into the listing, so it counts as a base. */
internal fun ListingInput.hasBase(): Boolean = ownBases().isNotEmpty() || stagedFileId != null

/**
 * The staged file is acknowledged by the reconcile step, not applied, so it never blocks here.
 * Stage 3 replaces this rule with applying the files.
 */
internal fun ListingInput.unapplied(): List<SyncFile.Recognized> =
    ownFiles().filter {
      it.fileId !in applied && it.fileId !in quarantined && it.fileId != stagedFileId
    }

internal fun ListingInput.ready(): ListingDecision.Ready {
  val bases = ownBases()
  val superseded = bases.flatMapTo(HashSet()) { it.supersedes }
  val current = bases.filter { it.fileId !in superseded }
  val covered = current.flatMapTo(HashSet()) { knownManifests[it.fileId].orEmpty() }
  val protectionIds = current.flatMapTo(HashSet()) { it.supersedes }
  val unreadableChanges = files.mapNotNull { file ->
    when {
      file is SyncFile.Unreadable && !file.isBase() -> file.fileId
      file is SyncFile.Recognized &&
          file.datasetId == datasetId &&
          file.kind == SyncFileKind.Change &&
          file.fileId in quarantined -> file.fileId
      else -> null
    }
  }
  val currentIds = current.map { it.fileId }.toSet()

  return ListingDecision.Ready(
      toApply = unapplied().sortedBy { it.fileId !in currentIds },
      currentBases = current.map { it.fileId },
      protectionBases = bases.map { it.fileId }.filter { it in protectionIds },
      uncoveredChanges =
          ownFiles().filter {
            it.kind == SyncFileKind.Change && it.fileId !in covered && it.fileId !in quarantined
          },
      unreadableChanges = unreadableChanges,
      datasetFiles = ownFiles().map { it.fileId }.filter { it !in quarantined },
  )
}

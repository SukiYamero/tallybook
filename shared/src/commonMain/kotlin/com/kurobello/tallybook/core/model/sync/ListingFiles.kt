package com.kurobello.tallybook.core.model.sync

/**
 * Step 0: a declined file, readable or not, is out of the input before any rule, so a declined
 * unreadable base cannot turn a good base into a protection base nobody applies.
 */
internal fun ListingInput.withoutDeclined(): ListingInput =
    copy(files = files.filter { quarantined[it.fileId] != QuarantineReason.Declined })

/** Files of this dataset, whatever the node that wrote them. */
internal fun ListingInput.ownFiles(): List<SyncFile.Recognized> =
    files.filterIsInstance<SyncFile.Recognized>().filter { it.datasetId == datasetId }

/** Every listed base, pending future-stamped ones included: they still count as a base. */
internal fun ListingInput.ownBases(): List<SyncFile.Recognized> =
    ownFiles().filter { it.kind == SyncFileKind.Base }

/**
 * Dataset files that take part in the structure and the manifest: not quarantined for any reason.
 */
internal fun ListingInput.liveOwnFiles(): List<SyncFile.Recognized> =
    ownFiles().filter { it.fileId !in quarantined }

/** The staged file is already on its way into the listing, so it counts as a base. */
internal fun ListingInput.hasBase(): Boolean = ownBases().isNotEmpty() || stagedFileId != null

/**
 * Current bases are those no unquarantined base supersedes; a base a current one supersedes is
 * protection. A quarantined base takes no part, so a poisoned `supersedes` list cannot hide a good
 * base.
 */
private class BaseStructure(val current: List<SyncFile.Recognized>, val protectionIds: Set<String>)

private fun ListingInput.baseStructure(): BaseStructure {
  val bases = liveOwnFiles().filter { it.kind == SyncFileKind.Base }
  val superseded = bases.flatMapTo(HashSet()) { it.supersedes }
  val current = bases.filter { it.fileId !in superseded }
  return BaseStructure(current, current.flatMapTo(HashSet()) { backedSupersedes(it) })
}

/**
 * The bases a current base supersedes that it provably contains. Once the base is applied its
 * recorded manifest says which: a base it lists in `supersedes` but not in its manifest is neither
 * current nor protection, so it is applied like any base nobody covers, and a compaction never
 * names a file this database has not applied. Before the base is applied the manifest is unknown
 * and the claim stands: the base is applied first and the analysis is read again.
 */
private fun ListingInput.backedSupersedes(base: SyncFile.Recognized): List<String> =
    knownManifests[base.fileId]?.let { manifest -> base.supersedes.filter { it in manifest } }
        ?: base.supersedes

/** The staged file is acknowledged by the reconcile step, not applied, so it never waits here. */
private fun ListingInput.toApply(structure: BaseStructure): List<SyncFile.Recognized> {
  val currentIds = structure.current.map { it.fileId }.toSet()
  return liveOwnFiles()
      .filter {
        it.fileId !in applied && it.fileId != stagedFileId && it.fileId !in structure.protectionIds
      }
      .sortedWith(
          compareBy(
              {
                when {
                  it.fileId in currentIds -> 0
                  it.kind == SyncFileKind.Base -> 1
                  else -> 2
                }
              },
              { it.fileId },
          )
      )
}

internal fun ListingInput.toApply(): List<SyncFile.Recognized> = toApply(baseStructure())

internal fun ListingInput.ready(): ListingDecision.Ready {
  val structure = baseStructure()
  val covered = structure.current.flatMapTo(HashSet()) { knownManifests[it.fileId].orEmpty() }
  val unreadableChanges = files.mapNotNull { file ->
    when {
      file is SyncFile.Unreadable && !file.isBase() -> file.fileId
      file is SyncFile.Recognized && file.datasetId == datasetId && file.fileId in quarantined ->
          file.fileId
      else -> null
    }
  }

  return ListingDecision.Ready(
      toApply = toApply(structure),
      absorbed = absorbed(),
      currentBases = structure.current.map { it.fileId },
      protectionBases = ownBases().map { it.fileId }.filter { it in structure.protectionIds },
      uncoveredChanges =
          liveOwnFiles().filter { it.kind == SyncFileKind.Change && it.fileId !in covered },
      unreadableChanges = unreadableChanges,
      datasetFiles = liveOwnFiles().map { it.fileId },
  )
}

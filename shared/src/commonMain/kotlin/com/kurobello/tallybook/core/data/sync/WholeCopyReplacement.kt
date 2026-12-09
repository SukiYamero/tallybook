package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncFileKind

/**
 * What [SyncLocalStore.replaceWithDriveCopy] commits: the rows, the files they came from and the
 * bookkeeping that makes the next cycle treat them as already applied.
 *
 * [aggregates] are strictly ascending by key. [applied] holds the folded files and the files their
 * bases' [manifests] cover; it and [manifests] replace what the database recorded before, so no
 * file the rows do not hold stays applied. [declined] are the files left out and [currentBases] the
 * bases a listing that ignores them still shows as current. [protectedHash] is the canonical hash
 * of the local rows the person's protected copy holds: the replacement refuses to run over rows
 * that changed after it was taken.
 */
class WholeCopyReplacement(
    val aggregates: List<SyncAggregate>,
    val applied: Map<String, SyncFileKind>,
    val manifests: Map<String, List<String>>,
    val declined: Collection<String>,
    val currentBases: List<String>,
    val protectedHash: String,
)

/** The local rows are not the ones that were protected, so nothing was replaced. */
class LocalChangedSinceProtection :
    IllegalStateException("The local rows changed after the copy was protected")

package com.kurobello.tallybook.core.model.sync

/**
 * What acknowledging a staged base installs, persisted with it so a crash after the upload can
 * still finish the job: the files its [manifest] includes (with their kinds), the bases it
 * [supersedes] and the files to delete once it is verified ([cleanup]).
 */
data class StagedPlan(
    val manifest: Map<String, SyncFileKind>,
    val supersedes: Set<String>,
    val cleanup: Set<String>,
) {
  companion object {
    val Empty = StagedPlan(emptyMap(), emptySet(), emptySet())
  }
}

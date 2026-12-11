package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.CompactionThresholds

/**
 * What a compaction reads at the points a debug build may change: when it is due and whether the
 * canonical-hash check is forced to fail. Release builds always bind [Default].
 */
internal interface CompactionTuning {
  val thresholds: CompactionThresholds
  val forceHashMismatch: Boolean

  data object Default : CompactionTuning {
    override val thresholds: CompactionThresholds = CompactionThresholds.Default
    override val forceHashMismatch: Boolean = false
  }
}

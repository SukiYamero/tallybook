package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.data.dataset.OrphanKeepReason

/** Reports a kept orphan dataset file; [cause] must not carry the file's ID. */
fun interface OrphanReporter {
  /**
   * `true` when the report was handed on (delivered, or held until the consent choice resolves);
   * `false` when it was dropped (reporting is off) or swallowed as a duplicate of this process.
   */
  fun report(reason: OrphanKeepReason, cause: Throwable): Boolean
}

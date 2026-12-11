package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals

private const val LOWER = "0a0a0a0a-0a0a"

/** The convergence consumer hears the listing every cycle took, so a stale hold can end. */
class ConvergenceListedTest {
  @Test
  fun `a cycle tells the convergence check which files it listed`() = withCycle { h ->
    h.audited.listedOnly += listedFile("lower-base", dataset = LOWER, kind = SyncFileKind.Base)
    h.audited.listedOnly += listedFile("lower-change", dataset = LOWER)

    h.run()

    assertEquals(
        setOf("lower-base", "lower-change"),
        h.listings.single().mapTo(mutableSetOf()) { it.fileId },
    )
  }

  @Test
  fun `every cycle reports its listing again`() = withCycle { h ->
    h.run()
    h.run()

    assertEquals(2, h.listings.size)
  }
}

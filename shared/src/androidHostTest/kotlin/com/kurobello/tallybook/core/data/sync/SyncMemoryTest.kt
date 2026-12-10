package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

class SyncMemoryTest {
  private val memory = SyncMemory(Clock.System)

  @Test
  fun `an edit turns an up to date or blocked dataset into a pending one`() {
    memory.show(SyncStatus.UpToDate(Instant.fromEpochMilliseconds(0)))
    memory.markPending(persistedPause = null)
    assertEquals(SyncStatus.Pending, memory.status.value)

    memory.show(SyncStatus.ConvergenceBlocked)
    memory.markPending(persistedPause = null)
    assertEquals(SyncStatus.Pending, memory.status.value)
  }

  @Test
  fun `update required of a held convergence turns pending after an edit`() {
    memory.show(SyncStatus.UpdateRequired)

    memory.markPending(persistedPause = null)

    assertEquals(SyncStatus.Pending, memory.status.value)
  }

  @Test
  fun `update required of a persisted pause stays after an edit`() {
    memory.show(SyncStatus.UpdateRequired)

    memory.markPending(persistedPause = SyncPause.UpdateRequired)

    assertEquals(SyncStatus.UpdateRequired, memory.status.value)
  }

  @Test
  fun `other pauses and a running backup stay shown`() {
    listOf(SyncStatus.BackingUp, SyncStatus.ChoiceRequired, SyncStatus.TooLarge).forEach {
      memory.show(it)
      memory.markPending(persistedPause = null)
      assertEquals(it, memory.status.value)
    }
  }
}

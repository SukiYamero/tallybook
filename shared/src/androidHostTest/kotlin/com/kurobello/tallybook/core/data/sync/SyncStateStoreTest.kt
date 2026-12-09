package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.ConvergenceBlock
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncFailure
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncRoot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class SyncStateStoreTest {

  private val published = Instant.parse("2026-12-08T10:00:00Z")
  private val owner = "subject-1"

  @Test
  fun `a dataset without the row reads as no association`() = withSyncDatabase { db ->
    runBlocking {
      assertNull(db.store.read())
      assertNull(db.store.observe().first())
    }
  }

  @Test
  fun `create stores the owner and association and a second create fails`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Building)

          val state = checkNotNull(store.read())
          assertEquals(owner, state.ownerSubject)
          assertEquals(AssociationState.Building, state.association)
          assertNull(state.associationCounts)
          assertNull(state.verifiedBaseFileId)
          assertEquals(emptyList(), state.lastKnownBases)
          assertNull(state.pause)
          assertEquals(CompactionPhase.None, state.compactionPhase)
          assertNull(state.failure)
          assertEquals(state, store.observe().first())
          assertFailsWith<IllegalStateException> { store.create("other", AssociationState.Ready) }
          assertEquals(owner, checkNotNull(store.read()).ownerSubject)
        }
      }

  @Test
  fun `markAssociationReady records the counts once`() = withSyncDatabase { db ->
    val store = db.store
    val counts = AssociationCounts(movimientos = 12, cuentas = 3, categorias = 40)
    runBlocking {
      store.create(owner, AssociationState.Building)

      store.markAssociationReady(counts)

      val state = checkNotNull(store.read())
      assertEquals(AssociationState.Ready, state.association)
      assertEquals(counts, state.associationCounts)
      assertFailsWith<IllegalStateException> { store.markAssociationReady(counts) }
    }
  }

  @Test
  fun `a transition on a dataset without sync state fails`() = withSyncDatabase { db ->
    runBlocking {
      assertFailsWith<IllegalStateException> { db.store.pause(SyncPause.TooLarge) }
      assertFailsWith<IllegalStateException> { db.store.recordFailure("x") }
      assertNull(db.store.read())
    }
  }

  @Test
  fun `acknowledging a change clears its keys except a row edited after staging`() =
      withSyncDatabase { db ->
        val store = db.store
        val kept = movimiento("mov-kept", stamp(1))
        val edited = movimiento("mov-edited", stamp(2))
        db.database.upsertRaw(kept)
        db.database.upsertRaw(edited)
        runBlocking {
          store.create(owner, AssociationState.Ready)
          store.stage(
              change("change-1"),
              mapOf(kept.key to stamp(1), edited.key to stamp(2)),
              plan = null,
          )
          db.execute(
              "UPDATE movimiento SET updated_at = '${stamp(3).value}' WHERE id = 'mov-edited'"
          )

          val acknowledged = store.acknowledgeStaged(published)

          assertEquals(change("change-1"), acknowledged)
          assertEquals(setOf(edited.key), db.outbox())
          val state = checkNotNull(store.read())
          assertNull(state.staged)
          assertEquals(published, state.lastPublishAt)
          assertNull(state.verifiedBaseFileId)
          assertEquals(
              mapOf("change-1" to SyncFileKind.Change),
              store.readTransaction { appliedFiles() },
          )
          assertEquals(emptyMap(), store.readTransaction { stagedKeys() })
        }
      }

  @Test
  fun `acknowledging clears the key of every stamped table`() = withSyncDatabase { db ->
    val tables =
        db.strings(
            "SELECT m.name FROM sqlite_master m, pragma_table_info(m.name) p " +
                "WHERE m.type = 'table' AND p.name = 'updated_at' ORDER BY m.name"
        )
    val samples = tables.map {
      checkNotNull(SyncRowSamples.roots[it]) { "$it needs a sample row" }.first() as SyncRoot
    }
    samples.forEach { db.database.upsertRaw(it) }
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)
      store.stage(
          change("change-1"),
          samples.associate { it.key to ChangeStamp.parse(it.updatedAt) },
          plan = null,
      )
      assertEquals(samples.map { it.key }.toSet(), db.outbox())

      store.acknowledgeStaged(published)

      assertEquals(emptySet(), db.outbox())
    }
  }

  @Test
  fun `acknowledging with nothing staged changes nothing`() = withSyncDatabase { db ->
    val store = db.store
    val row = movimiento("mov-a", stamp(1))
    db.database.upsertRaw(row)
    runBlocking {
      store.create(owner, AssociationState.Ready)

      assertNull(store.acknowledgeStaged(published))

      assertEquals(setOf(row.key), db.outbox())
      assertNull(checkNotNull(store.read()).lastPublishAt)
    }
  }

  @Test
  fun `a staged base keeps its plan across a reopen and acknowledging installs it`() =
      withSyncDatabase { db ->
        val row = movimiento("mov-a", stamp(1))
        db.database.upsertRaw(row)
        val plan =
            StagedPlan(
                manifest =
                    mapOf(
                        "base-old" to SyncFileKind.Base,
                        "change-1" to SyncFileKind.Change,
                        "change-2" to SyncFileKind.Change,
                    ),
                supersedes = setOf("base-old"),
                cleanup = setOf("change-1", "change-2"),
            )
        runBlocking {
          db.store.create(owner, AssociationState.Ready)
          db.store.setCompactionPhase(CompactionPhase.Uploading)
          db.store.stage(base("base-new"), mapOf(row.key to stamp(1)), plan)

          db.reopen()
          val store = db.store

          assertEquals(base("base-new"), checkNotNull(store.read()).staged)
          assertEquals(plan, store.readTransaction { stagedPlan() })
          assertEquals(mapOf(row.key to stamp(1)), store.readTransaction { stagedKeys() })

          store.acknowledgeStaged(published)

          val state = checkNotNull(store.read())
          assertEquals("base-new", state.verifiedBaseFileId)
          assertEquals(CompactionPhase.Cleaning, state.compactionPhase)
          assertNull(state.staged)
          assertEquals(published, state.lastPublishAt)
          assertEquals(emptySet(), db.outbox())
          store.readTransaction {
            assertEquals(
                mapOf(
                    "base-new" to SyncFileKind.Base,
                    "base-old" to SyncFileKind.Base,
                    "change-1" to SyncFileKind.Change,
                    "change-2" to SyncFileKind.Change,
                ),
                appliedFiles(),
            )
            assertEquals(setOf("base-old", "change-1", "change-2"), baseManifest("base-new"))
            assertEquals(setOf("change-1", "change-2"), cleanupIds())
            assertEquals(StagedPlan.Empty, stagedPlan())
            assertEquals(emptyMap(), stagedKeys())
          }
        }
      }

  @Test
  fun `a first base without cleanup leaves no cleaning phase`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)
      store.stage(base("base-1"), emptyMap(), StagedPlan.Empty)

      store.acknowledgeStaged(published)

      val state = checkNotNull(store.read())
      assertEquals("base-1", state.verifiedBaseFileId)
      assertEquals(CompactionPhase.None, state.compactionPhase)
      assertEquals(setOf<String>(), store.readTransaction { cleanupIds() })
    }
  }

  @Test
  fun `staging validates the file against the plan and the single staged slot`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Ready)

          assertFailsWith<IllegalArgumentException> {
            store.stage(change("change-1"), emptyMap(), StagedPlan.Empty)
          }
          assertFailsWith<IllegalArgumentException> {
            store.stage(base("base-1"), emptyMap(), null)
          }
          assertNull(checkNotNull(store.read()).staged)

          store.stage(change("change-1"), emptyMap(), null)
          assertFailsWith<IllegalStateException> {
            store.stage(change("change-2"), emptyMap(), null)
          }
          assertEquals(change("change-1"), checkNotNull(store.read()).staged)
        }
      }

  @Test
  fun `clearStaged drops the file keys and plan and ends an unfinished compaction upload`() =
      withSyncDatabase { db ->
        val store = db.store
        val row = movimiento("mov-a", stamp(1))
        db.database.upsertRaw(row)
        runBlocking {
          store.create(owner, AssociationState.Ready)
          store.setCompactionPhase(CompactionPhase.Uploading)
          store.stage(
              base("base-new"),
              mapOf(row.key to stamp(1)),
              StagedPlan(mapOf("c" to SyncFileKind.Change), emptySet(), setOf("c")),
          )

          store.clearStaged()

          val state = checkNotNull(store.read())
          assertNull(state.staged)
          assertEquals(CompactionPhase.None, state.compactionPhase)
          assertEquals(setOf(row.key), db.outbox())
          store.readTransaction {
            assertEquals(StagedPlan.Empty, stagedPlan())
            assertEquals(emptyMap(), stagedKeys())
            assertEquals(emptyMap(), appliedFiles())
          }
        }
      }

  @Test
  fun `clearStaged keeps a cleaning phase`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)
      store.setCompactionPhase(CompactionPhase.Cleaning)

      store.clearStaged()

      assertEquals(CompactionPhase.Cleaning, checkNotNull(store.read()).compactionPhase)
    }
  }

  @Test
  fun `pause and clearPause round trip the reason and detail`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)

      SyncPause.entries.forEach { reason ->
        store.pause(reason, "detail")
        val state = checkNotNull(store.read())
        assertEquals(reason to "detail", state.pause to state.pauseDetail)
      }
      store.clearPause()

      val state = checkNotNull(store.read())
      assertNull(state.pause)
      assertNull(state.pauseDetail)
    }
  }

  @Test
  fun `the listing, the missing streak and forgetting the verified base`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Ready)
          store.stage(base("base-1"), emptyMap(), StagedPlan.Empty)
          store.acknowledgeStaged(published)
          store.recordListing(listOf("base-1", "base-2"))
          assertEquals(1, store.missingObserved())
          assertEquals(2, store.missingObserved())
          store.pause(SyncPause.BackupsMissing)
          assertEquals(
              listOf("base-1", "base-2"),
              checkNotNull(store.read()).lastKnownBases,
          )
          assertEquals(2, checkNotNull(store.read()).missingStreak)

          store.missingCleared()
          assertEquals(0, checkNotNull(store.read()).missingStreak)
          store.missingObserved()
          store.forgetVerifiedBase()

          val state = checkNotNull(store.read())
          assertNull(state.verifiedBaseFileId)
          assertEquals(emptyList(), state.lastKnownBases)
          assertEquals(0, state.missingStreak)
          assertNull(state.pause)
          assertEquals(
              mapOf("base-1" to SyncFileKind.Base),
              store.readTransaction { appliedFiles() },
          )
        }
      }

  @Test
  fun `the cleanup set shrinks and the cleaning phase ends with it`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)
      store.stage(
          base("base-new"),
          emptyMap(),
          StagedPlan(
              mapOf("c1" to SyncFileKind.Change, "c2" to SyncFileKind.Change),
              emptySet(),
              setOf("c1", "c2"),
          ),
      )
      store.acknowledgeStaged(published)

      store.removeCleanup("c1")
      assertEquals(CompactionPhase.Cleaning, checkNotNull(store.read()).compactionPhase)
      store.removeCleanup("c2")

      assertEquals(setOf<String>(), store.readTransaction { cleanupIds() })
      assertEquals(CompactionPhase.None, checkNotNull(store.read()).compactionPhase)
    }
  }

  @Test
  fun `quarantine records the reason and replaces it`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)

      store.quarantine("file-1", QuarantineReason.DigestMismatch)
      store.quarantine("file-2", QuarantineReason.DecodeFailed)
      store.quarantine("file-1", QuarantineReason.UnreadableProperties)

      assertEquals(
          mapOf(
              "file-1" to QuarantineReason.UnreadableProperties,
              "file-2" to QuarantineReason.DecodeFailed,
          ),
          store.readTransaction { quarantined() },
      )
    }
  }

  @Test
  fun `a future-stamp quarantine round trips its recorded maximum as a number`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Ready)

          store.quarantine("late", QuarantineReason.FutureStamp, maxStampMillis = 1_900_000_000_123)
          store.quarantine("bad", QuarantineReason.DigestMismatch)

          assertEquals(
              mapOf(
                  "late" to QuarantineReason.FutureStamp,
                  "bad" to QuarantineReason.DigestMismatch,
              ),
              store.readTransaction { quarantined() },
          )
          assertEquals(
              mapOf("late" to 1_900_000_000_123),
              store.readTransaction { quarantinedStamps() },
          )
          assertEquals(
              "future_stamp@1900000000123",
              db.database.syncQueries
                  .selectQuarantine()
                  .executeAsList()
                  .first { it.file_id == "late" }
                  .reason,
          )
        }
      }

  @Test
  fun `only a future-stamp quarantine takes a maximum and it must have one`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Ready)

          assertFailsWith<IllegalArgumentException> {
            store.quarantine("late", QuarantineReason.FutureStamp)
          }
          assertFailsWith<IllegalArgumentException> {
            store.quarantine("bad", QuarantineReason.DecodeFailed, maxStampMillis = 5)
          }
          assertEquals(emptyMap(), store.readTransaction { quarantined() })
        }
      }

  @Test
  fun `releasing future stamps frees only the entries at or below the limit`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Ready)
          store.quarantine("below", QuarantineReason.FutureStamp, maxStampMillis = 1_000)
          store.quarantine("at", QuarantineReason.FutureStamp, maxStampMillis = 2_000)
          store.quarantine("above", QuarantineReason.FutureStamp, maxStampMillis = 2_001)
          QuarantineReason.entries
              .filter { it != QuarantineReason.FutureStamp }
              .forEach { store.quarantine("other-${it.code}", it) }

          assertEquals(2, store.releaseFutureStamps(limitMillis = 2_000))

          assertEquals(
              setOf("above") +
                  QuarantineReason.entries
                      .filter { it != QuarantineReason.FutureStamp }
                      .map { "other-${it.code}" },
              store.readTransaction { quarantined() }.keys,
          )
          assertEquals(0, store.releaseFutureStamps(limitMillis = 2_000))
          assertEquals(1, store.releaseFutureStamps(limitMillis = Long.MAX_VALUE))
        }
      }

  @Test
  fun `a base size alert only rises and reports the crossing`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)

      assertTrue(store.raiseBaseSizeAlert(2))
      assertFalse(store.raiseBaseSizeAlert(2))
      assertTrue(store.raiseBaseSizeAlert(4))
      assertFalse(store.raiseBaseSizeAlert(2))
      assertFailsWith<IllegalArgumentException> { store.raiseBaseSizeAlert(3) }

      assertEquals(4, checkNotNull(store.read()).baseSizeAlert)
    }
  }

  @Test
  fun `a failure streak grows only while the reason repeats`() = withSyncDatabase { db ->
    val store = db.store
    runBlocking {
      store.create(owner, AssociationState.Ready)

      assertEquals(1, store.recordFailure("permission"))
      assertEquals(2, store.recordFailure("permission"))
      assertEquals(SyncFailure("permission", 2), checkNotNull(store.read()).failure)
      assertEquals(1, store.recordFailure("configuration"))
      store.clearFailure()

      assertNull(checkNotNull(store.read()).failure)
      assertEquals(1, store.recordFailure("permission"))
    }
  }

  @Test
  fun `a convergence block counts per winner, is held at three and is not a cycle failure`() =
      withSyncDatabase { db ->
        val store = db.store
        val first = checkNotNull(DatasetId.parse("ds-first"))
        val second = checkNotNull(DatasetId.parse("ds-second"))
        runBlocking {
          store.create(owner, AssociationState.Ready)
          assertNull(checkNotNull(store.read()).convergenceBlock)

          assertEquals(ConvergenceBlock(first, 1), store.recordConvergenceBlock(first))
          assertEquals(ConvergenceBlock(first, 2), store.recordConvergenceBlock(first))
          assertFalse(checkNotNull(store.read()?.convergenceBlock).isHeld)
          store.recordFailure("transient")
          store.clearFailure()
          assertEquals(ConvergenceBlock(first, 3), store.recordConvergenceBlock(first))
          assertTrue(checkNotNull(store.read()?.convergenceBlock).isHeld)
          assertEquals(ConvergenceBlock(second, 1), store.recordConvergenceBlock(second))
          assertEquals(ConvergenceBlock(second, 1), checkNotNull(store.read()).convergenceBlock)
        }
      }

  @Test
  fun `transitions compose in the caller's transaction and roll back together`() =
      withSyncDatabase { db ->
        val store = db.store
        val row = movimiento("mov-a", stamp(1))
        db.database.upsertRaw(row)
        runBlocking {
          store.create(owner, AssociationState.Ready)
          store.stage(change("change-1"), mapOf(row.key to stamp(1)), null)

          assertFailsWith<IllegalStateException> {
            db.database.transaction {
              with(store) {
                this@transaction.acknowledgeStaged(published)
                this@transaction.raiseBaseSizeAlert(2)
                error("boom")
              }
            }
          }

          val state = checkNotNull(store.read())
          assertEquals(change("change-1"), state.staged)
          assertEquals(0, state.baseSizeAlert)
          assertNull(state.lastPublishAt)
          assertEquals(setOf(row.key), db.outbox())
          assertEquals(emptyMap(), store.readTransaction { appliedFiles() })

          db.database.transaction {
            with(store) {
              assertNotNull(this@transaction.acknowledgeStaged(published))
              this@transaction.raiseBaseSizeAlert(2)
            }
          }

          assertEquals(2, checkNotNull(store.read()).baseSizeAlert)
          assertEquals(emptySet(), db.outbox())
        }
      }

  @Test
  fun `capture helpers drop chosen keys or the whole outbox`() = withSyncDatabase { db ->
    val a = movimiento("mov-a", stamp(1))
    val b = movimiento("mov-b", stamp(2))
    db.database.upsertRaw(a)
    db.database.upsertRaw(b)
    val store = db.store

    db.database.transaction { with(store) { this@transaction.dropFromOutbox(listOf(a.key)) } }
    assertEquals(setOf(b.key), db.outbox())
    assertEquals(listOf(b.key), store.outboxKeys())
    assertEquals(1, store.outboxSize())

    db.database.transaction { with(store) { this@transaction.clearOutbox() } }
    assertEquals(emptySet(), db.outbox())
  }

  @Test
  fun `hasBase holds for a verified base or a listed base and for neither before the first`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.create(owner, AssociationState.Ready)
          assertFalse(checkNotNull(store.read()).hasBase)

          store.recordListing(listOf("base-a"))
          assertTrue(checkNotNull(store.read()).hasBase)

          store.recordListing(emptyList())
          assertFalse(checkNotNull(store.read()).hasBase)

          db.database.syncQueries.updateVerifiedBase("base-b")
          val verified = checkNotNull(store.read())
          assertTrue(verified.hasBase)
          assertEquals(emptyList(), verified.lastKnownBases)
        }
      }

  @Test
  fun `recordApplied and recordBaseManifest are idempotent and need a sync state`() =
      withSyncDatabase { db ->
        val store = db.store
        db.database.transaction {
          assertFailsWith<IllegalStateException> {
            with(store) { this@transaction.recordApplied(mapOf("a" to SyncFileKind.Change)) }
          }
        }
        runBlocking { store.create(owner, AssociationState.Ready) }

        repeat(2) {
          db.database.transaction {
            with(store) {
              this@transaction.recordApplied(
                  mapOf("base-1" to SyncFileKind.Base, "chg-1" to SyncFileKind.Change)
              )
              this@transaction.recordBaseManifest("base-1", listOf("chg-1", "chg-2"))
            }
          }
        }

        assertEquals(
            mapOf("base-1" to SyncFileKind.Base, "chg-1" to SyncFileKind.Change),
            store.appliedFiles(),
        )
        assertEquals(setOf("chg-1", "chg-2"), store.baseManifest("base-1"))
      }

  @Test
  fun `quarantineMany records every entry and clearQuarantine lifts only the named ones`() =
      withSyncDatabase { db ->
        val store = db.store
        runBlocking {
          store.quarantineMany(
              listOf(
                  QuarantineEntry("late", QuarantineReason.FutureStamp, 1_900_000_000_000),
                  QuarantineEntry("bad", QuarantineReason.DecodeFailed),
                  QuarantineEntry("left-out", QuarantineReason.Declined),
              )
          )
          assertEquals(
              mapOf(
                  "late" to QuarantineReason.FutureStamp,
                  "bad" to QuarantineReason.DecodeFailed,
                  "left-out" to QuarantineReason.Declined,
              ),
              store.readTransaction { quarantined() },
          )

          store.clearQuarantine(listOf("late", "bad", "unknown"))

          assertEquals(
              mapOf("left-out" to QuarantineReason.Declined),
              store.readTransaction { quarantined() },
          )
          assertFailsWith<IllegalArgumentException> {
            store.quarantineMany(listOf(QuarantineEntry("x", QuarantineReason.FutureStamp)))
          }
        }
      }

  private fun stamp(counter: Int): ChangeStamp =
      ChangeStamp.parse(SyncRowSamples.stamp(1_800_000_000_000, counter))

  private fun change(id: String) =
      StagedFile(id, SyncFileKind.Change, Digests("sha-$id", "md5-$id", 10))

  private fun base(id: String) =
      StagedFile(id, SyncFileKind.Base, Digests("sha-$id", "md5-$id", 99))

  private fun movimiento(id: String, stamp: ChangeStamp): SyncRoot =
      (SyncRowSamples.roots.getValue("movimiento").first() as MovimientoRow).copy(
          id = id,
          updatedAt = stamp.value,
          deletedAt = null,
      )
}

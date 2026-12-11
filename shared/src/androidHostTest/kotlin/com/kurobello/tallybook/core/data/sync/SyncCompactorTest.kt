package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException

private const val DUE = 50

private class FixedTuning(
    override val thresholds: CompactionThresholds,
    override val forceHashMismatch: Boolean = false,
) : CompactionTuning

private fun etiquetaAggregate(id: String, stamp: String): SyncAggregate =
    SyncAggregate.of(EtiquetaRow(id, "Viaje", null, "2026-01-01T00:00:00Z", stamp, null))

/** Cuentas, categorías, tags, children, an edit of an older row and tombstones, by change. */
private fun changeContent(i: Int): List<SyncAggregate> =
    buildList {
          add(
              movimientoAggregate(
                  "mov-$i",
                  foreignStamp(i),
                  children = listOf(etiquetaLink("mov-$i", "tag-1", 0)),
              )
          )
          if (i % 5 == 0) add(categoriaAggregate("cat-$i", foreignStamp(i)))
          if (i % 7 == 0) add(cuentaAggregate("cue-$i", foreignStamp(i)))
          if (i % 11 == 0) {
            add(movimientoAggregate("gone-$i", foreignStamp(i), deleted = foreignStamp(i)))
          }
          if (i == 20) add(movimientoAggregate("mov-0", foreignStamp(i), descripcion = "edited"))
        }
        .sortedBy { it.key }

class SyncCompactorTest {

  @Test
  fun `a base and fifty changes become one verified base and the changes are deleted`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status)
        val state = checkNotNull(h.stateStore.read())
        val merged = checkNotNull(state.verifiedBaseFileId)
        assertEquals(setOf("gen-1", merged), bases(h).toSet())
        assertEquals(emptySet(), changeFiles(h))
        assertEquals((1..DUE).map { "chg-$it" }.toSet(), h.audited.deleted.toSet())
        assertEquals(emptySet(), h.stateStore.cleanupIds())
        assertEquals(CompactionPhase.None, state.compactionPhase)
        assertNull(state.staged)

        val base = checkNotNull(h.envelope(merged).base)
        assertEquals(listOf("gen-1"), base.supersedes)
        assertEquals((listOf("gen-1") + (1..DUE).map { "chg-$it" }).sorted(), base.manifest)
        assertEquals(base.contentHash, h.audited.stored.getValue(merged).properties.contentHash)
        assertEquals(1, h.audited.downloaded.count { it == "gen-1" })
        assertAllDeletesProven(h)
      }

  @Test
  fun `the folded base reproduces every row of cuentas categorias tags and tombstones`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        val expected =
            h.fixture.database.selectAllAggregates().filter { it.stamp != ChangeStamp.SEED }

        h.run()

        val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        val aggregates = h.envelope(merged).aggregates
        assertEquals(expected.sortedBy { it.key }, aggregates)
        val tables = aggregates.map { it.key.table }.toSet()
        assertTrue(setOf("cuenta", "categoria", "etiqueta", "movimiento").all { it in tables })
        assertTrue(aggregates.any { it.root.deletedAt != null })
        val edited = aggregates.first { it.key.id == "mov-0" }.root
        assertEquals("edited", (edited as MovimientoRow).descripcion)
      }

  @Test
  fun `compaction reports its start verification and cleanup without file ids`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)

        h.run()

        val crumbs = h.telemetry.crumbs
        assertTrue(SyncBreadcrumb.CompactionStart(DUE + 1) in crumbs)
        assertTrue(SyncBreadcrumb.CompactionVerified in crumbs)
        assertTrue(SyncBreadcrumb.Cleanup(deleted = DUE, pending = 0) in crumbs)
        assertEquals(emptyList(), h.telemetry.events)
        assertTrue("chg-" !in h.telemetry.text() && "gen-" !in h.telemetry.text())
      }

  @Test
  fun `the second compaction deletes the older base and never downloads the protection base`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        h.run()
        val first = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertTrue("gen-1" in h.audited.stored)
        h.audited.downloaded.clear()
        h.audited.deleted.clear()
        seedChanges(h, 1..DUE, prefix = "later", offset = 100)

        assertIs<SyncStatus.UpToDate>(h.run())

        val second = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertEquals(setOf(first, second), bases(h).toSet())
        assertTrue("gen-1" !in h.audited.stored)
        assertTrue("gen-1" in h.audited.deleted)
        assertTrue(first !in h.audited.deleted)
        assertTrue("gen-1" !in h.audited.downloaded)
        assertEquals(listOf(first), h.envelope(second).base?.supersedes)
        assertAllDeletesProven(h)
      }

  @Test
  fun `two current bases are folded and both are superseded and kept`() = withCompaction { h ->
    seedBase(h)
    val other = seedForeignBase(h, "base-F")
    seedChanges(h, 1..DUE)

    assertIs<SyncStatus.UpToDate>(h.run())

    val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
    assertTrue(merged != "gen-1" && merged != "base-F")
    assertEquals(setOf("gen-1", "base-F"), checkNotNull(h.envelope(merged).base).supersedes.toSet())
    assertEquals(setOf("gen-1", "base-F", merged), bases(h).toSet())
    assertTrue(other.all { agg -> h.envelope(merged).aggregates.any { it.key == agg.key } })
    assertEquals(emptySet(), changeFiles(h))
    assertAllDeletesProven(h)

    seedChanges(h, 1..DUE, prefix = "later", offset = 100)
    assertIs<SyncStatus.UpToDate>(h.run())
    assertTrue("gen-1" in h.audited.deleted && "base-F" in h.audited.deleted)
    assertAllDeletesProven(h)
  }

  @Test
  fun `the ON_STOP flush never compacts or cleans up`() = withCompaction { h ->
    seedBase(h)
    seedChanges(h, 1..DUE)

    val status = h.run(CycleMode.PublishOnly)

    assertIs<SyncStatus.UpToDate>(status)
    assertEquals(1, bases(h).size)
    assertEquals(emptyList(), h.audited.deleted)
    assertEquals(0, h.audited.count("download"))
  }

  @Test
  fun `a kill at every checkpoint leaves a state the next cycle completes without a second base`() {
    val kills =
        listOf(
            SyncCheckpoint.AfterStage to 1,
            SyncCheckpoint.AfterCreate to 1,
            SyncCheckpoint.AfterAcknowledge to 1,
            SyncCheckpoint.AfterCleanupDelete to 1,
            SyncCheckpoint.AfterCleanupDelete to 25,
            SyncCheckpoint.AfterCleanupDelete to DUE,
        )
    kills.forEach { (point, nth) ->
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        var reached = 0
        h.atCheckpoint = {
          if (it == point && ++reached == nth) throw CancellationException("killed at $it")
        }

        assertFailsWith<CancellationException>("$point $nth") { h.run() }

        if (point == SyncCheckpoint.AfterStage || point == SyncCheckpoint.AfterCreate) {
          assertEquals(emptyList(), h.audited.deleted, "nothing deleted before the ack $point")
        }
        assertAllDeletesProven(h)
        h.atCheckpoint = {}

        assertIs<SyncStatus.UpToDate>(h.run(), "$point $nth")

        val state = checkNotNull(h.stateStore.read())
        assertEquals(2, bases(h).size, "$point $nth: one new base only")
        assertEquals(emptySet(), changeFiles(h), "$point $nth")
        assertEquals(emptySet(), h.stateStore.cleanupIds(), "$point $nth")
        assertEquals(CompactionPhase.None, state.compactionPhase, "$point $nth")
        assertNull(state.staged, "$point $nth")
        assertEquals(state.verifiedBaseFileId, bases(h).single { it != "gen-1" }, "$point $nth")
        assertAllDeletesProven(h)
      }
    }
  }

  @Test
  fun `a change that appears while the base is created survives and stays out of its manifest`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        h.audited.onCreate = {
          h.audited.stored["late-1"] =
              foreignChange(500, listOf(movimientoAggregate("late", foreignStamp(500))))
        }

        assertIs<SyncStatus.UpToDate>(h.run())

        val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertTrue("late-1" in h.audited.stored)
        assertTrue("late-1" !in h.audited.deleted)
        assertTrue("late-1" !in checkNotNull(h.envelope(merged).base).manifest)
        assertAllDeletesProven(h)
      }

  @Test
  fun `a change that the listing has not shown yet is neither folded nor deleted`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        h.audited.stored["lag-1"] =
            foreignChange(600, listOf(movimientoAggregate("lag", foreignStamp(600))))
        h.audited.unlisted += "lag-1"

        assertIs<SyncStatus.UpToDate>(h.run())

        assertTrue("lag-1" in h.audited.stored)
        assertTrue("lag-1" !in h.audited.deleted)
        assertEquals(DUE, h.audited.deleted.size)
      }

  @Test
  fun `a listed file that is gone aborts the compaction with nothing deleted`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE - 1)
        applyChange(h, "ghost")
        h.audited.listedOnly += listedFile("ghost", size = 100)

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status)
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(1, bases(h).size)
        assertNull(h.stateStore.read()?.pause)
        assertNull(h.stateStore.read()?.staged)
        assertEquals(
            listOf(SyncReasonCode.DOWNLOAD_MISSING),
            h.telemetry.events
                .filter { it.key == SyncEventKey.COMPACTION_ABORTED }
                .map { it.reason },
        )
      }

  @Test
  fun `a change whose bytes fail their digest is quarantined and never deleted`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        val damaged = h.audited.stored.getValue("chg-9")
        h.audited.stored["chg-9"] = StoredFile(damaged.properties, damaged.bytes + 1)

        val status = h.run()

        assertEquals(SyncStatus.CouldNotVerify, status)
        assertEquals(
            mapOf("chg-9" to QuarantineReason.DigestMismatch),
            h.stateStore.quarantined(),
        )
        assertEquals(SyncPause.CouldNotVerify, h.stateStore.read()?.pause)
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(1, bases(h).size)
        assertTrue("chg-9" in h.audited.stored)

        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(emptyList(), h.audited.deleted)
      }

  @Test
  fun `a change that cannot be decoded is quarantined and never deleted`() = withCompaction { h ->
    seedBase(h)
    seedChanges(h, 1..DUE)
    val garbage = byteArrayOf(1, 2, 3, 4)
    val file = h.audited.stored.getValue("chg-9")
    h.audited.stored["chg-9"] =
        StoredFile(file.properties.copy(sha256 = cycleDigestsOf(garbage).sha256), garbage)

    assertEquals(SyncStatus.CouldNotVerify, h.run())

    assertEquals(mapOf("chg-9" to QuarantineReason.DecodeFailed), h.stateStore.quarantined())
    assertEquals(emptyList(), h.audited.deleted)
    assertTrue("chg-9" in h.audited.stored)
  }

  @Test
  fun `a base that cannot be decoded pauses without quarantine and deletes nothing`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        val garbage = byteArrayOf(9, 9, 9)
        val file = h.audited.stored.getValue("gen-1")
        h.audited.stored["gen-1"] =
            StoredFile(file.properties.copy(sha256 = cycleDigestsOf(garbage).sha256), garbage)

        assertEquals(SyncStatus.CouldNotVerify, h.run())

        assertEquals(emptyMap(), h.stateStore.quarantined())
        assertEquals(SyncPause.CouldNotVerify, h.stateStore.read()?.pause)
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(DUE + 1, h.audited.stored.size)
      }

  @Test
  fun `a forced mismatch retries once after a re-list then pauses with zero deletes`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        h.fixture.write(movimientoAggregate("local-only", ownStamp(30)))
        h.fixture.clearOutbox()
        val stored = h.audited.stored.size
        h.audited.log.clear()

        val status = h.run()

        assertEquals(SyncStatus.CouldNotVerify, status)
        assertEquals(listOf(2.seconds), h.relistDelays)
        assertEquals(3, h.audited.count("list"))
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(0, h.audited.count("create"))
        assertEquals(stored, h.audited.stored.size)
        assertEquals(SyncPause.CouldNotVerify, h.stateStore.read()?.pause)
        val event = h.telemetry.events.single { it.key == SyncEventKey.HASH_MISMATCH }
        assertEquals(mapOf(SyncCountKey.FILES to DUE + 1), event.counts)
        assertEquals(SyncStep.COMPACT, event.step)
        assertTrue("local-only" !in h.telemetry.text())
      }

  @Test
  fun `a lowered threshold compacts three changes that the default leaves alone`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..3)

        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(listOf("gen-1"), bases(h))
        assertEquals(emptyList(), h.audited.deleted)

        h.tuning = FixedTuning(CompactionThresholds(changeCount = 3))
        assertIs<SyncStatus.UpToDate>(h.run())

        val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
        assertEquals(setOf("gen-1", merged), bases(h).toSet())
        assertEquals(emptySet(), changeFiles(h))
        assertEquals(setOf("chg-1", "chg-2", "chg-3"), h.audited.deleted.toSet())
        assertAllDeletesProven(h)
      }

  @Test
  fun `a forced canonical hash mismatch pauses the compaction and deletes nothing`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..3)
        h.tuning = FixedTuning(CompactionThresholds(changeCount = 3), forceHashMismatch = true)

        assertEquals(SyncStatus.CouldNotVerify, h.run())

        assertEquals(SyncPause.CouldNotVerify, h.stateStore.read()?.pause)
        assertEquals(listOf(2.seconds), h.relistDelays)
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(listOf("gen-1"), bases(h))
        assertEquals(1, h.telemetry.events.count { it.key == SyncEventKey.HASH_MISMATCH })
      }

  @Test
  fun `a mismatch caused by listing lag succeeds on the second look`() = withCompaction { h ->
    seedBase(h)
    seedChanges(h, 1..DUE + 1)
    h.audited.unlisted += "chg-7"
    h.beforeRelist = { h.audited.unlisted.clear() }

    assertIs<SyncStatus.UpToDate>(h.run())

    val merged = checkNotNull(h.stateStore.read()?.verifiedBaseFileId)
    assertEquals(1, h.relistDelays.size)
    assertTrue("chg-7" in checkNotNull(h.envelope(merged).base).manifest)
    assertTrue("chg-7" in h.audited.deleted)
    assertEquals(emptyList(), h.telemetry.events.filter { it.key == SyncEventKey.HASH_MISMATCH })
    assertAllDeletesProven(h)
  }

  @Test
  fun `a base that fails verification is the only file removed`() = withCompaction { h ->
    seedBase(h)
    seedChanges(h, 1..DUE)
    h.audited.corruptNextCreate = true

    val status = h.run()

    assertEquals(SyncStatus.Failed("upload_mismatch", retryable = true), status)
    val audit = h.deleteAudit.single()
    assertEquals(audit.stagedId, audit.id)
    assertEquals(setOf("gen-1"), bases(h).toSet())
    assertEquals((1..DUE).map { "chg-$it" }.toSet(), changeFiles(h))
    val state = checkNotNull(h.stateStore.read())
    assertNull(state.staged)
    assertEquals("gen-1", state.verifiedBaseFileId)
    assertEquals(CompactionPhase.None, state.compactionPhase)
    assertEquals(emptySet(), h.stateStore.cleanupIds())
    assertTrue(
        h.telemetry.events.any {
          it.key == SyncEventKey.COMPACTION_ABORTED && it.reason == SyncReasonCode.VERIFY_FAILED
        }
    )
  }

  @Test
  fun `a delete that fails stays pending and the next cycle finishes it`() = withCompaction { h ->
    seedBase(h)
    seedChanges(h, 1..DUE)
    var deletes = 0
    h.atCheckpoint = {
      if (it == SyncCheckpoint.AfterCleanupDelete && ++deletes == 3) {
        h.audited.failAlways("delete", GoogleApiError.PermissionDenied)
      }
    }

    val status = h.run()

    assertEquals(SyncStatus.Failed("permission_denied", retryable = false), status)
    assertEquals(3, h.audited.deleted.size)
    assertEquals(DUE - 3, h.stateStore.cleanupIds().size)
    assertEquals(CompactionPhase.Cleaning, h.stateStore.read()?.compactionPhase)
    assertTrue(SyncBreadcrumb.Cleanup(deleted = 3, pending = DUE - 3) in h.telemetry.crumbs)
    assertEquals(DUE - 3, changeFiles(h).size)

    h.audited.failAlways("delete", null)
    h.atCheckpoint = {}

    assertIs<SyncStatus.UpToDate>(h.run())
    assertEquals(emptySet(), changeFiles(h))
    assertEquals(emptySet(), h.stateStore.cleanupIds())
    assertEquals(CompactionPhase.None, h.stateStore.read()?.compactionPhase)
    assertEquals(2, bases(h).size)
    assertAllDeletesProven(h)
  }

  @Test
  fun `a due compaction waits for the cycle after a cleanup instead of planning from a stale listing`() =
      withCompaction { h ->
        seedBase(h)
        seedChanges(h, 1..DUE)
        h.atCheckpoint = {
          if (it == SyncCheckpoint.AfterCleanupDelete && h.audited.deleted.size == 3) {
            throw CancellationException("killed")
          }
        }
        assertFailsWith<CancellationException> { h.run() }
        h.atCheckpoint = {}
        assertTrue(h.stateStore.cleanupIds().isNotEmpty())
        seedChanges(h, 1..DUE, prefix = "later", offset = 100)
        h.telemetry.events.clear()

        val status = h.run()

        assertIs<SyncStatus.UpToDate>(status, status.toString())
        assertEquals(emptyList(), h.telemetry.events)
        assertEquals(emptySet(), h.stateStore.cleanupIds())
        assertEquals(2, bases(h).size)

        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(emptyList(), h.telemetry.events)
        assertEquals(2, bases(h).size)
        assertTrue("gen-1" !in bases(h))
        assertEquals(emptySet(), changeFiles(h))
        assertAllDeletesProven(h)
      }

  @Test
  fun `a cleanup file outside the verified manifest is abandoned and never deleted`() =
      withCompaction { h ->
        stageVerifiedBase(h, manifest = setOf("m1"), cleanup = setOf("m1", "outside"))
        h.audited.stored["m1"] = foreignChange(1, listOf(movimientoAggregate("m", foreignStamp(1))))

        val status = h.run()

        assertEquals(SyncStatus.Failed("cleanup_unverified", retryable = true), status)
        assertEquals(emptyList(), h.audited.deleted)
        assertEquals(emptySet(), h.stateStore.cleanupIds())
        assertTrue("m1" in h.audited.stored)
      }

  @Test
  fun `a verified base that Drive no longer holds blocks the cleanup`() = withCompaction { h ->
    seedForeignBase(h, "other-base")
    stageVerifiedBase(h, manifest = setOf("m1"), cleanup = setOf("m1"), onDrive = false)
    h.audited.stored["m1"] = foreignChange(1, listOf(movimientoAggregate("m", foreignStamp(1))))

    val status = h.run()

    assertEquals(SyncStatus.Failed("cleanup_unverified", retryable = true), status)
    assertEquals(emptyList(), h.audited.deleted)
    assertTrue("m1" in h.audited.stored)
  }

  @Test
  fun `a verified base whose stored manifest differs blocks the cleanup`() = withCompaction { h ->
    stageVerifiedBase(
        h,
        manifest = setOf("m1"),
        cleanup = setOf("m1"),
        storedDigest = "f".repeat(64),
    )
    h.audited.stored["m1"] = foreignChange(1, listOf(movimientoAggregate("m", foreignStamp(1))))

    assertEquals(SyncStatus.Failed("cleanup_unverified", retryable = true), h.run())
    assertEquals(emptyList(), h.audited.deleted)
  }

  private fun withCompaction(block: suspend (CycleHarness) -> Unit) = withCycle { h ->
    h.realCompaction = true
    block(h)
  }

  private suspend fun seedBase(h: CycleHarness) {
    h.fixture.write(
        movimientoAggregate(
            "mov-0",
            ownStamp(1),
            children = listOf(etiquetaLink("mov-0", "tag-1", 0)),
        ),
        etiquetaAggregate("tag-1", ownStamp(2)),
        cuentaAggregate("cue-a", ownStamp(3)),
        categoriaAggregate("cat-a", ownStamp(4)),
    )
    val first = h.run()
    assertIs<SyncStatus.UpToDate>(first, first.toString())
    assertEquals(listOf("gen-1"), bases(h))
  }

  /** Changes another device published, already applied here: rows in the database and a file. */
  private suspend fun seedChanges(
      h: CycleHarness,
      numbers: IntRange,
      prefix: String = "chg",
      offset: Int = 0,
  ) {
    numbers.forEach { number ->
      val aggregates = changeContent(number + offset)
      aggregates.forEach { h.fixture.write(it) }
      h.fixture.clearOutbox()
      val id = "$prefix-$number"
      h.audited.stored[id] = foreignChange(number + offset, aggregates)
      applyChange(h, id)
    }
  }

  private fun foreignChange(index: Int, aggregates: List<SyncAggregate>): StoredFile {
    val envelope =
        SyncEnvelope(
            schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
            datasetId = CYCLE_OWNER.id,
            ownerSubject = CYCLE_OWNER.subject,
            node = FOREIGN_NODE,
            createdAt = CYCLE_NOW,
            aggregates = aggregates.sortedBy { it.key },
        )
    val encoded = assertIs<SyncEncodeResult.Encoded>(SyncCodec().encode(envelope), "change $index")
    val properties =
        SyncFileProperties(
            kind = SyncFileKind.Change,
            datasetId = CYCLE_OWNER.id,
            node = FOREIGN_NODE,
            formatVersion = SyncFileFormat.VERSION,
            sha256 = encoded.digests.sha256,
            contentHash = null,
            manifestSha256 = null,
            supersedes = emptyList(),
        )
    return StoredFile(properties, encoded.bytes)
  }

  /** A base from another device with its own content, applied here. Returns that content. */
  private suspend fun seedForeignBase(h: CycleHarness, id: String): List<SyncAggregate> {
    val content =
        listOf(
                cuentaAggregate("cue-foreign", foreignStamp(900)),
                categoriaAggregate("cat-foreign", foreignStamp(901)),
                etiquetaAggregate("tag-foreign", foreignStamp(902)),
            )
            .sortedBy { it.key }
    content.forEach { h.fixture.write(it) }
    h.fixture.clearOutbox()
    val info =
        SyncBaseInfo(
            manifest = emptyList(),
            supersedes = emptyList(),
            contentHash = CanonicalContent.hash(content.asSequence()),
        )
    val envelope =
        SyncEnvelope(
            schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
            datasetId = CYCLE_OWNER.id,
            ownerSubject = CYCLE_OWNER.subject,
            node = FOREIGN_NODE,
            createdAt = CYCLE_NOW,
            aggregates = content,
            base = info,
        )
    val encoded = assertIs<SyncEncodeResult.Encoded>(SyncCodec().encode(envelope))
    h.audited.stored[id] =
        StoredFile(
            SyncFileProperties(
                kind = SyncFileKind.Base,
                datasetId = CYCLE_OWNER.id,
                node = FOREIGN_NODE,
                formatVersion = SyncFileFormat.VERSION,
                sha256 = encoded.digests.sha256,
                contentHash = info.contentHash,
                manifestSha256 = manifestDigest(info.manifest),
                supersedes = emptyList(),
            ),
            encoded.bytes,
        )
    h.stateStore.stage(
        StagedFile(id, SyncFileKind.Base, encoded.digests),
        emptyMap(),
        StagedPlan.Empty,
    )
    h.stateStore.acknowledgeStaged(h.wall.now())
    return content
  }

  private suspend fun stageVerifiedBase(
      h: CycleHarness,
      manifest: Set<String>,
      cleanup: Set<String>,
      onDrive: Boolean = true,
      storedDigest: String = manifestDigest(manifest.toList()),
  ) {
    val plan = StagedPlan(manifest.associateWith { SyncFileKind.Change }, emptySet(), cleanup)
    h.stateStore.stage(StagedFile("vb", SyncFileKind.Base, Digests("s", "m", 1)), emptyMap(), plan)
    h.stateStore.acknowledgeStaged(h.wall.now())
    if (onDrive) {
      h.audited.stored["vb"] =
          StoredFile(
              SyncFileProperties(
                  kind = SyncFileKind.Base,
                  datasetId = CYCLE_OWNER.id,
                  node = OWN_NODE,
                  formatVersion = SyncFileFormat.VERSION,
                  sha256 = "0".repeat(64),
                  contentHash = "1".repeat(64),
                  manifestSha256 = storedDigest,
                  supersedes = emptyList(),
              ),
              byteArrayOf(1),
          )
    }
  }

  private suspend fun applyChange(h: CycleHarness, id: String) {
    val digests = cycleDigestsOf(h.audited.stored[id]?.bytes ?: byteArrayOf(0))
    h.stateStore.stage(StagedFile(id, SyncFileKind.Change, digests), emptyMap(), null)
    h.stateStore.acknowledgeStaged(h.wall.now())
  }

  private fun bases(h: CycleHarness): List<String> =
      h.audited.stored.filterValues { it.properties.kind == SyncFileKind.Base }.keys.toList()

  private fun changeFiles(h: CycleHarness): Set<String> =
      h.audited.stored.filterValues { it.properties.kind == SyncFileKind.Change }.keys.toSet()

  /** Every delete hit a file in the manifest of a base that was already verified. */
  private fun assertAllDeletesProven(h: CycleHarness) {
    h.deleteAudit.forEach { audit ->
      if (audit.id == audit.stagedId) return@forEach
      assertTrue(audit.verifiedBase != null, "no verified base when ${audit.id} was deleted")
      assertTrue(audit.id != audit.verifiedBase, "the verified base itself was deleted")
      assertTrue(
          audit.id in audit.verifiedManifest,
          "${audit.id} is not in the manifest of ${audit.verifiedBase}",
      )
    }
  }

  private fun CycleHarness.envelope(id: String): SyncEnvelope {
    val file = audited.stored.getValue(id)
    val expectation = SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, file.properties.sha256)
    return assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(file.bytes, expectation)).envelope
  }
}

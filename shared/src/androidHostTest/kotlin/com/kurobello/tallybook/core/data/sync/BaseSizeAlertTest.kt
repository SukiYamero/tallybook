package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.SizeBucket
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

private const val MIB = 1024L * 1024

class BaseSizeAlertTest {

  @Test
  fun `a base raises each threshold once, in the write that acknowledges it`() =
      withSyncDatabase { db ->
        runBlocking {
          val telemetry = RecordingSyncTelemetry()
          val verifier =
              UploadVerifier(
                  AuditedRemote(),
                  db.store,
                  telemetry,
                  SyncCheckpoints.None,
                  WallClock(),
              )
          db.store.create("subject-A", AssociationState.Ready)

          fun alert() = checkNotNull(db.store.current()).baseSizeAlert

          suspend fun acknowledge(id: String, kind: SyncFileKind, size: Long) {
            val plan = StagedPlan.Empty.takeIf { kind == SyncFileKind.Base }
            db.store.stage(StagedFile(id, kind, Digests("s", "m", size)), emptyMap(), plan)
            verifier.acknowledge()
          }

          acknowledge("base-1", SyncFileKind.Base, MIB + MIB / 2)
          assertEquals(0, alert())
          assertEquals(emptyList(), telemetry.events)

          acknowledge("base-2", SyncFileKind.Base, 2 * MIB + 1)
          assertEquals(2, alert())
          assertEquals(listOf(SyncEventKey.BASE_SIZE_2MIB), telemetry.events.map { it.key })
          assertEquals(SizeBucket.UNDER_4_MIB, telemetry.events.single().sizeBucket)

          acknowledge("base-3", SyncFileKind.Base, 3 * MIB)
          assertEquals(1, telemetry.events.size)

          acknowledge("change-1", SyncFileKind.Change, 5 * MIB)
          assertEquals(2, alert())
          assertEquals(1, telemetry.events.size)

          acknowledge("base-4", SyncFileKind.Base, 4 * MIB)
          assertEquals(4, alert())
          assertEquals(
              listOf(SyncEventKey.BASE_SIZE_2MIB, SyncEventKey.BASE_SIZE_4MIB),
              telemetry.events.map { it.key },
          )

          acknowledge("base-5", SyncFileKind.Base, 6 * MIB)
          assertEquals(2, telemetry.events.size)
        }
      }

  @Test
  fun `a base already at four mebibytes reports only the larger threshold`() =
      withSyncDatabase { db ->
        runBlocking {
          val telemetry = RecordingSyncTelemetry()
          val verifier =
              UploadVerifier(
                  AuditedRemote(),
                  db.store,
                  telemetry,
                  SyncCheckpoints.None,
                  WallClock(),
              )
          db.store.create("subject-A", AssociationState.Ready)
          db.store.stage(
              StagedFile("base-1", SyncFileKind.Base, Digests("s", "m", 4 * MIB + 5)),
              emptyMap(),
              StagedPlan.Empty,
          )

          verifier.acknowledge()

          assertEquals(listOf(SyncEventKey.BASE_SIZE_4MIB), telemetry.events.map { it.key })
          assertEquals(4, checkNotNull(db.store.current()).baseSizeAlert)
        }
      }

  @Test
  fun `acknowledging with nothing staged reports nothing`() = withSyncDatabase { db ->
    runBlocking {
      val telemetry = RecordingSyncTelemetry()
      val verifier =
          UploadVerifier(AuditedRemote(), db.store, telemetry, SyncCheckpoints.None, WallClock())
      db.store.create("subject-A", AssociationState.Ready)

      assertNull(verifier.acknowledge())
      assertEquals(emptyList(), telemetry.events)
    }
  }
}

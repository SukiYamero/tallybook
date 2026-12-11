package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.HybridChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.sync.ConvergenceCheck
import com.kurobello.tallybook.core.data.sync.CycleContext
import com.kurobello.tallybook.core.data.sync.CycleHarness
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OWN_NODE
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.StoredFile
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncCycle
import com.kurobello.tallybook.core.data.sync.SyncFileFetcher
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.withCycle
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers

internal const val EMAIL = "person@example.com"

internal class RecordedFailures : DataFailureReporter {
  val reported = mutableListOf<Pair<DataOperation, Throwable>>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    reported += operation to cause
  }
}

internal class TestHost(private val cycle: SyncCycle) : ChoiceHost {
  var epochBumps = 0
  var cycleRequests = 0
  var open = true

  override suspend fun <T> exclusively(block: suspend () -> T): T? = cycle.exclusive(block)

  override fun isOpen(): Boolean = open

  override suspend fun bumpEpoch(): DataOutcome<Unit> {
    epochBumps++
    return DataOutcome.Success(Unit)
  }

  override fun requestCycle() {
    cycleRequests++
  }
}

internal class HookedStore(private val delegate: ProtectedCopyStore) :
    ProtectedCopyStore by delegate {
  var afterSave: suspend () -> Unit = {}

  override suspend fun save(
      owner: com.kurobello.tallybook.core.model.dataset.Dataset.Google,
      bytes: ByteArray,
      at: kotlin.time.Instant,
  ): DataOutcome<ProtectedCopy.Owned> = delegate.save(owner, bytes, at).also { afterSave() }
}

internal object OwnNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(OWN_NODE)
}

/**
 * A [WholeCopyChoice] over the cycle harness' file-backed dataset, fake Drive and a real folder.
 */
internal class Rig(val h: CycleHarness, val parent: File) {
  val directory = parent.resolve(ProtectedCopyName.DIRECTORY)
  val store = HookedStore(AndroidProtectedCopyStore(directory, Dispatchers.Unconfined))
  val failures = RecordedFailures()
  val clock = HybridChangeClock(h.wall, OwnNode)
  var reseeds = 0
  lateinit var host: TestHost
  lateinit var choice: WholeCopyChoice

  suspend fun build(protectionCodec: SyncCodec): Rig {
    val userInfo =
        createGoogleHttpClient(
            MockEngine {
              respond(
                  """{"sub":"${h.owner.subject}"}""",
                  HttpStatusCode.OK,
                  headersOf(HttpHeaders.ContentType, "application/json"),
              )
            }
        )
    val tokens = VerifiedDriveTokens(h.client, h.links, GoogleApiTransport(userInfo))
    val drive = OwnerDrive(h.owner, tokens, h.audited, pause = {})
    val inspector =
        ListingInspector(
            drive,
            CycleContext(h.stateStore, clock = h.wall),
            ConvergenceCheck.None,
        )
    host = TestHost(h.cycle())
    clock.prepare { DataOutcome.Success(h.fixture.maxStamp()) }
    choice =
        WholeCopyChoice(
            email = { EMAIL },
            reader = DriveCopyReader(drive, SyncFileFetcher(drive, SyncCodec()), inspector),
            stateStore = h.stateStore,
            localStore = h.fixture.store,
            protector =
                CopyProtector(
                    h.owner,
                    protectionCodec,
                    store,
                    OwnNode,
                    h.wall,
                    Dispatchers.Unconfined,
                    failures,
                ),
            host = host,
            changeClock = clock,
            storedMax = { DataOutcome.Success(h.fixture.maxStamp()) },
            reseed = {
              reseeds++
              DataOutcome.Success(Unit)
            },
            clock = h.wall,
            failures = failures,
        )
    return this
  }

  fun protectedFiles(): List<File> = directory.listFiles().orEmpty().toList()

  fun rows(): List<SyncAggregate> = h.fixture.database.selectAllAggregates()
}

internal fun withRig(
    protectionCodec: SyncCodec = SyncCodec(),
    block: suspend (CycleHarness, Rig) -> Unit,
) = withCycle { h ->
  val parent = Files.createTempDirectory("tallybook-choice").toFile()
  try {
    block(h, Rig(h, parent).build(protectionCodec))
  } finally {
    parent.deleteRecursively()
  }
}

internal fun CycleHarness.corrupt(id: String) {
  audited.stored[id] = StoredFile(audited.stored.getValue(id).properties, byteArrayOf(9))
}

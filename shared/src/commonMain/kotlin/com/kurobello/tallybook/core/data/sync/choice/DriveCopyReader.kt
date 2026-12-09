package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.FetchOutcome
import com.kurobello.tallybook.core.data.sync.FetchResult
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.ListingInspector
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncFileFetcher
import com.kurobello.tallybook.core.data.sync.toStatus
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.ListingInput
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncMerge
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.absorbed
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.model.sync.isBase
import com.kurobello.tallybook.core.model.sync.liveOwnFiles
import com.kurobello.tallybook.core.model.sync.ownBases
import com.kurobello.tallybook.core.model.sync.withoutDeclined
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Instant

/** The newest file of a Drive copy, for the preview: when it was written and by which device. */
internal class CopySource(val createdAt: Instant, val node: String)

/**
 * What the files of this dataset that can be read add up to, with the blocking files left out: the
 * rows, and what the replacement must record about the files they came from. [declinedAbsorbed] are
 * absorbed files of a former dataset that could not be read and were left out of the fold.
 */
internal class DriveCopy(
    val aggregates: List<SyncAggregate>,
    val applied: Map<String, SyncFileKind>,
    val manifests: Map<String, List<String>>,
    val currentBases: List<String>,
    val newest: CopySource?,
    val declinedAbsorbed: Set<String>,
)

/** The files that stop the dataset, and whether the pause holds against a fresh listing. */
internal class Blocking(val fileIds: Set<String>, val choiceRequired: Boolean)

internal sealed interface DriveRead<out T> {
  class Read<out T>(val value: T) : DriveRead<T>

  /** A file that should be readable is not: nothing was changed. */
  data object Unreadable : DriveRead<Nothing>

  class Failed(val retryable: Boolean) : DriveRead<Nothing>
}

/**
 * Reads Drive for a whole-copy choice without writing anything: which files block the dataset and
 * what the rest of them hold, the absorbed files of a former dataset included (the rows this
 * database took from them are Drive's copy too). The listing and every download are fresh, never
 * the cycle's.
 */
internal class DriveCopyReader(
    private val drive: OwnerDrive,
    private val fetcher: SyncFileFetcher,
    private val inspector: ListingInspector,
) {
  private class Listed(val listing: Listing, val input: ListingInput)

  /** The blocking files of a fresh listing; no file is downloaded. */
  suspend fun blocking(): DriveRead<Blocking> =
      listed().map { Blocking(it.input.blockingFiles(), it.input.raisesChoice()) }

  /**
   * The fold of every readable file once the blocking ones are declined. An absorbed file that
   * cannot be read is blocking too, so it is left out and counted with the rest.
   */
  suspend fun fold(): DriveRead<Pair<Blocking, DriveCopy>> =
      listed().andThen { listed ->
        val blocking = Blocking(listed.input.blockingFiles(), listed.input.raisesChoice())
        val serverTime = checkNotNull(listed.listing.serverTime)
        val remaining = listed.input.remainingWithout(blocking.fileIds)
        fold(remaining, listed.input.absorbed(), listed.listing, serverTime).map {
          Blocking(blocking.fileIds + it.declinedAbsorbed, blocking.choiceRequired) to it
        }
      }

  private suspend fun listed(): DriveRead<Listed> =
      when (val call = drive.call { list(it) }) {
        is DriveCall.NoToken -> DriveRead.Failed(call.error.toStatus().retryable())
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Failure -> DriveRead.Failed(result.error.toStatus().retryable())
              is GoogleApiResult.Success ->
                  // Without Google's time no stamp can be screened, and a stamp that is not
                  // screened must never reach the local clock.
                  if (result.value.serverTime == null) {
                    DriveRead.Failed(retryable = true)
                  } else {
                    DriveRead.Read(
                        Listed(result.value, inspector.input(result.value).withoutDeclined())
                    )
                  }
            }
      }

  private suspend fun fold(
      remaining: List<SyncFile.Recognized>,
      absorbed: List<SyncFile.Recognized>,
      listing: Listing,
      serverTime: Instant,
  ): DriveRead<DriveCopy> {
    val fold = Fold(remaining.associate { it.fileId to it.kind } + listing.kinds())
    val superseded =
        remaining.filter { it.kind == SyncFileKind.Base }.flatMapTo(HashSet()) { it.supersedes }
    val bases =
        remaining
            .filter { it.kind == SyncFileKind.Base && it.fileId !in superseded }
            .sortedBy { it.fileId }
    val stopped =
        fold.addAll(bases, serverTime)
            ?: fold.addAll(fold.uncovered(remaining), serverTime)
            ?: fold.addAll(absorbed, serverTime, absorbed = true)
    return stopped ?: DriveRead.Read(fold.result(bases.map { it.fileId }))
  }

  /** Folds the files one after another so only the merged rows are held, never every envelope. */
  private inner class Fold(private val kinds: Map<String, SyncFileKind>) {
    private var rows: Map<AggregateKey, SyncAggregate> = emptyMap()
    private val read = mutableMapOf<String, SyncFileKind>()
    private val manifests = linkedMapOf<String, List<String>>()
    private val declinedAbsorbed = mutableSetOf<String>()
    private var newest: SyncEnvelope? = null

    /** `null` when every file was folded in, the read that ends the fold otherwise. */
    suspend fun addAll(
        files: List<SyncFile.Recognized>,
        serverTime: Instant,
        absorbed: Boolean = false,
    ): DriveRead<Nothing>? {
      for (file in files) {
        add(file, serverTime, absorbed)?.let {
          return it
        }
      }
      return null
    }

    /** The changes no folded base's manifest names: only these still need a download. */
    fun uncovered(remaining: List<SyncFile.Recognized>): List<SyncFile.Recognized> {
      val covered = manifests.values.flatten().toSet()
      return remaining
          .filter { it.kind == SyncFileKind.Change && it.fileId !in covered }
          .sortedBy { it.fileId }
    }

    private suspend fun add(
        file: SyncFile.Recognized,
        serverTime: Instant,
        absorbed: Boolean,
    ): DriveRead<Nothing>? =
        when (val outcome = fetcher.fetch(listOf(file), serverTime)) {
          is FetchOutcome.DriveFailure -> DriveRead.Failed(outcome.call.statusOf().retryable())
          is FetchOutcome.UpdateRequired -> DriveRead.Failed(retryable = false)
          is FetchOutcome.Fetched -> {
            when (val result = outcome.results.single()) {
              is FetchResult.Ok -> {
                merge(file, result.envelope, absorbed)
                null
              }
              // Another device deleted it since the listing: nothing is replaced on a stale view.
              is FetchResult.Missing -> DriveRead.Failed(retryable = true)
              is FetchResult.Unreadable -> unreadable(file, result, absorbed)
            }
          }
        }

    // An absorbed file that cannot be read is declined, like a blocking base, so the choice can
    // complete without it. A stamp still ahead of Google's time is the exception: it becomes
    // readable, so declining it would drop its rows for good.
    private fun unreadable(
        file: SyncFile.Recognized,
        result: FetchResult.Unreadable,
        absorbed: Boolean,
    ): DriveRead<Nothing>? =
        when {
          !absorbed -> DriveRead.Unreadable
          result.reason == QuarantineReason.FutureStamp -> DriveRead.Failed(retryable = true)
          else -> {
            declinedAbsorbed += file.fileId
            null
          }
        }

    private fun merge(file: SyncFile.Recognized, envelope: SyncEnvelope, absorbed: Boolean) {
      rows = SyncMerge.merge(rows, envelope.aggregates.asSequence()).aggregates
      read[file.fileId] = file.kind
      envelope.base?.let { manifests[file.fileId] = it.manifest }
      // The preview describes the dataset's own newest file, and a copy of nothing but absorbed
      // rows is not a Drive copy to replace this phone's rows with.
      if (!absorbed && newest?.let { it.createdAt >= envelope.createdAt } != true) newest = envelope
    }

    fun result(currentBases: List<String>): DriveCopy =
        DriveCopy(
            aggregates = rows.values.sortedBy { it.key },
            applied =
                manifests.values.flatten().associateWith { kinds[it] ?: SyncFileKind.Change } +
                    read,
            manifests = manifests,
            currentBases = currentBases,
            newest = newest?.let { CopySource(it.createdAt, it.node) },
            declinedAbsorbed = declinedAbsorbed,
        )
  }
}

private fun Listing.kinds(): Map<String, SyncFileKind> =
    files.filterIsInstance<SyncFile.Recognized>().associate { it.fileId to it.kind }

/**
 * The bases that stop this dataset: a base listed with unreadable properties, and a base of this
 * dataset that was quarantined for any reason but a stamp still ahead of Google's time. Declined
 * files are already out of [this].
 */
private fun ListingInput.blockingFiles(): Set<String> {
  val unreadable = files.filter { it is SyncFile.Unreadable && it.isBase() }.map { it.fileId }
  val quarantinedBases =
      ownBases()
          .filter { base ->
            quarantined[base.fileId].let { it != null && it != QuarantineReason.FutureStamp }
          }
          .map { it.fileId }
  return (unreadable + quarantinedBases).toSet()
}

/** Whether a fresh listing still stops the dataset for a choice; any other decision does not. */
private fun ListingInput.raisesChoice(): Boolean = analyze(this) is ListingDecision.ChoiceRequired

/**
 * The files of this dataset that take part in the fold: [this] with [blocking] declined as well,
 * and nothing else quarantined. A declined base's `supersedes` is ignored, so the bases it claimed
 * stay current.
 */
private fun ListingInput.remainingWithout(blocking: Set<String>): List<SyncFile.Recognized> =
    copy(quarantined = quarantined + blocking.associateWith { QuarantineReason.Declined })
        .withoutDeclined()
        .liveOwnFiles()

private fun SyncStatus.retryable(): Boolean = this !is SyncStatus.Failed || retryable

private fun DriveCall<*>.statusOf(): SyncStatus =
    when (this) {
      is DriveCall.NoToken -> error.toStatus()
      is DriveCall.Completed ->
          (result as? GoogleApiResult.Failure)?.error?.toStatus() ?: SyncStatus.Offline
    }

private inline fun <T, R> DriveRead<T>.map(transform: (T) -> R): DriveRead<R> = andThen {
  DriveRead.Read(transform(it))
}

private inline fun <T, R> DriveRead<T>.andThen(next: (T) -> DriveRead<R>): DriveRead<R> =
    when (this) {
      is DriveRead.Read -> next(value)
      DriveRead.Unreadable -> DriveRead.Unreadable
      is DriveRead.Failed -> this
    }

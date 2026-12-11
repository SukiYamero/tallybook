package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Instant

/** What fetching a list of files came to. */
internal sealed interface FetchOutcome {
  /**
   * One result per file read, in the order requested. [deferred] are the files after the last one
   * read, left unrequested because the decoded size reached the caller's budget.
   */
  class Fetched(
      val results: List<FetchResult>,
      val deferred: List<SyncFile.Recognized> = emptyList(),
  ) : FetchOutcome

  /** A token or Drive error: the caller maps it with its own context. */
  class DriveFailure(val call: DriveCall<*>) : FetchOutcome

  /** A file needs a newer app; nothing is quarantined and no file after it was fetched. */
  class UpdateRequired(val fileId: String) : FetchOutcome
}

internal sealed interface FetchResult {
  val file: SyncFile.Recognized

  class Ok(override val file: SyncFile.Recognized, val envelope: SyncEnvelope) : FetchResult

  /** Drive answered 404 for the ID: another device deleted it. */
  class Missing(override val file: SyncFile.Recognized) : FetchResult

  /**
   * The file cannot be applied. [code] is the decode failure, when there was one; [maxStampMillis]
   * is set for [QuarantineReason.FutureStamp] so that the quarantine can release itself.
   */
  class Unreadable(
      override val file: SyncFile.Recognized,
      val reason: QuarantineReason,
      val code: SyncDecodeError? = null,
      val maxStampMillis: Long? = null,
  ) : FetchResult
}

/**
 * Downloads other devices' files and turns each into a verified envelope, or the reason it cannot
 * be read, without touching the database: the caller quarantines, pauses and reports. It holds no
 * dataset-scope state, so a private join can build one over its own [OwnerDrive].
 */
internal class SyncFileFetcher(private val drive: OwnerDrive, private val codec: SyncCodec) {

  /**
   * Files are read one after another, so a caller passes at most the files of one apply batch. The
   * decoded envelopes stay in memory until the caller commits them: once the files read so far
   * inflate to [decodedBudget] bytes the rest is [FetchOutcome.Fetched.deferred]. The file that
   * crosses the budget is kept, so every call makes progress.
   */
  suspend fun fetch(
      files: List<SyncFile.Recognized>,
      serverTime: Instant,
      decodedBudget: Long = Long.MAX_VALUE,
  ): FetchOutcome {
    val results = ArrayList<FetchResult>(files.size)
    var decoded = 0L
    for (file in files) {
      if (results.isNotEmpty() && decoded >= decodedBudget) break
      when (val read = read(file, serverTime)) {
        is Read.Done -> {
          results += read.result
          decoded += read.inflatedBytes
        }
        is Read.Stop -> return read.outcome
      }
    }
    return FetchOutcome.Fetched(results, deferred = files.drop(results.size))
  }

  private sealed interface Read {
    /** [inflatedBytes] is what the kept envelope was inflated from; zero for a file not kept. */
    class Done(val result: FetchResult, val inflatedBytes: Long = 0) : Read

    class Stop(val outcome: FetchOutcome) : Read
  }

  private sealed interface Download {
    class Bytes(val bytes: ByteArray) : Download

    class Settled(val result: FetchResult) : Download

    class Failed(val call: DriveCall<*>) : Download
  }

  private suspend fun read(file: SyncFile.Recognized, serverTime: Instant): Read {
    val first = attempt(file, serverTime)
    // A transient transport corruption must not quarantine a good file: one more download decides.
    return if (first.isDigestMismatch()) attempt(file, serverTime) else first
  }

  private fun Read.isDigestMismatch(): Boolean =
      this is Read.Done &&
          result is FetchResult.Unreadable &&
          result.code == SyncDecodeError.DigestMismatch

  private suspend fun attempt(file: SyncFile.Recognized, serverTime: Instant): Read =
      when (val downloaded = download(file)) {
        is Download.Bytes -> decode(file, downloaded.bytes, serverTime)
        is Download.Settled -> Read.Done(downloaded.result)
        is Download.Failed -> Read.Stop(FetchOutcome.DriveFailure(downloaded.call))
      }

  private suspend fun download(file: SyncFile.Recognized): Download {
    val call = drive.call { download(it, file.fileId, SyncCodec.DEFAULT_MAX_BYTES) }
    val result = (call as? DriveCall.Completed)?.result
    return when {
      result is GoogleApiResult.Success -> Download.Bytes(result.value)
      result is GoogleApiResult.Failure && result.error == GoogleApiError.NotFound ->
          Download.Settled(FetchResult.Missing(file))
      // A media download is never parsed, so its only InvalidResponse is a body above the cap.
      result is GoogleApiResult.Failure && result.error == GoogleApiError.InvalidResponse ->
          Download.Settled(FetchResult.Unreadable(file, QuarantineReason.TooLarge))
      else -> Download.Failed(call)
    }
  }

  private fun decode(file: SyncFile.Recognized, bytes: ByteArray, serverTime: Instant): Read {
    val expected = SyncExpectation(drive.owner.subject, file.datasetId, file.sha256)
    return when (val decoded = codec.decode(bytes, expected)) {
      is SyncDecodeResult.Decoded -> {
        val screened = screen(file, decoded.envelope, serverTime)
        Read.Done(screened, if (screened is FetchResult.Ok) decoded.inflatedBytes else 0)
      }
      is SyncDecodeResult.Failed -> failed(file, decoded.error)
    }
  }

  private fun failed(file: SyncFile.Recognized, error: SyncDecodeError): Read =
      when (error) {
        SyncDecodeError.UpdateRequired -> Read.Stop(FetchOutcome.UpdateRequired(file.fileId))
        SyncDecodeError.WrongOwner,
        SyncDecodeError.WrongDataset ->
            Read.Done(FetchResult.Unreadable(file, QuarantineReason.WrongOwner, error))
        SyncDecodeError.DigestMismatch ->
            Read.Done(FetchResult.Unreadable(file, QuarantineReason.DigestMismatch, error))
        else -> Read.Done(FetchResult.Unreadable(file, QuarantineReason.DecodeFailed, error))
      }

  /** The listing's properties must hold in the bytes, and no stamp may be ahead of the bound. */
  private fun screen(
      file: SyncFile.Recognized,
      envelope: SyncEnvelope,
      serverTime: Instant,
  ): FetchResult =
      when {
        !matchesListing(file, envelope) ->
            FetchResult.Unreadable(file, QuarantineReason.DecodeFailed, SyncDecodeError.Malformed)
        StampBound.exceeds(envelope.aggregates, serverTime) ->
            FetchResult.Unreadable(
                file,
                QuarantineReason.FutureStamp,
                maxStampMillis = StampBound.maxStamp(envelope.aggregates)?.epochMillis,
            )
        else -> FetchResult.Ok(file, envelope)
      }

  private fun matchesListing(file: SyncFile.Recognized, envelope: SyncEnvelope): Boolean {
    val base = envelope.base
    return envelope.kind == file.kind &&
        (base == null || file.manifestSha256 == manifestDigest(base.manifest))
  }
}

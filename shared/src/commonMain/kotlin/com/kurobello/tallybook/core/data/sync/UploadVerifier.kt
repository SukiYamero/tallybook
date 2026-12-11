package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.SizeBucket
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.time.Clock

private const val BASE_ALERT_4_MIB = 4

internal sealed interface VerifyResult {
  data object Match : VerifyResult

  data object Mismatch : VerifyResult

  data object Missing : VerifyResult

  /** The check could not run; nothing is known about the bytes Drive holds. */
  data class Failed(val error: GoogleApiError) : VerifyResult
}

internal sealed interface ReconcileResult {
  /** [file] is what was acknowledged, `null` when nothing was staged. */
  data class Acknowledged(val file: StagedFile?) : ReconcileResult

  data object Discarded : ReconcileResult

  /** Everything stays staged; the next cycle starts from the same state. */
  data class Pending(val error: GoogleApiError) : ReconcileResult
}

/** The check that decided a verification; its reason code is what telemetry reports. */
private enum class Branch(val reason: SyncReasonCode) {
  Md5(SyncReasonCode.MD5_CHECKSUM),
  Sha256(SyncReasonCode.SHA256_CHECKSUM),
  Download(SyncReasonCode.DOWNLOAD_DIGEST),
}

/**
 * Decides whether the bytes Drive holds are the bytes this device staged, and settles a staged
 * upload whose outcome is unknown. It never deletes anything but the staged file itself.
 *
 * The chain, fixed by the device evidence: `md5Checksum` + `size`, else `sha256Checksum` + `size`,
 * else a metadata `size` check plus a download and a local SHA-256. The first two need no request
 * beyond the create response, so the default path is free. One verifier serves one cycle at a time.
 */
internal class UploadVerifier(
    private val remote: SyncRemote,
    private val stateStore: SyncStateStore,
    private val telemetry: SyncTelemetry = SyncTelemetry.None,
    private val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
    private val clock: Clock = Clock.System,
) {
  // A mismatch found by verify and again by the reconcile that follows is one signal, not two.
  private var reportedFileId: String? = null

  /**
   * Checks the file [fileId] against [staged]. [created] is the create response when there is one;
   * its checksums are used first, and metadata is read only when they cannot decide.
   */
  suspend fun verify(
      grant: DriveAccessGrant,
      created: SyncFile.Recognized?,
      fileId: String,
      staged: Digests,
  ): VerifyResult {
    val fromCreate = created?.let { checksumVerdict(it, staged) }
    if (fromCreate != null) return conclude(fileId, fromCreate)
    return when (val result = remote.metadata(grant, fileId)) {
      is GoogleApiResult.Failure -> VerifyResult.Failed(result.error)
      is GoogleApiResult.Success -> verifyMetadata(grant, result.value, fileId, staged)
    }
  }

  private suspend fun verifyMetadata(
      grant: DriveAccessGrant,
      file: SyncFile?,
      fileId: String,
      staged: Digests,
  ): VerifyResult =
      when (file) {
        null -> VerifyResult.Missing
        // A file we created always carries its properties; without them it is not our upload.
        !is SyncFile.Recognized -> mismatch(fileId, SyncReasonCode.VERIFY_FAILED)
        else ->
            checksumVerdict(file, staged)?.let { conclude(fileId, it) }
                ?: verifyByDownload(grant, file, fileId, staged)
      }

  /**
   * Settles the staged upload, if any: acknowledged when Drive holds exactly its bytes, discarded
   * when Drive does not hold it or holds something else (deleted first), left staged when the
   * outcome cannot be established. Each step is a single persisted change, so a kill anywhere
   * repeats the same decision from the same state.
   */
  suspend fun reconcileStaged(grant: DriveAccessGrant): ReconcileResult {
    val staged = stateStore.read()?.staged ?: return ReconcileResult.Acknowledged(null)
    return when (val result = verify(grant, null, staged.fileId, staged.digests)) {
      VerifyResult.Match -> ReconcileResult.Acknowledged(acknowledge())
      VerifyResult.Missing -> discard()
      VerifyResult.Mismatch -> deleteThenDiscard(grant, staged.fileId)
      is VerifyResult.Failed -> ReconcileResult.Pending(result.error)
    }
  }

  /**
   * Acknowledges the staged file, whose bytes the caller has verified, and reports a base that
   * first crossed a size threshold. Returns the settled file, `null` when nothing was staged.
   */
  suspend fun acknowledge(): StagedFile? {
    val settled = stateStore.settleStaged(clock.now())
    settled.crossedLevel?.let { level ->
      val key =
          if (level >= BASE_ALERT_4_MIB) SyncEventKey.BASE_SIZE_4MIB
          else SyncEventKey.BASE_SIZE_2MIB
      telemetry.event(
          SyncReport(key, sizeBucket = settled.file?.let { SizeBucket.of(it.digests.size) })
      )
    }
    checkpoints.reached(SyncCheckpoint.AfterAcknowledge)
    return settled.file
  }

  private suspend fun discard(): ReconcileResult {
    stateStore.clearStaged()
    return ReconcileResult.Discarded
  }

  private suspend fun deleteThenDiscard(grant: DriveAccessGrant, fileId: String): ReconcileResult =
      when (val deleted = remote.delete(grant, fileId)) {
        is GoogleApiResult.Failure -> ReconcileResult.Pending(deleted.error)
        is GoogleApiResult.Success -> {
          // A kill here leaves the ID staged and already gone: the next reconcile sees a 404.
          checkpoints.reached(SyncCheckpoint.AfterStagedDelete)
          discard()
        }
      }

  private fun conclude(fileId: String, verdict: Verdict): VerifyResult =
      if (verdict.matches) VerifyResult.Match else mismatch(fileId, verdict.branch.reason)

  private fun mismatch(fileId: String, reason: SyncReasonCode): VerifyResult {
    report(fileId, reason)
    return VerifyResult.Mismatch
  }

  private fun report(fileId: String, reason: SyncReasonCode) {
    if (reportedFileId == fileId) return
    reportedFileId = fileId
    telemetry.event(
        SyncReport(SyncEventKey.UPLOAD_VERIFY_FAILED, reason = reason, step = SyncStep.VERIFY)
    )
  }

  private suspend fun verifyByDownload(
      grant: DriveAccessGrant,
      file: SyncFile.Recognized,
      fileId: String,
      staged: Digests,
  ): VerifyResult {
    if (file.size != null && file.size != staged.size) {
      return mismatch(fileId, SyncReasonCode.DIGEST_MISMATCH)
    }
    // One byte of headroom: a larger file downloads and fails the size check instead of the cap.
    return when (val result = remote.download(grant, fileId, staged.size + 1)) {
      is GoogleApiResult.Failure ->
          if (result.error == GoogleApiError.NotFound) {
            VerifyResult.Missing.also { report(fileId, SyncReasonCode.DOWNLOAD_MISSING) }
          } else {
            VerifyResult.Failed(result.error)
          }
      is GoogleApiResult.Success ->
          if (result.value.matches(staged)) VerifyResult.Match
          else mismatch(fileId, Branch.Download.reason)
    }
  }
}

private class Verdict(val branch: Branch, val matches: Boolean)

private fun checksumVerdict(file: SyncFile.Recognized, staged: Digests): Verdict? {
  val size = file.size ?: return null
  val sameSize = size == staged.size
  return when {
    file.md5Checksum != null ->
        Verdict(Branch.Md5, sameSize && file.md5Checksum.equals(staged.md5, ignoreCase = true))
    file.sha256Checksum != null ->
        Verdict(
            Branch.Sha256,
            sameSize && file.sha256Checksum.equals(staged.sha256, ignoreCase = true),
        )
    else -> null
  }
}

private fun ByteArray.matches(staged: Digests): Boolean =
    size.toLong() == staged.size &&
        sha256Digest().also { it.update(this) }.hex().equals(staged.sha256, ignoreCase = true)

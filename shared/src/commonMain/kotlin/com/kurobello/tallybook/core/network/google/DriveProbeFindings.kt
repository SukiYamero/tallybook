package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import io.ktor.http.HttpStatusCode
import okio.ByteString.Companion.encodeUtf8

/**
 * What one `files.list` form returned: its [status], whether the probe file was in it, and how
 * many.
 */
internal class ListObservation(val status: HttpStatusCode, val found: Boolean, val listed: Int) {
  val label: String
    get() =
        when {
          status != HttpStatusCode.OK -> "http${status.value}"
          found -> "found"
          else -> "missing"
        }
}

private enum class DigestCheck(val label: String) {
  Match("match"),
  Mismatch("mismatch"),
  Absent("absent"),
}

internal fun createChecksumsResult(reply: DriveReply): DriveProbeResult {
  if (reply.status != HttpStatusCode.OK) {
    return DriveProbeResult(
        DriveProbeBehavior.CreateChecksums,
        DriveProbeVerdict.Inconclusive,
        "status=${reply.status.value}",
    )
  }
  val created = probeJson.decodeFromString<ProbeCreatedFile>(reply.body)
  val bytes = DriveProbeProtocol.CONTENT.encodeUtf8()
  val md5 = created.md5Checksum.checkAgainst(bytes.md5().hex())
  val sha256 = created.sha256Checksum.checkAgainst(bytes.sha256().hex())
  val size =
      when (created.size?.toLongOrNull()) {
        null -> DigestCheck.Absent
        bytes.size.toLong() -> DigestCheck.Match
        else -> DigestCheck.Mismatch
      }
  val echoed =
      created.appProperties?.get(DriveProbeProtocol.KIND_KEY) == DriveProbeProtocol.KIND_VALUE
  val verified =
      DigestCheck.Match in setOf(md5, sha256) &&
          DigestCheck.Mismatch !in setOf(md5, sha256) &&
          size == DigestCheck.Match
  return DriveProbeResult(
      DriveProbeBehavior.CreateChecksums,
      if (verified) DriveProbeVerdict.Confirmed else DriveProbeVerdict.NotConfirmed,
      "status=${reply.status.value} md5=${md5.label} sha256=${sha256.label} size=${size.label} " +
          "appProperties=${if (echoed) "echoed" else "missing"}",
  )
}

internal fun duplicateIdResult(status: HttpStatusCode, settled: ListObservation): DriveProbeResult {
  val rejected = status == HttpStatusCode.Conflict && settled.listed <= 1
  return DriveProbeResult(
      DriveProbeBehavior.DuplicateId,
      if (rejected) DriveProbeVerdict.Confirmed else DriveProbeVerdict.NotConfirmed,
      "status=${status.value} probeFilesListed=${settled.listed}",
  )
}

internal fun listingResult(
    immediate: ListObservation,
    settled: ListObservation,
    keyOnly: ListObservation,
    either: ListObservation,
): DriveProbeResult =
    DriveProbeResult(
        DriveProbeBehavior.ListByAppProperties,
        if (settled.found) DriveProbeVerdict.Confirmed else DriveProbeVerdict.NotConfirmed,
        "valueRightAfterCreate=${immediate.label} valueAfterDuplicate=${settled.label} " +
            "keyOnly=${keyOnly.label} orOfTwo=${either.label}",
    )

internal fun clearTokenResult(
    cleared: GoogleAccessResult<Unit>,
    staleStatus: HttpStatusCode,
    renewed: RenewedToken,
): DriveProbeResult {
  val clearedLabel = cleared.label()
  return when (renewed) {
    is RenewedToken.Failed ->
        DriveProbeResult(
            DriveProbeBehavior.ClearToken,
            DriveProbeVerdict.NotConfirmed,
            "clearToken=$clearedLabel requestWithClearedToken=${staleStatus.value} " +
                "reauthorize=${renewed.error.name}",
        )
    is RenewedToken.Issued ->
        DriveProbeResult(
            DriveProbeBehavior.ClearToken,
            if (
                cleared is GoogleAccessResult.Success &&
                    renewed.changed &&
                    renewed.status == HttpStatusCode.OK
            ) {
              DriveProbeVerdict.Confirmed
            } else {
              DriveProbeVerdict.NotConfirmed
            },
            "clearToken=$clearedLabel requestWithClearedToken=${staleStatus.value} " +
                "reauthorize=ok tokenChanged=${renewed.changed} " +
                "requestWithNewToken=${renewed.status.value}",
        )
  }
}

/** What re-authorizing after a cleared token produced: a working request or the error. */
internal sealed interface RenewedToken {
  class Issued(val changed: Boolean, val status: HttpStatusCode) : RenewedToken

  class Failed(val error: GoogleAccessError) : RenewedToken
}

private fun String?.checkAgainst(expectedHex: String): DigestCheck =
    when {
      this == null -> DigestCheck.Absent
      equals(expectedHex, ignoreCase = true) -> DigestCheck.Match
      else -> DigestCheck.Mismatch
    }

private fun GoogleAccessResult<Unit>.label(): String =
    when (this) {
      is GoogleAccessResult.Success -> "ok"
      is GoogleAccessResult.Failure -> error.name
    }

package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException

/** The Drive/auth behaviors that stage 2 of the backup builds on, one result each. */
internal enum class DriveProbeBehavior {
  CreateChecksums,
  DuplicateId,
  ListByAppProperties,
  ClearToken,
  DateHeader,
}

/** [Inconclusive] means the probe could not observe the behavior, not that it does not hold. */
internal enum class DriveProbeVerdict {
  Confirmed,
  NotConfirmed,
  Inconclusive,
}

/** [observation] holds only statuses and match flags; it never carries tokens, IDs or digests. */
internal data class DriveProbeResult(
    val behavior: DriveProbeBehavior,
    val verdict: DriveProbeVerdict,
    val observation: String,
) {
  fun logLine(): String = "${behavior.name} ${verdict.name} $observation"
}

/** [leftoverFiles] counts probe files that could not be deleted from `appDataFolder`. */
internal data class DriveProbeReport(
    val results: List<DriveProbeResult>,
    val leftoverFiles: Int,
)

internal fun interface DriveProbeRunner {
  suspend fun run(account: GoogleAccount): GoogleAccessResult<DriveProbeReport>
}

internal fun interface DriveProbeLog {
  fun line(message: String)
}

private val fileBehaviors =
    listOf(
        DriveProbeBehavior.CreateChecksums,
        DriveProbeBehavior.DuplicateId,
        DriveProbeBehavior.ListByAppProperties,
    )

/**
 * Debug-only check of the Drive and token behaviors stage 2 relies on, run against the linked
 * account's `appDataFolder` with fixed non-financial bytes tagged `tallybookKind=probe`. It deletes
 * its own files, and any a previous run left behind, and is removed once `DriveSyncRemote` covers
 * the same calls.
 */
internal class DriveContractProbe(
    private val client: HttpClient,
    private val access: GoogleAccessClient,
    private val clock: Clock,
    private val log: DriveProbeLog,
) : DriveProbeRunner, AutoCloseable {
  private val ping = DriveProbeProtocol.listQuery(null)

  override suspend fun run(account: GoogleAccount): GoogleAccessResult<DriveProbeReport> {
    val grant =
        when (val authorization = authorize(account)) {
          is GoogleAccessResult.Failure -> return authorization
          is GoogleAccessResult.Success -> authorization.value
        }
    val drive = DriveCalls(client, clock)
    val findings = mutableMapOf<DriveProbeBehavior, DriveProbeResult>()
    val leftovers = Leftovers()
    val token = grant.accessToken
    observed(findings, fileBehaviors) {
      purgeProbeFiles(drive, token, leftovers)
      try {
        probeFileContract(drive, token, findings, leftovers)
      } finally {
        withContext(NonCancellable) { deleteTracked(drive, token, leftovers) }
      }
    }
    observed(findings, listOf(DriveProbeBehavior.ClearToken)) {
      findings[DriveProbeBehavior.ClearToken] = probeClearToken(drive, account, grant)
    }
    findings[DriveProbeBehavior.DateHeader] = drive.dateResult()

    val results =
        DriveProbeBehavior.entries.map { behavior ->
          findings[behavior]
              ?: DriveProbeResult(behavior, DriveProbeVerdict.Inconclusive, "not run")
        }
    results.forEach { log.line(it.logLine()) }
    log.line("Cleanup leftoverFiles=${leftovers.count}")
    return GoogleAccessResult.Success(DriveProbeReport(results, leftovers.count))
  }

  private suspend fun authorize(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> {
    val authorization = access.authorizeDrive(account)
    val grant = (authorization as? GoogleAccessResult.Success)?.value ?: return authorization
    val error =
        when {
          !grant.grantedScopes.containsAll(GoogleScopes.driveAccess) ->
              GoogleAccessError.PermissionDenied
          grant.accessToken.isBlank() -> GoogleAccessError.Unauthorized
          else -> null
        }
    return if (error == null) authorization else GoogleAccessResult.Failure(error)
  }

  private suspend fun purgeProbeFiles(drive: DriveCalls, token: String, leftovers: Leftovers) {
    val listing =
        drive.call(
            HttpMethod.Get,
            DriveProbeProtocol.FILES_PATH,
            token,
            DriveProbeProtocol.listQuery(DriveProbeProtocol.VALUE_QUERY),
        )
    if (listing.status != HttpStatusCode.OK) return
    probeJson.decodeFromString<ProbeFileList>(listing.body).files.forEach { file ->
      if (!drive.deleteFile(token, file.id)) leftovers.count++
    }
  }

  private suspend fun probeFileContract(
      drive: DriveCalls,
      token: String,
      findings: MutableMap<DriveProbeBehavior, DriveProbeResult>,
      leftovers: Leftovers,
  ) {
    val fileId = drive.generateId(token)
    leftovers.tracked = fileId
    val create = drive.createFile(token, fileId)
    findings[DriveProbeBehavior.CreateChecksums] = createChecksumsResult(create)
    if (create.status != HttpStatusCode.OK) throw ProbeAbort("create http=${create.status.value}")

    val valueQuery = DriveProbeProtocol.VALUE_QUERY
    val immediate = drive.listObservation(token, valueQuery, fileId)
    val duplicate = drive.createFile(token, fileId)
    val settled = drive.listObservation(token, valueQuery, fileId)
    findings[DriveProbeBehavior.DuplicateId] = duplicateIdResult(duplicate.status, settled)
    val keyOnly = drive.listObservation(token, DriveProbeProtocol.KEY_QUERY, fileId)
    val either = drive.listObservation(token, DriveProbeProtocol.OR_QUERY, fileId)
    findings[DriveProbeBehavior.ListByAppProperties] =
        listingResult(immediate, settled, keyOnly, either)
  }

  private suspend fun deleteTracked(drive: DriveCalls, token: String, leftovers: Leftovers) {
    val id = leftovers.tracked ?: return
    val deleted =
        try {
          drive.deleteFile(token, id)
        } catch (_: HttpRequestTimeoutException) {
          false
        } catch (_: IOException) {
          false
        }
    if (deleted) leftovers.tracked = null else leftovers.count++
  }

  private suspend fun probeClearToken(
      drive: DriveCalls,
      account: GoogleAccount,
      staleGrant: DriveAccessGrant,
  ): DriveProbeResult {
    val staleToken = staleGrant.accessToken
    val cleared = access.clearToken(staleGrant)
    val staleStatus =
        drive.call(HttpMethod.Get, DriveProbeProtocol.FILES_PATH, staleToken, ping).status
    val renewed =
        when (val authorization = authorize(account)) {
          is GoogleAccessResult.Failure -> RenewedToken.Failed(authorization.error)
          is GoogleAccessResult.Success -> {
            val renewedToken = authorization.value.accessToken
            val status =
                drive.call(HttpMethod.Get, DriveProbeProtocol.FILES_PATH, renewedToken, ping).status
            RenewedToken.Issued(changed = renewedToken != staleToken, status = status)
          }
        }
    return clearTokenResult(cleared, staleStatus, renewed)
  }

  override fun close() {
    client.close()
  }
}

/** [tracked] is the file still to delete; [count] the probe files known to remain in Drive. */
private class Leftovers {
  var count = 0
  var tracked: String? = null
}

/**
 * Records [reason] for every behavior in [behaviors] still without a result when a call fails, so
 * one broken request leaves the other findings intact.
 */
private suspend fun observed(
    findings: MutableMap<DriveProbeBehavior, DriveProbeResult>,
    behaviors: List<DriveProbeBehavior>,
    block: suspend () -> Unit,
) {
  val reason =
      try {
        block()
        return
      } catch (abort: ProbeAbort) {
        abort.reason
      } catch (_: HttpRequestTimeoutException) {
        "request timed out"
      } catch (_: IOException) {
        "network error"
      } catch (_: SerializationException) {
        "unreadable response"
      }
  behaviors.forEach { behavior ->
    findings.getOrPut(behavior) {
      DriveProbeResult(behavior, DriveProbeVerdict.Inconclusive, "aborted: $reason")
    }
  }
}

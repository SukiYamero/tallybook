package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeErasureGateway : ErasureGateway {
  val network = MutableStateFlow(true)
  override val online = network

  val linkedOwner = MutableStateFlow<Dataset.Google?>(A_DATASET)
  override val owner = linkedOwner

  val resumeFailureSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
  override val resumeFailures = resumeFailureSignals

  var preflightResult: (() -> ErasePreflight)? = null
  var preflightCalls = 0
    private set

  var reauthResult: suspend (Dataset.Google) -> GoogleAccessResult<GoogleAccount> = {
    GoogleAccessResult.Success(ACCOUNT_A)
  }
  val reauthOwners = mutableListOf<Dataset.Google>()

  var eraseResult: CompletableDeferred<ErasureOutcome?> = CompletableDeferred(ErasureOutcome.Erased)
  var eraseCalls = 0
    private set

  var resumeRetries = 0
    private set

  override suspend fun preflight(): ErasePreflight {
    preflightCalls++
    preflightResult?.let {
      return it()
    }
    return ErasePreflight.Ready(A_DATASET)
  }

  override suspend fun reauthenticate(owner: Dataset.Google): GoogleAccessResult<GoogleAccount> {
    reauthOwners += owner
    return reauthResult(owner)
  }

  override fun erase(): Deferred<ErasureOutcome?> {
    eraseCalls++
    return eraseResult
  }

  override fun retryResume() {
    resumeRetries++
  }
}

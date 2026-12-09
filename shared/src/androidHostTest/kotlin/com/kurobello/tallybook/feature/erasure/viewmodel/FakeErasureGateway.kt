package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow

internal class FakeErasureGateway : ErasureGateway {
  override val transition = MutableStateFlow<TransitionState>(TransitionState.Idle(null))
  override val markedOwners = MutableStateFlow<List<Dataset.Google>>(emptyList())
  override val linkedSubject = MutableStateFlow<String?>(ACCOUNT_A.subject)
  val network = MutableStateFlow(true)
  override val online = network

  var facts = RetainedFacts(hasProtectedCopy = false, guestCopy = GuestCopyState.NotPending)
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

  var email: String? = "a@example.com"
  var signOuts = 0
    private set

  override suspend fun linkedEmail(): String? = email

  override suspend fun signOutLinkedAccount() {
    if (linkedSubject.value != null) signOuts++
  }

  override suspend fun preflight(): ErasePreflight {
    preflightCalls++
    preflightResult?.let {
      return it()
    }
    return if (network.value) ErasePreflight.Ready(A_DATASET, facts) else ErasePreflight.Offline
  }

  override suspend fun reauthenticate(owner: Dataset.Google): GoogleAccessResult<GoogleAccount> {
    reauthOwners += owner
    return reauthResult(owner)
  }

  override fun erase(): Deferred<ErasureOutcome?> {
    eraseCalls++
    return eraseResult
  }
}

package com.kurobello.tallybook.feature.erasure.viewmodel

/** One-shot work the host does on the platform for the view model. */
internal sealed interface ErasureEffect {
  /** Opens the sign-in flow, so the person can finish an erasure with the account that owns it. */
  data object OpenSignIn : ErasureEffect
}

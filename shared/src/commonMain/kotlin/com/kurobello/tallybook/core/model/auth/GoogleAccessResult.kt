package com.kurobello.tallybook.core.model.auth

sealed interface GoogleAccessResult<out T> {
  data class Success<T>(val value: T) : GoogleAccessResult<T>

  data class Failure(val error: GoogleAccessError) : GoogleAccessResult<Nothing>
}

enum class GoogleAccessError {
  ConfigurationMissing,
  Cancelled,
  Busy,
  Unavailable,
  PermissionDenied,
  IdentityMismatch,
  AnotherAccountRetained,
  InvalidResponse,
  Network,
  Unauthorized,
  RateLimited,
  RemoteFailure,
  CleanupPending,
  LocalStorage,

  /** Drive access needs the person's consent again; only a foreground user action can obtain it. */
  ConsentRequired,
}

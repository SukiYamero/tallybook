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
  InvalidResponse,
  Network,
  Unauthorized,
  RateLimited,
  RemoteFailure,
  CleanupPending,
  LocalStorage,

  /**
   * The linked account's guest data is not yet verified as backed up: no other account may link.
   */
  MigrationPending,

  /**
   * [MigrationPending] as the person meets it on a phone that is offline: only a presentation layer
   * that knows the network produces it, never a repository.
   */
  MigrationPendingOffline,

  /** Drive access needs the person's consent again; only a foreground user action can obtain it. */
  ConsentRequired,
}

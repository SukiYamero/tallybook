package com.kurobello.tallybook.core.model.auth

/**
 * A short-lived Drive bearer token held only in memory. Not a data class, so the token never
 * reaches logs or crash reports through [toString].
 */
class DriveAccessGrant(val accessToken: String, val grantedScopes: Set<String>) {
  override fun toString(): String = "DriveAccessGrant(grantedScopes=$grantedScopes)"
}

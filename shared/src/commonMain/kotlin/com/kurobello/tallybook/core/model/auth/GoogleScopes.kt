package com.kurobello.tallybook.core.model.auth

object GoogleScopes {
  const val OPEN_ID = "openid"
  const val DRIVE_APP_DATA = "https://www.googleapis.com/auth/drive.appdata"

  /** `openid` lets the Drive bearer prove which account it belongs to through UserInfo. */
  val driveAccess: Set<String> = setOf(OPEN_ID, DRIVE_APP_DATA)
}

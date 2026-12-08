package com.kurobello.tallybook.core.data.auth

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount

/** Proves a grant really belongs to [GoogleAccount] and can write to its `appDataFolder`. */
fun interface DriveAccessVerifier {
  suspend fun verify(account: GoogleAccount, grant: DriveAccessGrant): GoogleAccessResult<Unit>
}

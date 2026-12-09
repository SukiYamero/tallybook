package com.kurobello.tallybook.core.database

import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlin.test.Test
import kotlin.test.assertEquals
import okio.Path.Companion.toPath
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask

class NativeDatabasePathTest {
  // Existing installs keep their database where SQLiter 1.3.3 put it; a library upgrade that moves
  // it must fail here before an install silently starts an empty guest.
  @Test
  fun guestDatabaseStaysInApplicationSupportDatabases() {
    val applicationSupport =
        NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
            .first() as String

    assertEquals(
        "$applicationSupport/databases/tallybook.db".toPath(),
        nativeDatabasePath(databaseFileName(Dataset.Guest)),
    )
  }
}

package com.kurobello.tallybook.core.data.sync.debug

internal actual fun platformSyncDebugLog(): SyncDebugLog = SyncDebugLog {
  println("TallybookSync $it")
}

package com.kurobello.tallybook.core.data.sync.debug

import android.util.Log

private const val TAG = "TallybookSync"

internal actual fun platformSyncDebugLog(): SyncDebugLog = SyncDebugLog { Log.d(TAG, it) }

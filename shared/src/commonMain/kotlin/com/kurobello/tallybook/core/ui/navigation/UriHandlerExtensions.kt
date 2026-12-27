package com.kurobello.tallybook.core.ui.navigation

import androidx.compose.ui.platform.UriHandler

// A phone with no app that opens the link throws; every caller already leaves another way forward.
internal fun UriHandler.openFirstAvailable(uri: String, fallbackUri: String? = null) {
  try {
    openUri(uri)
  } catch (_: IllegalArgumentException) {
    if (fallbackUri == null) return
    try {
      openUri(fallbackUri)
    } catch (_: IllegalArgumentException) {}
  }
}

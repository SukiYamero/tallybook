package com.kurobello.tallybook.core.data

/**
 * Where this app's store page lives. Both accessors return `null` on a platform with no store page
 * to open, so common code never carries a package name.
 */
interface StoreLink {
  /** The store application's own deep link; it fails to open when that application is missing. */
  fun detailsUri(): String?

  /** A web page for the same listing, used when [detailsUri] cannot be opened. */
  fun webUri(): String? = null
}

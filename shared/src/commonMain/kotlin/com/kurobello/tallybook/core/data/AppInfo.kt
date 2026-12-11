package com.kurobello.tallybook.core.data

fun interface AppInfo {
  fun versionName(): String

  /**
   * Changes whenever the app is installed over itself, which the version name does not: a build
   * that only fixes what an older one could not read keeps its version name.
   */
  fun buildId(): String = versionName()
}

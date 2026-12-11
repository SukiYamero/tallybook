package com.kurobello.tallybook.core.data

internal class PlayStoreLink(private val applicationId: String) : StoreLink {
  override fun detailsUri(): String = "market://details?id=$applicationId"

  override fun webUri(): String = "https://play.google.com/store/apps/details?id=$applicationId"
}

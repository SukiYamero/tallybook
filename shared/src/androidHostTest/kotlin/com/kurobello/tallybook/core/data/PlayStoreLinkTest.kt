package com.kurobello.tallybook.core.data

import kotlin.test.Test
import kotlin.test.assertEquals

class PlayStoreLinkTest {
  private val link: StoreLink = PlayStoreLink("com.kurobello.tallybook")

  @Test
  fun `details uri targets the store app with the application id`() {
    assertEquals("market://details?id=com.kurobello.tallybook", link.detailsUri())
  }

  @Test
  fun `web uri targets the store website with the application id`() {
    assertEquals(
        "https://play.google.com/store/apps/details?id=com.kurobello.tallybook",
        link.webUri(),
    )
  }
}

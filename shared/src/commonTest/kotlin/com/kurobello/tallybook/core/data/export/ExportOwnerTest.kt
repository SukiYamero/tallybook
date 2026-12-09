package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyName
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExportOwnerTest {
  private val subject = "subject-a@example"

  @Test
  fun theGuestKeyIsGuest() {
    assertEquals("guest", ExportOwner.Guest.key)
    assertEquals(ExportOwner.Guest, ExportOwner.of(Dataset.Guest))
  }

  @Test
  fun anAccountKeyIsTheProtectedCopyTagOfItsSubject() {
    assertEquals(ProtectedCopyName.ownerTag(subject), ExportOwner.Account(subject).key)
  }

  @Test
  fun aGoogleDatasetMapsToItsAccountAndNoOtherOwnerSharesItsKey() {
    val dataset = Dataset.Google(DatasetId.parse("aaaa0001-aaaa")!!, subject)

    assertEquals(ExportOwner.Account(subject), ExportOwner.of(dataset))
    assertFalse(ExportOwner.Account(subject).key == ExportOwner.Account("subject-b").key)
  }

  @Test
  fun theSubjectNeverAppearsInAKeyOrAString() {
    val owner = ExportOwner.Account(subject)

    assertFalse(owner.key.contains("subject"))
    assertFalse(owner.toString().contains("subject"))
    assertEquals(16, owner.key.length)
  }

  @Test
  fun onlyTheGuestKeyAndASixteenHexKeyNameAnOwnerFolder() {
    assertTrue(ExportOwner.isOwnerKey("guest"))
    assertTrue(ExportOwner.isOwnerKey(ExportOwner.Account(subject).key))
    assertFalse(ExportOwner.isOwnerKey("tallybook-2026-03-04.csv"))
    assertFalse(ExportOwner.isOwnerKey("0123456789ABCDEF"))
    assertFalse(ExportOwner.isOwnerKey("0123456789abcde"))
    assertFalse(ExportOwner.isOwnerKey("0123456789abcdef0"))
    assertFalse(ExportOwner.isOwnerKey("Guest"))
  }
}

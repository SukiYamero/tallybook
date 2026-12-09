package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.OwnerTag
import com.kurobello.tallybook.core.model.dataset.Dataset

/** Whose dataset wrote a CSV export, so an erasure of one owner never deletes another's file. */
sealed interface ExportOwner {
  /** The folder name of this owner's exports: `guest` or the 16-hex owner tag. */
  val key: String

  data object Guest : ExportOwner {
    override val key: String = GUEST_KEY
  }

  /** [subject] never reaches a path or a log: only its tag does. */
  data class Account(val subject: String) : ExportOwner {
    override val key: String = OwnerTag.of(subject)

    override fun toString(): String = "Account(key=$key)"
  }

  companion object {
    private const val GUEST_KEY = "guest"
    private val ACCOUNT_KEY = Regex("[0-9a-f]{${OwnerTag.LENGTH}}")

    fun of(dataset: Dataset): ExportOwner =
        when (dataset) {
          Dataset.Guest -> Guest
          is Dataset.Google -> Account(dataset.subject)
        }

    /** Whether [name] is a folder name [key] can produce, as opposed to a legacy export entry. */
    internal fun isOwnerKey(name: String): Boolean = name == GUEST_KEY || ACCOUNT_KEY.matches(name)
  }
}

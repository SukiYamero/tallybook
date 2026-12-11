package com.kurobello.tallybook.core.model.dataset

import kotlin.jvm.JvmInline
import kotlin.uuid.Uuid

/** Identifies one local dataset; the value is safe to embed in a file name. */
@JvmInline
value class DatasetId private constructor(val value: String) : Comparable<DatasetId> {

  override fun toString(): String = value

  /** IDs are `[a-z0-9-]`, so code-unit order is the same on every platform. */
  override fun compareTo(other: DatasetId): Int = value.compareTo(other.value)

  companion object {
    private val FORMAT = Regex("[a-z0-9-]{1,64}")

    val GUEST: DatasetId = DatasetId("guest")

    fun parse(raw: String): DatasetId? = if (FORMAT.matches(raw)) DatasetId(raw) else null

    // A v4 UUID is 36 characters, so it can never spell "guest".
    fun random(): DatasetId = DatasetId(Uuid.random().toString())
  }
}

sealed interface Dataset {
  val id: DatasetId

  data object Guest : Dataset {
    override val id: DatasetId = DatasetId.GUEST
  }

  /** [subject] is the stable Google account subject, never the email. */
  data class Google(override val id: DatasetId, val subject: String) : Dataset {
    init {
      require(id != DatasetId.GUEST) { "A Google dataset cannot use the guest ID" }
      require(subject.isNotBlank()) { "A Google dataset needs a subject" }
    }

    // The subject identifies a person and must not reach logs through the data-class default.
    override fun toString(): String = "Google(id=$id)"
  }
}

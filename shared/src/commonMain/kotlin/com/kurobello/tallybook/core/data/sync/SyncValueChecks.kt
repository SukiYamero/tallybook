package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.ChangeStamp
import kotlin.time.Instant
import kotlinx.datetime.LocalDate

/** Single-value checks shared by the row validators; each returns `null` when the value is fine. */
internal object SyncValueChecks {
  fun first(vararg errors: SyncDecodeError?): SyncDecodeError? = errors.firstOrNull { it != null }

  fun known(value: String, accepted: Set<String>): SyncDecodeError? =
      if (value in accepted) null else SyncDecodeError.UpdateRequired

  fun flag(value: Long): SyncDecodeError? = constraint(value == 0L || value == 1L)

  fun constraint(satisfied: Boolean): SyncDecodeError? =
      if (satisfied) null else SyncDecodeError.InvalidValue

  fun stamp(value: String): SyncDecodeError? =
      if (runCatching { ChangeStamp.parse(value) }.isSuccess) null else SyncDecodeError.InvalidStamp

  fun instant(value: String): SyncDecodeError? =
      if (runCatching { Instant.parse(value) }.isSuccess) null else SyncDecodeError.InvalidDate

  fun date(value: String): SyncDecodeError? =
      if (runCatching { LocalDate.parse(value) }.isSuccess) null else SyncDecodeError.InvalidDate
}

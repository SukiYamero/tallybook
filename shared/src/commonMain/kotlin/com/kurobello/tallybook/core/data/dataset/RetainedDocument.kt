package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Fixed messages: a report of this failure must never carry a subject or a dataset ID.
internal class InvalidRetainedStoreException(message: String) : IllegalStateException(message)

@Serializable
private enum class StoredClaim(val claim: GuestClaim) {
  @SerialName("absent") Absent(GuestClaim.None),
  @SerialName("moved") Moved(GuestClaim.Moved),
  // Written by earlier builds for a guest that gained data of its own; it is a plain release now,
  // and no write produces it.
  @SerialName("diverged") Diverged(GuestClaim.None),
}

@Serializable private class StoredIntent(@SerialName("n") val device: String? = null)

@Serializable
private class StoredPlan(
    @SerialName("i") val ids: List<String>,
    @SerialName("m") val markerFileId: String,
    // Absent when empty, and from every document written before the cap stopped counting old
    // erases.
    @SerialName("n") val namedBefore: List<String>? = null,
    // Absent unless the one pre-marker delete of a full Drive was used.
    @SerialName("f") val roomFreed: Boolean? = null,
)

@Serializable
@Suppress("LongParameterList") // One field per stored key of a record.
private class StoredRecord(
    @SerialName("s") val subject: String,
    @SerialName("d") val dataset: String,
    @SerialName("g") val claim: StoredClaim,
    @SerialName("c") val convergedFrom: String? = null,
    @SerialName("e") val erasePending: Boolean,
    // Present exactly when [erasePending] is: the datasets the erase decided to delete and the ID
    // of its Drive marker.
    @SerialName("p") val erasePlan: StoredPlan? = null,
    // Absent from every document written before the reaction existed.
    @SerialName("x") val erasedElsewhere: StoredIntent? = null,
)

@Serializable
private class StoredDocument(
    @SerialName("v") val version: Int,
    @SerialName("records") val records: List<StoredRecord>,
    // Written by earlier builds; ignored, and never written again.
    @SerialName("last") val last: String? = null,
)

/**
 * The single versioned document that holds every retained record: one key, so every change is one
 * atomic edit, and a document that cannot be trusted whole is not trusted in part.
 */
@Suppress("TooManyFunctions")
internal object RetainedDocument {
  const val VERSION = 2

  val KEY = stringPreferencesKey("retained_datasets")

  // Outside the document on purpose: it is written in the same edit that removes the record, and
  // a document that cannot be read must not hide that a sign-out is owed.
  val SIGN_OUT_PENDING_KEY = stringPreferencesKey("retained_sign_out_pending")

  // The same reason: the guest erase starts by setting it, before anything is deleted.
  val GUEST_ERASE_OWED_KEY = booleanPreferencesKey("retained_guest_erase_owed")

  // Written in the same edit that lands a silent erase: a kill before the platform credentials are
  // cleared must not leave them behind with nothing to say so.
  val CREDENTIAL_CLEAR_OWED_KEY = booleanPreferencesKey("retained_credential_clear_owed")

  // Written in the same edit that removes the record the reaction erased. Absent is none, empty is
  // a notice without a device name, anything else is that name.
  val ERASED_ELSEWHERE_NOTICE_KEY = stringPreferencesKey("retained_erased_elsewhere_notice")

  // The accounts whose erase finished in the background while the person stayed on the guest. Each
  // subject is added in the same edit that removes its record; the notice shows the next time that
  // account signs in.
  val ERASE_COMPLETED_NOTICES_KEY = stringSetPreferencesKey("retained_erase_completed_notices")

  // Unknown keys are a failure on purpose: a newer build's field must not be silently dropped by
  // the next write of this one.
  private val json = Json {
    encodeDefaults = true
    explicitNulls = false
  }

  /** @throws InvalidRetainedStoreException for anything but a valid document of this version. */
  fun decode(text: String): RetainedState {
    val document =
        try {
          json.decodeFromString<StoredDocument>(text)
        } catch (_: IllegalArgumentException) {
          invalid("The retained store document is not valid")
        }
    if (document.version != VERSION) invalid("The retained store document has an unknown version")
    val state = RetainedState(document.records.map { it.toRecord() })
    state.violation()?.let(::invalid)
    return state
  }

  /** What the device file holds: the document, or the failure to read it. */
  fun read(preferences: Preferences): DataOutcome<RetainedState> =
      try {
        when (val document = preferences.asMap()[KEY]) {
          is String -> DataOutcome.Success(decode(document))
          null ->
              // The migration removes every old key it converts, so one that is left is a record it
              // refused as invalid: reads and writes fail until it is repaired, never an empty
              // store.
              if (LegacyRetainedKeys.anyPresent(preferences)) {
                invalid("An old retained record could not be migrated")
              } else {
                DataOutcome.Success(RetainedState.Empty)
              }
          else -> invalid("The retained store document is not a string")
        }
      } catch (error: InvalidRetainedStoreException) {
        DataOutcome.Failure(DataError.Local(error))
      }

  /** Whether a guest erase is owed; a value that is not a boolean is a failure. */
  fun readGuestEraseOwed(preferences: Preferences): DataOutcome<Boolean> =
      when (val value = preferences.asMap()[GUEST_ERASE_OWED_KEY]) {
        null -> DataOutcome.Success(false)
        is Boolean -> DataOutcome.Success(value)
        else ->
            DataOutcome.Failure(
                DataError.Local(
                    InvalidRetainedStoreException("The owed guest erase is not a boolean")
                )
            )
      }

  /**
   * Whether the platform credential clear of a silent erase is owed; a non-boolean is a failure.
   */
  fun readCredentialClearOwed(preferences: Preferences): DataOutcome<Boolean> =
      when (val value = preferences.asMap()[CREDENTIAL_CLEAR_OWED_KEY]) {
        null -> DataOutcome.Success(false)
        is Boolean -> DataOutcome.Success(value)
        else ->
            DataOutcome.Failure(
                DataError.Local(
                    InvalidRetainedStoreException("The owed credential clear is not a boolean")
                )
            )
      }

  /** The subject whose sign-out is owed; a value that is not a non-blank string is a failure. */
  fun readSignOutPending(preferences: Preferences): DataOutcome<String?> =
      when (val value = preferences.asMap()[SIGN_OUT_PENDING_KEY]) {
        null -> DataOutcome.Success(null)
        is String ->
            if (value.isBlank()) {
              DataOutcome.Failure(
                  DataError.Local(InvalidRetainedStoreException("The pending sign-out is blank"))
              )
            } else {
              DataOutcome.Success(value)
            }
        else ->
            DataOutcome.Failure(
                DataError.Local(
                    InvalidRetainedStoreException("The pending sign-out is not a string")
                )
            )
      }

  /** The pending notice; a value that is not a string is a failure, never "none". */
  fun readErasedElsewhereNotice(preferences: Preferences): DataOutcome<ErasedElsewhereNotice?> =
      when (val value = preferences.asMap()[ERASED_ELSEWHERE_NOTICE_KEY]) {
        null -> DataOutcome.Success(null)
        is String -> DataOutcome.Success(ErasedElsewhereNotice(value.ifEmpty { null }))
        else ->
            DataOutcome.Failure(
                DataError.Local(
                    InvalidRetainedStoreException("The erased-elsewhere notice is not a string")
                )
            )
      }

  /** The subjects with a pending erase-completed notice; a value that is not a set is a failure. */
  fun readEraseCompletedNotices(preferences: Preferences): DataOutcome<Set<String>> =
      when (val value = preferences.asMap()[ERASE_COMPLETED_NOTICES_KEY]) {
        null -> DataOutcome.Success(emptySet())
        is Set<*> -> DataOutcome.Success(value.filterIsInstance<String>().toSet())
        else ->
            DataOutcome.Failure(
                DataError.Local(
                    InvalidRetainedStoreException("The erase-completed notices are not a set")
                )
            )
      }

  /**
   * Applies [change] to the stored state and stores the result when it differs: the preferences
   * stay untouched for any failure, and a state that is invalid before or after the change is a
   * failure, never a partial write. Meant to run inside one DataStore `edit`.
   */
  fun edit(
      preferences: MutablePreferences,
      change: (RetainedState) -> DataOutcome<RetainedState>,
  ): DataOutcome<Unit> =
      read(preferences).andThen { before ->
        change(before).andThen(::checked).map { after ->
          if (after != before) store(preferences, after)
        }
      }

  private fun checked(state: RetainedState): DataOutcome<RetainedState> =
      state.violation()?.let {
        DataOutcome.Failure(DataError.Local(InvalidRetainedStoreException(it)))
      } ?: DataOutcome.Success(state)

  private fun store(preferences: MutablePreferences, state: RetainedState) {
    if (state == RetainedState.Empty) {
      preferences.remove(KEY)
    } else {
      preferences[KEY] = encode(state)
    }
  }

  fun encode(state: RetainedState): String =
      json.encodeToString(
          StoredDocument(version = VERSION, records = state.records.map { it.toStored() })
      )

  private fun StoredRecord.toRecord(): RetainedRecord {
    val id = validDatasetId(dataset)
    val former = convergedFrom?.let(::validDatasetId)
    return RetainedRecord(
        dataset = Dataset.Google(id, subject.requireSubject()),
        guestClaim = claim.claim,
        convergedFrom = former,
        googleErasePending = erasePlan(),
        erasedElsewhere = erasedElsewhere?.let { ErasedElsewhereIntent(it.device) },
    )
  }

  private fun StoredRecord.erasePlan(): ErasePlan? {
    val stored = erasePlan
    if (erasePending != (stored != null)) invalid("The erase marker and its plan do not match")
    return stored?.let { plan ->
      val ids = plan.ids.map(::validDatasetId).toSet()
      val earlier = plan.namedBefore.orEmpty()
      val before = earlier.map(::validDatasetId).toSet()
      if (
          ids.isEmpty() ||
              ids.size != plan.ids.size ||
              before.size != earlier.size ||
              plan.markerFileId.isBlank()
      ) {
        invalid("A retained erase plan is not valid")
      }
      try {
        ErasePlan(ids, plan.markerFileId, before, plan.roomFreed == true)
      } catch (_: IllegalArgumentException) {
        invalid("A retained erase plan is not valid")
      }
    }
  }

  private fun ErasePlan.toStored() =
      StoredPlan(
          ids = frozenIds.map { it.value }.sorted(),
          markerFileId = markerFileId,
          namedBefore = namedBefore.takeIf { it.isNotEmpty() }?.map { it.value }?.sorted(),
          roomFreed = true.takeIf { roomFreed },
      )

  private fun RetainedRecord.toStored() =
      StoredRecord(
          subject = dataset.subject,
          dataset = dataset.id.value,
          claim = StoredClaim.entries.first { it.claim == guestClaim },
          convergedFrom = convergedFrom?.value,
          erasePending = googleErasePending != null,
          erasePlan = googleErasePending?.toStored(),
          erasedElsewhere = erasedElsewhere?.let { StoredIntent(it.device) },
      )

  private fun String.requireSubject(): String =
      takeIf(String::isNotBlank) ?: invalid("A retained record has a blank subject")

  private fun validDatasetId(raw: String): DatasetId =
      DatasetId.parse(raw)?.takeIf { it != DatasetId.GUEST }
          ?: invalid("A retained record has an invalid dataset ID")
}

private fun invalid(message: String): Nothing = throw InvalidRetainedStoreException(message)

/** The first invariant [RetainedState] breaks, or `null`. */
internal fun RetainedState.violation(): String? {
  val ids = records.flatMap { listOfNotNull(it.dataset.id, it.convergedFrom) }
  return when {
    records.map { it.dataset.subject }.distinct().size != records.size ->
        "The retained store holds two records of one subject"
    ids.distinct().size != ids.size -> "The retained store reuses a dataset ID"
    records.any { it.googleErasePending != null && it.erasedElsewhere != null } ->
        "The retained store holds an erase marker and an erased-elsewhere intent on one record"
    records.count { it.guestClaim != GuestClaim.None } > 1 ->
        "The retained store holds more than one guest claim"
    else -> null
  }
}

/**
 * The keys of the stage-2/3 single-record store. They are read only by the migration and to refuse
 * a store whose old record could not be migrated.
 */
internal object LegacyRetainedKeys {
  private val ID = stringPreferencesKey("retained_dataset_id")
  private val SUBJECT = stringPreferencesKey("retained_dataset_subject")
  private val GUEST_PENDING_ERASE = booleanPreferencesKey("retained_dataset_guest_pending_erase")
  private val CONVERGED_FROM = stringPreferencesKey("retained_dataset_converged_from")

  private val all = listOf(ID, SUBJECT, GUEST_PENDING_ERASE, CONVERGED_FROM)

  fun anyPresent(preferences: Preferences): Boolean = all.any { it in preferences }

  fun removeAll(preferences: MutablePreferences) = all.forEach { preferences.remove(it) }

  /** `null` when the old keys do not hold one valid record. */
  fun readRecord(preferences: Preferences): RetainedRecord? {
    // Raw values, so a wrongly typed key is invalid instead of a ClassCastException.
    val values = preferences.asMap()
    val id = (values[ID] as? String)?.let(DatasetId::parse)?.takeIf { it != DatasetId.GUEST }
    val subject = (values[SUBJECT] as? String)?.takeIf(String::isNotBlank)
    val flag = values[GUEST_PENDING_ERASE] as? Boolean
    val rawFormer = values[CONVERGED_FROM]
    val former =
        (rawFormer as? String)?.let(DatasetId::parse)?.takeIf { it != DatasetId.GUEST && it != id }
    return if (id != null && subject != null && flag != null) {
      RetainedRecord(
              dataset = Dataset.Google(id, subject),
              guestClaim = if (flag) GuestClaim.Moved else GuestClaim.None,
              convergedFrom = former,
          )
          .takeIf { rawFormer == null || former != null }
    } else {
      null
    }
  }
}

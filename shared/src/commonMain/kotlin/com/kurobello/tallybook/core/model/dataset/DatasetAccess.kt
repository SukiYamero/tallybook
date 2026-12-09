package com.kurobello.tallybook.core.model.dataset

/**
 * Whether the person is signed in to the account that owns the open dataset. A [SignedOut] session
 * has the same database and screens as a [Linked] one but no sync coordinator, so nothing in it can
 * ask Google for a token; its edits wait in the outbox until the same account signs in again. Only
 * a Google dataset can be [SignedOut]; the guest is [Linked] by convention.
 */
enum class DatasetAccess {
  Linked,
  SignedOut,
}

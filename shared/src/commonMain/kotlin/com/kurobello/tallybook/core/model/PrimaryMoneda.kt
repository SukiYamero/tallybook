package com.kurobello.tallybook.core.model

/**
 * A missing currency after app startup is a failure: startup stores one before any screen opens.
 */
internal fun DataOutcome<Moneda?>.requirePrimaryMoneda(): DataOutcome<Moneda> =
    when (this) {
      is DataOutcome.Failure -> this
      is DataOutcome.Success ->
          data?.let { DataOutcome.Success(it) }
              ?: DataOutcome.Failure(
                  DataError.InvalidInput("The primary currency is missing after app startup")
              )
    }

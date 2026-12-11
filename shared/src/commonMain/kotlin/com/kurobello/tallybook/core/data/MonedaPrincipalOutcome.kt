package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda

/** Screens run after app startup, which stores the currency, so an absent one is a failure. */
internal fun DataOutcome<Moneda?>.requireMonedaPrincipal(): DataOutcome<Moneda> =
    when (this) {
      is DataOutcome.Failure -> this
      is DataOutcome.Success ->
          data?.let { DataOutcome.Success(it) }
              ?: DataOutcome.Failure(
                  DataError.InvalidInput("The primary currency is uninitialized after app startup")
              )
    }

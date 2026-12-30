package com.kurobello.tallybook.core.data.export

/** The decimal mark of the phone's own region, not of the in-app language. */
fun interface DeviceDecimalSeparatorProvider {
  fun current(): Char
}

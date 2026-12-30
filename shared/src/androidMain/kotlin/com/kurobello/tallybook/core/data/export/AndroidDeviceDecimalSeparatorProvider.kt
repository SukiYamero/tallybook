package com.kurobello.tallybook.core.data.export

import android.content.res.Resources
import java.text.DecimalFormatSymbols

class AndroidDeviceDecimalSeparatorProvider : DeviceDecimalSeparatorProvider {
  // The process default follows the in-app language; spreadsheets follow the device's own region.
  override fun current(): Char =
      DecimalFormatSymbols.getInstance(Resources.getSystem().configuration.locales.get(0))
          .decimalSeparator
}

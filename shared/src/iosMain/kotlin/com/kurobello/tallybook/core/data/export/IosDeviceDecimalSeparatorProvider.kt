package com.kurobello.tallybook.core.data.export

import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.decimalSeparator

class IosDeviceDecimalSeparatorProvider : DeviceDecimalSeparatorProvider {
  override fun current(): Char = NSLocale.currentLocale.decimalSeparator.first()
}

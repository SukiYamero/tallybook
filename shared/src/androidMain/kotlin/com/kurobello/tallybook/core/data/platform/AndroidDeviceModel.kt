package com.kurobello.tallybook.core.data.platform

import android.content.ContentResolver
import android.os.Build
import android.provider.Settings
import com.kurobello.tallybook.core.model.sync.sanitizeDeviceName

class AndroidDeviceModel
internal constructor(
    private val readName: () -> String?,
    private val manufacturer: String,
    private val model: String,
) : DeviceModel {
  constructor(
      contentResolver: ContentResolver
  ) : this(
      readName = { Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) },
      manufacturer = Build.MANUFACTURER,
      model = Build.MODEL,
  )

  override fun name(): String? = sanitizeDeviceName(settingName() ?: hardwareName())

  // Some ROMs restrict the setting; the hardware name then stands in for it.
  private fun settingName(): String? =
      try {
        readName()?.takeIf(String::isNotBlank)
      } catch (_: SecurityException) {
        null
      }

  private fun hardwareName(): String {
    val maker = manufacturer.trim()
    val device = model.trim()
    return if (maker.isEmpty() || device.startsWith(maker, ignoreCase = true)) {
      device
    } else {
      "$maker $device"
    }
  }
}

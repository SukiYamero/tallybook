package com.kurobello.tallybook.core.data.platform

import com.kurobello.tallybook.core.model.sync.sanitizeDeviceName
import platform.UIKit.UIDevice

/** The user-assigned device name needs an entitlement since iOS 16, so only the model is read. */
class IosDeviceModel : DeviceModel {
  override fun name(): String? = sanitizeDeviceName(UIDevice.currentDevice.model)
}

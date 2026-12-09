package com.kurobello.tallybook.core.data.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AndroidDeviceModelTest {
  private fun deviceModel(
      setting: () -> String? = { null },
      manufacturer: String = "Xiaomi",
      model: String = "23127PN0CG",
  ) = AndroidDeviceModel(setting, manufacturer, model)

  @Test
  fun `the device name setting wins over the hardware name`() {
    assertEquals("Mi telefono", deviceModel(setting = { "Mi telefono" }).name())
  }

  @Test
  fun `a null setting falls back to manufacturer and model`() {
    assertEquals("Xiaomi 23127PN0CG", deviceModel(setting = { null }).name())
  }

  @Test
  fun `a blank setting falls back to manufacturer and model`() {
    assertEquals("Xiaomi 23127PN0CG", deviceModel(setting = { " \t " }).name())
  }

  @Test
  fun `a restricted setting read falls back to manufacturer and model`() {
    val restricted = deviceModel(setting = { throw SecurityException("denied") })

    assertEquals("Xiaomi 23127PN0CG", restricted.name())
  }

  @Test
  fun `the manufacturer is not repeated when the model starts with it`() {
    assertEquals("Xiaomi 14", deviceModel(manufacturer = "Xiaomi", model = "Xiaomi 14").name())
    assertEquals("xiaomi 14", deviceModel(manufacturer = "XIAOMI", model = "xiaomi 14").name())
  }

  @Test
  fun `a blank manufacturer leaves just the model`() {
    assertEquals("Pixel 8", deviceModel(manufacturer = "  ", model = "Pixel 8").name())
  }

  @Test
  fun `a 40 character name is kept and a 41 character name is cut`() {
    assertEquals("a".repeat(40), deviceModel(setting = { "a".repeat(40) }).name())
    assertEquals("a".repeat(40), deviceModel(setting = { "a".repeat(41) }).name())
  }

  @Test
  fun `a multi-byte name is cut to 100 bytes without splitting a character`() {
    assertEquals("€".repeat(33), deviceModel(setting = { "€".repeat(40) }).name())
    assertEquals(
        "😀".repeat(25),
        deviceModel(setting = { "😀".repeat(40) }).name(),
    )
  }

  @Test
  fun `control characters are removed from the name`() {
    assertEquals("Pixel 8", deviceModel(setting = { "Pi\u0000xel\n 8\t" }).name())
  }

  @Test
  fun `a name with nothing printable is null`() {
    assertNull(deviceModel(setting = { "\u0000\n" }, manufacturer = "", model = " ").name())
  }

  @Test
  fun `toString does not contain the name`() {
    val withSetting = deviceModel(setting = { "Maria's private phone" })
    val hardware = deviceModel(manufacturer = "Acme", model = "Secret9")

    assertFalse(withSetting.toString().contains("Maria"))
    assertFalse(hardware.toString().contains("Secret9"))
    assertFalse(hardware.toString().contains("Acme"))
  }
}

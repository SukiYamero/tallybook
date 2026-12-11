package com.kurobello.tallybook.core.database

import java.sql.Driver
import java.sql.DriverManager
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin

/**
 * Registers the sqlite JDBC driver of each Robolectric sandbox.
 *
 * `DriverManager` is shared by the whole JVM but only hands out a driver whose class is the one the
 * caller's class loader resolves, and a sandbox loads its own copy of the driver. `DriverManager`
 * registers the driver of whichever loader first touches it, so without this every sandbox but that
 * one fails with "No suitable driver" depending on the test class order. The loader of plain JVM
 * tests is covered by `jdbc.drivers` in the module build script.
 */
internal class SqliteDriverPlugin : TestEnvironmentLifecyclePlugin {
  override fun onSetupApplicationState() {
    val driverClass = Class.forName("org.sqlite.JDBC").asSubclass(Driver::class.java)
    // getDrivers() only lists the drivers the caller's loader can use.
    if (DriverManager.getDrivers().asSequence().none { it.javaClass == driverClass }) {
      DriverManager.registerDriver(driverClass.getDeclaredConstructor().newInstance())
    }
  }
}

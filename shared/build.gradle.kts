import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlinMultiplatform)
  alias(libs.plugins.kotlinSerialization)
  alias(libs.plugins.androidMultiplatformLibrary)
  alias(libs.plugins.composeMultiplatform)
  alias(libs.plugins.composeCompiler)
  alias(libs.plugins.detekt)
  alias(libs.plugins.ktfmt)
  alias(libs.plugins.sqldelight)
}

detekt {
  buildUponDefaultConfig = true
  config.setFrom("$rootDir/config/detekt.yml")
  source.setFrom(
      "src/commonMain/kotlin",
      "src/androidMain/kotlin",
      "src/iosMain/kotlin",
  )
}

sqldelight {
  databases {
    create("TallybookDatabase") {
      packageName.set("com.kurobello.tallybook.core.database")
      schemaOutputDirectory.set(file("src/commonMain/sqldelight/databases"))
      verifyMigrations.set(true)
    }
  }
}

kotlin {
  listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
    iosTarget.binaries.framework {
      baseName = "Shared"
      isStatic = true
    }
  }

  android {
    namespace = "com.kurobello.tallybook.shared"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    minSdk = libs.versions.android.minSdk.get().toInt()

    compilerOptions { jvmTarget = JvmTarget.JVM_11 }
    androidResources { enable = true }
    withHostTest { isIncludeAndroidResources = true }
    withDeviceTestBuilder { sourceSetTreeName = "test" }
        .configure { instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
  }

  sourceSets {
    androidMain.dependencies {
      implementation(libs.compose.uiToolingPreview)
      implementation(libs.koin.android)
      implementation(libs.sqldelight.androidDriver)
      implementation(libs.androidx.activity.compose)
      implementation(libs.androidx.lifecycle.process)
      implementation(libs.sentry.kmp)
      implementation(libs.ktor.client.android)
      implementation(libs.androidx.credentials)
      implementation(libs.androidx.credentials.playServicesAuth)
      implementation(libs.googleid)
      implementation(libs.playServices.auth)
    }
    commonMain.dependencies {
      implementation(libs.compose.runtime)
      implementation(libs.compose.foundation)
      implementation(libs.compose.material3)
      implementation(libs.compose.ui)
      implementation(libs.compose.components.resources)
      implementation(libs.compose.uiToolingPreview)
      implementation(libs.compose.unstyled.modal.bottom.sheet)
      implementation(libs.compose.unstyled.dialog)
      implementation(libs.composables.icons.lucide)
      implementation(libs.androidx.datastore.preferences.core)
      implementation(libs.androidx.lifecycle.viewmodelCompose)
      implementation(libs.androidx.lifecycle.viewmodelNavigation3)
      implementation(libs.androidx.lifecycle.runtimeCompose)
      implementation(libs.kotlinx.coroutines.core)
      implementation(libs.kotlinx.datetime)
      implementation(libs.kotlinx.serialization.core)
      implementation(libs.kotlinx.serialization.json)
      implementation(libs.ktor.client.core)
      implementation(libs.koin.core)
      implementation(libs.koin.compose)
      implementation(libs.koin.composeViewmodel)
      implementation(libs.navigation3.runtime)
      implementation(libs.navigation3.ui)
      implementation(libs.okio)
      implementation(libs.sqldelight.runtime)
      implementation(libs.sqldelight.coroutinesExtensions)
      implementation(libs.vico.compose)
    }
    iosMain.dependencies { implementation(libs.sqldelight.nativeDriver) }
    commonTest.dependencies {
      implementation(libs.compose.uiTest)
      implementation(libs.ktor.client.mock)
      implementation(libs.kotlin.test)
      implementation(libs.kotlinx.coroutines.test)
      implementation(libs.kotlinx.serialization.json)
    }
    getByName("androidDeviceTest").dependencies {
      implementation(libs.androidx.compose.ui.test.junit4)
      implementation(libs.androidx.compose.ui.test.manifest)
      implementation(libs.androidx.testExt.junit)
    }
    getByName("androidHostTest").dependencies {
      implementation(libs.robolectric)
      implementation(libs.androidx.compose.ui.test.junit4)
      implementation(libs.androidx.compose.ui.test.manifest)
      implementation(libs.sqldelight.sqliteDriver)
    }
  }
}

dependencies { androidRuntimeClasspath(libs.compose.uiTooling) }

val windowsHostTestShim =
    tasks.register<JavaCompile>("compileWindowsHostTestShim") {
      source("src/windowsHostTestShim/java")
      classpath = files()
      destinationDirectory.set(layout.buildDirectory.dir("classes/windowsHostTestShim"))
      options.release.set(11)
    }

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
  if (name == "testAndroidHostTest") {
    // DebugOnlyReferencesTest scans these sources, which are not otherwise an input of this task.
    inputs
        .dir(rootProject.layout.projectDirectory.dir("androidApp/src"))
        .withPropertyName("androidAppSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Compose Multiplatform common UI tests need a device or native UI host; Robolectric cannot
    // initialize their v2 test environment. Pure common tests still run in this host task.
    exclude("**/ui/test/**")
    // DriverManager discovers drivers through the context class loader of whichever test touches it
    // first, which inside a Robolectric sandbox is not the loader plain JVM tests see.
    systemProperty("jdbc.drivers", "org.sqlite.JDBC")
    // The 20k and 50k size cases only run when asked: -Ptallybook.syncSizeFull
    systemProperty(
        "tallybook.syncSizeFull",
        providers.gradleProperty("tallybook.syncSizeFull").isPresent.toString(),
    )
    // The single-device sync simulation: 20 seeds by default, 200 at the stage exit
    // (-Ptallybook.simSeeds=200); -Ptallybook.simSeed=N replays one seed.
    systemProperty(
        "tallybook.simSeeds",
        providers.gradleProperty("tallybook.simSeeds").getOrElse("20"),
    )
    providers.gradleProperty("tallybook.simSeed").orNull?.let {
      systemProperty("tallybook.simSeed", it)
    }
    // The multi-device simulation worlds: -Ptallybook.simWorldSeeds=200 at the stage exit,
    // -Ptallybook.simWorldSeed=N replays one.
    systemProperty(
        "tallybook.simWorldSeeds",
        providers.gradleProperty("tallybook.simWorldSeeds").getOrElse("15"),
    )
    providers.gradleProperty("tallybook.simWorldSeed").orNull?.let {
      systemProperty("tallybook.simWorldSeed", it)
    }
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "--add-opens=java.base/java.security=ALL-UNNAMED",
        "--add-opens=java.base/java.text=ALL-UNNAMED",
        "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    )
  }
}

if (System.getProperty("os.name").startsWith("Windows")) {
  // AGP assigns the classpath when it creates the task, so the shim is prepended after evaluation.
  afterEvaluate {
    tasks.named<org.gradle.api.tasks.testing.Test>("testAndroidHostTest") {
      classpath = files(windowsHostTestShim.map { it.destinationDirectory }) + classpath
    }
  }
}

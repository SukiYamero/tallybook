import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.androidApplication)
  alias(libs.plugins.composeCompiler)
  alias(libs.plugins.detekt)
  alias(libs.plugins.ktfmt)
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_11 } }

detekt {
  buildUponDefaultConfig = true
  config.setFrom("$rootDir/config/detekt.yml")
}

val sentryDsn = providers.gradleProperty("tallybook.sentry.dsn").getOrElse("")

// Public OAuth web client ID used by Credential Manager; blank builds show a setup error on
// sign-in.
val googleWebClientId =
    providers.gradleProperty("tallybook.google.webClientId").getOrElse("").also { id ->
      require(id.all { it.isLetterOrDigit() || it in ".-_" }) {
        "tallybook.google.webClientId must be an OAuth client ID"
      }
    }

// Debug builds send nothing unless `-Ptallybook.sentry.debug=true` is passed for a device check.
val sentryInDebug =
    providers.gradleProperty("tallybook.sentry.debug").map(String::toBoolean).getOrElse(false)

// Release builds stay unsigned when the untracked keystore.properties is absent.
val keystoreProperties =
    providers
        .fileContents(rootProject.layout.projectDirectory.file("keystore.properties"))
        .asText
        .map { text -> Properties().apply { load(text.reader()) } }
        .orNull

// Only the credential-provider APIs of androidx.credentials use it, and its manifest declares two
// permissions.
configurations.configureEach { exclude(group = "androidx.biometric", module = "biometric") }

dependencies {
  implementation(project(":shared"))

  implementation(libs.androidx.activity.compose)
  implementation(libs.compose.uiToolingPreview)
  debugImplementation(libs.compose.uiTooling)
}

android {
  namespace = "com.kurobello.tallybook"
  compileSdk = libs.versions.android.compileSdk.get().toInt()

  defaultConfig {
    applicationId = "com.kurobello.tallybook"
    minSdk = libs.versions.android.minSdk.get().toInt()
    targetSdk = libs.versions.android.targetSdk.get().toInt()
    versionCode = 1
    versionName = "1.0"
    buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")
    buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
  }
  // Libraries bring dozens of languages the app does not speak.
  androidResources { localeFilters += listOf("en", "es", "es-rAR", "pt-rBR") }
  // The in-app language can differ from the phone's, whose language is the only one a split
  // installs.
  bundle { language { enableSplit = false } }
  packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
  signingConfigs {
    keystoreProperties?.let { properties ->
      fun required(key: String) =
          requireNotNull(properties.getProperty(key)?.takeIf(String::isNotBlank)) {
            "keystore.properties is missing $key"
          }
      create("release") {
        storeFile = rootProject.file(required("storeFile"))
        storePassword = required("storePassword")
        keyAlias = required("keyAlias")
        keyPassword = required("keyPassword")
      }
    }
  }
  buildTypes {
    debug {
      buildConfigField("String", "SENTRY_ENVIRONMENT", "\"development\"")
      buildConfigField("boolean", "SENTRY_ENABLED", sentryInDebug.toString())
    }
    release {
      buildConfigField("String", "SENTRY_ENVIRONMENT", "\"production\"")
      buildConfigField("boolean", "SENTRY_ENABLED", "true")
      isMinifyEnabled = true
      isShrinkResources = true
      signingConfig = signingConfigs.findByName("release")
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    buildConfig = true
    compose = true
  }
}

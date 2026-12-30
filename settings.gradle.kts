rootProject.name = "tallybook"

pluginManagement {
    // Kotlin 2.4 needs R8 9.1.29 or newer; AGP 9.0.1 bundles 9.0.32.
    buildscript {
        repositories { google() }
        dependencies { classpath("com.android.tools:r8:9.1.57") }
    }
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

include(":androidApp")
include(":shared")
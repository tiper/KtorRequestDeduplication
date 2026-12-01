rootProject.name = "KtorRequestDeduplication"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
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
    // Lets CI test against a newer Ktor than the library is built and published against, with
    // the newer Kotlin it needs: -PktorVersion=... -PkotlinVersion=...
    versionCatalogs {
        create("libs") {
            providers.gradleProperty("ktorVersion").orNull?.let { version("ktor", it) }
            providers.gradleProperty("kotlinVersion").orNull?.let { version("kotlin", it) }
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

include(":plugin")

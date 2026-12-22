// The test app that scripts/check-nav3-golden-transcripts-on-device.py drives. See README.md.
import groovy.json.JsonSlurper

plugins {
  id("com.android.application")
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
  id("io.sentry.spotless")
  id("io.sentry.jdk-target")
}

val sentryVersion = libs.versions.sentry.get()

// The newest androidx.fragment that the unit tests in sentry-android-navigation3 run on.
val androidxFragmentVersion =
  providers
    .fileContents(layout.settingsDirectory.file("../gradle/androidx-fragment-versions.json"))
    .asText
    .map { json -> (JsonSlurper().parseText(json) as List<*>).last() as String }
    .get()

android {
  namespace = "io.sentry.tests.nav3.devicecheck"
  compileSdk = libs.versions.compileSdk.get().toInt()
  compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()

  defaultConfig {
    applicationId = "io.sentry.tests.nav3.devicecheck"
    // Navigation 3 requires minSdk 23; the Sentry SDK still supports 21.
    minSdk = 23
    targetSdk = libs.versions.targetSdk.get().toInt()
    versionCode = 1
    versionName = "1.0"
  }

  buildTypes {
    debug {
      // The SDK modules only publish a release variant, so fall back to it for the debug build.
      matchingFallbacks += "release"
    }
  }

  buildFeatures { compose = true }

  // The device check script installs and drives the debug build only.
  androidComponents.beforeVariants { it.enable = it.buildType == "debug" }
}

dependencies {
  implementation("io.sentry:sentry-android-core:$sentryVersion")
  implementation("io.sentry:sentry-android-navigation3:$sentryVersion")

  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.foundation)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.viewpager2)
  implementation("androidx.fragment:fragment:$androidxFragmentVersion")
}

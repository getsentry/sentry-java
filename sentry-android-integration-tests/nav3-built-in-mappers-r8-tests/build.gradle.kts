// Runs nav3-built-in-mappers-r8-app on a device. See its README.md.
plugins {
  id("com.android.test")
  id("io.sentry.spotless")
  id("io.sentry.jdk-target")
  alias(libs.plugins.kotlin.android)
}

android {
  namespace = "io.sentry.tests.nav3.r8.test"
  compileSdk = libs.versions.compileSdk.get().toInt()
  compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()

  defaultConfig {
    minSdk = libs.versions.minSdk.get().toInt()
    targetSdk = libs.versions.targetSdk.get().toInt()
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  buildTypes {
    create("release") {
      isDebuggable = true
      signingConfig = signingConfigs.getByName("debug")
    }
  }

  targetProjectPath = ":nav3-built-in-mappers-r8-app"
  // Keeps the tests out of the checked app's process. Otherwise they'd share its classes and need
  // keep rules, which could hide what R8 removes from a real app.
  experimentalProperties["android.experimental.self-instrumenting"] = true
}

androidComponents.beforeVariants { it.enable = it.buildType == "release" }

// Uninstall any existing copy of the app first. connectedReleaseAndroidTest installs the new one,
// but if a copy is already there, that install can fail without failing the build. The tests would
// then run against the old copy.
tasks
  .matching { it.name == "connectedReleaseAndroidTest" }
  .configureEach { dependsOn(":nav3-built-in-mappers-r8-app:uninstallRelease") }

dependencies {
  implementation(libs.androidx.test.ext.junit)
  implementation(libs.androidx.test.runner)
  implementation(libs.androidx.test.uiautomator)
  implementation(libs.google.truth)
}

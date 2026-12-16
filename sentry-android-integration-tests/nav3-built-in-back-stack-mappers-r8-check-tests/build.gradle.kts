// Runs nav3-built-in-back-stack-mappers-r8-check on a device. See its README.md.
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

  targetProjectPath = ":nav3-built-in-back-stack-mappers-r8-check"
  // Keeps the tests out of the checked app's process. Otherwise they'd share its classes and need
  // keep rules, which could hide what R8 removes from a real app.
  experimentalProperties["android.experimental.self-instrumenting"] = true
}

androidComponents.beforeVariants { it.enable = it.buildType == "release" }

// connectedReleaseAndroidTest installs the check app itself. If one is already installed, that can
// fail without failing the build, and the tests would then check the old app.
tasks
  .matching { it.name == "connectedReleaseAndroidTest" }
  .configureEach { dependsOn(":nav3-built-in-back-stack-mappers-r8-check:uninstallRelease") }

dependencies {
  implementation(libs.androidx.test.ext.junit)
  implementation(libs.androidx.test.runner)
  implementation(libs.androidx.test.uiautomator)
  implementation(libs.google.truth)
}

import io.gitlab.arturbosch.detekt.Detekt
import org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
  id("com.android.library")
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.gradle.versions)
  alias(libs.plugins.kotlin.serialization)
  id("io.sentry.detekt")
  id("io.sentry.spotless")
  id("io.sentry.jdk-target")
  id("io.sentry.publish")
  id("io.sentry.api-validation")
  id("io.sentry.robolectric")
  id("io.sentry.dependency-matrix")
}

val kotlinxSerializationFloor =
  dependencyMatrix.oldestVersion("kotlinx-serialization-versions.json")

android {
  compileSdk = libs.versions.compileSdk.get().toInt()
  namespace = "io.sentry.compose.navigation3"

  defaultConfig {
    minSdk = libs.versions.minSdk.get().toInt()

    buildConfigField("String", "VERSION_NAME", "\"${project.version}\"")
  }

  buildTypes {
    getByName("release") { consumerProguardFiles("proguard-rules.pro") }
  }

  // AGP 9 only generates unit tests for the testBuildType. The debug variant is
  // disabled, so unit tests must target release to run at all.
  testBuildType = "release"

  kotlin {
    compilerOptions.jvmTarget = JVM_1_8
    compilerOptions.languageVersion = KotlinVersion.KOTLIN_1_9
    compilerOptions.apiVersion = KotlinVersion.KOTLIN_1_9
  }

  testOptions {
    unitTests.apply {
      isReturnDefaultValues = true
      // AGP 9.5 can't create the Compose Preview task without it, which breaks any
      // build that creates every task, such as an LSP's Gradle import.
      isIncludeAndroidResources = true
      // Lets tests check that MIN_KOTLINX_SERIALIZATION_VERSION matches the oldest tested version.
      all { it.systemProperty("nav3.kotlinxSerializationFloor", kotlinxSerializationFloor) }
    }
  }

  lint {
    warningsAsErrors = true
    checkDependencies = true

    // Lifecycle 2.8.3's lint checks are incompatible with AGP 9.5. Lifecycle 2.10.0 fixes them,
    // but raises minSdk to 23 while this SDK still supports 21.
    disable += "ObsoleteLintCustomCheck"

    // We run a full lint analysis as build part in CI, so skip vital checks for assemble tasks.
    checkReleaseBuilds = false
  }

  buildFeatures {
    buildConfig = true
    compose = true
  }

  androidComponents.beforeVariants {
    it.enable = !Config.Android.shouldSkipDebugVariant(it.buildType)
  }
}

kotlin { explicitApi() }

sentryApiValidation { ignoredPackages.add("io.sentry.compose.navigation3.internal") }

dependencies {
  implementation(projects.sentry)

  compileOnly(libs.androidx.compose.runtime)
  compileOnly(libs.androidx.compose.ui)
  compileOnly(libs.androidx.lifecycle.runtime.compose)
  // Only SentryNavAutoInstrumentation uses navigation3-runtime. It's called from navigation3-ui's
  // NavDisplay, so apps that reach it always have it.
  compileOnly(libs.androidx.navigation3.runtime)
  compileOnly(libs.kotlinx.serialization.core) {
    version { strictly(kotlinxSerializationFloor) }
  }

  testImplementation(projects.sentryAndroidCore)
  testImplementation(projects.sentryTestSupport)

  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.fragment)
  testImplementation(libs.androidx.lifecycle.runtime)
  testImplementation(libs.androidx.navigation.compose)
  testImplementation(libs.androidx.navigation3.runtime)
  testImplementation(libs.androidx.navigation3.ui)
  testImplementation(libs.androidx.test.core)
  testImplementation(libs.androidx.test.ext.junit)
  testImplementation(libs.androidx.viewpager2)
  testImplementation(libs.google.truth)
  testImplementation(libs.kotlin.test.junit)
  testImplementation(libs.kotlinx.serialization.core) {
    version { strictly(kotlinxSerializationFloor) }
  }
  testImplementation(libs.mockito.core)
  testImplementation(libs.mockito.kotlin)
  testImplementation(libs.roboelectric)
}

dependencyMatrix {
  // Apps may ship a newer kotlinx.serialization than the one this module compiles against.
  // .github/workflows/android-integration-matrix.yml runs the unit tests on each version: the
  // floor, the latest stable release, and the latest release candidate, if there's a newer one.
  androidUnitTests(
    name = "kotlinxSerialization",
    // The whole group would also force kotlinx-coroutines.
    groups = listOf("org.jetbrains.kotlinx:kotlinx-serialization-*"),
    versionsFile = "kotlinx-serialization-versions.json",
  )
}

tasks.withType<Detekt>().configureEach {
  // Target version of the generated JVM bytecode. It is used for type resolution.
  jvmTarget = JavaVersion.VERSION_1_8.toString()
}

tasks.withType<Test>().configureEach {
  // With -Pnav3.updateGoldens or -Pnav3.updateGoldens=true, NavStatePublishingGoldenTest writes
  // its transcripts to the golden files instead of checking them.
  val updateGoldens =
    providers
      .gradleProperty("nav3.updateGoldens")
      .map { it.isEmpty() || it.toBoolean() }
      .getOrElse(false)
  systemProperty("nav3.updateGoldens", updateGoldens.toString())
  if (updateGoldens) {
    doNotTrackState("Writes the golden files, which aren't declared as outputs")
  }
}

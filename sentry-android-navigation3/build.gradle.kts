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

val kotlinxSerializationFloor = matrixLibs.versions.kotlinxSerialization.floor.get()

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
      // Lets tests check that MIN_KOTLINX_SERIALIZATION_VERSION matches the catalog's floor.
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

// Unit tests run against the kotlinx.serialization floor by default. CI also runs them against the
// latest stable release, as apps may ship a newer kotlinx.serialization dependency.
val testKotlinxVersion =
  when (val selection = providers.gradleProperty("nav3TestKotlinx").getOrElse("floor")) {
    "floor" -> kotlinxSerializationFloor
    "latestStable" -> matrixLibs.versions.kotlinxSerialization.latestStable.get()
    else -> error("nav3TestKotlinx must be floor or latestStable, but was $selection.")
  }

dependencies {
  implementation(projects.sentry)

  compileOnly(libs.androidx.compose.runtime)
  compileOnly(libs.androidx.compose.ui)
  compileOnly(libs.androidx.lifecycle.runtime.compose)
  compileOnly(matrixLibs.kotlinxSerialization.core) {
    version { strictly(kotlinxSerializationFloor) }
  }

  testImplementation(projects.sentryAndroidCore)
  testImplementation(projects.sentryTestSupport)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.fragment.ktx)
  testImplementation(libs.androidx.test.core)
  testImplementation(libs.androidx.test.ext.junit)
  testImplementation(libs.androidx.viewpager2)
  testImplementation(libs.google.truth)
  testImplementation(libs.kotlin.test.junit)
  testImplementation(libs.mockito.core)
  testImplementation(libs.mockito.kotlin)
  testImplementation(libs.roboelectric)
  testImplementation(matrixLibs.kotlinxSerialization.core) {
    version { strictly(testKotlinxVersion) }
  }
}

// The Fragment tests check the orders between an Activity and its Fragments that the nav root
// selection policy relies on. androidx.fragment ensures those orders, and a release may change
// them. .github/workflows/android-integration-matrix.yml runs the unit tests on each version.
// Neither this module nor Navigation 3 depends on androidx.fragment, so a host app may use any
// version. The oldest is sentry-android-fragment's floor.
dependencyMatrix {
  androidUnitTests(
    name = "androidxFragment",
    groups = listOf("androidx.fragment"),
    versionsFile = "androidx-fragment-versions.json",
  )
}

tasks.withType<Detekt>().configureEach {
  // Target version of the generated JVM bytecode. It is used for type resolution.
  jvmTarget = JavaVersion.VERSION_1_8.toString()
}

tasks.withType<Test>().configureEach {
  // With -Pnav3.updateGoldens, NavStatePublishingGoldenTest writes its transcripts to the golden
  // files instead of checking them.
  systemProperty(
    "nav3.updateGoldens",
    providers.gradleProperty("nav3.updateGoldens").isPresent.toString(),
  )
}

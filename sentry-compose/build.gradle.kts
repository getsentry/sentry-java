import io.gitlab.arturbosch.detekt.Detekt
import org.jetbrains.dokka.gradle.DokkaTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
  alias(libs.plugins.kotlin.multiplatform)
  alias(libs.plugins.kotlin.compose)
  id("com.android.library")
  alias(libs.plugins.gradle.versions)
  id("io.sentry.detekt")
  alias(libs.plugins.dokka)
  alias(libs.plugins.dokka.javadoc)
  `maven-publish` // necessary for publishMavenLocal task to publish correct artifacts
  id("io.sentry.spotless")
  id("io.sentry.jdk-target")
  id("io.sentry.publish.multiplatform")
  id("io.sentry.api-validation")
  id("io.sentry.robolectric")
  id("io.sentry.dependency-matrix")
}

// The oldest versions this module supports, which it must compile against. The Compose compiler
// emits calls into the Compose runtime it compiles against, so compiling against a newer version
// makes our composables crash with a NoSuchMethodError in apps that use an older one.
val composeFloor = dependencyMatrix.oldestVersion("sentry-compose-ui-versions.json")
// These must match the pins of the oldest version in gradle/sentry-compose-ui-versions.json.
val material3Floor = "1.2.1"
val navigationFloor = "2.7.7"

kotlin {
  explicitApi()

  androidTarget {
    compilerOptions {
      jvmTarget.set(JvmTarget.JVM_1_8)
      apiVersion.set(KotlinVersion.KOTLIN_1_9)
      languageVersion.set(KotlinVersion.KOTLIN_1_9)
    }
    publishLibraryVariants("release")
  }
  jvm("desktop") {
    compilerOptions {
      jvmTarget.set(JvmTarget.JVM_1_8)
      apiVersion.set(KotlinVersion.KOTLIN_1_9)
      languageVersion.set(KotlinVersion.KOTLIN_1_9)
    }
  }

  coreLibrariesVersion = "1.8"

  sourceSets.all {
    // Allow all experimental APIs, since MPP projects are themselves experimental
    languageSettings.apply {
      optIn("kotlin.Experimental")
      optIn("kotlin.ExperimentalMultiplatform")
    }
  }

  sourceSets {
    getByName("commonMain") {
      compilerOptions {
        apiVersion.set(KotlinVersion.KOTLIN_1_9)
        languageVersion.set(KotlinVersion.KOTLIN_1_9)
      }
    }
    getByName("androidMain") {
      dependencies {
        api(projects.sentry)
        api(projects.sentryAndroidNavigation)

        compileOnly("androidx.compose.foundation:foundation") { version { strictly(composeFloor) } }
        compileOnly("androidx.compose.runtime:runtime") { version { strictly(composeFloor) } }
        compileOnly("androidx.compose.ui:ui") { version { strictly(composeFloor) } }
        compileOnly("androidx.compose.material3:material3") { version { strictly(material3Floor) } }
        compileOnly("androidx.navigation:navigation-compose") {
          version { strictly(navigationFloor) }
        }
        implementation(libs.androidx.lifecycle.common.java8)
      }
    }
    getByName("androidUnitTest") {
      dependencies {
        implementation(libs.androidx.compose.material3)
        implementation(libs.androidx.compose.ui.test.junit4)
        implementation(libs.androidx.navigation.compose)
        implementation(libs.androidx.test.ext.junit)
        implementation(libs.androidx.test.rules)
        implementation(libs.androidx.test.runner)
        implementation(libs.google.truth)
        implementation(libs.kotlin.test.junit)
        implementation(libs.mockito.core)
        implementation(libs.mockito.kotlin)
        implementation(libs.roboelectric)
      }
    }
  }
}

android {
  compileSdk = libs.versions.compileSdk.get().toInt()
  compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()
  namespace = "io.sentry.compose"

  defaultConfig {
    minSdk = libs.versions.minSdk.get().toInt()

    // for AGP 4.1
    buildConfigField("String", "VERSION_NAME", "\"${project.version}\"")
  }

  buildTypes {
    getByName("debug") { consumerProguardFiles("proguard-rules.pro") }
    getByName("release") { consumerProguardFiles("proguard-rules.pro") }
  }

  // AGP 9 only generates unit tests for the testBuildType. The debug variant is
  // disabled, so unit tests must target release to run at all.
  testBuildType = "release"

  testOptions {
    animationsDisabled = true
    unitTests.apply {
      isReturnDefaultValues = true
      isIncludeAndroidResources = true
    }
  }

  lint {
    warningsAsErrors = true
    checkDependencies = true

    // We run a full lint analysis as build part in CI, so skip vital checks for assemble tasks.
    checkReleaseBuilds = false

    // Lint 9.5 can't load the custom checks bundled with older androidx.lifecycle releases and
    // reports that it skips them. They only cover lifecycle APIs this module doesn't call.
    disable += "ObsoleteLintCustomCheck"
  }

  buildFeatures { buildConfig = true }

  androidComponents.beforeVariants {
    it.enable = !Config.Android.shouldSkipDebugVariant(it.buildType)
  }
}

// The gesture and view hierarchy integrations read Compose internals, which change between Compose
// versions. .github/workflows/android-integration-matrix.yml runs each version's task.
dependencyMatrix {
  androidUnitTests(
    name = "composeUi",
    groups =
      listOf(
        "androidx.compose.ui",
        "androidx.compose.foundation",
        "androidx.compose.animation",
        "androidx.compose.runtime",
      ),
    versionsFile = "sentry-compose-ui-versions.json",
  )
}

// The default detekt source set is src/{main,test}, which doesn't exist in a multiplatform module.
detekt { source.setFrom("src/androidMain/kotlin", "src/androidUnitTest/kotlin") }

tasks.withType<Detekt>().configureEach {
  // Target version of the generated JVM bytecode. It is used for type resolution.
  jvmTarget = JavaVersion.VERSION_1_8.toString()
}

tasks.withType<DokkaTask>().configureEach {
  // suppress unattached source sets for docs
  dokkaSourceSets {
    matching {
      it.name.contains("androidandroid", ignoreCase = true) ||
        it.name.contains("testfixtures", ignoreCase = true)
    }
      .configureEach { suppress.set(true) }
  }
}

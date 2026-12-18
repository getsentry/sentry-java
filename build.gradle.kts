import com.diffplug.spotless.LineEnding
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
  `java-library`
  alias(libs.plugins.spotless)
  alias(libs.plugins.detekt)
  `maven-publish`
  alias(libs.plugins.kotlin.android) apply false
  alias(libs.plugins.kotlin.multiplatform) apply false
  alias(libs.plugins.kotlin.jvm) apply false
  alias(libs.plugins.kotlin.spring) apply false
  alias(libs.plugins.buildconfig) apply false
  // dokka is applied directly by sentry-compose; pinned here so it is on the classpath.
  alias(libs.plugins.dokka) apply false
  alias(libs.plugins.dokka.javadoc) apply false
  alias(libs.plugins.kotlin.compose) apply false
  alias(libs.plugins.errorprone) apply false
  alias(libs.plugins.gradle.versions) apply false
  id("io.sentry.javadoc.aggregate")
  alias(libs.plugins.android.application) apply false
}

buildscript {
  repositories {
    google()
  }
  dependencies {
    // Replaces the R8 bundled with AGP when the AGP matrix job overrides AGP. See r8 in
    // libs.versions.toml.
    if (System.getenv("VERSION_AGP") != null) classpath(libs.android.r8)
    classpath(libs.commons.compress)
  }
}

allprojects {
  group = Config.Sentry.group
  version = providers.gradleProperty(Config.Sentry.versionNameProp).get()
  description = Config.Sentry.description
  tasks {
    withType<Test>().configureEach {
      testLogging.exceptionFormat = TestExceptionFormat.FULL
      testLogging.events =
        setOf(
          TestLogEvent.SKIPPED,
          TestLogEvent.FAILED,
        )
    }
  }
}

// Subprojects format their own sources through `io.sentry.spotless`. This covers the build code
// that
// belongs to no subproject: the root and settings scripts of every build, build-logic, and
// buildSrc.
spotless {
  lineEndings = LineEnding.UNIX
  kotlin {
    target("build-logic/src/**/*.kt", "buildSrc/src/**/*.kt")
    ktfmt().googleStyle()
  }
  kotlinGradle {
    target(
      "*.gradle.kts",
      "build-logic/*.gradle.kts",
      "build-logic/src/**/*.gradle.kts",
      "buildSrc/*.gradle.kts",
      "sentry-samples/*.gradle.kts",
      "sentry-android-integration-tests/*.gradle.kts",
    )
    ktfmt().googleStyle()
  }
}

tasks.register("buildForCodeQL") {
  subprojects
    .filter {
      !it.displayName.contains("bom") && it.name != "sentry-opentelemetry"
    }
    .forEach { proj ->
      if (proj.plugins.hasPlugin("com.android.library")) {
        proj.tasks.findByName("compileReleaseUnitTestSources")?.let { testTask ->
          this.dependsOn(testTask)
        }
      } else {
        proj.tasks.findByName("testClasses")?.let { testTask ->
          this.dependsOn(testTask)
        }
      }
    }
}

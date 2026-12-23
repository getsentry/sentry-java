package io.sentry.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.ExtensionAware
import org.gradle.kotlin.dsl.create
import org.jetbrains.kotlin.gradle.dsl.KotlinSingleTargetExtension
import org.jetbrains.kotlin.gradle.dsl.abi.AbiValidationExtension
import org.jetbrains.kotlin.gradle.dsl.abi.AbiValidationMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

private val KOTLIN_PLUGIN_IDS =
  listOf(
    "org.jetbrains.kotlin.jvm",
    "org.jetbrains.kotlin.android",
    "org.jetbrains.kotlin.multiplatform",
  )

/**
 * Checks the public ABI of a module against the dump checked into its `api` directory, using the
 * Kotlin Gradle plugin's own ABI validation. Adds `checkKotlinAbi`, which `check` depends on, and
 * `updateKotlinAbi`, which rewrites the dump. Both also cover the hybrid SDK API dump, see
 * [registerHybridSdkApiDump].
 */
@OptIn(ExperimentalAbiValidation::class)
class SentryApiValidationPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    val extension = project.extensions.create<ApiValidationExtension>("sentryApiValidation")

    // The abiValidation extension only exists once a Kotlin plugin has been applied, and a module
    // may list this plugin before that one.
    KOTLIN_PLUGIN_IDS.forEach {
      project.pluginManager.withPlugin(it) { enable(project, extension) }
    }
  }

  private fun enable(project: Project, extension: ApiValidationExtension) {
    val kotlin = project.extensions.getByName("kotlin") as ExtensionAware
    when (val abi = kotlin.extensions.getByName("abiValidation")) {
      is AbiValidationMultiplatformExtension -> abi.also { it.enabled.set(true) }
      is AbiValidationExtension -> abi.also { it.enabled.set(true) }
      else -> throw GradleException("Unexpected abiValidation extension: ${abi.javaClass.name}")
    }.filters {
      exclude {
        // Lazy, because the module configures the extension after this plugin has been applied.
        byNames.addAll(extension.ignoredPackages.map { it.map { pkg -> "$pkg.**" } })
        // Internal API has no compatibility guarantee, so changing it isn't an API change.
        annotatedWith.add("org.jetbrains.annotations.ApiStatus.Internal")
      }
    }
    // KGP's check reads the api directory that its update writes but doesn't order the two, so
    // Gradle fails `updateKotlinAbi check` for using an output without a dependency.
    val update = project.tasks.named("updateKotlinAbi")
    project.tasks.named("checkKotlinAbi") { mustRunAfter(update) }
    // Multiplatform modules have no hybrid SDK API.
    if (kotlin is KotlinSingleTargetExtension<*>) {
      registerHybridSdkApiDump(project, kotlin.target)
    }
  }
}

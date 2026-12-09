package io.sentry.gradle

import java.io.File
import java.net.URLClassLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.abi.tools.AbiFilters
import org.jetbrains.kotlin.abi.tools.AbiTools
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget

private const val HYBRID_SDK_API = "io.sentry.HybridSdkApi"

/**
 * Adds a second ABI dump to the module, `api/<module>-hybrid.api`, that lists only the elements
 * marked `@HybridSdkApi`. `checkKotlinAbi` checks it and `updateKotlinAbi` rewrites it. A module
 * without marked elements has no dump file, so every module is covered without opting in.
 *
 * KGP's own dump tasks take only the one set of filters in `abiValidation.filters`, and KGP no
 * longer supports the `abiValidation.variants` DSL that added dumps with filters of their own. So
 * these tasks run KGP's ABI tools themselves.
 */
internal fun registerHybridSdkApiDump(project: Project, target: KotlinTarget) {
  val fileName = "${project.name}-hybrid.api"
  // The ABI tools that KGP resolves for the main dump, so both dumps have the same format.
  val abiTools = project.configurations.named("kotlinInternalAbiValidation")
  // The same compilation that KGP dumps.
  val compilationName =
    if (target.platformType == KotlinPlatformType.androidJvm) "release" else "main"
  val compiledClasses = project.files()
  target.compilations
    .matching { it.name == compilationName }
    .all { compiledClasses.from(output.classesDirs) }

  val dump =
    project.tasks.register<DumpHybridSdkApiTask>("dumpHybridSdkApi") {
      abiToolsClasspath.from(abiTools)
      classes.from(compiledClasses)
      dumpFile.set(project.layout.buildDirectory.file("kotlin/abi-hybrid/$fileName"))
    }
  val check =
    project.tasks.register<CheckHybridSdkApiTask>("checkHybridSdkApi") {
      abiToolsClasspath.from(abiTools)
      actualDump.set(dump.flatMap { it.dumpFile })
      referenceDump.set(project.layout.projectDirectory.file("api/$fileName"))
    }
  val update =
    project.tasks.register<UpdateHybridSdkApiTask>("updateHybridSdkApi") {
      actualDump.set(dump.flatMap { it.dumpFile })
      referenceDump.set(project.layout.projectDirectory.file("api/$fileName"))
    }

  project.tasks.named("checkKotlinAbi") { dependsOn(check) }
  project.tasks.named("updateKotlinAbi") { dependsOn(update) }
}

@CacheableTask
abstract class DumpHybridSdkApiTask : DefaultTask() {
  @get:Classpath abstract val abiToolsClasspath: ConfigurableFileCollection

  @get:Classpath abstract val classes: ConfigurableFileCollection

  @get:OutputFile abstract val dumpFile: RegularFileProperty

  @TaskAction
  fun dump() {
    val classFiles = classes.asFileTree.matching { include("**/*.class") }
    val filters = AbiFilters(emptySet(), emptySet(), setOf(HYBRID_SDK_API), emptySet())
    withAbiTools(abiToolsClasspath) { tools ->
      dumpFile.get().asFile.bufferedWriter().use { tools.printJvmDump(it, classFiles, filters) }
    }
  }
}

@DisableCachingByDefault(because = "Produces no output")
abstract class CheckHybridSdkApiTask : DefaultTask() {
  @get:Classpath abstract val abiToolsClasspath: ConfigurableFileCollection

  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val actualDump: RegularFileProperty

  // Not an @InputFile, because a module without marked elements has no reference dump.
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val referenceDump: RegularFileProperty

  @TaskAction
  fun check() {
    val actual = actualDump.get().asFile
    val reference = referenceDump.get().asFile
    if (!reference.isFile) {
      if (actual.isEmptyDump()) return
      throw GradleException("$reference doesn't exist. Run updateKotlinAbi to create it.")
    }
    val diff = withAbiTools(abiToolsClasspath) { it.filesDiff(reference, actual) } ?: return
    throw GradleException(
      "The API that hybrid SDKs use has changed. Coordinate with the hybrid SDKs that use it, " +
        "then run updateKotlinAbi.\n\n$diff",
    )
  }
}

// Its output is the one file, not the whole api directory, which KGP's dump reads from.
@DisableCachingByDefault(because = "Only copies a file")
abstract class UpdateHybridSdkApiTask : DefaultTask() {
  @get:InputFile
  @get:PathSensitive(PathSensitivity.NONE)
  abstract val actualDump: RegularFileProperty

  @get:OutputFile abstract val referenceDump: RegularFileProperty

  @TaskAction
  fun update() {
    val actual = actualDump.get().asFile
    val reference = referenceDump.get().asFile
    if (actual.isEmptyDump()) reference.delete() else actual.copyTo(reference, overwrite = true)
  }
}

private fun File.isEmptyDump() = readText().isBlank()

private fun <T> withAbiTools(classpath: FileCollection, action: (AbiTools) -> T): T {
  val urls = classpath.map { it.toURI().toURL() }.toTypedArray()
  return URLClassLoader(urls, AbiToolsApiClassLoader()).use { action(AbiTools.getInstance(it)) }
}

/**
 * Shares only the ABI tools API with the tools, so that they run on the Kotlin libraries from their
 * own classpath and not on the ones Gradle and KGP load. KGP isolates its own dump the same way.
 */
private class AbiToolsApiClassLoader : ClassLoader(getPlatformClassLoader()) {
  override fun loadClass(name: String, resolve: Boolean): Class<*> =
    // Exact, because the implementation and its shaded ASM live in subpackages of the API's.
    if (name.substringBeforeLast('.') == AbiTools::class.java.packageName) {
      AbiTools::class.java.classLoader.loadClass(name)
    } else {
      super.loadClass(name, resolve)
    }
}

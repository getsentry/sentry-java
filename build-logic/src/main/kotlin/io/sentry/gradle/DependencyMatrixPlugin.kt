package io.sentry.gradle

import com.android.build.api.variant.HasHostTests
import com.android.build.api.variant.HasHostTestsBuilder
import com.android.build.api.variant.HostTestBuilder
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import groovy.json.JsonSlurper
import javax.inject.Inject
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import org.gradle.language.base.plugins.LifecycleBasePlugin

/**
 * Tests a module against several versions of its third-party dependencies, as apps may use older or
 * newer versions than the ones we compile against.
 *
 * Each matrix in a module's `dependencyMatrix` block tests a single dependency, such as
 * kotlinx.serialization, or several that are released together, such as the Compose UI groups. A
 * JSON file in `gradle/` lists the versions to test.
 *
 * **How to use it**
 *
 * To add a matrix:
 *
 * 1. List the dependency versions you want to test against in a new `gradle/<name>-versions.json`,
 *    oldest first. See [MatrixVersion] for the format.
 *
 * 2. Apply `io.sentry.dependency-matrix` in the module's build file, and add a `dependencyMatrix`
 *    block that calls [DependencyMatrixExtension.androidUnitTests] or
 *    [DependencyMatrixExtension.jvmTestSuites].
 *
 * 3. Add the matrix's `<name>Test` task to a CI workflow, such as `android-integration-matrix.yml`
 *    or `spring-boot-4-matrix.yml`.
 *
 * Once a matrix has been added, you can update the versions you test against by adding or removing
 * them from the matrix's version file, `gradle/<name>-versions.json`.
 *
 * **Automatic updates (optional)**
 *
 * Dependabot can't update `gradle/<name>-versions.json` files, but
 * [Junior](https://github.com/getsentry/junior) can. Ask it for a scheduled automation that opens a
 * PR against `gradle/<name>-versions.json` to:
 *
 * - replace the latest stable version when there's a new one;
 *
 * - add or replace the latest pre-release, and remove it once a newer stable version is out; and
 *
 * - leave the oldest version alone, as raising it can change what we support.
 */
class DependencyMatrixPlugin : Plugin<Project> {
  override fun apply(project: Project) {
    project.extensions.create("dependencyMatrix", DependencyMatrixExtension::class.java)
  }
}

/**
 * One entry in a `gradle/<name>-versions.json` file, written as either:
 *
 * - a version: `"1.13.1"`, or
 *
 * - a version with pins: `{"version": "1.8.3", "pin": {"androidx.compose.material3": "1.3.2"}}`
 *
 * `version` applies to the dependencies listed in the matrix's `groups`, such as Compose UI. `pin`
 * sets the version of any other dependency the tests use that aren't covered by the matrix's
 * `groups`, such as Material 3, when its usual version is too new to work with `version`. Pinning a
 * dependency that `groups` already covers is an error.
 *
 * A dependency is a group (`io.ktor`) or a module (`io.ktor:ktor-client-core`). A module name can
 * end in `*`.
 */
internal class MatrixVersion(
  val version: String,
  val groups: List<String>,
  pinned: Map<String, String>,
) {
  init {
    pinned.keys.forEach { pin ->
      val group = groups.find { it.matches(pin.substringBefore(':'), pin.substringAfter(':', "")) }
      check(group == null) {
        "The dependency matrix can't pin $pin, because it tests $group at $version"
      }
    }
  }

  val forced = groups.associateWith { version } + pinned
  val suffix = version.replace('.', '_').replace('-', '_')
}

abstract class DependencyMatrixExtension @Inject constructor(private val project: Project) {

  /**
   * The first version in `gradle/<versionsFile>`, which is the oldest. A module that compiles
   * against the oldest version it supports can read it here rather than repeat it.
   */
  fun oldestVersion(versionsFile: String): String =
    versions(emptyList(), versionsFile).first().version

  /**
   * Runs an Android library module's unit tests with every dependency in [groups] at each version
   * in `gradle/<versionsFile>`, in `<name>Test<version>`, such as `composeUiTest1_13_0_rc01`.
   *
   * An entry in [groups] can also be a module, such as
   * `org.jetbrains.kotlinx:kotlinx-serialization-*`, for a group whose other modules have versions
   * of their own.
   */
  fun androidUnitTests(name: String, groups: List<String>, versionsFile: String) {
    matrix(name, groups, versionsFile) { version ->
      listOf(androidUnitTest("$name${version.suffix}", version))
    }
  }

  /**
   * Runs a JVM module's test suites with every dependency in [groups] at each version in
   * `gradle/<versionsFile>`. [suites] picks the suites; each runs in `<suite><Name><version>`, such
   * as `integrationTestSpringBoot3_4_13`, and `<name>Test<version>` runs all of a version's.
   */
  fun jvmTestSuites(
    name: String,
    groups: List<String>,
    versionsFile: String,
    suites: JvmTestSuitesMatrix.() -> Unit,
  ) {
    matrix(name, groups, versionsFile) { version ->
      JvmTestSuitesMatrix(project, name, version).apply(suites).tests
    }
  }

  /**
   * Registers `<name>Test<version>` for each version in `gradle/<versionsFile>`, running the test
   * tasks that [tests] returns for it, and `<name>Test` for every version. The versions run one at
   * a time: the configuration cache would run them all at once, and their test JVMs together ran
   * out of memory with 16 GB.
   */
  private fun matrix(
    name: String,
    groups: List<String>,
    versionsFile: String,
    tests: (MatrixVersion) -> List<String>,
  ) {
    val all =
      project.tasks.register("${name}Test") {
        description = "Runs the tests with every version in gradle/$versionsFile."
        group = LifecycleBasePlugin.VERIFICATION_GROUP
      }
    var previous = emptyList<String>()
    versions(groups, versionsFile).forEach { version ->
      val current = tests(version)
      val before = previous
      project.tasks.named { it in current }.configureEach { mustRunAfter(before) }
      previous = current
      val versionTest =
        project.tasks.register("${name}Test${version.suffix}") {
          description = "Runs the tests with ${groups.joinToString()} at ${version.version}."
          group = LifecycleBasePlugin.VERIFICATION_GROUP
          dependsOn(current)
        }
      all.configure { dependsOn(versionTest) }
    }
  }

  private fun versions(groups: List<String>, versionsFile: String): List<MatrixVersion> {
    val file = project.layout.settingsDirectory.file("gradle/$versionsFile")
    val entries =
      JsonSlurper().parseText(project.providers.fileContents(file).asText.get()) as List<*>
    check(entries.isNotEmpty()) { "gradle/$versionsFile lists no versions" }
    return entries.map { entry ->
      val version = if (entry is Map<*, *>) entry["version"] as String else entry as String
      val pin = (entry as? Map<*, *>)?.get("pin") as Map<*, *>?
      val pinned = pin.orEmpty().entries.associate { (group, v) -> group as String to v as String }
      MatrixVersion(version, groups, pinned)
    }
  }

  /**
   * A build type of [name] based on the test build type, whose unit tests compile and run with the
   * [version]. Android needs a variant per version, because AGP builds the R class and resources
   * the unit tests run with from the variant's dependencies. The tests also compile against
   * [version]: Kotlin compiler plugins such as the Compose compiler emit calls into the library's
   * runtime that older versions don't have.
   *
   * Revisit this once the modules can use AGP test suites: a test suite per version could replace
   * the extra build types.
   */
  private fun androidUnitTest(name: String, version: MatrixVersion): String {
    val components = project.extensions.getByType(LibraryAndroidComponentsExtension::class.java)
    components.finalizeDsl { android ->
      val base = android.testBuildType
      android.buildTypes.create(name) {
        initWith(android.buildTypes.getByName(base))
        matchingFallbacks += base
      }
    }
    // AGP only generates unit tests for the test build type.
    components.beforeVariants(components.selector().withBuildType(name)) {
      (it as HasHostTestsBuilder).hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
    components.onVariants(components.selector().withBuildType(name)) {
      val unitTest = (it as HasHostTests).hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE)
      unitTest.compileConfiguration.force(version.forced)
      unitTest.runtimeConfiguration.force(version.forced)
      unitTest.runtimeConfiguration.checkResolvesTo(version)
    }
    val unitTest = "test${name.replaceFirstChar(Char::uppercase)}UnitTest"
    // Keeps them out of `check`, which runs the test build type's unit tests only, like without a
    // matrix. For example, `composeUi` at 1.8.3 adds the build type `composeUi1_8_3`, and AGP makes
    // `test` depend on its `testComposeUi1_8_3UnitTest`. In a Kotlin Multiplatform module, such as
    // sentry-compose, KGP's `allTests`, which `check` also runs, depends on it too. Both add those
    // dependencies after the build script runs, so they can only be removed in afterEvaluate.
    project.afterEvaluate {
      project.tasks
        .named { it == "test" || it == "allTests" }
        .configureEach {
          setDependsOn(dependsOn.mapNotNull { it.withoutTask(unitTest) })
        }
    }
    return unitTest
  }
}

/**
 * Returns this task dependency without the task named [name], or null when it is that task.
 *
 * AGP adds each unit test to `test` as a `TaskProvider`. KGP adds them to `allTests` as one
 * provider of a list of providers of task lists, so this looks inside providers and lists:
 * ```
 * test:     [provider(task 'testReleaseUnitTest'), provider(task 'testComposeUi1_8_3UnitTest')]
 * allTests: [provider { [provider { [task 'testReleaseUnitTest'] },
 *                        provider { [task 'testComposeUi1_8_3UnitTest'] }] }]
 * ```
 */
private fun Any.withoutTask(name: String): Any? =
  when (this) {
    is TaskProvider<*> -> takeUnless { it.name == name }
    is Task -> takeUnless { it.name == name }
    is Provider<*> -> map { it.withoutTask(name) ?: emptyList<Any>() }
    is Iterable<*> -> mapNotNull { it?.withoutTask(name) }
    else -> this
  }

/**
 * The test suites of a JVM module that run on [version]. The suites and the module compile once,
 * against the catalog's version, and each suite's tests run on a runtime classpath resolved for
 * [version].
 */
class JvmTestSuitesMatrix
internal constructor(
  private val project: Project,
  private val name: String,
  private val version: MatrixVersion,
) {
  internal val tests = mutableListOf<String>()
  private val suffix = name.replaceFirstChar(Char::uppercase) + version.suffix

  /**
   * Runs [suite]'s tests in `<testName><Name><version>`. [testName] tells apart several tasks of
   * one suite, and [configure] adds what the suite's own task has beyond its classes and classpath.
   */
  fun test(suite: String, testName: String = suite, configure: Test.() -> Unit = {}) {
    // Created now rather than with the task, so `dependencies --configuration` finds it.
    val runtimeClasspath = runtimeClasspath(suite)
    val task = "$testName$suffix"
    project.tasks.register(task, Test::class.java) {
      description = "Runs $testName on $name ${version.version}."
      group = LifecycleBasePlugin.VERIFICATION_GROUP
      testClassesDirs = sourceSet(suite).output.classesDirs
      classpath = runtimeClasspath
      useJUnit()
      configure()
    }
    tests += task
  }

  /** [sourceSet]'s output and runtime dependencies, with the matrix's groups at [version]. */
  fun runtimeClasspath(sourceSet: String): FileCollection {
    val sources = sourceSet(sourceSet)
    val configurationName = "$sourceSet${suffix}RuntimeClasspath"
    val configurations = project.configurations
    val dependencies =
      configurations.findByName(configurationName)
        ?: configurations
          .resolvable(configurationName) {
            extendsFrom(
              configurations.getByName(sources.implementationConfigurationName),
              configurations.getByName(sources.runtimeOnlyConfigurationName),
            )
            attributes.addAllLater(
              configurations.getByName(sources.runtimeClasspathConfigurationName).attributes,
            )
            force(version.forced)
            checkResolvesTo(version)
          }
          .get()
    return sources.output + dependencies
  }

  private fun sourceSet(name: String) =
    project.extensions.getByType(SourceSetContainer::class.java).getByName(name)
}

/**
 * Has every dependency in a forced group or module resolve to its version, as setting the version
 * in the catalog does. This also overrides a `strictly` version.
 */
private fun Configuration.force(versions: Map<String, String>) {
  // A module's own version takes precedence over its group's.
  val (modules, groups) = versions.entries.partition { ':' in it.key }
  resolutionStrategy.eachDependency {
    val forced =
      (modules + groups).firstOrNull { (key) -> key.matches(requested.group, requested.name) }
    forced?.let { useVersion(it.value) }
  }
}

/**
 * Fails the build unless every dependency in the matrix's `groups` resolves to [version]. Without
 * this, a typo in `groups` would go unnoticed, and the tests would pass on the wrong version.
 *
 * Pins aren't checked: modules can share a versions file, so a pin may be for a dependency that
 * this module doesn't use.
 */
private fun Configuration.checkResolvesTo(version: MatrixVersion) {
  val configuration = name
  incoming.afterResolve {
    // Gradle's own error will indicate what it couldn't find and where it looked.
    if (resolutionResult.allDependencies.any { it is UnresolvedDependencyResult }) {
      return@afterResolve
    }
    val resolved = resolutionResult.allComponents.mapNotNull { it.id as? ModuleComponentIdentifier }
    version.groups.forEach { group ->
      val versions =
        resolved.filter { group.matches(it.group, it.module) }.map { it.version }.distinct()
      check(versions == listOf(version.version)) {
        "The dependency matrix expected $group at ${version.version} in $configuration, but found " +
          versions.joinToString().ifEmpty { "no such dependency" }
      }
    }
  }
}

/** Whether this group, or module whose name can end in `*`, includes the module [group]:[name]. */
private fun String.matches(group: String, name: String) =
  when {
    ':' !in this -> this == group
    endsWith("*") -> "$group:$name".startsWith(removeSuffix("*"))
    else -> this == "$group:$name"
  }

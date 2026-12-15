package io.sentry.compose.navigation3.internal.lifecycle

import android.os.Build
import java.io.File
import org.junit.Test

/**
 * Runs every scenario of [NavLeaseGoldenTest] through both [NavLeaseCoordinator] and
 * [NavForegroundCoordinator], and checks the steps where they treat the scope differently against a
 * golden file. See [leaseScenario] to update it.
 */
class NavCoordinatorComparisonTest {

  @Test
  fun `the coordinators differ only where the golden file says`() {
    val (different, same) =
      collectScenarios()
        .sortedBy { it.name }
        .map { it.name to differences(it) }
        .partition { (_, differences) -> differences.isNotEmpty() }

    val report = buildString {
      appendLine("# Steps where NavForegroundCoordinator (new) treats the scope differently from")
      appendLine("# NavLeaseCoordinator (old), in the scenarios of NavLeaseGoldenTest.")
      appendLine()
      appendLine("Same in ${same.size} of ${same.size + different.size} scenarios:")
      same.forEach { (name, _) -> appendLine("  $name") }
      different.forEach { (name, differences) ->
        appendLine()
        appendLine("## $name")
        appendLine()
        append(differences)
      }
    }
    checkGolden(File("src/test/resources/nav-coordinator-comparison.txt"), report)
  }

  private fun differences(scenario: CollectedScenario): String {
    val byApiLevel = API_LEVELS.associateWith { differences(scenario, it) }
    return if (byApiLevel.values.distinct().size == 1) {
      byApiLevel.values.first()
    } else {
      byApiLevel.entries.joinToString("\n") { (apiLevel, differences) ->
        val heading = if (apiLevel < Build.VERSION_CODES.Q) "Below API 29" else "API 29+"
        "$heading:\n${differences.ifEmpty { "  same\n" }}"
      }
    }
  }

  private fun differences(scenario: CollectedScenario, apiLevel: Int): String {
    val old = NavLeaseScenario(apiLevel, ::NavLeaseCoordinator).apply(scenario.block).outcomes
    val new = NavLeaseScenario(apiLevel, ::NavForegroundCoordinator).apply(scenario.block).outcomes
    check(old.map { it.step } == new.map { it.step })

    return old
      .zip(new)
      .filter { (old, new) -> old != new }
      .joinToString("") { (old, new) -> "▶ ${old.step}\n  old: ${old.text}\n  new: ${new.text}\n" }
  }

  private val StepOutcome.text: String
    get() {
      val calls = calls.joinToString().ifEmpty { "nothing" }
      return "$calls → published: ${published.joinToString().ifEmpty { "none" }}"
    }
}

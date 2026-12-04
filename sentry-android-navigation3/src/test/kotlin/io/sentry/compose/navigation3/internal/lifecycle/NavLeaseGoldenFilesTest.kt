package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/**
 * Checks that the golden files and the scenarios in [NavLeaseGoldenTest] and
 * [NavLeaseSagpGoldenTest] match one to one.
 */
class NavLeaseGoldenFilesTest {

  @Test
  fun `every golden file belongs to a scenario, and every scenario has its own name`() {
    val scenarioNames = collectScenarioNames {
      listOf(NavLeaseGoldenTest(), NavLeaseSagpGoldenTest()).forEach { tests ->
        tests.javaClass.declaredMethods
          .filter { it.isAnnotationPresent(Test::class.java) }
          .forEach { it.invoke(tests) }
      }
    }

    assertWithMessage("Scenario names used more than once")
      .that(scenarioNames)
      .containsNoDuplicates()
    assertWithMessage(
        "Golden files without a scenario, e.g., left behind by a renamed or deleted one, or " +
          "scenarios without a golden file. Delete the first; run the tests with " +
          "-Pnav3.updateGoldens to create the second.",
      )
      .that(goldenFileNames())
      .containsExactlyElementsIn(scenarioNames)
    assertThat(scenarioNames).isNotEmpty()
  }
}

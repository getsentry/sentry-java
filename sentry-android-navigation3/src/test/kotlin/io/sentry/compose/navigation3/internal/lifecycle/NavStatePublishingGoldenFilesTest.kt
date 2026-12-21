package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/**
 * Checks the names of the [goldenScenarios] against each other and against the golden files.
 *
 * A scenario without a golden file needs no check here: [NavStatePublishingGoldenTest] fails for
 * it.
 */
class NavStatePublishingGoldenFilesTest {

  @Test
  fun `every scenario has its own name`() {
    val scenarioNames = goldenScenarios.map { it.name }

    assertWithMessage("Scenario names used more than once")
      .that(scenarioNames)
      .containsNoDuplicates()
  }

  @Test
  fun `every golden file belongs to a scenario`() {
    val scenarioNames = goldenScenarios.map { it.name }

    val goldenFilesWithoutScenario = goldenFileNames() - scenarioNames.toSet()

    assertWithMessage(
        "Golden files without a scenario, e.g., left behind by a renamed or deleted scenario. " +
          "Delete them.",
      )
      .that(goldenFilesWithoutScenario)
      .isEmpty()
  }
}

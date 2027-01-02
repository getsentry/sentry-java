package io.sentry.compose.navigation3.internal.lifecycle

import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Checks what the nav effect filter and the nav state pipeline decide in each of the
 * [goldenScenarios], i.e., the [NavDecisionLog] lines the scenario produces, against the transcript
 * in the scenario's golden file in `src/test/resources/nav-state-publishing-golden-transcripts`, so
 * that a change to the filtering, selection, or publishing policy shows up as a diff of the
 * decisions it changes. See [GoldenScenario.checkTranscript] for how to update the golden files,
 * and this package's `TESTING.md` for how to read a transcript and why a scenario's event order
 * must be checked against a device.
 */
@RunWith(Parameterized::class)
internal class NavStatePublishingGoldenTest(private val scenario: GoldenScenario) {

  @Test
  fun `the scenario's transcript matches its golden file`() {
    scenario.checkTranscript()
  }

  companion object {
    @JvmStatic @Parameterized.Parameters(name = "{0}") fun scenarios() = goldenScenarios
  }
}

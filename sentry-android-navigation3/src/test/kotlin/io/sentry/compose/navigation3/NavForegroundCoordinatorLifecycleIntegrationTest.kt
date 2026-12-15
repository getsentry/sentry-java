package io.sentry.compose.navigation3

import io.sentry.compose.navigation3.internal.lifecycle.INavCoordinator
import io.sentry.compose.navigation3.internal.lifecycle.NavForegroundCoordinator

/** Runs the tests of [SentryNavEffectLifecycleIntegrationTest] with [NavForegroundCoordinator]. */
class NavForegroundCoordinatorLifecycleIntegrationTest : SentryNavEffectLifecycleIntegrationTest() {

  override fun newCoordinator(): INavCoordinator = NavForegroundCoordinator()
}

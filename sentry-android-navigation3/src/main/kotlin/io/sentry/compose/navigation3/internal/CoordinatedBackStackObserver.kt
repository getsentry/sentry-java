package io.sentry.compose.navigation3.internal

import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.backstack.BackStackObserver
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectPlacement
import io.sentry.compose.navigation3.internal.lifecycle.NavScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline

/**
 * A [BackStackObserver] whose updates to a shared mutable [IScope] are coordinated with those of
 * other `BackStackObserver`s.
 *
 * Coordination is achieved via [NavScopes].
 *
 * One instance records for all nav effects in a [NavEffectGroup]. The group decides which nav
 * effect's snapshots the instance receives.
 *
 * **Usage**
 *
 * Creating an instance registers the observed nav effect with the [NavStatePipeline]. Call
 * [dispose] when observation ends.
 *
 * Instances targeting the same [IScope] must be created with the same [NavStatePipeline].
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Confine its use to the main thread. The [NavStatePipeline]
 * that its [NavScopes] registers with acts on the callbacks of the
 * [lifecycle][NavEffectOwner.lifecycle] of the nav effect's owner, and the Android framework
 * invokes those callbacks from the main thread.
 */
internal class CoordinatedBackStackObserver(
  scopes: IScopes,
  pipeline: NavStatePipeline,
  /** The placement of the nav effects whose back stacks this instance observes. */
  placement: NavEffectPlacement,
) {

  private val navScopes = NavScopes(scopes, pipeline, placement)
  private val observer = BackStackObserver(navScopes)

  fun onBackStackChanged(snapshot: BackStackSnapshot<*>) {
    navScopes.onBackStackUpdate()
    observer.onBackStackChanged(snapshot)
  }

  fun dispose() {
    // Call disposal on both the observer and navScopes in case their (currently overlapping)
    // implementations drift over time.
    observer.dispose()
    navScopes.dispose()
  }
}

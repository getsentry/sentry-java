package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.DefaultNavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline

/**
 * Every nav effect in the composition, grouped by [NavEffectOwner].
 *
 * **The big picture: Managing access to the globally shared `IScope`**
 *
 * The Android SDK writes nav data to a globally shared `IScope` instance. To avoid overwriting or
 * misattributing nav state, only one nav effect may write to that `IScope` at a time. We use a
 * two-tiered system to ensure as much:
 *
 * - *Tier 1*: Keep one nav effect per owner, and ignore the owner's others. [OwnerNavEffects]
 *   handles this tier, with one instance per owner. This class creates the instances, and passes
 *   each nav effect's calls to the instance of its owner.
 *
 * - *Tier 2*: Select one of the kept nav effects, based (roughly) on which owner is currently in a
 *   resumed state, and publish its nav state to the shared `IScope`. The [NavStatePipeline] handles
 *   this tier.
 *
 * ```text
 *    nav effect    nav effect          nav effect
 *         │             │                   │
 *         └──────┬──────┘                   │
 *                │ register(), onBackStackChanged(), unregister()
 *                ▼                          ▼
 * ┌───────────────────────────────────────────────────┐
 * │                 NavEffectRegistry                 │
 * │                                                   │
 * │  ┌─────────────────────┐ ┌─────────────────────┐  │
 * │  │   OwnerNavEffects   │ │   OwnerNavEffects   │  │  Tier 1: Which of the owner's
 * │  │                     │ │                     │  │  nav effects is kept?
 * │  │ keeps one nav effect│ │ keeps one nav effect│  │
 * │  └──────────┬──────────┘ └──────────┬──────────┘  │
 * └─────────────┼───────────────────────┼─────────────┘
 *               │ nav state of the owner│
 *               └───────────┬───────────┘
 *                           ▼
 *                 ┌──────────────────┐
 *                 │ NavStatePipeline │                   Tier 2: Which owner is
 *                 └─────────┬────────┘                   the user on?
 *                           ▼
 *                     shared IScope
 * ```
 *
 * **Owners**
 *
 * An owner is an Activity or Fragment. The content of a Compose `Dialog` counts as a separate owner
 * from the content beneath it, because the two show different screens. A nav effect in the `Dialog`
 * is therefore kept alongside one beneath it, and tier 2 chooses between them.
 *
 * Tier 1 treats owners independently: a nav effect never affects which nav effect is kept for
 * another owner. The same applies to nav effects of one owner that have different [IScopes].
 *
 * **Usage**
 *
 * All nav effects that write to the same `IScope` must use the same instance.
 *
 * 1. When a nav effect enters the composition, call [register].
 *
 * 2. Pass each update of its back stack to [onBackStackChanged].
 *
 * 3. When the nav effect leaves the composition, call [unregister].
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the main thread.
 */
internal class NavEffectRegistry(
  private val pipeline: NavStatePipeline,
  /** Logs the choices made in tier 1, which the [NavStatePipeline] can't see. */
  private val decisionLog: NavDecisionLog = DefaultNavDecisionLog(),
) {

  private val owners = mutableMapOf<OwnerKey, OwnerNavEffects>()

  /** The owner of each registered nav effect. */
  private val ownerKeys = mutableMapOf<NavEffectId, OwnerKey>()

  /** Registers [effect] as the newest nav effect of [owner]. Must be called once per [effect]. */
  fun register(
    effect: NavEffectId,
    scopes: IScopes,
    owner: NavEffectOwner,
    /** Whether the nav effect is in a dialog window (see [NavStatePipeline.register]). */
    isInDialogWindow: Boolean,
  ) {
    val key = OwnerKey(scopes, owner.lifecycle, isInDialogWindow)
    ownerKeys[effect] = key
    owners.getOrPut(key) { startRecording(scopes, owner, isInDialogWindow) }.add(effect)
  }

  /**
   * Reports a change to the back stack of [effect], or to the options that apply to it. No-ops if
   * the nav effect isn't registered.
   *
   * Callers must not report the same state twice in a row, as doing so may duplicate Sentry data.
   */
  fun onBackStackChanged(effect: NavEffectId, snapshot: BackStackSnapshot<*>) {
    owners[ownerKeys[effect]]?.onBackStackChanged(effect, snapshot)
  }

  /** Removes [effect]. Repeated calls no-op. */
  fun unregister(effect: NavEffectId) {
    val key = ownerKeys.remove(effect) ?: return
    val ownerNavEffects = owners.getValue(key)

    ownerNavEffects.remove(effect)
    if (ownerNavEffects.isEmpty) {
      owners.remove(key)
    }
  }

  private fun startRecording(
    scopes: IScopes,
    owner: NavEffectOwner,
    isInDialogWindow: Boolean,
  ): OwnerNavEffects {
    val observer = CoordinatedBackStackObserver(scopes, pipeline)
    observer.attach(owner, isInDialogWindow)
    return OwnerNavEffects(owner, observer, decisionLog)
  }

  private data class OwnerKey(
    private val scopes: IScopes,
    private val lifecycle: Lifecycle,
    private val isInDialogWindow: Boolean,
  )
}

/**
 * The [NavEffectRegistry] shared by default by all nav effects.
 *
 * **Lifetime**
 *
 * The default instance and its [NavStatePipeline] live as long as the process, since they follow
 * nav effect lifecycles rather than the SDK's. Closing and re-initializing the SDK doesn't require
 * a reset because:
 *
 * - nav effects resolve the current scopes on every call;
 *
 * - while the SDK is closed, [NavStatePipeline] keeps tracking Activities and nav effects, but
 *   publishes nothing, since there's no scope; and
 *
 * - unpublishing compares by reference, so values published to an earlier scope don't affect the
 *   current one.
 *
 * Not resetting has two limitations:
 *
 * - The new scope has no screen name or navigation context until the published nav effect navigates
 *   or another nav effect is published, because [NavStatePipeline] doesn't detect the new scope.
 *
 * - A nav transaction that's still running when the SDK is closed and re-initialized can be bound
 *   to the new scope the next time it's published, although its client has been closed. Spans then
 *   attach to it, and are lost, until it times out or the next navigation finishes it.
 */
internal val defaultNavEffectRegistry: NavEffectRegistry = NavEffectRegistry(NavStatePipeline())

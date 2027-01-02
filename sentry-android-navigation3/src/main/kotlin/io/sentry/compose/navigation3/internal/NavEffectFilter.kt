package io.sentry.compose.navigation3.internal

import android.view.View
import androidx.lifecycle.Lifecycle
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.DefaultNavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectPlacement
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline

/**
 * A filter that lets only one [NavEffect] per [NavEffectOwner] and window record its nav state.
 *
 * **The big picture: Managing access to the globally shared `IScope`**
 *
 * The Android SDK writes nav state to a globally shared `IScope` instance. To avoid clobbering or
 * misattributing that state, only one nav effect may write to the `IScope` at a time. We use a
 * two-tiered system to ensure as much:
 *
 * - *Tier 1 filters out all but a single nav effect per owner and window*: `NavEffectFilter`
 *   creates an [OwnerNavEffects] instance for each `NavEffectOwner` and window. `OwnerNavEffects`
 *   chooses one of the owner's nav effects in that window to observe and ignores the others.
 *
 * - *Tier 2 selects the resumed tier 1 owner and publishes the state of its effect*: Each of the
 *   observed effects from tier 1 is registered with the [NavStatePipeline]. The pipeline selects
 *   one of those effects based (roughly) on which owner is currently in a resumed state. The
 *   pipeline publishes the selected effect's nav state to the shared `IScope`. (The selected effect
 *   changes as owners enter and leave resumed state.)
 *
 * Here's an overview:
 * ```text
 * ┌────────────────────────────┐ ┌─────────────────────────┐
 * │    Nav effect owner #1     │ │   Nav effect owner #2   │
 * │    (e.g., HomeActivity)    │ │ (e.g., ProductActivity) │
 * │                            │ │                         │
 * │ Nav effect A  Nav effect B │ │      Nav effect C       │
 * │       │             │      │ │           │             │
 * │       └──────┬──────┘      │ │           │             │
 * └──────────────┼─────────────┘ └───────────┼─────────────┘
 *     register(), onBackStackChanged(), unregister()
 *                │                           │
 *                │                           │
 * -------------------------------------------------------------------------------
 *                │                           │
 *                ▼                           ▼              Tier 1:
 * ┌─────────────────────────────────────────────────────┐
 * │                  NavEffectFilter                    │   Observes one nav
 * │                                                     │   effect per owner and
 * │  ┌─────────────────────┐ ┌───────────────────────┐  │   ignores the rest
 * │  │   OwnerNavEffects   │ │   OwnerNavEffects     │  │
 * │  │  (for HomeActivity) │ │ (for ProductActivity) │  │
 * │  │                     │ │                       │  │
 * │  │ observes nav effect │ │  observes nav effect  │  │
 * │  │ B and ignores A     │ │  C (its sole effect)  │  │
 * │  └──────────┬──────────┘ └──────────┬────────────┘  │
 * └─────────────┼───────────────────────┼───────────────┘
 *               │                       │
 *               └───────────┬───────────┘
 *         Each observed nav effect is registered
 *               with the NavStatePipeline
 *                           │
 * -------------------------------------------------------------------------------
 *                           │
 *                           ▼               Tier 2:
 *                 ┌──────────────────┐
 *                 │ NavStatePipeline │      Selects (roughly) the resumed owner
 *                 └─────────┬────────┘      from tier 1; publishes the nav state
 *                           │               from that owner's observed effect to
 *                           ▼               the shared IScope; updates published
 *                      shared IScope        state as owners resume and un-resume
 *
 * ```
 *
 * **Usage**
 *
 * All nav effects that write to the same `IScope` must use the same filter instance.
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
internal class NavEffectFilter(
  private val pipeline: NavStatePipeline,
  /** Logs the choices made in tier 1, which the [NavStatePipeline] can't see. */
  private val decisionLog: NavDecisionLog = DefaultNavDecisionLog(),
) {

  private val owners = mutableMapOf<OwnerKey, OwnerNavEffects>()

  /** The owner of each registered nav effect. */
  private val ownerKeys = mutableMapOf<NavEffectId, OwnerKey>()

  /**
   * Registers [effectId] as the newest nav effect of the [owner][NavEffectPlacement.owner] in
   * [placement]. Must not be called again for [effectId] until it's been unregistered.
   */
  fun register(
    effectId: NavEffectId,
    placement: NavEffectPlacement,
    scopes: IScopes,
  ) {
    val key = OwnerKey(scopes, placement.owner.lifecycle, placement.dialogRootView)
    ownerKeys[effectId] = key
    owners.getOrPut(key) { startRecording(scopes, placement) }.add(effectId)
  }

  /**
   * Reports a change to the back stack of [effectId], or to the options that apply to it. No-ops if
   * the nav effect isn't registered.
   *
   * Callers must not report the same state twice in a row, as doing so may duplicate Sentry data.
   */
  fun onBackStackChanged(effectId: NavEffectId, snapshot: BackStackSnapshot<*>) {
    owners[ownerKeys[effectId]]?.onBackStackChanged(effectId, snapshot)
  }

  /** Removes [effectId]. Repeated calls no-op. */
  fun unregister(effectId: NavEffectId) {
    val key = ownerKeys.remove(effectId) ?: return
    val ownerNavEffects = owners.getValue(key)

    ownerNavEffects.remove(effectId)
    if (ownerNavEffects.isEmpty) {
      owners.remove(key)
    }
  }

  private fun startRecording(scopes: IScopes, placement: NavEffectPlacement): OwnerNavEffects {
    val observer = CoordinatedBackStackObserver(scopes, pipeline)
    observer.attach(placement)
    return OwnerNavEffects(placement.owner, observer, decisionLog)
  }

  /**
   * Identifies the nav effects of which only one is observed.
   *
   * Nav effects of one owner that have different [scopes] have different keys, so one is observed
   * for each [IScopes]. The same applies to nav effects of one owner that are in different windows,
   * e.g., those in a Compose `Dialog` and those in the content beneath, so that showing and closing
   * the `Dialog` doesn't affect the record of the content beneath.
   */
  private data class OwnerKey(
    private val scopes: IScopes,
    private val lifecycle: Lifecycle,
    /** See [NavEffectPlacement.dialogRootView]. */
    private val dialogRootView: View?,
  )
}

/**
 * The [NavEffectFilter] shared by default by all nav effects.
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
internal val defaultNavEffectFilter: NavEffectFilter = NavEffectFilter(NavStatePipeline())

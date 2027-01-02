package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes
import io.sentry.compose.navigation3.internal.backstack.BackStackObserver
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.DefaultNavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectPlacement
import io.sentry.compose.navigation3.internal.lifecycle.NavScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline

/**
 * A filter that lets only one [NavEffect] per [NavEffectPlacement] record its nav state.
 *
 * **The big picture: Managing access to the globally shared `IScope`**
 *
 * The Android SDK writes nav state to a globally shared `IScope` instance. To avoid clobbering or
 * misattributing that state, only one nav effect may write to the `IScope` at a time. We use a
 * two-tiered system to ensure as much:
 *
 * - *Tier 1 filters out all but a single nav effect per placement*: `NavEffectFilter` creates a
 *   [NavEffectGroup] for each `NavEffectPlacement`. The `NavEffectGroup` chooses one of the nav
 *   effects in that placement to observe and ignores the others.
 *
 * - *Tier 2 selects one of the observed effects and publishes its state*: Each of the observed
 *   effects from tier 1 is registered with the [NavStatePipeline]. The pipeline selects one of
 *   those effects based (roughly) on which owner is currently in a resumed state. The pipeline
 *   publishes the selected effect's nav state to the shared `IScope`. (The selected effect changes
 *   as owners enter and leave resumed state.)
 *
 * Here's an overview:
 * ```text
 * ┌────────────────────────────┐ ┌─────────────────────────┐
 * │  Nav effect placement #1   │ │ Nav effect placement #2 │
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
 * │                                                     │   effect per placement
 * │  ┌─────────────────────┐ ┌───────────────────────┐  │   and ignores the rest
 * │  │   NavEffectGroup    │ │    NavEffectGroup     │  │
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
 *                 │ NavStatePipeline │      Selects (roughly) the effect whose
 *                 └─────────┬────────┘      owner resumed last; publishes its nav
 *                           │               state to the shared IScope; updates
 *                           ▼               the published state as owners
 *                      shared IScope        resume and un-resume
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

  /**
   * The [group][NavEffectGroup] of each placement + [IScopes] that has a registered nav effect.
   *
   * Must not contain empty groups.
   */
  private val groups: MutableMap<GroupKey, NavEffectGroup> = mutableMapOf()

  /** The [GroupKey] of each registered nav effect. */
  private val groupKeys: MutableMap<NavEffectId, GroupKey> = mutableMapOf()

  /**
   * Registers the nav effect identified by [effectId] with the given [placement].
   *
   * Nav effects must be registered in the order in which they enter the composition. If several
   * have the same [placement] and [scopes], the order helps decide which one is observed. See
   * [NavEffectGroup].
   *
   * Must not be called again for [effectId] until that effect has been [unregistered][unregister].
   */
  fun register(
    effectId: NavEffectId,
    placement: NavEffectPlacement,
    scopes: IScopes,
  ) {
    val key = GroupKey(scopes, placement)
    groupKeys[effectId] = key
    groups.getOrPut(key) { startRecording(scopes, placement) }.add(effectId)

    // Unlike classes in the `NavStatePipeline` whose registration methods return an object that can
    // be written to and disposed, this method doesn't return anything; instead NavEffectFilter's
    // methods require callers always to pass a NavEffectId to identify the registration of
    // interest.
    //
    // Using an ID is advantageous because the filter's client is a Composable that registers the
    // nav effect in one `DisposableEffect` and reports its back stack updates in another. Both need
    // a value that identifies the nav effect, and a NavEffectId can be created during composition
    // before either of them runs.
  }

  /**
   * Reports a change to the back stack of [effectId], or to the options that apply to it. No-ops if
   * the nav effect isn't registered.
   *
   * Callers must not report the same state twice in a row, as doing so may duplicate Sentry data.
   */
  fun onBackStackChanged(effectId: NavEffectId, snapshot: BackStackSnapshot<*>) {
    groups[groupKeys[effectId]]?.onBackStackChanged(effectId, snapshot)
  }

  /** Removes [effectId]. Repeated calls no-op. */
  fun unregister(effectId: NavEffectId) {
    val key = groupKeys.remove(effectId) ?: return
    val group = groups.getValue(key)

    group.remove(effectId)
    if (group.isEmpty) {
      groups.remove(key)
    }
  }

  private fun startRecording(scopes: IScopes, placement: NavEffectPlacement): NavEffectGroup =
    NavEffectGroup(
      owner = placement.owner,
      observer = BackStackObserver(NavScopes(scopes, pipeline, placement)),
      decisionLog = decisionLog,
    )

  /**
   * Identifies a [NavEffectGroup].
   *
   * Nav effects that have equal placements but different [scopes] are in different groups, so one
   * is observed for each [IScopes].
   */
  private data class GroupKey(
    private val scopes: IScopes,
    private val placement: NavEffectPlacement,
  )
}

/**
 * A group of nav effects that have the same [placement][NavEffectPlacement]. One of them is
 * observed and the others are ignored.
 *
 * Only the observed nav effect's back stack is *recorded*, i.e., passed to the group's
 * [BackStackObserver], which derives breadcrumbs and nav state (e.g., the screen name and the nav
 * transaction) from it.
 *
 * **Choosing the observed effect**
 *
 * The group observes its newest [manual][NavEffectType.MANUAL] nav effect, i.e., the one most
 * recently passed to [add]. If it has no manual effects, the group observes the newest [auto][NavEffectType.AUTO]
 * effect. All other effects are ignored.
 *
 * The group re-chooses on each call to [add] or [remove], so an ignored nav effect may be observed
 * later.
 *
 * **Changing the observed effect**
 *
 * When the observed nav effect changes, the user may or may not have moved to another nav
 * destination:
 *
 * - If the top entry of the newly-observed effect's back stack is the entry that the group recorded
 *   last, the user is on the same screen and the group must not record a navigation event. E.g., a
 *   manual nav effect leaves the composition and the auto nav effect for the same `NavDisplay` is
 *   observed.
 *
 * - If the top entry differs from what was last recorded, the user has moved and the group must
 *   record a navigation event. E.g., the nav effect of a main flow replaces that of a login flow.
 *
 * **Policy rationale**
 *
 * Most groups have a single nav effect. Those that have several usually do so for one of the
 * following reasons, each of which helps explain the rationale for the policy described above:
 *
 * 1. The host app explicitly calls `SentryNavEffect` but also uses Nav3 auto-instrumentation via
 *    the Sentry Android Gradle Plugin. Both nav effects will have the same back stack, so ignoring
 *    the auto effect doesn't result in our losing any nav data, and observing the manual effect
 *    respects the host app's `BackStackEntryMapper` and `SentryNavOptions`.
 *
 * 2. The host app replaces one `NavDisplay` and its `NavEffect` with another (e.g., a login flow
 *    with the main flow) and animates the change, so that both nav effects are briefly in the
 *    composition. The newer nav effect belongs to the screen that the user is moving to.
 *
 * Permanently showing several `NavDisplay`s with different back stacks in one placement isn't
 * supported, e.g., side by side nav displays.
 *
 * **Usage**
 *
 * Use one instance of this class for all nav effects that have the same placement and share the
 * same `IScopes` instance:
 *
 * 1. When a nav effect enters the composition, call [add].
 *
 * 2. Pass each update of its back stack to [onBackStackChanged], whether or not the nav effect is
 *    observed. The group records only the updates of the observed nav effect, but it needs the
 *    latest back stack of each of the others in case that nav effect is observed later.
 *
 * 3. When the nav effect leaves the composition, call [remove]. If the group [is empty][isEmpty]
 *    afterward, discard it. A nav effect added later must go in a new group.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the main thread.
 */
internal class NavEffectGroup(
  /** The owner that all nav effects in this group have in common. */
  private val owner: NavEffectOwner,
  /**
   * Records the back stack of the observed nav effect.
   *
   * Shared by all nav effects in this group because the observer remembers the back stack entry
   * that was last recorded.
   */
  private val observer: BackStackObserver,
  /**
   * Logs the observation-vs-filtering choices between the group's nav effects.
   *
   * This class must write one "filter line" when a nav effect is added but ignored, and one when
   * another nav effect takes over. It must not write a line for the only nav effect in a group.
   *
   * See [NavDecisionLog] for the rules that every logged line must follow.
   */
  private val decisionLog: NavDecisionLog,
) {

  /**
   * The ID of the nav effect that's currently being observed.
   *
   * `null` if this group [is empty][isEmpty].
   */
  private val observedEffectId: NavEffectId?
    get() =
      latestSnapshots.keys.lastOrNull { it.type == NavEffectType.MANUAL }
        ?: latestSnapshots.keys.lastOrNull()

  /**
   * A snapshot of each nav effect's latest back stack, provided it reported one.
   *
   * Entries are listed from oldest to newest.
   */
  private val latestSnapshots: LinkedHashMap<NavEffectId, BackStackSnapshot<*>?> = linkedMapOf()

  /**
   * Returns `true` if every nav effect that was [added][add] has been [removed][remove], or if none
   * were added to begin with.
   */
  val isEmpty: Boolean
    get() = latestSnapshots.isEmpty()

  /**
   * Adds the nav effect identified by [effectId] to the group as its newest member.
   *
   * **Note**: [effectId] must not already be a group member. Adding it again discards its last
   * snapshot and doesn't make it the newest nav effect.
   */
  fun add(effectId: NavEffectId) {
    val previouslyObservedId = observedEffectId
    latestSnapshots[effectId] = null

    when {
      previouslyObservedId == null -> Unit
      observedEffectId == effectId -> logSwitch(from = previouslyObservedId, to = effectId)
      else -> decisionLog.log { "${owner.name}: ignoring ${effectId.type.logLabel} nav effect" }
    }
  }

  /**
   * Reports an update of the specified [effect][effectId]'s back stack.
   *
   * - If the effect is observed, [snapshot] is recorded immediately.
   *
   * - If the effect is ignored, [snapshot] is only stored. It will be recorded if the effect is
   *   observed later, unless a newer snapshot has replaced it by then.
   *
   * No-ops if [effectId] isn't a group member.
   */
  fun onBackStackChanged(effectId: NavEffectId, snapshot: BackStackSnapshot<*>) {
    if (effectId !in latestSnapshots) {
      return
    }
    latestSnapshots[effectId] = snapshot
    if (effectId == observedEffectId) {
      observer.onBackStackChanged(snapshot)
    }
  }

  /**
   * Removes the nav effect identified by [effectId]. Recording ends when the last group member is
   * removed, and this instance must not be used afterward.
   *
   * No-ops if [effectId] isn't a group member.
   */
  fun remove(effectId: NavEffectId) {
    if (effectId !in latestSnapshots) {
      return
    }
    val wasObserved = effectId == observedEffectId
    latestSnapshots.remove(effectId)

    val newlyObserved = observedEffectId
    when {
      newlyObserved == null -> observer.dispose()
      wasObserved -> {
        logSwitch(from = effectId, to = newlyObserved)
        recordLatestSnapshot(newlyObserved)
      }
    }
  }

  private fun recordLatestSnapshot(effectId: NavEffectId) {
    // While an owner is being destroyed, its nav effects are removed one by one. Those that remain
    // are about to be removed too, so the user isn't on their screens.
    if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
      latestSnapshots[effectId]?.let(observer::onBackStackChanged)
    }
  }

  private fun logSwitch(from: NavEffectId, to: NavEffectId) {
    decisionLog.log {
      "${owner.name}: switching from ${from.type.logLabel} nav effect to " +
        "${to.type.logLabel} nav effect"
    }
  }
}

/**
 * Uniquely identifies one registered nav effect.
 *
 * Equality relies on instance identity, i.e., the default `equals()` method. This class must
 * therefore not override `equals()` or become a `data class`.
 */
internal class NavEffectId(val type: NavEffectType)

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

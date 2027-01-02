package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.compose.navigation3.internal.backstack.BackStackObserver
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectPlacement

/**
 * A group of nav effects that have the same [placement][NavEffectPlacement]. One of them is
 * observed and the others are ignored. The observed nav effect is the only one that records nav
 * state.
 *
 * **Choosing the observed effect**
 *
 * The group observes the [manual][NavEffectType.MANUAL] nav effect most recently passed to [add]
 * (aka, the "newest effect") or, if it has no manual ones, its newest [auto][NavEffectType.AUTO]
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
   * Reports an update of the back stack of the nav effect identified by [effectId]. Records
   * [snapshot] if that nav effect is observed.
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

/** Identifies one nav effect for as long as it's in the composition. */
internal class NavEffectId(val type: NavEffectType)

internal enum class NavEffectType(val logLabel: String) {

  /** A nav effect automatically added by the Sentry Android Gradle Plugin. */
  AUTO("auto"),

  /** A nav effect manually added by the host app. */
  MANUAL("manual"),
}

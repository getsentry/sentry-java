package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectPlacement

/**
 * A group of nav effects that have equal [placements][NavEffectPlacement]. One of them is observed,
 * and the others are ignored. Only the back stack of the observed nav effect is recorded.
 *
 * **Which nav effect is observed**
 *
 * The observed nav effect is the newest [manual][NavEffectType.MANUAL] one or, if the group has no
 * manual ones, the newest [auto][NavEffectType.AUTO] one. The choice is made again whenever a nav
 * effect is added or removed, so an ignored nav effect may be observed later.
 *
 * Most groups have a single nav effect. Those that have several usually do so for one of these
 * reasons:
 *
 * 1. The host app calls `SentryNavEffect` and also uses the auto-instrumentation of the Sentry
 *    Android Gradle Plugin. Both nav effects have the same back stack, so ignoring the auto one
 *    loses nothing, and observing the manual one respects the mapper and options that the host app
 *    chose.
 *
 * 2. The host app replaces one `NavDisplay` and its nav effect with another (e.g., a login flow
 *    with the main flow) and animates the change, so that both nav effects are briefly in the
 *    composition. The newer nav effect belongs to the screen that the user is moving to.
 *
 * Permanently showing several `NavDisplay`s with different back stacks in one placement, e.g., side
 * by side, isn't supported. The navigation of the ignored nav effects is lost.
 *
 * **When another nav effect takes over**
 *
 * Recording continues from the latest back stack of the nav effect that takes over. If the top of
 * that back stack is the entry that was recorded last, the current screen must not be recorded
 * again.
 */
internal class NavEffectGroup(
  /** The owner that all nav effects in the group have in common. */
  private val owner: NavEffectOwner,
  /**
   * Records the back stack of the observed nav effect. All nav effects in the group share it,
   * because it remembers the entry that was recorded last.
   */
  private val observer: CoordinatedBackStackObserver,
  /**
   * Logs the choices between the group's nav effects.
   *
   * This class must write one "filter line" when a nav effect is added but ignored, and one when
   * another nav effect takes over. It must not write a line for the only nav effect in a group.
   *
   * See [NavDecisionLog] for the rules that every line must follow.
   */
  private val decisionLog: NavDecisionLog,
) {

  /** Each nav effect's latest back stack, if it has reported one, from oldest to newest. */
  private val latestSnapshots = linkedMapOf<NavEffectId, BackStackSnapshot<*>?>()

  private val observed: NavEffectId?
    get() =
      latestSnapshots.keys.lastOrNull { it.type == NavEffectType.MANUAL }
        ?: latestSnapshots.keys.lastOrNull()

  /** Whether every nav effect that was added has been removed. */
  val isEmpty: Boolean
    get() = latestSnapshots.isEmpty()

  /** Adds [effectId] as the group's newest nav effect. */
  fun add(effectId: NavEffectId) {
    val previouslyObserved = observed
    latestSnapshots[effectId] = null

    when {
      previouslyObserved == null -> Unit
      observed == effectId -> logSwitch(from = previouslyObserved, to = effectId)
      else -> decisionLog.log { "${owner.name}: ignoring ${effectId.type.logLabel} nav effect" }
    }
  }

  /**
   * Reports the latest back stack of [effectId], which must have been added. Records [snapshot] if
   * [effectId] is observed.
   */
  fun onBackStackChanged(effectId: NavEffectId, snapshot: BackStackSnapshot<*>) {
    latestSnapshots[effectId] = snapshot
    if (effectId == observed) {
      observer.onBackStackChanged(snapshot)
    }
  }

  /**
   * Removes [effectId], which must have been added. Recording ends when the last nav effect is
   * removed, and this instance must not be used afterwards.
   */
  fun remove(effectId: NavEffectId) {
    val wasObserved = effectId == observed
    latestSnapshots.remove(effectId)

    val newlyObserved = observed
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

/** Whether a nav effect was added by the host app or by the Sentry Android Gradle Plugin. */
internal enum class NavEffectType(val logLabel: String) {

  /** A nav effect automatically added by the Sentry Android Gradle Plugin. */
  AUTO("auto"),

  /** A nav effect manually added by the host app. */
  MANUAL("manual"),
}

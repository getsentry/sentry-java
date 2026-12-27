package io.sentry.compose.navigation3.internal

import androidx.lifecycle.Lifecycle
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.lifecycle.NavDecisionLog
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner

/**
 * The nav effects of one [NavEffectOwner], of which one is kept and the others are ignored. Only
 * the back stack of the kept nav effect is recorded.
 *
 * **Which nav effect is kept**
 *
 * The kept nav effect is the newest [manual][NavEffectKind.MANUAL] one or, if the owner has no
 * manual ones, the newest [auto][NavEffectKind.AUTO] one. The choice is made again whenever a nav
 * effect is added or removed, so an ignored nav effect may be kept later.
 *
 * Most owners have a single nav effect. Those that have several usually do so for one of these
 * reasons:
 *
 * 1. The host app calls `SentryNavEffect` and also uses the auto-instrumentation of the Sentry
 *    Android Gradle Plugin. Both nav effects observe the same back stack, so ignoring the auto one
 *    loses nothing, and keeping the manual one respects the mapper and options that the host app
 *    chose.
 *
 * 2. The host app replaces one `NavDisplay` and its nav effect with another (e.g., a login flow
 *    with the main flow) and animates the change, so that both nav effects are briefly in the
 *    composition. The newer nav effect belongs to the screen that the user is moving to.
 *
 * An owner that permanently shows several `NavDisplay`s with different back stacks, e.g., side by
 * side, isn't supported. The navigation of the ignored nav effects is lost.
 *
 * **When another nav effect takes over**
 *
 * Recording continues from the latest back stack of the nav effect that takes over. If the top of
 * that back stack is the entry that was recorded last, the current screen must not be recorded
 * again.
 */
internal class OwnerNavEffects(
  private val owner: NavEffectOwner,
  /**
   * Records the back stack of the kept nav effect. All nav effects of the owner share it, because
   * it remembers the entry that was recorded last.
   */
  private val observer: CoordinatedBackStackObserver,
  /**
   * Logs the choices between the owner's nav effects.
   *
   * This class must write one "registry line" when a nav effect is added but ignored, and one when
   * another nav effect takes over. It must not write a line for the only nav effect of an owner.
   *
   * See [NavDecisionLog] for the rules that every line must follow.
   */
  private val decisionLog: NavDecisionLog,
) {

  /** Each nav effect's latest back stack, if it has reported one, from oldest to newest. */
  private val latestSnapshots = linkedMapOf<NavEffectId, BackStackSnapshot<*>?>()

  private val kept: NavEffectId?
    get() =
      latestSnapshots.keys.lastOrNull { it.kind == NavEffectKind.MANUAL }
        ?: latestSnapshots.keys.lastOrNull()

  /** Whether every nav effect that was added has been removed. */
  val isEmpty: Boolean
    get() = latestSnapshots.isEmpty()

  /** Adds [effect] as the owner's newest nav effect. */
  fun add(effect: NavEffectId) {
    val previouslyKept = kept
    latestSnapshots[effect] = null

    when {
      previouslyKept == null -> Unit
      kept == effect -> logSwitch(from = previouslyKept, to = effect)
      else -> decisionLog.log { "${owner.name}: ignoring ${effect.kind.logLabel} nav effect" }
    }
  }

  /**
   * Reports the latest back stack of [effect], which must have been added. Records [snapshot] if
   * [effect] is kept.
   */
  fun onBackStackChanged(effect: NavEffectId, snapshot: BackStackSnapshot<*>) {
    latestSnapshots[effect] = snapshot
    if (effect == kept) {
      observer.onBackStackChanged(snapshot)
    }
  }

  /**
   * Removes [effect], which must have been added. Recording ends when the last nav effect is
   * removed, and this instance must not be used afterwards.
   */
  fun remove(effect: NavEffectId) {
    val wasKept = effect == kept
    latestSnapshots.remove(effect)

    val newlyKept = kept
    when {
      newlyKept == null -> observer.dispose()
      wasKept -> {
        logSwitch(from = effect, to = newlyKept)
        recordLatestSnapshot(newlyKept)
      }
    }
  }

  private fun recordLatestSnapshot(effect: NavEffectId) {
    // While an owner is being destroyed, its nav effects are removed one by one. Those that remain
    // are about to be removed too, so the user isn't on their screens.
    if (owner.lifecycle.currentState != Lifecycle.State.DESTROYED) {
      latestSnapshots[effect]?.let(observer::onBackStackChanged)
    }
  }

  private fun logSwitch(from: NavEffectId, to: NavEffectId) {
    decisionLog.log {
      "${owner.name}: switching from ${from.kind.logLabel} nav effect to " +
        "${to.kind.logLabel} nav effect"
    }
  }
}

/** Identifies one nav effect for as long as it's in the composition. */
internal class NavEffectId(val kind: NavEffectKind)

internal enum class NavEffectKind(val logLabel: String) {
  /** A `SentryNavEffect` called by the host app. */
  MANUAL("manual"),
  /** A nav effect added by the Sentry Android Gradle Plugin. */
  AUTO("auto"),
}

package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.IScope

/**
 * A `SentryNavEffect`'s staged state, which can be published to the [IScope] it shares with other
 * nav effects.
 *
 * At most one nav state may be published to a scope at a time. Before calling [publishTo] on a nav
 * state, the caller must call [unpublishFrom] or [onUnregistered] on the nav state that is
 * published to the same scope.
 *
 * If the caller follows this rule, a nav state will be published from a call to [publishTo] until
 * the next call to [unpublishFrom] or [onUnregistered] on it.
 */
internal interface IStagedNavState {

  /** Publishes the nav effect's staged nav state to [scope]. */
  fun publishTo(scope: IScope)

  /**
   * Retries a nav transaction blocked by an Activity's `ui.load`, subject to
   * [StagedNavTransaction.retryPublishIfBlocked]. Leaves other published nav state alone.
   */
  fun retryTransactionPublication(scope: IScope)

  /** Removes published nav state from [scope], retaining it to be published again later. */
  fun unpublishFrom(scope: IScope)

  /** Called after unregistering. Passes the affected [scope] or `null` if none was available. */
  fun onUnregistered(scope: IScope?)
}

/** Info about an Activity, as tracked inside the [NavStatePipeline]. */
internal class TrackedActivity(
  /**
   * The Activity's name in the [NavDecisionLog]: the name of its class, and a number that
   * distinguishes it from other Activities with that name, e.g., `HomeActivity#2`.
   */
  val name: String,
) {

  override fun toString(): String = name
}

/**
 * Info about a `SentryNavEffect` and its [owner][NavEffectOwner], as tracked inside the
 * [NavStatePipeline].
 */
internal class TrackedNavEffect(
  /**
   * The name of the nav effect's owner in the [NavDecisionLog]: its [name][NavEffectOwner.name],
   * and a number that distinguishes it from other owners with that name, e.g., `PickerDialog#2`.
   *
   * If the owner is the nav effect's [activity], this must be the [activity]'s
   * [name][TrackedActivity.name]. Otherwise, the two names must differ.
   */
  val ownerName: String,
  /**
   * The nav effect's [Activity][NavEffectOwner.hostActivity].
   *
   * Will be a stand-in value if that Activity is unknown, i.e., a [TrackedActivity] created for
   * this tracked nav effect alone, and never shared with another tracked nav effect, even if both
   * are owned by the same Activity.
   *
   * In the [NavDecisionLog], each stand-in's name begins with [UNKNOWN_ACTIVITY_PREFIX].
   */
  val activity: TrackedActivity,
  /** Whether the nav effect is [in a dialog window][NavEffectOwner.isInDialogWindow]. */
  val isInDialogWindow: Boolean = false,
  /**
   * The nav effect's number among all nav effects that its owner has had, in registration order,
   * starting from 1.
   */
  private val numberInOwner: Int = 1,
) {

  /** Whether the nav effect's owner is its [activity], rather than, e.g., a Fragment in it. */
  val isOwnedByActivity: Boolean
    get() = ownerName == activity.name

  /**
   * Returns the label that stands for the nav effect in the [NavDecisionLog]: its [ownerName]
   * followed by `effect`, e.g., `HomeActivity#2 effect`.
   *
   * If the owner has had other nav effects before this one, the label will end with this nav
   * effect's number among them, e.g., `HomeActivity#2 effect 2`.
   */
  override fun toString(): String =
    if (numberInOwner == 1) "$ownerName effect" else "$ownerName effect $numberInOwner"
}

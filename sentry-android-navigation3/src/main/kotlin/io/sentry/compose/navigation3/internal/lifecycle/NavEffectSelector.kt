package io.sentry.compose.navigation3.internal.lifecycle

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle

/**
 * Responsible for choosing the `NavEffect` eligible to publish its state to the Android SDK's
 * globally shared `IScope`.
 *
 * The choice is made based on the [NavEvent]s this class receives via [handle]. Info about the
 * eligible `NavEffect` is exposed via [selectedEffect].
 *
 * **Selection policy**
 *
 * The goal is to select the `NavEffect` that has access to the back stack entry matching the user's
 * current destination. The selector can't observe that directly, so it has to infer the proper
 * effect based on lifecycle events. It does so in two steps:
 *
 * 1. *Choose the most recently resumed Activity.* If no Activity is resumed, choose the more recent
 *    of i) the last created Activity or ii) the Activity the user last visited.
 *
 * 2. *Select one nav effect for the chosen Activity.* An Activity can contain several
 *    [NavEffectOwner]s. Select the nav effect whose owner resumed last (subject to certain edge
 *    cases).
 *
 * The idea behind (1) is that the most recently resumed Activity will usually be the one the user
 * is on or, during a transition, the one they're moving to.
 *
 * For (2), we assume that each `NavEffectOwner` has at most one nav effect per window. That's a
 * safe assumption thanks to the tier 1 filtering described in the `NavEffectFilter` KDoc.
 *
 * **An edge case: Dialog windows**
 *
 * An Activity's content can be in several windows: the Activity's own, and one above it for each
 * open dialog, e.g., a `DialogFragment` or a Compose `Dialog`. Lifecycle events reflect the order
 * in which nav effect owners resume, but they don't tell us which window is currently on top. The
 * two usually agree because a dialog normally opens after the content beneath it. But they can
 * disagree if, for example:
 *
 * - the content beneath a Compose `Dialog` is replaced while the `Dialog` is open; or
 *
 * - a `DialogFragment` is restored after a configuration change, and its content composes before
 *   that of the Fragment beneath.
 *
 * In such cases, the nav effect in the dialog window is the one the user is on. The selector's
 * policy therefore prefers it to a nav effect in the Activity's own window.
 */
@Suppress("TooManyFunctions")
internal class NavEffectSelector(
  /**
   * Logs each [NavEvent] handled by this selector and the nav effect selected after each event.
   *
   * **Usage**
   *
   * The selector must write one "event line" to the [NavDecisionLog] for every [NavEvent] it
   * [handles][handle], including an event that doesn't change the selection. Otherwise, different
   * sequences of events could produce the same log, and the golden tests described in this
   * package's `TESTING.md` wouldn't show that the selector handled an event differently until a nav
   * effect was published differently because of it.
   *
   * Each event line must have the format `<event>; selected: <selection>`, where `<event>` is the
   * event's [logText][NavEvent.logText], and `<selection>` must be one of:
   * - `<nav effect>`, if the selected nav effect's owner is its Activity;
   * - `<nav effect> in <Activity>`, if the selected nav effect has any other owner;
   * - `none (no eligible nav effect in <Activity>)`, if only an Activity is selected; or
   * - `none (no selected Activity)`.
   *
   * See [NavDecisionLog] for the rules that every line must follow.
   */
  private val decisionLog: NavDecisionLog,
) {

  /**
   * The nav effect eligible to publish its data to the Android SDK's globally shared `IScope`.
   *
   * In most cases, this is the nav effect of the Activity or Fragment that the user is looking at.
   * The selector infers it from lifecycle events, so the two may differ briefly, e.g., while one
   * Activity opens over another.
   *
   * `null` while the user is on an owner without a ready nav effect, e.g., in an Activity with no
   * `NavEffect`, on a screen whose `NavEffect` hasn't sent its first back stack update, or before
   * any Activity has been [selected][selectedActivity].
   */
  val selectedEffect: TrackedNavEffect?
    get() = activitiesTheUserMayBeIn().firstNotNullOfOrNull { selectedEffectIn(it) }

  /**
   * The Activity the user is deemed to be in, whether that Activity has a nav effect or not.
   *
   * `null` until an Activity is created or resumed. Also `null` after the selected Activity is
   * destroyed, if no other Activity is resumed then, until another Activity is created or resumed.
   */
  @VisibleForTesting
  val selectedActivity: TrackedActivity?
    get() = activitiesTheUserMayBeIn().firstOrNull()

  /**
   * The Activity the user was last in, which is [selectedActivity] while no Activity is resumed.
   *
   * While an Activity is resumed, this field is ignored and may be out of date.
   */
  private var lastActivity: TrackedActivity? = null

  /**
   * Activities reported by incoming [NavEvent]s that are currently resumed (as far as the events
   * show).
   *
   * Ordered based on when each Activity last resumed (or the nav effect in it), with the last entry
   * being the Activity that resumed most recently.
   */
  private val resumedActivities: MutableList<TrackedActivity> = mutableListOf()

  /** The nav effects that are currently [registered][NavEvent.EffectRegistered]. */
  private val registeredEffects: MutableList<RegisteredNavEffect> = mutableListOf()

  /**
   * The number of times the selector has recorded that the user came to a nav effect's
   * [owner][NavEffectOwner], including [provisional][RegisteredNavEffect.provisionalArrival]
   * arrivals. A later arrival has a higher number.
   */
  private var arrivals: Long = 0L

  /**
   * Records [event] and returns the current [selectedEffect], which may or may not be changed from
   * the previously selected effect.
   */
  fun handle(event: NavEvent): TrackedNavEffect? {
    record(event)
    val selected = selectedEffect
    decisionLog.log { "${event.logText}; selected: ${describeSelection(selected)}" }
    return selected
  }

  private fun describeSelection(selected: TrackedNavEffect?): String {
    val activity = selectedActivity
    return when {
      selected != null && selected.isOwnedByActivity -> "$selected"
      selected != null -> "$selected in ${selected.activity}"
      activity != null -> "none (no eligible nav effect in $activity)"
      else -> "none (no selected Activity)"
    }
  }

  private fun record(event: NavEvent) {
    when (event) {
      is NavEvent.ActivityCreated -> recordActivityCreated(event.activity)
      is NavEvent.ActivityResumed -> recordMovedTo(event.activity)
      is NavEvent.ActivityPaused -> recordActivityPaused(event.activity)
      is NavEvent.ActivityDestroying -> recordActivityDestroying(event.activity)
      is NavEvent.EffectRegistered -> recordEffectRegistered(event)
      is NavEvent.EffectLifecycleResumed ->
        ifRegistered(event.effect) { recordEffectLifecycleResumed(it) }
      is NavEvent.EffectLifecyclePaused ->
        ifRegistered(event.effect) {
          recordEffectLifecyclePaused(it, event.hasActivityPaused)
        }
      is NavEvent.BackStackUpdated -> ifRegistered(event.effect) { recordBackStackUpdated(it) }
      is NavEvent.EffectUnregistered -> ifRegistered(event.effect) { recordEffectUnregistered(it) }
      // ActivityDestroying already recorded the destruction. The destroyed Activity's `ui.load`
      // transaction may have blocked a nav transaction, which concerns only the publisher.
      is NavEvent.ActivityDestroyed -> Unit
      is NavEvent.EffectRefused -> Unit
      is NavEvent.EffectLifecycleChanged -> Unit
    }
  }

  /** Calls [block] with the selector's record of [effect]. No-ops if [effect] isn't registered. */
  private fun ifRegistered(effect: TrackedNavEffect, block: (RegisteredNavEffect) -> Unit) {
    registeredEffects.find { it.effect === effect }?.let(block)
  }

  private fun recordActivityCreated(activity: TrackedActivity) {
    if (resumedActivities.isEmpty()) {
      lastActivity = activity
    }
  }

  /**
   * A paused Activity stays selected unless another Activity is resumed, e.g., in multi-resume,
   * where Android keeps several Activities resumed at once.
   */
  private fun recordActivityPaused(activity: TrackedActivity) {
    lastActivity = selectedActivity
    resumedActivities -= activity
  }

  private fun recordActivityDestroying(activity: TrackedActivity) {
    if (selectedActivity === activity || lastActivity === activity) {
      lastActivity = null
    }
    resumedActivities -= activity
  }

  private fun recordEffectRegistered(event: NavEvent.EffectRegistered) {
    val effect = RegisteredNavEffect(event.effect)
    event.newActivityState?.let { state ->
      recordActivityCreated(effect.activity)
      if (state.isAtLeast(Lifecycle.State.RESUMED)) {
        recordMovedTo(effect.activity)
      }
    }
    registeredEffects += effect
    if (event.lifecycleState == Lifecycle.State.RESUMED) {
      recordEffectLifecycleResumed(effect)
    }
  }

  private fun recordEffectLifecycleResumed(effect: RegisteredNavEffect) {
    // A nav effect resumes only after its Activity has resumed. If the Activity isn't resumed here,
    // its resume callback is missing: the Activity is unknown, or it resumed just before watching
    // started.
    if (!isResumed(effect.activity)) {
      recordMovedTo(effect.activity)
    }
    recordArrival(effect)
  }

  private fun recordEffectLifecyclePaused(
    effect: RegisteredNavEffect,
    hasActivityPaused: Boolean,
  ) {
    if (hasActivityPaused) {
      recordActivityPaused(effect.activity)
    }
    // A nav effect that pauses along with its Activity is still the one the user was last on there.
    if (isResumed(effect.activity)) {
      effect.arrival = null
      discardProvisionalArrivalsIn(effect.activity)
    }
  }

  /**
   * Marks [effect] ready on its first back stack update, from which it has nav state to publish.
   */
  private fun recordBackStackUpdated(effect: RegisteredNavEffect) {
    if (effect.isReady) {
      return
    }

    effect.isReady = true

    // Until the Activity resumes, the selector can't tell whether the user will be on this nav
    // effect, so it records a provisional arrival. For example, the nav effect may be in a hidden
    // Fragment that won't resume with the Activity, because the host app has capped the Fragment's
    // lifecycle with FragmentTransaction.setMaxLifecycle(). (Hiding a Fragment doesn't cap it.)
    if (!isResumed(effect.activity)) {
      effect.provisionalArrival = ++arrivals
    }
  }

  /**
   * Discards the provisional arrivals in the resumed [activity] once a nav effect that the user was
   * on there has paused on its own or has been unregistered. (By then, any other nav effect that
   * the user came to when the Activity resumed will have resumed too, so a nav effect with only a
   * provisional arrival is one the user isn't on, e.g., in a hidden Fragment that never resumes.)
   */
  private fun discardProvisionalArrivalsIn(activity: TrackedActivity) {
    registeredEffects.filter { it.activity === activity }.forEach { it.provisionalArrival = null }
  }

  private fun recordEffectUnregistered(effect: RegisteredNavEffect) {
    registeredEffects -= effect
    if (effect.arrival != null && isResumed(effect.activity)) {
      discardProvisionalArrivalsIn(effect.activity)
    }
  }

  private fun isResumed(activity: TrackedActivity): Boolean = activity in resumedActivities

  /** Records that the user is now on [effect]'s owner. No-ops if already recorded. */
  private fun recordArrival(effect: RegisteredNavEffect) {
    if (effect.arrival == null) {
      effect.arrival = ++arrivals
      if (isResumed(effect.activity)) {
        recordMovedTo(effect.activity)
      }
    }
  }

  /** Records that the user moved to [resumedActivity], which makes it the last resumed Activity. */
  private fun recordMovedTo(resumedActivity: TrackedActivity) {
    resumedActivities -= resumedActivity
    resumedActivities += resumedActivity
  }

  /** The Activities in which to look for the [selectedEffect], in priority order. */
  private fun activitiesTheUserMayBeIn(): List<TrackedActivity> =
    // Prioritize the resumed Activities with the most recently resumed first. If none is resumed,
    // return the lastActivity if non-null.
    resumedActivities.asReversed().ifEmpty { listOfNotNull(lastActivity) }

  /**
   * Of [activity]'s [current][RegisteredNavEffect.isCurrent] nav effects, the one with the latest
   * [arrival][RegisteredNavEffect.arrival], or, if none has an arrival, the latest
   * [provisional arrival][RegisteredNavEffect.provisionalArrival]. If any of them are in a dialog
   * window, only those are considered.
   *
   * `null` if [activity] has no current nav effect.
   */
  private fun selectedEffectIn(activity: TrackedActivity): TrackedNavEffect? =
    registeredEffects
      .filter { it.activity === activity && it.isCurrent }
      // compareBy orders null (i.e., no arrival) before every arrival.
      .maxWithOrNull(
        compareBy({ it.effect.isInDialogWindow }, { it.arrival }, { it.provisionalArrival }),
      )
      ?.effect

  /** A registered nav effect, and what the selector has recorded about it. */
  private class RegisteredNavEffect(val effect: TrackedNavEffect) {

    val activity: TrackedActivity
      get() = effect.activity

    /**
     * Whether the nav effect has nav state to publish, i.e., has had at least one back stack
     * update.
     */
    var isReady: Boolean = false

    /**
     * The order in which the user came to this nav effect's [owner][NavEffectOwner], relative to
     * the owners of other nav effects. The user comes to an owner when the nav effect resumes.
     *
     * `null` if the user isn't on the owner, i.e., they haven't come to it yet, or they've since
     * gone to other content in the same Activity.
     */
    var arrival: Long? = null

    /**
     * This nav effect's position in the order in which nav effects became [ready][isReady] while
     * their Activity wasn't resumed. The selector uses it to choose between nav effects that have
     * no [arrival].
     *
     * The user may turn out not to be on the nav effect's [owner][NavEffectOwner], e.g., if the
     * owner is a hidden Fragment that never resumes. So a provisional arrival only makes the nav
     * effect eligible to be selected until the user has an [arrival] at another nav effect in the
     * same Activity.
     *
     * `null` if the nav effect became ready while its Activity was resumed, or if the user has
     * since left a nav effect in the same Activity while the Activity was resumed.
     */
    var provisionalArrival: Long? = null

    /**
     * Whether the user is on the [owner][NavEffectOwner] of this nav effect, was on it when its
     * Activity paused, or may be on it once its Activity resumes, and it has nav state to publish.
     *
     * Only a current nav effect may be [selected][selectedEffect].
     */
    val isCurrent: Boolean
      get() = isReady && (arrival != null || provisionalArrival != null)
  }
}

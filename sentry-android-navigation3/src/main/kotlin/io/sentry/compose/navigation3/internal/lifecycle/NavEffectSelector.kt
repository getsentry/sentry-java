package io.sentry.compose.navigation3.internal.lifecycle

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle

/**
 * Responsible for choosing the `SentryNavEffect` (aka, "nav effect") eligible to publish its state
 * to the Android SDK's globally shared `IScope`.
 *
 * The choice is made based on the [NavEvent]s this class receives via [handle]. Info about the
 * eligible `SentryNavEffect` is exposed via [selectedEffect].
 */
@Suppress("TooManyFunctions")
internal class NavEffectSelector(
  /**
   * Logs each [NavEvent] handled by this selector and the nav effect selected after each event.
   *
   * **Rules of use**
   *
   * The selector must write one "event line" to the [NavDecisionLog] for every [NavEvent] it
   * [handles][handle], including an event that doesn't change the selection. Otherwise, different
   * sequences of events could produce the same log, and the golden tests described in this
   * package's `TESTING.md` wouldn't show that the selector handled an event differently until a nav
   * effect was published differently because of it.
   *
   * Each event line must have the format `<event>; selected: <nav effect, or no nav effect> in
   * <Activity, or no Activity>`, where `<event>` is the event's [logText][NavEvent.logText].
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
   * `SentryNavEffect`, on a screen whose `SentryNavEffect` hasn't sent its first back stack update,
   * or before any Activity has been [selected][selectedActivity].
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
  private val registeredEffects: MutableList<MutableTrackedNavEffect> = mutableListOf()

  /**
   * The number of times the selector has recorded that the user came to a nav effect's
   * [owner][NavEffectOwner], including [provisional][MutableTrackedNavEffect.provisionalArrival]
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
    decisionLog.log {
      val activity = selected?.activity ?: selectedActivity
      "${event.logText}; selected: ${selected ?: "no nav effect"} in ${activity ?: "no Activity"}"
    }
    return selected
  }

  private fun record(event: NavEvent) {
    when (event) {
      is NavEvent.ActivityCreated -> recordActivityCreated(event.activity)
      is NavEvent.ActivityResumed -> recordMovedTo(event.activity)
      is NavEvent.ActivityPaused -> recordActivityPaused(event.activity)
      is NavEvent.ActivityDestroying -> recordActivityDestroying(event.activity)
      is NavEvent.EffectRegistered -> recordEffectRegistered(event)
      is NavEvent.EffectLifecycleResumed -> recordEffectLifecycleResumed(event.effect.asMutable())
      is NavEvent.EffectLifecyclePaused ->
        recordEffectLifecyclePaused(event.effect.asMutable(), event.hasActivityPaused)
      is NavEvent.BackStackUpdated -> recordBackStackUpdated(event.effect.asMutable())
      is NavEvent.EffectUnregistered -> recordEffectUnregistered(event.effect.asMutable())
      // ActivityDestroying already recorded the destruction. The destroyed Activity's `ui.load`
      // transaction may have blocked a nav transaction, which concerns only the publisher.
      is NavEvent.ActivityDestroyed -> Unit
      is NavEvent.EffectRefused -> Unit
      is NavEvent.EffectLifecycleChanged -> Unit
    }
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
    val effect = event.effect.asMutable()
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

  private fun recordEffectLifecycleResumed(effect: MutableTrackedNavEffect) {
    // A nav effect resumes only after its Activity has resumed. If the Activity isn't resumed here,
    // its resume callback is missing: the Activity is unknown, or it resumed just before watching
    // started.
    if (!isResumed(effect.activity)) {
      recordMovedTo(effect.activity)
    }
    recordArrival(effect)
  }

  private fun recordEffectLifecyclePaused(
    effect: MutableTrackedNavEffect,
    hasActivityPaused: Boolean,
  ) {
    if (hasActivityPaused) {
      recordActivityPaused(effect.activity)
    }
    // A nav effect that pauses along with its Activity is still the one the user was last on there.
    if (!effect.isOwnedByActivity && isResumed(effect.activity)) {
      effect.arrival = null
      discardProvisionalArrivalsIn(effect.activity)
    }
  }

  /**
   * Marks [effect] ready on its first back stack update, from which it has nav state to publish.
   */
  private fun recordBackStackUpdated(effect: MutableTrackedNavEffect) {
    if (effect.isReady) {
      return
    }

    effect.isReady = true

    // Until the Activity resumes, the selector can't tell whether the user will be on this nav
    // effect, so it records a provisional arrival. For example, the nav effect may be in a hidden
    // Fragment, which won't resume with the Activity.
    if (!isResumed(effect.activity)) {
      effect.provisionalArrival = ++arrivals
    }
  }

  /**
   * Discards the provisional arrivals in the resumed [activity] once a nav effect that the user was
   * on there has paused on its own or has been unregistered. (By then, any other nav effect that
   * the user came to when the Activity resumed will have resumed too, so a nav effect with only a
   * provisional arrival is one the user isn't on, e.g., in a hidden Fragment.)
   */
  private fun discardProvisionalArrivalsIn(activity: TrackedActivity) {
    registeredEffects.filter { it.activity === activity }.forEach { it.provisionalArrival = null }
  }

  private fun recordEffectUnregistered(effect: MutableTrackedNavEffect) {
    registeredEffects -= effect
    if (effect.arrival != null && isResumed(effect.activity)) {
      discardProvisionalArrivalsIn(effect.activity)
    }
  }

  private fun isResumed(activity: TrackedActivity): Boolean = activity in resumedActivities

  /** Records that the user is now on [effect]'s owner. No-ops if already recorded. */
  private fun recordArrival(effect: MutableTrackedNavEffect) {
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
   * Of [activity]'s [current][MutableTrackedNavEffect.isCurrent] nav effects, the one with the
   * latest [arrival][MutableTrackedNavEffect.arrival], or, if none has an arrival, the latest
   * [provisional arrival][MutableTrackedNavEffect.provisionalArrival]. If any of them are in a
   * dialog window, only those are considered.
   *
   * `null` if [activity] has no current nav effect.
   */
  private fun selectedEffectIn(activity: TrackedActivity): TrackedNavEffect? =
    registeredEffects
      .filter { it.activity === activity && it.isCurrent }
      // compareBy orders null (i.e., no arrival) before every arrival.
      .maxWithOrNull(
        compareBy({ it.isInDialogWindow }, { it.arrival }, { it.provisionalArrival }),
      )
}

/**
 * The only implementation of [TrackedNavEffect], which also holds what [NavEffectSelector] has
 * recorded about the nav effect.
 *
 * Only [NavEffectSelector] may read or write the recorded state. All other code must refer to an
 * instance as a [TrackedNavEffect] once it's been created.
 */
internal class MutableTrackedNavEffect(
  override val ownerName: String,
  override val activity: TrackedActivity,
  override val isOwnedByActivity: Boolean = false,
  override val isInDialogWindow: Boolean = false,
  /**
   * The nav effect's number among all nav effects that its owner has had, in registration order,
   * starting from 1.
   */
  private val numberInOwner: Int = 1,
) : TrackedNavEffect {

  /**
   * Whether the nav effect has nav state to publish, i.e., has had at least one back stack update.
   */
  var isReady: Boolean = false

  /**
   * The order in which the user came to this nav effect's owner, relative to the owners of other
   * nav effects. The user comes to an owner when the nav effect resumes.
   *
   * `null` if the user isn't on the owner, i.e., they haven't come to it yet, or they've since gone
   * to other content in the same Activity.
   */
  var arrival: Long? = null

  /**
   * This nav effect's position in the order in which nav effects became [ready][isReady] while
   * their Activity wasn't resumed. The selector uses it to choose between nav effects that have no
   * [arrival].
   *
   * The user may turn out not to be on the nav effect's owner, e.g., if the owner is a hidden
   * Fragment that never resumes. So a provisional arrival only makes the nav effect eligible to be
   * selected until the user has an [arrival] at another nav effect in the same Activity.
   *
   * `null` if the nav effect became ready while its Activity was resumed, or if the user has since
   * left a nav effect in the same Activity while the Activity was resumed.
   */
  var provisionalArrival: Long? = null

  /**
   * Whether the user is on this nav effect, was on it when its Activity paused, or may be on it
   * once its Activity resumes, and it has nav state to publish.
   *
   * Only a current nav effect may be [selected][NavEffectSelector.selectedEffect].
   */
  val isCurrent: Boolean
    get() = isReady && (arrival != null || provisionalArrival != null)

  override fun toString(): String =
    if (numberInOwner == 1) "$ownerName effect" else "$ownerName effect $numberInOwner"
}

/** This nav effect as its only implementation, [MutableTrackedNavEffect]. */
private fun TrackedNavEffect.asMutable(): MutableTrackedNavEffect =
  when (this) {
    is MutableTrackedNavEffect -> this
  }

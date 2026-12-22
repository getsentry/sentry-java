package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import io.sentry.IScopes

/**
 * An event that influences which nav effect should be able to publish its data to the globally
 * shared `IScope`. Includes lifecycle events of the host app's Activities and of
 * [nav effect owners][NavEffectOwner], back stack updates, etc.
 *
 * Events are sent by [NavEventSource].
 */
internal sealed interface NavEvent {

  /**
   * The `<event>` part of this event's event line in the [NavDecisionLog], e.g., `HomeActivity
   * resumed`.
   *
   * It must follow the rules for lines described in the [NavDecisionLog] KDoc.
   */
  val logText: String

  class ActivityCreated(val activity: TrackedActivity) : NavEvent {
    override val logText: String
      get() = "$activity created"
  }

  class ActivityResumed(val activity: TrackedActivity) : NavEvent {
    override val logText: String
      get() = "$activity resumed"
  }

  class ActivityPaused(val activity: TrackedActivity) : NavEvent {
    override val logText: String
      get() = "$activity paused"
  }

  /**
   * Event sent before [activity]'s Fragments are destroyed, and before [ActivityDestroyed].
   *
   * For the stand-in of an unknown Activity, the event is sent before the [EffectUnregistered] of
   * the stand-in's nav effect, and no [ActivityDestroyed] follows.
   */
  class ActivityDestroying(val activity: TrackedActivity) : NavEvent {
    override val logText: String
      get() = "$activity destroying"
  }

  /**
   * Event sent after [activity] is destroyed, once `ActivityLifecycleIntegration` has removed the
   * Activity's `ui.load` transaction from the scope.
   */
  class ActivityDestroyed(val activity: TrackedActivity) : NavEvent {
    override val logText: String
      get() = "$activity destroyed"
  }

  /**
   * Event sent when [effect] is [registered][NavEventSource.register]. The event contains the
   * [navState] to publish to [scopes] while [effect] is selected.
   *
   * If [NavEventSource] hasn't reported [effect]'s Activity before, because the Activity is unknown
   * or its callbacks came before [NavActivityWatcher] started watching, [newActivityState] will be
   * the Activity's state when [effect] is registered in place of the Activity events that weren't
   * sent. Otherwise, [newActivityState] will be `null`.
   */
  class EffectRegistered(
    val effect: TrackedNavEffect,
    /** [effect]'s lifecycle state when [effect] is registered. */
    val lifecycleState: Lifecycle.State,
    /**
     * The lifecycle state of [effect]'s Activity if this event first reports the Activity, or else
     * `null`.
     *
     * If the Activity's lifecycle state can't be read, because the Activity is unknown or isn't a
     * `LifecycleOwner`, will be [Lifecycle.State.CREATED].
     */
    val newActivityState: Lifecycle.State?,
    val navState: IStagedNavState,
    val scopes: IScopes,
  ) : NavEvent {
    override val logText: String
      get() = "$effect registered (owner $lifecycleState, in ${effect.activity})"
  }

  /**
   * Event sent instead of [EffectRegistered] if [NavEventSource.register] refuses the nav effect
   * because its lifecycle is already destroyed. The nav effect is never registered.
   */
  class EffectRefused(
    /**
     * The [name][NavEffectOwner.name] of the nav effect's owner. Unlike a
     * [TrackedNavEffect.ownerName], it has no number, because an owner may be numbered only when
     * one of its nav effects is registered.
     */
    val ownerName: String,
  ) : NavEvent {
    override val logText: String
      get() = "$ownerName effect not registered (owner already destroyed)"
  }

  class EffectLifecycleResumed(val effect: TrackedNavEffect) : NavEvent {
    override val logText: String
      get() = "${effect.ownerName} resumed"
  }

  class EffectLifecyclePaused(
    val effect: TrackedNavEffect,
    /**
     * Whether [effect]'s Activity was paused when [effect] paused.
     *
     * [hasActivityPaused] may be `true` before the Activity's [ActivityPaused] event has been sent,
     * and will always be `true` if the Activity is unknown or is [effect]'s owner.
     */
    val hasActivityPaused: Boolean,
  ) : NavEvent {
    override val logText: String
      get() = "${effect.ownerName} paused"
  }

  /** Event sent when [effect] is created, started, or stopped. */
  class EffectLifecycleChanged(
    val effect: TrackedNavEffect,
    /** The lifecycle event [effect] received: `ON_CREATE`, `ON_START`, or `ON_STOP`. */
    val lifecycleEvent: Lifecycle.Event,
  ) : NavEvent {
    override val logText: String
      get() =
        when (lifecycleEvent) {
          Lifecycle.Event.ON_CREATE -> "${effect.ownerName} created"
          Lifecycle.Event.ON_START -> "${effect.ownerName} started"
          Lifecycle.Event.ON_STOP -> "${effect.ownerName} stopped"
          else -> "${effect.ownerName} received $lifecycleEvent"
        }
  }

  /** Event sent before [effect] applies a back stack update. */
  class BackStackUpdated(val effect: TrackedNavEffect) : NavEvent {
    override val logText: String
      get() = "$effect updates its back stack"
  }

  class EffectUnregistered(val effect: TrackedNavEffect) : NavEvent {
    override val logText: String
      get() = "$effect unregistered"
  }
}

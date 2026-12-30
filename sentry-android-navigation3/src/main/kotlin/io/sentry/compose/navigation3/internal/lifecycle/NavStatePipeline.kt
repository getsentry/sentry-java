package io.sentry.compose.navigation3.internal.lifecycle

import android.os.Build
import androidx.annotation.VisibleForTesting
import io.sentry.IScope
import io.sentry.IScopes

/**
 * // TODO ADAM: Update language to indicate that these are the filtered set of effects. A pipeline
 * that lets us ensure at most one `SentryNavEffect` (aka, "nav effect") can publish its state to
 * the Android SDK's globally shared [IScope] at a time.
 *
 * The pipeline converts relevant signals into [NavEvent]s and interprets them in order to select a
 * single nav effect for publication. It then updates that selection as new events arrive.
 * Unselected nav effects must stage their state until they're selected.
 *
 * See the "Usage" section below for details about how to register signals with the pipeline.
 *
 * **The pipeline in detail**
 *
 * Each `SentryNavEffect` writes to its own [NavScopes] instance as if it were the only
 * `SentryNavEffect` in the host app's process. In reality, a host app might have multiple
 * `SentryNavEffect`s active at the same time, e.g., one in each of two Activities during a
 * transition.
 *
 * `NavScopes` is responsible for ensuring that simultaneously active `SentryNavEffect`s don't
 * interfere with one another. The nav state pipeline implements the actual coordinating logic,
 * including the rules for deciding which nav effect can publish and when.
 *
 * **Stages**
 *
 * This class creates the pipeline and connects its three stages:
 * ```text
 *  Activity callbacks      Nav effect's          SentryNavEffect
 *   (every Activity)        lifecycle            (via NavScopes)
 *           │                   │                       │
 *           ▼                   │ ON_RESUME,            │ register(),
 * ┌────────────────────┐        │ ON_PAUSE,             │ onBackStackUpdate(),
 * │ NavActivityWatcher │        │ ON_DESTROY,           │ dispose()
 * │                    │        │ etc.                  │
 * │  hides API level   │        │                       │
 * │    differences     │        │                       │
 * └─────────┬──────────┘        │                       │
 *           └───────────────────┼───────────────────────┘
 *                               │
 *                           raw signal
 *                               │
 *                               ▼
 *               ┌──────────────────────────────┐
 *               │        NavEventSource        │
 *               │                              │
 *               │ turns Android's signals into │
 *               │       plain NavEvents        │
 *               └───────────────┬──────────────┘
 *                               │
 *                           NavEvent
 *                               │
 *                               ▼
 *               ┌──────────────────────────────┐
 *               │       NavEffectSelector      │
 *               │                              │
 *               │    interprets events and     │
 *               │    derives selectedEffect    │─ logs events ───┐
 *               └───────────────┬──────────────┘                 │
 *                               │                                ▼
 *                     NavEvent + selectedEffect          ┌────────────────┐
 *                               │                        │ NavDecisionLog │
 *                               ▼                        └────────────────┘
 *               ┌──────────────────────────────┐                 ▲
 *               │      NavStatePublisher       │                 │
 *               │                              │                 │
 *               │   unpublishes old selected   │─ logs updates ──┘
 *               │  effect state and publishes  │
 *               │  new selected effect state   │
 *               └───────────────┬──────────────┘
 *                               │
 *                               ▼
 *                         shared IScope
 * ```
 *
 * See the package README for details about the selection policy and its rationale.
 *
 * **Usage**
 *
 * The pipeline collects two kinds of signal automatically:
 *
 * - the lifecycle events of the nav effect's [owner][NavEffectOwner]; and
 *
 * - the lifecycle callbacks of every Activity in the host app.
 *
 * Each `SentryNavEffect` is the only entity that knows when it starts, when its back stack changes,
 * and when it stops, so those signals must be wired up manually:
 *
 * 1. When a `SentryNavEffect` enters the composition, call [register] with the nav effect's owner
 *    and its [nav state][StagedNavState]. Keep the returned [NavEffectRegistration].
 *
 * 2. Before each back stack update, call [NavEffectRegistration.onBackStackUpdate]. Then write the
 *    update's nav data to the nav state.
 *
 * 3. When the `SentryNavEffect` leaves the composition, call [NavEffectRegistration.dispose].
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the main thread.
 */
internal class NavStatePipeline(
  decisionLog: NavDecisionLog = DefaultNavDecisionLog(),
  /** The API level that decides which Activity lifecycle callbacks we should expect. */
  @VisibleForTesting apiLevel: Int = Build.VERSION.SDK_INT,
) {

  private val eventSource = NavEventSource(onEvent = ::handle, apiLevel = apiLevel)
  private val selector = NavEffectSelector(decisionLog)
  private val publisher = NavStatePublisher(decisionLog)

  /**
   * Registers [owner]'s `SentryNavEffect` with the pipeline until the returned registration is
   * [disposed][NavEffectRegistration.dispose] or the owner's [lifecycle][NavEffectOwner.lifecycle]
   * is destroyed.
   *
   * Returns `null` if the owner's lifecycle has already been destroyed.
   *
   * [isInDialogWindow] must be whether the nav effect is in a window of its own, above the window
   * of the owner's [host Activity][NavEffectOwner.hostActivity], as the content of a Compose
   * `Dialog` or a `DialogFragment` is.
   *
   * See the "Usage" section in the class KDoc for instructions about keeping `navState` up-to-date
   * during registration.
   *
   * **Registration lifetime**
   *
   * While the nav effect is registered, [navState] will be published to the shared [IScope] from
   * [scopes] while the nav effect is selected, and unpublished if another effect is selected. The
   * nav effect can be selected only after the first call to
   * [NavEffectRegistration.onBackStackUpdate].
   *
   * When the nav effect is unregistered, the pipeline unpublishes [navState], and then calls
   * [IStagedNavState.onUnregistered] on it, even if unpublishing throws.
   */
  // TODO ADAM: Use a better type rather than these params? We're registering a NavEffect, after all.
  fun register(
    scopes: IScopes,
    owner: NavEffectOwner,
    navState: IStagedNavState,
    isInDialogWindow: Boolean = false,
  ): NavEffectRegistration? = eventSource.register(scopes, owner, navState, isInDialogWindow)

  /**
   * Passes [event] to the [selector], and then passes `event` to the [publisher] along with the
   * [selected nav effect][NavEffectSelector.selectedEffect].
   */
  private fun handle(event: NavEvent) =
    publisher.handle(event, selectedEffect = selector.handle(event))
}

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
  /** Whether the nav effect is in a dialog window, above the [activity]'s own window. */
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

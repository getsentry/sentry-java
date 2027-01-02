package io.sentry.compose.navigation3.internal.lifecycle

import android.os.Build
import androidx.annotation.VisibleForTesting
import io.sentry.IScope
import io.sentry.IScopes

/**
 * A pipeline that lets at most one of the nav effects [registered][register] with it publish its
 * state to the Android SDK's globally shared [IScope] at a time.
 *
 * The pipeline converts relevant signals into [NavEvent]s and interprets them in order to select a
 * single nav effect for publication. It then updates that selection as new events arrive. While a
 * nav effect isn't selected, the pipeline stages its nav state, i.e., stores the state without
 * writing it to the shared `IScope`.
 *
 * See the "Usage" section below for details about how to register signals with the pipeline and how
 * to write nav state.
 *
 * **The pipeline in detail**
 *
 * Each `NavEffect` writes to a [NavScopes] instance as if it were the only nav effect in the host
 * app's process. In reality, several effects might be active at the same time, e.g., one in each of
 * two Activities during a transition.
 *
 * `NavScopes` passes those writes to the pipeline, which ensures that the nav effects don't
 * interfere with one another by deciding which of them can publish and when.
 *
 * **Stages**
 *
 * This class creates the pipeline and connects its three stages:
 * ```text
 *  Activity callbacks      Nav effect's             NavEffect
 *   (every Activity)        lifecycle            (via NavScopes)
 *           │                   │                       │
 *           ▼                   │ ON_RESUME,            │ register(),
 * ┌────────────────────┐        │ ON_PAUSE,             │ updateBackStack(),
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
 * *Registration:*
 *
 * The pipeline collects two kinds of signal automatically:
 *
 * - the lifecycle events of the nav effect's [owner][NavEffectOwner]; and
 *
 * - the lifecycle callbacks of every Activity in the host app.
 *
 * The pipeline can't detect when a [placement][NavEffectPlacement] gets its first nav effect, when
 * a nav effect's back stack changes, or when a placement no longer has any nav effects, so those
 * signals must be wired up manually:
 *
 * 1. When a placement gets its first nav effect, call [register] with the placement. Keep the
 *    returned [NavStateWriter] until the registration ends.
 *
 * 2. For each back stack update of the nav effect that the registration represents, call
 *    [NavStateWriter.updateBackStack], and write the update's nav state in its callback.
 *
 * 3. When the placement no longer has any nav effects, call [NavStateWriter.dispose], which ends
 *    the registration.
 *
 * *Writing nav state:*
 *
 * Callers must not write a nav effect's state directly to the shared `IScope`. Instead, they must
 * write it in the callback of [NavStateWriter.updateBackStack], whether or not the nav effect is
 * selected.
 *
 * *One nav effect per placement:*
 *
 * The pipeline selects between nav effects that have different placements. It can't tell which of
 * several nav effects with the same placement the user is on, because they share a lifecycle and a
 * window. Callers must therefore choose between those themselves:
 *
 * - A placement must have at most one registration per [IScopes] at a time.
 *
 * - Each registration must represent exactly one nav effect at a time. If a different nav effect
 *   with the same placement takes over, it must use the existing registration's `NavStateWriter`.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. All callers must confine their access to the main thread.
 */
internal class NavStatePipeline(
  decisionLog: NavDecisionLog = DefaultNavDecisionLog(),
  /** The API level that decides which Activity lifecycle callbacks we should expect. */
  @VisibleForTesting apiLevel: Int = Build.VERSION.SDK_INT,
  /** Creates the nav state of a nav effect that's being registered with the given [IScopes]. */
  @VisibleForTesting private val createNavState: (IScopes) -> StagedNavState = ::StagedNavState,
) {

  private val eventSource = NavEventSource(onEvent = ::handle, apiLevel = apiLevel)
  private val selector = NavEffectSelector(decisionLog)
  private val publisher = NavStatePublisher(decisionLog)

  /**
   * Registers the nav effect displayed at [placement] with the pipeline until the returned writer
   * is [disposed][NavStateWriter.dispose] or the [lifecycle][NavEffectOwner.lifecycle] of the nav
   * effect's owner is destroyed. If that lifecycle has already been destroyed, the registration
   * will be over by the time this method returns.
   *
   * [placement] must not already be registered with the same [scopes]. See the "One nav effect per
   * placement" section in the class KDoc.
   *
   * **Registration lifetime**
   *
   * While the nav effect is registered, the nav state written via the returned writer will be
   * published to the shared [IScope] from [scopes] while the nav effect is selected, and
   * unpublished if another effect is selected. The nav effect can be selected only after the first
   * call to [NavStateWriter.updateBackStack].
   *
   * When the nav effect is unregistered, the pipeline unpublishes its nav state and finishes its
   * nav transaction, if the SDK provides a scope.
   *
   * See the "Usage" section in the class KDoc for instructions about keeping the nav state
   * up-to-date during registration.
   */
  fun register(scopes: IScopes, placement: NavEffectPlacement): NavStateWriter {
    val navState = createNavState(scopes)
    return StagingNavStateWriter(
      scopes = scopes,
      navState = navState,
      eventRegistration = eventSource.register(scopes, placement, navState),
    )
  }

  /**
   * Passes [event] to the [selector], and then passes `event` to the [publisher] along with the
   * [selected nav effect][NavEffectSelector.selectedEffect].
   */
  private fun handle(event: NavEvent) =
    publisher.handle(event, selectedEffect = selector.handle(event))
}

/**
 * Writes the nav state of a nav effect that's been [registered][NavStatePipeline.register] with a
 * [NavStatePipeline].
 *
 * The registration lasts until this writer is [disposed][dispose] or the
 * [lifecycle][NavEffectOwner.lifecycle] of the nav effect's owner is destroyed.
 */
internal interface NavStateWriter {

  /**
   * Reports a back stack update of the nav effect, and then runs [write], which must write the
   * update's nav state to the [INavScope] passed to it.
   *
   * Nav state written while the nav effect isn't published is staged, and is published if the nav
   * effect is published later. Once the registration is over, nav state can still be written but
   * will never be published.
   *
   * If the SDK doesn't provide a scope (e.g., the SDK is disabled), the update is still reported,
   * but [write] isn't run.
   */
  fun updateBackStack(write: (INavScope) -> Unit)

  /**
   * Unregisters the nav effect. If the SDK provides a scope, the nav effect's nav state is
   * unpublished and its nav transaction is finished. Repeated calls no-op.
   */
  fun dispose()
}

/** A [NavStateWriter] that writes to [navState]. */
private class StagingNavStateWriter(
  private val scopes: IScopes,
  private val navState: StagedNavState,
  /** `null` if the lifecycle of the nav effect's owner was already destroyed on registration. */
  private val eventRegistration: NavEventSource.Registration?,
) : NavStateWriter {

  override fun updateBackStack(write: (INavScope) -> Unit) {
    // Report the update first. A nav effect's first update may publish it, and writes made after
    // that go directly to the scope.
    eventRegistration?.onBackStackUpdate()
    scopes.configureScope { scope -> write(StagingNavScope(scope, navState)) }
  }

  override fun dispose() {
    // A transaction inherits contexts from the scope when it finishes. Finish it before
    // unregistering the nav effect, which may publish another nav effect's nav data to the scope.
    try {
      scopes.configureScope { scope -> navState.finishNavTransaction(scope) }
    } finally {
      // Called even if finishing throws, or the pipeline would leak the nav effect.
      eventRegistration?.dispose()
    }
  }
}

/**
 * An [INavScope] that passes each read and write to [navState], which stages a write or makes it in
 * [scope], depending on whether [navState] is published.
 */
private class StagingNavScope(
  private val scope: IScope,
  private val navState: StagedNavState,
) : INavScope {

  override var screen: String?
    get() = navState.screen(scope)
    set(value) = navState.setScreen(scope, value)

  override fun setNavigationContext(value: Any?) = navState.setNavigationContext(scope, value)

  override fun rotatePropagationContext() = navState.rotatePropagationContext(scope)

  override fun updateNavTransactionRequest(request: NavTransactionRequest) =
    navState.updateNavTransactionRequest(request)

  /** See [StagedNavState.startNavTransaction]. */
  override fun startNavTransaction(request: NavTransactionRequest) =
    navState.startNavTransaction(scope, request)

  override fun finishNavTransaction() = navState.finishNavTransaction(scope)
}

/**
 * A `NavEffect`'s staged state, which can be published to the [IScope] it shares with other nav
 * effects.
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
 * Info about a `NavEffect` and its [owner][NavEffectOwner], as tracked inside the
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
  /** Whether the nav effect is in an overlay window, above the [activity]'s own window. */
  val isInOverlayWindow: Boolean = false,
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

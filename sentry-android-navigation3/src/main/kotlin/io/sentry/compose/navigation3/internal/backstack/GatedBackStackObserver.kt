package io.sentry.compose.navigation3.internal.backstack

import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGate
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGateListener
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGateRegistration
import io.sentry.compose.navigation3.internal.lifecycle.NavRootInfo
import io.sentry.compose.navigation3.internal.lifecycle.debugName

/**
 * Observes a back stack through a [CoordinatedBackStackObserver] for an auto-instrumented
 * `SentryNavEffect`, only while a [NavEffectGate] keeps it active.
 *
 * A dormant effect records nothing and holds no registration with the nav lease coordinator. It
 * still remembers the latest back stack it was given, so that if the gate activates it later (e.g.,
 * because the effect ahead of it left), it starts from the current back stack instead of waiting
 * for the next navigation.
 *
 * Each activation creates a fresh observer via [createObserver] and attaches it to the nav root
 * passed to [register]; each deactivation disposes it, which unpublishes its nav state and finishes
 * its nav transaction.
 *
 * **Usage**
 *
 * Call [register] before the first [onBackStackChanged], and [unregister] when observation ends.
 *
 * **Thread safety**
 *
 * This class is ***not*** thread-safe. Confine its use to the main thread.
 */
internal class GatedBackStackObserver<T : Any>(
  private val createObserver: () -> CoordinatedBackStackObserver<T>,
) : NavEffectGateListener {

  private var registration: NavEffectGateRegistration? = null
  private var rootInfo: NavRootInfo? = null
  private var observer: CoordinatedBackStackObserver<T>? = null
  private var latestBackStack: List<T>? = null

  /**
   * Registers this effect with [gate] as an auto-instrumented effect of [navRoot]. Whenever the
   * gate activates the effect, its observer attaches to [rootInfo]. The gate may activate it before
   * this method returns.
   *
   * [navRoot] is the gate's key for the effect's Activity or Fragment (the View tree's
   * `LifecycleOwner`), compared by identity.
   */
  fun register(gate: NavEffectGate, navRoot: Any, rootInfo: NavRootInfo) {
    this.rootInfo = rootInfo
    registration = gate.registerAuto(navRoot, this, rootInfo.name ?: navRoot.debugName)
  }

  /** Unregisters this effect from its gate, deactivating it if it's active. */
  fun unregister() {
    registration?.dispose()
    registration = null
  }

  /** Records [backStack] as the latest back stack and, while this effect is active, applies it. */
  fun onBackStackChanged(backStack: List<T>) {
    latestBackStack = backStack
    observer?.onBackStackChanged(backStack)
  }

  override fun onActivated() {
    val info = checkNotNull(rootInfo) { "register() must be called before activation" }
    val activeObserver = createObserver()
    observer = activeObserver
    activeObserver.attach(info)
    latestBackStack?.let { activeObserver.onBackStackChanged(it) }
  }

  override fun onDeactivated() {
    observer?.dispose()
    observer = null
  }
}

/**
 * The [NavEffectGate] shared by default by all `SentryNavEffect`s, manual and auto-instrumented, so
 * manual effects can keep auto-instrumented ones in the same nav root dormant.
 */
internal val defaultNavEffectGate: NavEffectGate = NavEffectGate()

package io.sentry.compose.navigation3.internal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import io.sentry.IScopes
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackKey
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGate
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import io.sentry.compose.navigation3.internal.lifecycle.NavRootInfo
import io.sentry.compose.navigation3.internal.lifecycle.debugName
import io.sentry.compose.navigation3.internal.lifecycle.defaultNavEffectGate
import io.sentry.compose.navigation3.internal.lifecycle.findActivity

/**
 * Implements [SentryNavEffect] for the host app's calls. Named for what sets it apart from the
 * public effect: it takes the [NavLeaseCoordinator] it registers with.
 *
 * @param gate where this effect registers its presence, which keeps auto-instrumented effects in
 *   the same nav root dormant (see [NavEffectGate]).
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> CoordinatedNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  coordinator: NavLeaseCoordinator,
  gate: NavEffectGate = defaultNavEffectGate,
) {
  val currentBackStackEntryMapper = rememberUpdatedState(backStackEntryMapper)
  val lifecycleOwner = LocalLifecycleOwner.current
  val lifecycle = lifecycleOwner.lifecycle
  val context = LocalContext.current
  // The gate groups effects by the View tree's owner, as auto-instrumented effects use it, so a
  // LocalLifecycleOwner provided above this effect can't hide it from the auto effect in its root.
  val viewTreeOwner = LocalView.current.findViewTreeLifecycleOwner()

  val observer =
    remember(scopes, options, lifecycle, coordinator) {
      CoordinatedBackStackObserver(
        scopes = scopes,
        options = options,
        entryMapper = ForwardingBackStackEntryMapper { currentBackStackEntryMapper.value },
        coordinator = coordinator,
      )
    }

  // Registered before the observer attaches, so an auto-instrumented effect in this nav root goes
  // dormant before this effect competes with it for the nav lease.
  DisposableEffect(gate, viewTreeOwner) {
    val registration = viewTreeOwner?.let { gate.registerManual(it) }
    onDispose { registration?.dispose() }
  }

  // Intentionally don't key on context. It's only used to find the Activity that displays the nav
  // root, which can't change without the lifecycle changing too, and that replaces the observer.
  // The context's identity can change more often (e.g., if the host app provides a new
  // ContextThemeWrapper on every recomposition), and re-attaching for those changes would
  // needlessly finish the nav transaction.
  DisposableEffect(observer) {
    observer.attach(NavRootInfo(lifecycle, context.findActivity(), lifecycleOwner.debugName))
    onDispose { observer.dispose() }
  }

  BackStackChangedEffect(backStack, observer, observer::onBackStackChanged)
}

/**
 * Implements the auto-instrumented counterpart of [SentryNavEffect], which observes [backStack]
 * only while [gate] keeps it active, through a [GatedBackStackObserver].
 *
 * @param navRoot the View tree's [LifecycleOwner]. Its lifecycle is what [coordinator] observes,
 *   and the [gate] groups effects by it.
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> GatedNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  coordinator: NavLeaseCoordinator,
  gate: NavEffectGate,
  navRoot: LifecycleOwner,
  hasInstrumentedAncestor: Boolean = false,
) {
  // An ancestor NavDisplay's effect records for this nav root, so this one only tells the gate it's
  // there (see NavEffectGate.registerNested).
  if (hasInstrumentedAncestor) {
    DisposableEffect(gate, navRoot) {
      val registration = gate.registerNested(navRoot)
      onDispose { registration.dispose() }
    }
    return
  }

  val currentBackStackEntryMapper = rememberUpdatedState(backStackEntryMapper)
  val context = LocalContext.current

  val observer =
    remember(scopes, options, navRoot, coordinator, gate) {
      GatedBackStackObserver {
        CoordinatedBackStackObserver(
          scopes = scopes,
          options = options,
          entryMapper = ForwardingBackStackEntryMapper { currentBackStackEntryMapper.value },
          coordinator = coordinator,
        )
      }
    }

  // Register first so the initial prepared back stack update can acquire navigation ownership.
  //
  // Intentionally don't key on context, for the same reason as CoordinatedNavEffect.
  DisposableEffect(observer) {
    observer.register(
      gate = gate,
      navRoot = navRoot,
      rootInfo = NavRootInfo(navRoot.lifecycle, context.findActivity(), navRoot.debugName),
    )
    onDispose { observer.unregister() }
  }

  BackStackChangedEffect(backStack, observer, observer::onBackStackChanged)
}

/** Calls [onChanged] with a copy of [backStack] whenever its contents or [observer] change. */
@Composable
private fun <T : Any> BackStackChangedEffect(
  backStack: List<T>,
  observer: Any,
  onChanged: (List<T>) -> Unit,
) {
  // Intentionally don't remember this copy. Snapshot-backed lists mutate in place, so
  // remember(backStack) { backStack.toList() } would cache a stale copy. (The key reference
  // retained by remember() and the backStack reference passed to this effect would point to the
  // same instance, causing remember() to always return the originally copied list.) Making a fresh
  // copy ensures a stable snapshot for the duration of each update and lets BackStackKey compare
  // it with the previous one.
  val copy = backStack.toList()

  DisposableEffect(observer, BackStackKey(copy)) {
    onChanged(copy)
    onDispose {}
  }
}

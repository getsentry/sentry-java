package io.sentry.compose.navigation3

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
import io.sentry.ScopesAdapter
import io.sentry.SentryOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackKey
import io.sentry.compose.navigation3.internal.backstack.CoordinatedBackStackObserver
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.backstack.GatedBackStackObserver
import io.sentry.compose.navigation3.internal.backstack.defaultNavEffectGate
import io.sentry.compose.navigation3.internal.backstack.defaultNavLeaseCoordinator
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectGate
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import io.sentry.compose.navigation3.internal.lifecycle.NavRootInfo
import io.sentry.compose.navigation3.internal.lifecycle.findActivity
import org.jetbrains.annotations.ApiStatus

/**
 * A composable effect for generating Sentry data from your Nav3 backstack. Configure it via
 * [options] and call it before you invoke your `NavDisplay`:
 * ```kotlin
 *  @Composable
 *  fun AppNavigation() {
 *    // Create your back stack like usual.
 *    val navBackStack = rememberNavBackStack(Home)
 *
 *    // Place SentryNavEffect in the same composable as your NavDisplay and call
 *    // the effect first. Doing so ensures the effect's lifecycle matches your
 *    // NavDisplay, and that any Sentry data produced by your initial nav
 *    // destination are attributed to the appropriate nav transaction.
 *    SentryNavEffect(
 *      backStack = navBackStack,
 *      backStackEntryMapper = BackStackEntryMapper.SerialName,
 *      options = SentryNavOptions(),
 *    )
 *
 *    // Configure your NavDisplay like usual.
 *    NavDisplay(
 *      backStack = navBackStack,
 *      ...
 *    )
 *  }
 * ```
 *
 * **Data generated**
 *
 * By default, the following are produced every time the top of the provided [backStack] changes:
 *
 * - a new navigation transaction (unless another transaction is already active on the current
 *   scope)
 * - a breadcrumb
 * - a screen name
 * - a record of the current back stack (last 5 entries)
 *
 * You can configure the above defaults via [SentryNavOptions]. (Screen names can be disabled via
 * [SentryOptions.setEnableScreenTracking].)
 *
 * **Limitations**
 *
 * *Tracks the back stack, not scenes*: `SentryNavEffect` generates all Sentry data based solely on
 * the top entry of your back stack. In particular, it has no awareness of
 * [Scenes](https://developer.android.com/guide/navigation/navigation-3/scenes). Transaction routes,
 * breadcrumbs, and screen names are all derived from the top entry of the back stack and are
 * updated as it changes.
 *
 * *No accommodation for predictive back*: `SentryNavEffect` doesn't make any special accommodations
 * for
 * [predictive back](https://developer.android.com/guide/navigation/custom-back/predictive-back-gesture)
 * gestures. That means that spans produced by predictively rendered composables can show up under
 * the current destination's transaction.
 *
 * *Limited support for simultaneously active `SentryNavEffect`s*: Multiple `SentryNavEffect`s are
 * supported only in certain setups: roughly, one effect per Activity or Fragment, placed next to
 * (and not inside) its `NavDisplay`. See the
 * [Navigation for Android docs](https://docs.sentry.io/platforms/android/integrations/navigation/#supported-setups)
 * for a detailed list of supported vs unsupported configurations.
 *
 * @param backStack The navigation backstack to observe.
 * @param backStackEntryMapper Maps each entry of the [backStack] to a name and optional arguments
 *   for display in Sentry. See the [BackStackEntryMapper] KDoc for best practices.
 * @param options The kinds of navigation info this effect should record.
 */
@ApiStatus.Experimental
@Composable
public fun <T : Any> SentryNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions = SentryNavOptions(),
) {
  SentryNavEffect(
    backStack = backStack,
    backStackEntryMapper = backStackEntryMapper,
    options = options,
    scopes = ScopesAdapter.getInstance(),
    coordinator = defaultNavLeaseCoordinator,
  )
}

/**
 * Implements [SentryNavEffect] for the host app's calls.
 *
 * @param gate where this effect registers its presence, which keeps auto-instrumented effects in
 *   the same nav root dormant (see [NavEffectGate]).
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> SentryNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  coordinator: NavLeaseCoordinator,
  gate: NavEffectGate = defaultNavEffectGate,
) {
  val currentBackStackEntryMapper = rememberUpdatedState(backStackEntryMapper)
  val lifecycle = LocalLifecycleOwner.current.lifecycle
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
    observer.attach(NavRootInfo(lifecycle, context.findActivity()))
    onDispose { observer.dispose() }
  }

  BackStackChangedEffect(backStack, observer, observer::onBackStackChanged)
}

/**
 * Implements the auto-instrumented counterpart of [SentryNavEffect], which observes [backStack]
 * only while [gate] keeps it active.
 *
 * @param navRoot the View tree's [LifecycleOwner]. Its lifecycle is what [coordinator] observes,
 *   and the [gate] groups effects by it.
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> AutoSentryNavEffect(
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
  // Intentionally don't key on context, for the same reason as SentryNavEffect.
  DisposableEffect(observer) {
    observer.register(
      gate = gate,
      navRoot = navRoot,
      rootInfo = NavRootInfo(navRoot.lifecycle, context.findActivity()),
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

package io.sentry.compose.navigation3

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import io.sentry.ScopesAdapter
import io.sentry.SentryOptions
import io.sentry.compose.navigation3.internal.NavEffect
import io.sentry.compose.navigation3.internal.NavEffectType
import io.sentry.compose.navigation3.internal.defaultNavEffectRegistry
import org.jetbrains.annotations.ApiStatus

/**
 * A composable effect for generating Sentry data from your Nav3 back stack. Configure it via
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
 * the current destination's transaction. If a predictively rendered composable itself calls
 * `SentryNavEffect` (e.g., in a Navigation 2 destination), its screen is recorded as soon as it's
 * rendered, even if the user then cancels the gesture.
 *
 * *Limited support for simultaneously active `SentryNavEffect`s*: Multiple `SentryNavEffect`s are
 * supported only in certain setups: roughly, one effect per Activity or Fragment, placed next to
 * (and not inside) its `NavDisplay`. See the
 * [Navigation for Android docs](https://docs.sentry.io/platforms/android/integrations/navigation/#supported-setups)
 * for a detailed list of supported vs unsupported configurations.
 *
 * @param backStack The navigation backstack to observe.
 * @param backStackEntryMapper Maps each entry of the [backStack] to a name and optional arguments
 *   for display in Sentry. See the [BackStackEntryMapper] KDoc for best practices and built-in
 *   mappers.
 * @param options The kinds of navigation info this effect should record.
 */
@ApiStatus.Experimental
@Composable
public fun <T : Any> SentryNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions = SentryNavOptions(),
) {
  val scopes = ScopesAdapter.getInstance()

  NavEffect(
    type = NavEffectType.MANUAL,
    backStack = backStack,
    backStackEntryMapper = backStackEntryMapper,
    options = options,
    scopes = scopes,
    registry = defaultNavEffectRegistry,
    // The View tree's owner is the Activity or Fragment that hosts the composition. The
    // LocalLifecycleOwner may be another one, e.g., that of a Navigation 2 destination, which
    // pauses whenever its NavHost animates a transition, although the user is still in the same
    // Activity or Fragment.
    lifecycleOwner = LocalView.current.findViewTreeLifecycleOwner() ?: LocalLifecycleOwner.current,
  )
}

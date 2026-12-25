package io.sentry.compose.navigation3.internal

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.LifecycleOwner
import io.sentry.IScopes
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackKey
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.findActivity
import io.sentry.compose.navigation3.internal.lifecycle.isInDialogWindowOf

/**
 * The implementation shared by all nav effects, both [manual][NavEffectCandidate.Manual]
 * (`SentryNavEffect`) and [auto][NavEffectCandidate.Auto] (`AutoNavEffect`).
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> NavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  filter: NavEffectFilter,
  /**
   * The `LifecycleOwner` of this nav effect's owner. Usually this is the `LifecycleOwner` of the
   * Activity or Fragment whose content calls the nav effect, but a manual nav effect may have
   * another one, e.g., the `LifecycleOwner` of a Nav2 destination.
   */
  lifecycleOwner: LifecycleOwner,
  /**
   * Creates the [NavEffectCandidate] that describes this nav effect.
   *
   * Called each time the nav effect [connects][NavEffectConnector.connect].
   */
  createCandidate:
    (owner: NavEffectOwner, isInDialogWindow: Boolean, view: View) -> NavEffectCandidate,
) {
  val currentBackStackEntryMapper = rememberUpdatedState(backStackEntryMapper)
  val entryMapper = remember {
    ForwardingBackStackEntryMapper { currentBackStackEntryMapper.value }
  }
  val context = LocalContext.current
  val view = LocalView.current

  val connector = remember(scopes, lifecycleOwner.lifecycle, filter) { NavEffectConnector(filter) }

  // Intentionally don't key on context or view. They're only used to find the Activity and window
  // that display the nav effect, which can't change without the lifecycle changing too, and that
  // replaces the connector. The context's identity can change more often (e.g., if the host app
  // provides a new ContextThemeWrapper on every recomposition), and reconnecting for those changes
  // would needlessly finish the nav transaction.
  //
  // Don't key on options either. Reconnecting for new options would let an older nav effect of the
  // same owner take over for a moment, and would make this one the newest.
  DisposableEffect(connector) {
    // A host app may replace LocalContext with a context that belongs to no Activity, e.g., one
    // returned by createConfigurationContext(). The view keeps the context it was created with,
    // which normally belongs to the Activity that displays the view.
    val activity = context.findActivity() ?: view.context.findActivity()
    val isInDialogWindow = view.isInDialogWindowOf(activity)
    val owner =
      NavEffectOwner(
        lifecycleOwner = lifecycleOwner,
        hostActivity = activity,
        isInDialogWindow = isInDialogWindow,
      )
    connector.connect(createCandidate(owner, isInDialogWindow, view))
    onDispose { connector.disconnect() }
  }

  // Intentionally don't remember this copy. Snapshot-backed lists mutate in place, so
  // remember(backStack) { backStack.toList() } would cache a stale copy. (The key reference
  // retained by remember() and the backStack reference passed to this effect would point to the
  // same instance, causing remember() to always return the originally copied list.) Making a fresh
  // copy ensures a stable snapshot for the duration of each update and lets BackStackKey compare
  // it with the previous one.
  val copy = backStack.toList()

  DisposableEffect(connector, options, BackStackKey(copy)) {
    connector.onBackStackChanged(BackStackSnapshot(copy, entryMapper, options))
    onDispose {}
  }
}

/**
 * Shares a nav effect's [connection][NavEffectConnection] between the `DisposableEffect`s that
 * connect and update it.
 */
private class NavEffectConnector(private val filter: NavEffectFilter) {

  private var connection: NavEffectConnection? = null

  fun connect(candidate: NavEffectCandidate) {
    connection = filter.connect(candidate)
  }

  fun onBackStackChanged(snapshot: BackStackSnapshot<*>) {
    connection?.onBackStackChanged(snapshot)
  }

  fun disconnect() {
    connection?.dispose()
    connection = null
  }
}

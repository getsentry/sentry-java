package io.sentry.compose.navigation3.internal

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
 * The implementation shared by all composable effects that generate Sentry data from a Nav3 back
 * stack.
 *
 * Nav effects may be [manual][NavEffectKind.MANUAL] (i.e., `SentryNavEffect`) or
 * [auto][NavEffectKind.AUTO] (i.e., `AutoNavEffect`).
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> NavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  registry: NavEffectRegistry,
  /** The `LifecycleOwner` of the Activity or Fragment that hosts the composition. */
  lifecycleOwner: LifecycleOwner,
  kind: NavEffectKind,
) {
  val currentBackStackEntryMapper = rememberUpdatedState(backStackEntryMapper)
  val entryMapper = remember {
    ForwardingBackStackEntryMapper { currentBackStackEntryMapper.value }
  }
  val context = LocalContext.current
  val view = LocalView.current

  val effect = remember(scopes, lifecycleOwner.lifecycle, registry) { NavEffectId(kind) }

  // Intentionally don't key on context or view. They're only used to find the Activity and window
  // that display the nav effect, which can't change without the lifecycle changing too, and that
  // replaces the ID. The context's identity can change more often (e.g., if the host app provides a
  // new ContextThemeWrapper on every recomposition), and registering again for those changes would
  // needlessly finish the nav transaction.
  //
  // Don't key on options either. Registering again for new options would let an older nav effect of
  // the same owner take over for a moment, and would make this one the newest.
  DisposableEffect(effect) {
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
    registry.register(effect, scopes, owner, isInDialogWindow)
    onDispose { registry.unregister(effect) }
  }

  // Intentionally don't remember this copy. Snapshot-backed lists mutate in place, so
  // remember(backStack) { backStack.toList() } would cache a stale copy. (The key reference
  // retained by remember() and the backStack reference passed to this effect would point to the
  // same instance, causing remember() to always return the originally copied list.) Making a fresh
  // copy ensures a stable snapshot for the duration of each update and lets BackStackKey compare
  // it with the previous one.
  val copy = backStack.toList()

  DisposableEffect(effect, options, BackStackKey(copy)) {
    registry.onBackStackChanged(effect, BackStackSnapshot(copy, entryMapper, options))
    onDispose {}
  }
}

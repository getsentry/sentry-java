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
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackKey
import io.sentry.compose.navigation3.internal.backstack.CoordinatedBackStackObserver
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.lifecycle.ContributorKind
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import io.sentry.compose.navigation3.internal.lifecycle.NavRootInfo
import io.sentry.compose.navigation3.internal.lifecycle.findActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Implements [SentryNavEffect] for both the host app's calls and auto-instrumentation.
 *
 * The effect's nav root is the Activity or Fragment that hosts the composition (the View tree's
 * [LifecycleOwner]), not [LocalLifecycleOwner], so that effects in one Activity or Fragment join
 * the same nav root whatever `LocalLifecycleOwner` is provided above them. `NavDisplay`, and
 * Navigation 2's `NavHost`, give their content per-scene and per-entry lifecycle owners, which drop
 * to STARTED during transitions and while overlays are shown. An auto-instrumented `NavDisplay`
 * nested in another's entry, or one placed in a Navigation 2 destination, would otherwise lose and
 * regain the nav lease whenever navigation animates.
 *
 * Without a View tree owner, a [ContributorKind.MANUAL] effect falls back to `LocalLifecycleOwner`,
 * and a [ContributorKind.AUTO] effect records nothing and logs once.
 *
 * @param kind how this effect came to observe [backStack], which ranks it among the other effects
 *   of its nav root.
 */
@Suppress("LongParameterList")
@Composable
internal fun <T : Any> SentryNavEffectInternal(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  coordinator: NavLeaseCoordinator,
  kind: ContributorKind = ContributorKind.MANUAL,
) {
  val currentBackStackEntryMapper = rememberUpdatedState(backStackEntryMapper)
  val navRoot = navRootOwner(kind, scopes) ?: return
  val lifecycle = navRoot.lifecycle
  val context = LocalContext.current

  val observer =
    remember(scopes, options, lifecycle, coordinator, kind) {
      CoordinatedBackStackObserver(
        scopes = scopes,
        options = options,
        entryMapper = ForwardingBackStackEntryMapper { currentBackStackEntryMapper.value },
        coordinator = coordinator,
        kind = kind,
      )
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

  // Intentionally don't remember this copy. Snapshot-backed lists mutate in place, so
  // remember(backStack) { backStack.toList() } would cache a stale copy. (The key reference
  // retained by remember() and the backStack reference passed to this effect would point to the
  // same instance, causing remember() to always return the originally copied list.) Making a fresh
  // copy ensures a stable snapshot for the duration of each update and lets BackStackKey compare
  // it with the previous one.
  val copy = backStack.toList()

  DisposableEffect(observer, BackStackKey(copy)) {
    observer.onBackStackChanged(backStack = copy)
    onDispose {}
  }
}

/**
 * Returns the [LifecycleOwner] of the nav root this effect belongs to, or `null` if a [kind] effect
 * records nothing here.
 */
@Composable
private fun navRootOwner(kind: ContributorKind, scopes: IScopes): LifecycleOwner? {
  val view = LocalView.current
  val viewTreeOwner = remember(view) { view.findViewTreeLifecycleOwner() }
  if (viewTreeOwner != null) {
    return viewTreeOwner
  }
  return when (kind) {
    ContributorKind.MANUAL -> {
      logOnce(
        loggedManualWithoutViewTreeOwner,
        scopes,
        "SentryNavEffect found no View tree LifecycleOwner and uses LocalLifecycleOwner instead.",
      )
      LocalLifecycleOwner.current
    }
    ContributorKind.AUTO -> {
      logOnce(
        loggedAutoWithoutViewTreeOwner,
        scopes,
        "Navigation 3 auto-instrumentation is inactive for a NavDisplay without a View tree " +
          "LifecycleOwner.",
      )
      null
    }
  }
}

private fun logOnce(logged: AtomicBoolean, scopes: IScopes, message: String) {
  if (logged.compareAndSet(false, true)) {
    scopes.options.logger.log(SentryLevel.DEBUG, message)
  }
}

// Internal so tests can reset them.
internal val loggedManualWithoutViewTreeOwner = AtomicBoolean(false)

internal val loggedAutoWithoutViewTreeOwner = AtomicBoolean(false)

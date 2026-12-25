package io.sentry.compose.navigation3.internal

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import io.sentry.IScopes
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions

/**
 * Does what [SentryNavEffect] does, but with the given [scopes] and [router] instead of the ones
 * that all nav effects share by default.
 *
 * Must match the implementation of [SentryNavEffect]. `SentryNavEffectTest` covers the original.
 */
@Composable
internal fun <T : Any> TestNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  router: NavEffectRouter,
) {
  NavEffect(
    backStack = backStack,
    backStackEntryMapper = backStackEntryMapper,
    options = options,
    scopes = scopes,
    router = router,
    lifecycleOwner = LocalLifecycleOwner.current,
  ) { owner, isInDialogWindow, view ->
    NavEffectCandidate.Manual(
      scopes = scopes,
      owner = owner,
      isInDialogWindow = isInDialogWindow,
      viewTreeLifecycle = view.findViewTreeLifecycleOwner()?.lifecycle,
    )
  }
}

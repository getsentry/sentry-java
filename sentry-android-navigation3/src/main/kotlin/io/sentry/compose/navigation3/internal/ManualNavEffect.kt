package io.sentry.compose.navigation3.internal

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import io.sentry.IScopes
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions

/**
 * The implementation of [SentryNavEffect].
 *
 * It connects a [BackStackInput.Manual] to the [router], which decides whether the effect records.
 */
@Composable
internal fun <T : Any> ManualNavEffect(
  backStack: List<T>,
  backStackEntryMapper: BackStackEntryMapper<T>,
  options: SentryNavOptions,
  scopes: IScopes,
  router: BackStackInputRouter,
) {
  BackStackInputEffect(
    backStack = backStack,
    backStackEntryMapper = backStackEntryMapper,
    options = options,
    scopes = scopes,
    router = router,
    lifecycleOwner = LocalLifecycleOwner.current,
  ) { owner, view ->
    BackStackInput.Manual(
      scopes = scopes,
      owner = owner,
      viewTreeLifecycle = view.findViewTreeLifecycleOwner()?.lifecycle,
    )
  }
}

package io.sentry.compose.navigation3.internal

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import io.sentry.IScopes
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions

/**
 * Does what [SentryNavEffect] does, but with the given [scopes] and [registry] instead of the ones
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
  registry: NavEffectRegistry,
) {
  NavEffect(
    type = NavEffectType.MANUAL,
    backStack = backStack,
    backStackEntryMapper = backStackEntryMapper,
    options = options,
    scopes = scopes,
    registry = registry,
    // Not the LocalLifecycleOwner, because each Navigation 2 destination provides its own, which
    // pauses whenever navigation animates.
    lifecycleOwner = LocalView.current.findViewTreeLifecycleOwner() ?: LocalLifecycleOwner.current,
  )
}

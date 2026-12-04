package io.sentry.compose

import io.sentry.ILogger
import io.sentry.util.LoadClass

/**
 * Whether `androidx.navigationevent`, through which [isBackNavigationInProgress] learns about back
 * navigations, is available. Navigation libraries such as Navigation 3 depend on it, but the SDK
 * doesn't.
 *
 * Kept apart from [isBackNavigationInProgress], so that checking it doesn't load a class that
 * refers to `androidx.navigationevent`.
 */
internal val isNavigationEventAvailable: Boolean by lazy {
  LoadClass()
    .isClassAvailable(
      "androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner",
      null as ILogger?,
    )
}

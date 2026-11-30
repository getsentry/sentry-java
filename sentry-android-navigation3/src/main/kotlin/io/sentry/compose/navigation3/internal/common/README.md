# `io.sentry.compose.navigation3.internal.common`

Package contains internal code that more than one `io.sentry.compose.navigation3` package needs, but that isn't part of what the Sentry UI
shows (see the `contract` package).

## Dependencies

This package may depend only on the `contract` package among `io.sentry.compose.navigation3` packages. As `backstack.kotlinx` depends on it,
it may ***not*** depend on Android, AndroidX, or kotlinx.serialization.

# `io.sentry.compose.navigation3.internal.backstack`

This package contains logic for observing a host app's back stack so that it can be converted into Sentry navigation data, including screen
names, navigation breadcrumbs, and transactions.

An Activity or Fragment can have several nav effects, e.g., a `SentryNavEffect` that the host app calls and one that the Sentry Android
Gradle Plugin adds. This package makes sure that only one of them records at a time. `BackStackInputRouter` is the entry point for that, and
its KDoc describes how it works. Choosing between the nav effects of *different* Activities and Fragments is the job of the
[`lifecycle` package](../lifecycle/README.md).

It also contains implementations of our built-in `BackStackEntryMapper`s that host apps can use to generate names and optional arguments
from their back stack.

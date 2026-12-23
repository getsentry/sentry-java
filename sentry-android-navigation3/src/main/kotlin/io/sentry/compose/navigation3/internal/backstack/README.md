# `io.sentry.compose.navigation3.internal.backstack`

This package contains logic for observing a host app's back stack so that it can be converted into Sentry navigation data, including screen
names, navigation breadcrumbs, and transactions.

An Activity or Fragment can have several nav effects, e.g., a `SentryNavEffect` that the host app calls and one that the Sentry Android
Gradle Plugin adds. This package makes sure that only one of them records at a time. `BackStackInputRouter` is the entry point for that, and
its KDoc describes how it works. Choosing between the nav effects of *different* Activities and Fragments is the job of the
[`lifecycle` package](../lifecycle/README.md).

It also contains implementations of our built-in `BackStackEntryMapper`s that host apps can use to generate names and optional arguments
from their back stack.

## Limitations of several nav effects

The newest eligible nav effect of an Activity or Fragment records. If nav effects of one kind show different back stacks at the same time,
e.g., those of two `NavDisplay`s side by side, this has the following consequences:

- If they enter the composition in one frame, each may record its first screen, although only the newest one records from then on.
- If they leave the composition in one frame, an older one may record its screen again just before it leaves.
- If the options of the newest one change, an older one may record its screen again just before the newest one does.
- If a `Crossfade` between two of them is reversed before it ends, the screen that the user returns to is recorded only once the animation
  ends.

A `NavDisplay` in a Compose `Dialog` beside another `NavDisplay` ends the other one's record while the `Dialog` is shown. When the `Dialog`
closes, the screen beneath is recorded again.

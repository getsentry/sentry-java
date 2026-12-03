# sentry-android-navigation3

[Navigation 3](https://developer.android.com/guide/navigation/navigation-3) instrumentation for the Sentry Android SDK.

Use `SentryNavEffect` alongside your `NavDisplay` to record navigation transactions, breadcrumbs, screen names, and back stack context as
users move around your app. Configure the data you want captured via `SentryNavOptions`.

Because Nav3 back stacks can have arbitrary key types, host apps need to provide `SentryNavEffect` with a mapping between their back stack
keys and the data Sentry should display for each (see `BackStackEntryMapper`).

Use `rememberSentryNavEntryProvider` in place of the effect to attribute `SentryTraced` composition and first-draw spans to the entry
that produced them, including during predictive Back. Supply the returned provider to the same `NavDisplay` as the back stack.

```kotlin
val sentryEntryProvider = rememberSentryNavEntryProvider(
  backStack = backStack,
  backStackEntryMapper = mapper,
  entryProvider = routes,
)
NavDisplay(backStack = backStack, entryProvider = sentryEntryProvider)
```

Preview measurements are kept until the destination becomes the top entry. Cancelling Back discards them. An explicit `LocalSentrySpan`
still takes precedence. Calls to `Sentry.getSpan()` continue to use the scope's active span. The provider attaches its measurements only
when Sentry starts a navigation transaction for the destination.

See the [Navigation for Android docs](https://docs.sentry.io/platforms/android/integrations/navigation/) for additional details, including
configuration, supported setups, and limitations.

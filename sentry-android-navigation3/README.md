# sentry-android-navigation3

[Navigation 3](https://developer.android.com/guide/navigation/navigation-3) instrumentation for the Sentry Android SDK.

Use `SentryNavEffect` alongside your `NavDisplay` to record navigation transactions, breadcrumbs, screen names, and back stack context as
users move around your app. Configure the data you want captured via `SentryNavOptions`.

This module requires Nav3. It doesn't declare its own dependencies on Compose, lifecycle, or kotlinx.serialization, but uses the versions
your Nav3 dependency brings in.

Because Nav3 back stacks can have arbitrary key types, host apps need to provide `SentryNavEffect` with a mapping between their back stack
keys and the data Sentry should display for each (see `BackStackEntryMapper` and the built-in `SerialName` and `SerialNameAndProperties`
mappers).

## Auto-instrumentation (experimental)

With the [Sentry Android Gradle Plugin](https://docs.sentry.io/platforms/android/configuration/gradle/), you can record the same data
without calling `SentryNavEffect`:

```kotlin
sentry {
  tracingInstrumentation {
    navigation3 { enabled = true }
  }
}
```

The plugin modifies `NavDisplay` inside `androidx.navigation3:navigation3-ui` so that every `NavDisplay(backStack = ...)` observes its back
stack and names entries with `BackStackEntryMapper.SerialName`. Arguments aren't recorded. `NavDisplay(entries = ...)` and
`NavDisplay(sceneState = ...)` aren't covered; call `SentryNavEffect` for those, passing it the back stack the entries are built from.

If an Activity or Fragment has more than one `NavDisplay`, only one of them records:

- a `SentryNavEffect` you call yourself takes priority over every auto-instrumented `NavDisplay` in the same Activity or Fragment,
  including the one it observes;
- otherwise, the first auto-instrumented `NavDisplay` composed in the Activity or Fragment records, which is usually the outermost one.
  A `NavDisplay` inside an auto-instrumented `NavDisplay`'s entries never records.

When a different `NavDisplay` or `SentryNavEffect` takes over recording, it starts a new transaction and adds a breadcrumb for its
current screen, even if that screen was already recorded. This happens when:

- the one that records leaves the screen, and the next one takes over;
- your `SentryNavEffect` leaves while an auto-instrumented `NavDisplay` on the same back stack stays, so the current screen is recorded
  twice;
- your `SentryNavEffect` appears beside an auto-instrumented `NavDisplay` that's already recording, so the current screen is recorded
  twice.

To record an inner `NavDisplay`'s back stack instead, hoist the back stack and call one `SentryNavEffect` on it, outside any `NavDisplay`.

Call your own `SentryNavEffect` before its `NavDisplay`, in the same composable or an enclosing one. If it's called after the `NavDisplay`,
inside one of its entries, or inside a subcomposition the `NavDisplay` isn't in (e.g., `BoxWithConstraints` or a lazy list item), the first
screen gets two transactions and two breadcrumbs.

See the [Navigation for Android docs](https://docs.sentry.io/platforms/android/integrations/navigation/) for additional details, including
configuration, supported setups, and limitations.

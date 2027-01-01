# `io.sentry.compose.navigation3.internal.sagp`

Package contains the Nav3 entry points that the Sentry Android Gradle Plugin (SAGP) calls from bytecode it rewrites.

## What the entry point does

SAGP redirects one call: the `rememberDecoratedNavEntries` call inside `NavDisplay(backStack = ...)`. The entry point observes the back
stack of that `NavDisplay`, by adding a nav effect (an "auto nav effect") for it. Whether the auto nav effect records depends on the other
nav effects of the same Activity or Fragment:

1. If the `NavDisplay` is in an entry of another instrumented `NavDisplay`, it gets no auto nav effect. The outermost one records.
2. If the host app manually calls `SentryNavEffect` in the same Activity or Fragment, that nav effect records instead. Nav effects in a
   Compose `Dialog` have the same owner as the content beneath, but `NavEffectRegistry` handles them separately, so the two don't affect
   each other.
3. Otherwise, the auto nav effect that was added last records.

The entry point applies rule 1. `OwnerNavEffects` applies the other two.

Don't document the entry point, here or elsewhere, as the call that records a `NavDisplay`. Later entry points may instrument other calls
for the same `NavDisplay`, e.g., to support `NavDisplay(entries = ...)`, and take over that job.

## Keep binary names and signatures unchanged

SAGP inserts calls to this package's entry point methods into app bytecode. Once a released SAGP version calls an entry point, later SDK
versions must preserve its binary class name, method name, and descriptor. Otherwise, apps built with that SAGP version and a newer SDK can
compile successfully but crash at runtime with `NoClassDefFoundError` or `NoSuchMethodError`.

Follow these rules when making updates in this package:

- Preserve every class and method targeted by a released SAGP version. Don't rename, move, or delete them, and don't change their parameters
  or return types. This includes Compose's generated `$composer`, `$changed`, and `$default` parameters.

- If a new signature is needed, add a new entry point and keep the existing one unchanged.

- Keep entry points small and delegate their work to other internal packages. Those implementations can change while the entry points remain
  compatible with released SAGP versions.

- Use the `public` keyword with `@ApiStatus.Internal` to mark entry points as internal. Kotlin's visibility rules can mangle binary names
  of `internal` entities.

- Test each entry point's owner, method name, and descriptor using the exact strings SAGP uses. See
  `SentryNavAutoInstrumentationSignatureTest`.

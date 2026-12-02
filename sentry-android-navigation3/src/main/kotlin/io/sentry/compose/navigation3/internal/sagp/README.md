# `io.sentry.compose.navigation3.internal.sagp`

Package contains the entry points that the Sentry Android Gradle Plugin (SAGP) calls from bytecode it rewrites, e.g.,
`SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries`, which SAGP's Navigation 3 auto-instrumentation calls in place of
`rememberDecoratedNavEntries` inside navigation3-ui's `NavDisplay`.

## Binary names and signatures are frozen

SAGP refers to these entry points by their binary class names, method names, and descriptors, not through source. Apps can combine any SAGP
version with any SDK version that SAGP supports, so once a SAGP release targets an entry point, it must keep working in every later SDK
version. A change here doesn't fail to compile anywhere. Instead, it fails at runtime in host apps with `NoClassDefFoundError` or
`NoSuchMethodError`.

Therefore, in this package:

- only add, never change: don't rename, move, or delete a class or method that a released SAGP version targets, and don't change its
  descriptor (parameters, including Compose's `$composer`, `$changed`, and `$default` parameters, or its return type);
- to change the contract, add a new entry point next to the old one, and keep the old one working;
- mark entry points `@ApiStatus.Internal`, not Kotlin `internal`, which would change their binary names; and
- pin each entry point's owner, name, and descriptor in a test that uses the same string literals as SAGP (e.g.,
  `SentryNavAutoInstrumentationSignatureTest`), and keep the `.api` file in sync.

Code outside this package stays free to change. Keep entry points thin: they should delegate to the internal packages, so that behavior can
evolve without touching the frozen surface.

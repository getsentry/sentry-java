# `io.sentry.compose.navigation3.internal.sagp`

Package contains the Nav3 entry points that the Sentry Android Gradle Plugin (SAGP) calls from bytecode it rewrites.

## Keep binary names and signatures unchanged

SAGP inserts calls to this package's entry point methods into app bytecode. Once a released SAGP version calls an entry point, later SDK
versions must preserve its binary class name, method name, and descriptor. Otherwise, apps built with that SAGP version and a newer SDK can
compile successfully but crash at runtime with `NoClassDefFoundError` or `NoSuchMethodError`.

Follow these rules when making updates in this package:

- Preserve every class and method targeted by a released SAGP version. Don’t rename, move, or delete them, and don't change their parameters
  or return types. This includes Compose’s generated `$composer`, `$changed`, and `$default` parameters.

- If a new signature is needed, add a new entry point and keep the existing one working.

- Keep entry points small and delegate their work to other internal packages. Those implementations can change while the entry points remain
  compatible with released SAGP versions.

- Use the `public` keyword with  `@ApiStatus.Internal` to mark entry points as internal. Kotlin’s visibility rules can mangle binary names
  of `internal` entities.

- Test each entry point’s owner, method name, and descriptor using the exact strings SAGP uses. See
  `SentryNavAutoInstrumentationSignatureTest`. Regenerate the `.api` file when adding an entry point.

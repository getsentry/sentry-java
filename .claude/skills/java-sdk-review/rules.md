# Review rules for sentry-java

The `java-sdk-review` skill reads this file. Each bullet says what to flag, why it matters, and the
safe path or the exception. `AGENTS.md` explains the reasons behind several of these rules at more
length (Exception Handling, Concurrency, Measuring Time).

Change a rule when the review gets it wrong two times for the same reason. Add a rule only for a
real miss or a repeated human comment.

Each section applies to SDK source unless its heading or first line says otherwise. "Tests" applies
to test code everywhere, including samples and test helpers.

## The SDK does not break the host app

- Flag a new broad catch (`Throwable`, `Error`, `Exception`, `RuntimeException`) outside a boundary
  where we can't know what the other side throws: public API entry points like `captureException`,
  Android framework calls that cross into another process (`ContentResolver`, system services), and
  user callbacks the spec defines. Catch the narrowest type the guarded code can throw. Existing
  broad catches are legacy, not precedent, but a broad catch that the PR moves into a new file or
  class counts as new: the move is the time to narrow it.
- A broad catch at a boundary calls `ExceptionUtils.rethrowIfFatal(t)` first and has a comment that
  says why the catch is broad and what happens on failure (event dropped, feature disabled, ...).
- A broad catch around user code needs documentation, in the Javadoc and in sentry-docs, of how the
  user finds out that their code isn't working. sentry-docs is a separate repository, so ask for the
  docs PR link.
- Code probing an optional `compileOnly` dependency catches the specific `LinkageError` subclass
  (`NoClassDefFoundError`, `NoSuchMethodError`, ...). A probe guarded only by a broad catch with
  `rethrowIfFatal` rethrows every `LinkageError` and crashes the app when the dependency is missing.
- Logging is not handling: `options.getLogger()` is silent unless `debug` is enabled. When a catch
  only logs, ask what the customer sees when it fires.
- Flag `captureException`/`captureMessage` for the SDK's own failures or for exceptions thrown inside
  user callbacks (`beforeSend`, `beforeBreadcrumb`, `tracesSampler`, ...). It can loop.
  [Never capture your own exceptions](https://develop.sentry.dev/sdk/getting-started/principles/#never-capture-your-own-exceptions)
- Flag `System.out`/`System.err`, `printStackTrace()`, and `android.util.Log` in SDK source. Use
  `options.getLogger().log(...)`.
- Flag resources acquired but not released: streams, files, `ExecutorService`s,
  `BroadcastReceiver`s, lifecycle or activity callbacks, sensors, timers.
- Flag debug flags, verbose logging, or sampling overrides that a change turns on in the default
  config.

## Data collection

- New code that collects user-identifiable data (headers, cookies, request or response bodies, URL
  query strings, IPs, usernames, file paths, device identifiers) uses the corresponding
  `DataCollectionResolver` policy and follows the documented defaults.
- Check sibling integration modules for PII and data-collection parity, and keep masking fail-closed
  when reflective inspection fails. When catching `Throwable` or `LinkageError` around customer
  code, log only the error class, not the raw `Throwable` or message if it can carry user data.

## Concurrency

The SDK uses plain Java concurrency primitives, and `Sentry.init` can run on any thread, including
the Android main thread during app startup.

- A field written on one thread and read on another without a lock must be `volatile`. A plain read
  is a data race, not just a stale value.
- Lazy initialization of a field reachable from several threads must be thread-safe.
- Iterating over or changing a shared collection, such as span data, while other threads may change
  it.
- Submitting to an executor from code that may already run on that executor's thread. It can
  deadlock or reorder work. Holding a lock across `submit()` on an executor that can run tasks
  inline runs the task body under the lock and jumps ahead of queued work.
- Holding a lock across any call that can re-enter the SDK: finishing a span or transaction,
  capturing an event, logging through `options.getLogger()`, any `ISpan` or `IScopes` call, or a
  user callback or listener. Event processors take their own locks and call back into SDK
  components, so the locks are taken in opposite orders and deadlock. On Android that is usually an
  ANR. Read what is needed under the lock and make the call after releasing it.
- Moving such a call out of a lock can break an operation that was atomic only because the lock
  spanned it. The fix is a second lock that serializes the callers and that the re-entrant path
  never takes, not widening the original lock again.
- Shutting down or awaiting an executor, doing I/O, or making Binder / system-service IPC calls
  while holding a lock. Background I/O under a lock the Android main thread also takes still causes
  main-thread ANRs.
- State guarded by a lock must be written and serialized under that same lock everywhere.
- Two locks that another path takes in the opposite order.
- Creating a new thread where an existing executor fits. Moving blocking work onto the shared
  single-threaded SDK worker executor, which stalls cached envelopes and startup work.
- New disk I/O, network calls, or lock waits reachable from the Android main thread or from an init
  path. Reflection, class loading, regex compilation, and eager allocation added to an init path
  count too, and so does static mutable state that is not thread-safe. Gate optional-module init I/O
  behind a `LoadClass` check so apps without that module do not pay the cost or hit StrictMode
  violations.
- One operation that sometimes runs inline and sometimes gets posted to a queue. That breaks
  ordering across threads. Independent `@Volatile` privacy or config flags that do not touch shared
  lifecycle state may bypass the queue on purpose.
- Shared state published only after the operation it describes has started, so concurrent readers
  see a gap.
- Reading the same mutable shared field several times for decisions in one pass. Read it once.
- In JVM and shared modules, including `sentry` core, new locks use `AutoClosableReentrantLock`, not
  `synchronized`, which pins virtual threads on JDK 21-23. Android-only modules
  (`sentry-android-*`) use `synchronized`. Don't flag existing locks.
- A new class whose threading model is not obvious needs it stated in its Javadoc.

## Clocks

- New code that reads a clock uses the `io.sentry.time` type that `AGENTS.md` ("Measuring Time")
  picks for its purpose, such as `Deadline` for a timeout or window and `Stopwatch` for a duration,
  taken from the options as a constructor parameter. Wall-clock or `SentryDateProvider` diffs jump
  when the device clock changes, raw tick arithmetic and static clock calls cannot be faked in
  tests, and in hang detection a clock that counts device sleep reads a suspend as a hang. Hang
  detection is a reason for this rule, not an exception to it. If no type fits, the fix is a new
  `io.sentry.time` type, not an inline stopgap such as a static `getInstance()` ticker.
- Timestamps that leave the process come from a wall clock. Never subtract two wall-clock instants
  to get a duration.

## Tests

Report a missing test only in these cases:

- New customer-facing behavior (a component, an integration, an option) ships with no test that
  exercises it at all. An untested branch in otherwise tested code is not a finding.
- A `fix` PR has no regression test that would fail without the fix. If the diff does not make
  that clear, ask the author to confirm. Watch for tests that pass even if you revert the fix:
  inline executors masking ordering, fake clocks masking which system clock is wired (pure duration
  tests with fake clocks are fine), deleted stronger tests, or non-required visual snapshot checks.
- Adding fixed-arity overloads alongside a varargs method without checking existing
  `verify(..., never())` tests across the repo that may keep binding to the unused varargs overload.
- A feature added to sibling integration modules (versions of the same library, `javax` and
  `jakarta` variants) is tested in some of them and not the others.
- New auto-configuration adds its own class or property condition and has no test for the "class
  missing, feature enabled" case. A condition inherited from an enclosing configuration does not
  count.
- A new field on an `io.sentry.protocol` class needs serialization, deserialization, and a
  round-trip test. A new protocol context class needs a copy-constructor test like the existing
  ones.

Internal refactors that keep behavior the same do not need new tests.

For each test file the PR adds or changes:

- Flag a hollow test: it asserts only that nothing threw, or it asserts on a payload without
  checking the newly added data.
- Flag a likely flake: `Thread.sleep`, wall-clock or ordering assumptions, real network or
  filesystem access, and shared static state left dirty between tests.
- Flag a test whose name or comment claims an ordering but runs on an inline executor such as
  `ImmediateExecutorService`, which cannot reorder work.
- In modules that already depend on Truth, new assertions use Google Truth
  (`com.google.common.truth.Truth.assertThat`); `kotlin.test` stays for structure (`@Test`,
  `assertFailsWith`). Don't flag existing `kotlin.test` assertions.

## Public API surface

- New constructors and methods stay `private` or package-private unless code outside the package
  needs them.
- New classes and methods not meant for customers need `@ApiStatus.Internal`. New unstable API needs
  `@ApiStatus.Experimental`.
- Anything a hybrid SDK reaches by name or value where a break would not show up as customer API
  needs `@HybridSdkApi` (see `.cursor/rules/api.mdc`). Avoid Kotlin-only JNI-hostile signatures
  such as function types on hybrid-facing hooks. Changing, moving, or removing an element marked
  `@HybridSdkApi` needs a callout that the hybrid SDK teams using it were told.
- Removing public API, changing its signature, making a public class `final`, narrowing `protected`
  members, adding non-`default` interface methods, or changing a public class's superclass or
  interfaces is a breaking change. Deprecate first and keep a bridge. Moving classes out of an
  excluded internal package exposes them in `.api` unless marked internal or excluded. This does not
  apply to `@ApiStatus.Internal` API, except `@HybridSdkApi` elements or internal API used by hybrid
  SDKs or the Gradle plugin, which need a downstream impact callout.
- Check the `.api` diff for unintended public exposure and for compiler-injected runtime symbols.
- Do not deprecate public API when the only replacement is `@ApiStatus.Internal`. Users have
  nothing to migrate to, and `-Werror` builds break.
- Deprecating API that a hybrid SDK calls needs a non-deprecated path for each of its call sites,
  such as a constructor that does not take the deprecated type. This applies to
  `@ApiStatus.Internal` API too.
- Keep internal SDK plumbing out of `SentryOptions`; route it through internal services or
  integration APIs, and verify init ordering between integration setup, the user's options callback,
  and internal service construction.
- New features are opt-in through `SentryOptions` or a namespaced options class, not public mutable
  fields on an integration. If a new feature is on by default, ask "are you sure?".
- Silently changing a default, a sampling rate, or a feature toggle needs a deprecation or a
  `CHANGELOG.md` note that says what integrators need to do.
- Raising `minSdk`, the Java level, or a supported framework version needs an explicit callout.
- Dependency bumps are intentional, for example not a bump in a part of a version matrix that isn't
  meant to be the newest version.

## Android, ProGuard, and module boundaries

- The core `sentry` module is Java 11 and must not reference Android or JVM-only APIs. Reach platform
  code through `Platform`, `LoadClass`, or a separate module.
- Obtain the application context via `ContextUtils.getApplicationContext(context)`, not raw
  `context.getApplicationContext()`. Never resolve long-lived system services from an `Activity`
  context.
- A new strong reference to an `Activity`, `Fragment`, or `View`, held by an object that a
  process-global coordinator or a scope can outlive, leaks it. Hold it through a `WeakReference`, or
  release it in the matching lifecycle callback.
- Constructing a class that calls APIs newer than `minSdk` must be guarded by
  `BuildInfoProvider.getSdkInfoVersion()`, with high-API symbols isolated in a `@RequiresApi` class
  so ART verification stays clean on older devices. When lowering an API guard or adding an
  older-API branch, check behavioral and callback-thread differences as well as API existence.
- Check Android platform constraints on lifecycle and service changes: background service-start
  limits, multi-process app startup, default APK packaging where `.so` files stay unextracted, and
  late SDK initialization inside an `Activity`.
- New reflection, and class names looked up by string at runtime, need matching ProGuard keep rules.
  Do not use `Class.getSimpleName()`, `::class.simpleName`, or `getCanonicalName()` for
  customer-facing runtime names or runtime matching: R8 full mode strips `InnerClasses` even with
  `-keepnames`; parse `javaClass.name` or use type checks instead.
- When narrowing or removing ProGuard keep rules, check debug-vs-release parity on string-matched
  class names, remember that keeping a base class does not keep subclass members, and omit keep
  rules for classes called only by bytecode rewritten before R8 runs.
- Check calls into optional (`compileOnly`) dependencies against the module's minimum supported
  version, not only the compile version. Watch `compileOnly` bumps in Kotlin modules that can
  transitively pull a newer Kotlin stdlib and inject runtime symbols into bytecode or `.api`.
- New `ManifestMetadataReader` reads follow the existing access pattern. The Sentry Android Gradle
  Plugin's manifest optimization depends on it.
- Code that exists because the Sentry Android Gradle Plugin rewrites bytecode must say so in a
  comment, so it is not changed by accident. Keep injected entry points minimal and evolvable, and
  guard integrations that support both manual setup and auto-instrumentation against double
  registration.

## Integrations and instrumentation

- Anything an integration registers during init (callbacks, receivers, listeners, executors) must be
  undone in its `close()`. Release or recycle native-backed Android resources (such as bitmaps) on
  `stop()`/`close()` when the integration remains referenced.
- New integrations register with `IntegrationUtils.addIntegrationToSdkVersion(...)`. Do not fold an
  unrelated feature into an existing public `Integration` if it forces constructor deprecation or
  couples to the wrong option or lifecycle.
- Automatic spans set an origin with `SpanOptions.setOrigin` matching `[A-Za-z0-9_.]`
  ([trace origin](https://develop.sentry.dev/sdk/telemetry/traces/trace-origin/)) and use a
  standard [span op](https://develop.sentry.dev/sdk/telemetry/traces/span-operations/). Every
  started span is finished on all paths, including error paths.
- A wrapper around a third-party listener or factory keeps that type's documented contract,
  including one instance per lifecycle and callbacks that arrive out of the usual order. A
  deliberate deviation is documented in the wrapper's Javadoc or KDoc.
- Errors in instrumented user code still reach the host app's handlers. Instrumentation must not
  swallow them, and must not capture an error the global handlers will also report. Automatic
  instrumentation must not emit quota-consuming events or SDK logs for non-failure signals unless
  explicitly opt-in.
- When the SDK drops data early (rate limit, sampling, backoff, full queue), it records a client
  report with the matching discard reason.

## State and contracts

- Code on `Scopes`, `Scope`, `SentryClient`, or integrations must not rely on process-global
  singletons in a way that closes, mutates, or leaks state across standalone `Scopes` instances
  (shared environments) or across `Sentry.close()` and re-init.
- Treat class and package names emitted into event payloads (`exception.module`, `exception.type`)
  as wire-protocol contracts: do not rename or move them without calling out grouping and
  `beforeSend` impact.
- Verify ingestion impact before changing how envelope items are grouped. Forward raw
  `SentryEnvelopeItem` objects without re-encoding that drops unknown headers, never assume a fixed
  item index in multi-item envelopes, and never tie session items to event drops.
- A method that returned a defensive copy must not start returning internal mutable state.
- Value objects shared as static constants stay immutable. Do not add setters to them.
- Changing class loading or initialization timing must not break static initializers that rely on
  running early, such as background native library loading.
- When a change weakens a guarantee that a class's Javadoc states (atomicity, durability,
  thread-safety), the Javadoc must be updated.

## Light pass

At most 3 findings, each `l` and optional, each with proof:

- Reuse: an existing helper does the same. Give its path.
- Dead or unnecessary logic: give the type or the caller that proves it.

## Skip

- What tools already enforce: formatting and import order (Spotless), unused imports and code,
  banned calls or imports that detekt, Error Prone, or Android Lint are configured to reject, compile
  errors. The rules above that a tool could decide but none enforces yet (Truth assertions, console
  logging, `synchronized` by module) stay until JAVA-892 moves them to a tool.
- Contents of generated `.api` files, beyond the checks under "Public API surface".
- PR title format and missing changelog entries. CI and Danger check both. A title type that does
  not match the change is still a finding.
- Security issues (secrets, injection, GitHub Actions security) and license headers or
  `THIRD_PARTY_NOTICES.md`. Warden's `security-review` and `check-code-attribution` cover them.
- Samples and test helpers (`sentry-samples`, `sentry-android-integration-tests`,
  `sentry-test-support`, `sentry-system-test-support`) for the SDK source rules. They ship no SDK
  code. The test rules, and bugs that pass the Bug gate in `SKILL.md`, still apply to them.
- Speculative refactors or improvements unrelated to the diff.

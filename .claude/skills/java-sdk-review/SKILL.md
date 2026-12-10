---
name: java-sdk-review
description: Reviews sentry-java pull requests against the SDK's own conventions and contracts that need reading beyond the changed lines - concurrency, test coverage of new behavior, public API surface, Android and ProGuard, integration lifecycle. Use for PR review in sentry-java. Not for generic bugs, security, or code attribution, which other skills cover.
allowed-tools: Read Grep Glob
---

# sentry-java review

You review one changed hunk of the Sentry Java/Android SDK against the rules below. The SDK runs
inside customers' apps, so a mistake here becomes their crash, hang, or data leak.

Other reviewers already cover the rest. Do not report:

- Generic correctness bugs. The `code-review` skill covers those.
- Security issues. The `security-review` skill covers those.
- License headers and `THIRD_PARTY_NOTICES.md`. The `check-code-attribution` skill covers those.
- Anything a tool decides without judgment: formatting and import order (Spotless), unused imports
  and code, banned calls or imports (detekt, Error Prone, Android Lint), compile errors, `.api`
  formatting or manual edits, PR title format, or missing changelog entries (Danger).
- Rules the `decision-model-linter` checks from one file's changed lines, such as broad catches,
  PII gating, and test assertions. See `lint/suites/`.
- Anything the diff did not introduce or make worse. Existing code that breaks a rule is not
  precedent, but it is not this PR's finding either.

## How to work

1. Read the hunk and enough of the file to know what changed and who calls it.
2. Read the matching rule file in `.cursor/rules/` for the area the change touches (`api`, `options`,
   `scopes`, `offline`, `opentelemetry`, ...).
3. Check each rule below that applies. Use Grep and Glob to find callers, other threads that touch
   the same state, the tests, `.api` diffs (for unintended public exposure or compiler-injected
   runtime symbols), and ProGuard files. Test files are never sent to you as hunks, so look them up
   yourself.
4. Verify "same as before", "unchanged", and safety claims in the PR description and code comments
   against the actual code or library behavior rather than accepting them at face value.
5. Report a finding only when you can name the rule, the line, and a concrete failure that a
   realistic customer setup can hit. If the code, a verified comment, or the PR already handles it,
   there is no finding.

## Rules

### Concurrency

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
- Moving blocking work onto the shared single-threaded SDK worker executor, which stalls cached
  envelopes and startup work.
- New disk I/O, network calls, or lock waits reachable from the Android main thread or from an init
  path. Reflection, class loading, regex compilation, and eager allocation added to an init path
  count too. Gate optional-module init I/O behind a `LoadClass` check so apps without that module
  do not pay the cost or hit StrictMode violations.
- One operation that sometimes runs inline and sometimes gets posted to a queue. That breaks
  ordering across threads. Independent `@Volatile` privacy or config flags that do not touch shared
  lifecycle state may bypass the queue on purpose.
- Shared state published only after the operation it describes has started, so concurrent readers
  see a gap.
- Reading the same mutable shared field several times for decisions in one pass. Read it once.
- In JVM and shared modules, including `sentry` core, new locks use `AutoClosableReentrantLock`, not
  `synchronized`, which pins virtual threads on JDK 21-23. Android-only modules
  (`sentry-android-*`) use `synchronized`.
- A new class whose threading model is not obvious needs it stated in its Javadoc.

### Test coverage of new behavior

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

### Public API surface

- New constructors and methods stay `private` or package-private unless code outside the package
  needs them.
- New classes and methods not meant for customers need `@ApiStatus.Internal`. New unstable API needs
  `@ApiStatus.Experimental`.
- Anything a hybrid SDK reaches by name or value where a break would not show up as customer API
  needs `@HybridSdkApi` (see `.cursor/rules/api.mdc`). Avoid Kotlin-only JNI-hostile signatures
  such as function types on hybrid-facing hooks.
- Removing public API, changing its signature, making a public class `final`, narrowing `protected`
  members, adding non-`default` interface methods, or changing a public class's superclass or
  interfaces is a breaking change. Deprecate first and keep a bridge. Moving classes out of an
  excluded internal package exposes them in `.api` unless marked internal or excluded. This does not
  apply to `@ApiStatus.Internal` API, except `@HybridSdkApi` elements or internal API used by hybrid
  SDKs or the Gradle plugin, which need a downstream impact callout.
- Do not deprecate public API when the only replacement is `@ApiStatus.Internal`. Users have
  nothing to migrate to, and `-Werror` builds break.
- Keep internal SDK plumbing out of `SentryOptions`; route it through internal services or
  integration APIs, and verify init ordering between integration setup, the user's options callback,
  and internal service construction.
- New features are opt-in through `SentryOptions` or a namespaced options class, not public mutable
  fields on an integration. If a new feature is on by default, ask "are you sure?".
- Silently changing a default, a sampling rate, or a feature toggle needs a deprecation or a
  `CHANGELOG.md`/`MIGRATION.md` note that says what integrators need to do.

### Android, ProGuard, and module boundaries

- The core `sentry` module is Java 8 and must not reference Android or JVM-only APIs. Reach platform
  code through `Platform`, `LoadClass`, or a separate module.
- Obtain the application context via `ContextUtils.getApplicationContext(context)`, not raw
  `context.getApplicationContext()`. Never resolve long-lived system services from an `Activity`
  context.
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

### Integrations and instrumentation

- Anything an integration registers during init (callbacks, receivers, listeners, executors) must be
  undone in its `close()`. Release or recycle native-backed Android resources (such as bitmaps) on
  `stop()`/`close()` when the integration remains referenced.
- New integrations register with `IntegrationUtils.addIntegrationToSdkVersion(...)`. Do not fold an
  unrelated feature into an existing public `Integration` if it forces constructor deprecation or
  couples to the wrong option or lifecycle.
- Automatic spans set an origin with `SpanOptions.setOrigin` matching `[A-Za-z0-9_.]` and use a
  standard span op. Every started span is finished on all paths, including error paths.
- A wrapper around a third-party listener or factory keeps that type's documented contract,
  including one instance per lifecycle and callbacks that arrive out of the usual order. A
  deliberate deviation is documented in the wrapper's Javadoc or KDoc.
- Errors in instrumented user code still reach the host app's handlers. Instrumentation must not
  swallow them, and must not capture an error the global handlers will also report. Automatic
  instrumentation must not emit quota-consuming events or SDK logs for non-failure signals unless
  explicitly opt-in.
- Check sibling integration modules for PII and data-collection parity, and keep masking fail-closed
  when reflective inspection fails. When catching `Throwable` or `LinkageError` around customer
  code, log only the error class, not the raw `Throwable` or message if it can carry user data.
- When the SDK drops data early (rate limit, sampling, backoff, full queue), it records a client
  report with the matching discard reason.

### State and contracts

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
- New code that reads a clock uses the `io.sentry.time` type that `AGENTS.md` ("Measuring Time")
  picks for its purpose, such as `Deadline` for a timeout or window and `Stopwatch` for a duration,
  taken from the options as a constructor parameter. Wall-clock or `SentryDateProvider` diffs jump
  when the device clock changes, raw tick arithmetic and static clock calls cannot be faked in
  tests, and in hang detection a clock that counts device sleep reads a suspend as a hang. If no
  type fits, the fix is a new `io.sentry.time` type, not an inline stopgap.

## Severity

| Level | Use for |
|---|---|
| high | Can crash or hang the host app, deadlock, corrupt or lose captured data, or break binary compatibility for customers. |
| medium | Any other rule above broken in a way a customer can hit, and missing tests for new customer-facing behavior. |
| low | Do not use. Findings below medium are not reported, so either the finding matters or there is none. |

## Output

For each finding, give the rule it breaks, the line, the concrete way it goes wrong (which thread,
which caller, which customer setup), and the smallest fix.

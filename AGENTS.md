# AGENTS.md

This file provides guidance to AI coding agents when working with code in this repository.

## Domain-Specific Rules

This file covers the whole repository. Before working on a specific area, read the matching
rule file in `.cursor/rules/`:

| Rule | Read it when working on |
|---|---|
| `api` | Public API surface, binary compatibility, `.api` files, `updateKotlinAbi`, `@HybridSdkApi`, API for hybrid SDKs, `IScope`/`IScopes`/`Sentry` static API, protocol classes |
| `options` | `SentryOptions`, namespaced options, `ExternalOptions`, `sentry.properties`, `ManifestMetadataReader`, Spring Boot properties |
| `scopes` | Scope management, forking, lifecycle, `ScopeType`, thread-local storage, scope bleeding, Hub → Scopes migration |
| `deduplication` | Duplicate event detection, `DuplicateEventDetectionEventProcessor`, `enableDeduplication` |
| `offline` | Caching, envelope storage, network failure handling, retries, `AsyncHttpTransport`, `EnvelopeCache`, rate limiting |
| `feature_flags` | `addFeatureFlag`, `FeatureFlagBuffer`, `maxFeatureFlags`, LaunchDarkly and OpenFeature integrations |
| `metrics` | `Sentry.metrics()`, `IMetricsApi`, count/distribution/gauge, `MetricsBatchProcessor` |
| `queues` | Queue tracing, `queue.publish`/`queue.process`, `enableQueueTracing`, Kafka instrumentation, messaging span data |
| `continuous_profiling_jvm` | `sentry-async-profiler`, `IContinuousProfiler`, `ProfileChunk`, JFR files, `ProfileLifecycle` |
| `opentelemetry` | `sentry-opentelemetry-*`, agent vs agentless, span processing, sampling, context propagation |
| `new_module` | Adding a new integration or sample module |
| `e2e_tests` | End-to-end tests, `MockSentryServer`, integration test suites, the OpenTelemetry agent fixture |
| `sql_sanitizing` | SQL query sanitizing (`SqlQueryAnalyzer`, `SqlSpanData`), syncing the vendored OpenTelemetry SQL grammar (`sync-otel-sql.sh`), the SQL leak corpus |

Rules can be combined — a tracing scope issue may need both `scopes` and `opentelemetry`.
There is no rule for Android profiling yet; read the `sentry-android-core` profiling code
directly and fetch related rules such as `options`, `offline`, or `api` as needed.

## Code Review

When reviewing a pull request, use the `java-sdk-review` skill. Its rules live in
[`.agents/skills/java-sdk-review/rules.md`](.agents/skills/java-sdk-review/rules.md).

Before resolving a review thread from an AI reviewer (Warden, Junior, etc.), reply in it with whether
the finding is real, a false positive, or partially correct, and a short reason. Never resolve one
without that reply. See [CONTRIBUTING.md](CONTRIBUTING.md#ai-review-findings).

## Project Overview

This is the Sentry Java/Android SDK - a comprehensive error monitoring and performance tracking SDK for Java and Android applications. The repository contains multiple modules for different integrations and platforms.

## Build System

The project uses **Gradle** with Kotlin DSL. Key build files:
- `build.gradle.kts` - Root build configuration
- `settings.gradle.kts` - Multi-module project structure
- `buildSrc/` and `build-logic/` - Custom build logic and plugins
- `Makefile` - High-level build commands

## Essential Commands

```bash
# Format code in every build and regenerate .api files (REQUIRED before committing)
make format api

# Run all tests and linter
./gradlew check

# Generate documentation
./gradlew aggregateJavadocs

# Dependency updates check
./gradlew dependencyUpdates -Drevision=release
```

To run tests, use the `test` skill rather than composing the Gradle invocation by hand — it
resolves the per-module test task, including integration test suites, for you.

### Android-Specific Commands
```bash
# Assemble Android test APKs, in a separate Gradle build that includes this one
./gradlew -p sentry-android-integration-tests :sentry-uitest-android:assembleRelease :sentry-uitest-android:assembleAndroidTest

# Run critical UI tests
./scripts/test-ui-critical.sh

# Build the Android sample, in the same separate Gradle build as the UI tests
./gradlew -p sentry-android-integration-tests :sentry-samples-android:assembleDebug

# Build the JVM samples, another separate Gradle build that includes this one
./gradlew -p sentry-samples assemble
```

## Development Workflow Rules

### Planning and Implementation Process
1. **First think through the problem**: Read the codebase for relevant files and propose a plan
2. **Check in before beginning**: Verify the plan before starting implementation
3. **Use todo tracking**: Work through todo items, marking them as complete as you go
4. **High-level communication**: Give high-level explanations of changes made, not step-by-step descriptions
5. **Simplicity first**: Make every task and code change as simple as possible. Avoid massive or complex changes. Impact as little code as possible.
6. **Don't code for impossible states**: Before you add state tracking or heuristics around a framework object, find out its real lifecycle.
7. **Format and regenerate**: Once done, format code and regenerate .api files: `make format api`
8. **Propose commit**: As final step, git stage relevant files and propose (but not execute) a single git commit command. This applies to implementation work; when the task is to open a PR, the `create-java-pr` skill takes over from here and does commit, push, and open it.

## Repository Skills

This repo ships task-specific skills, declared in `agents.toml` with sources under
`.agents/skills`. Your harness already lists them with their descriptions — prefer them over
performing the steps manually.

## Module Architecture

The repository is organized into multiple modules:

### Core Modules
- **`sentry`** - Core Java SDK implementation
- **`sentry-android-core`** - Core Android SDK implementation
- **`sentry-android`** - High-level Android SDK
- **`sentry-android-ndk`** - Native (NDK) crash handling

### Integration Modules
- **Spring Framework**: `sentry-spring*`, `sentry-spring-boot*`
- **Logging**: `sentry-logback`, `sentry-log4j2`, `sentry-jul`, `sentry-android-timber`
- **Web**: `sentry-servlet*`, `sentry-okhttp`, `sentry-openfeign`
- **GraphQL**: `sentry-graphql*`, `sentry-apollo*`
- **Android UI**: `sentry-android-fragment`, `sentry-android-navigation`, `sentry-android-navigation3`, `sentry-compose`
- **Session Replay**: `sentry-android-replay`
- **Database**: `sentry-jdbc`, `sentry-android-sqlite`, `sentry-jcache`
- **Reactive**: `sentry-reactor`, `sentry-ktor-client`
- **Feature Flags**: `sentry-launchdarkly-android`, `sentry-launchdarkly-server`, `sentry-openfeature`
- **Queues**: `sentry-kafka`
- **Profiling**: `sentry-async-profiler` (JVM continuous profiling)
- **Monitoring**: `sentry-opentelemetry*`, `sentry-quartz`
- **Other**: `sentry-spotlight`, `sentry-kotlin-extensions`, `sentry-android-distribution`

### Utility Modules
- **`sentry-test-support`** - Shared test utilities, including `MockSentryServer` and envelope matchers
- **`sentry-samples`** - Example applications, in two separate Gradle builds that include this one: `sentry-samples` (JVM) and `sentry-android-integration-tests` (the Android sample, next to the Android UI tests, benchmark and size test). Root tasks such as `check` and `spotlessApply` don't reach them
- **`sentry-bom`** - Bill of Materials for dependency management

### Key Architectural Patterns
- **Multi-platform**: Supports JVM, Android, and Kotlin Multiplatform (Compose modules)
- **Modular Design**: Each integration is a separate module with minimal dependencies
- **Options Pattern**: Features are opt-in via `SentryOptions` and similar configuration classes
- **Transport Layer**: Pluggable transport implementations for different environments
- **Scope Management**: Thread-safe scope/context management for error tracking

## Development Guidelines

### Code Style
- **Languages**: Java 11+ and Kotlin
- **Formatting**: Enforced via Spotless
- **API Compatibility**: Binary compatibility is enforced. `.api` files are generated, never hand-edited

### Comments

The default is no comment. Add one only when it gives a reason that the code, the names, and the
class Javadoc don't, in one short sentence: a rationale, a gotcha, the meaning of a magic number,
why an empty catch is safe, or a comment this file requires (for example on a broad catch).

- Don't describe what the next line does, in production code or in tests.
- Don't repeat what a method Javadoc already describes.
- Existing narrating comments are not a pattern to copy.

**Javadoc of an interface, callback, or model class describes only the type itself**, in general
terms. Requirements on the implementer are fine ("Must be fast, no I/O."). Don't name who calls it,
when, or on which thread: a type can't promise how others use it. A thread contract belongs on the
methods of the component that owns the thread.

### Exception Handling

The following section applies only in cases where the spec (sentry-docs) do not define an exception
handling strategy.

Inside the SDK, **never add a broad catch** (`Throwable`, `Error`, `Exception`,
`RuntimeException`). Catch the narrowest type the guarded code can actually throw. The many
existing broad catches are legacy, not precedent: they hide real bugs in our own code and make it
appear that Sentry is broken.

A broad catch is allowed only at a boundary where we can't know what the other side throws. Two
examples:

- public API entry points like `captureException`
- Android framework calls that cross into another process (`ContentResolver`, system services)
- user callbacks like `beforeSendLogs` defined in the spec (sentry-docs)

At a boundary follow the spec (sentry-docs) otherwise if no spec is defined for this case:

- Call `ExceptionUtils.rethrowIfFatal(t)` first so `OutOfMemoryError`, `StackOverflowError`, etc.
  are never swallowed. It also rethrows `LinkageError`, so code probing an optional `compileOnly`
  dependency must catch the specific subclass (`NoClassDefFoundError`, ...) before it.
- A code comment is required saying why the catch is broad and what happens on failure (event
  dropped, feature disabled, ...).
- If wrapping user code with a broad catch, documentation is **required** explaining how the user
  is expected to discover that the code they wrote isn't working. Both in the Javadoc and in sentry-docs.
- Logging is not handling: `options.getLogger()` is silent unless `debug` is enabled, so a failure
  that is only logged is invisible in production.

Instrumentation that wraps user code is not a boundary for the user's own exceptions: let them
propagate unchanged.

### Concurrency

**Never hold a lock across a call that can re-enter the SDK.** Read what you need under the lock,
release it, then make the call.

Finishing a span or transaction, capturing an event, and invoking a user-supplied callback all run
arbitrary SDK code on the calling thread. `SentryTracer.finish()` calls `scopes.captureTransaction(...)`
synchronously, which runs every registered `EventProcessor` — and those processors take their own
locks and call back into SDK components. A lock held across such a call is therefore acquired in the
opposite order from the processor's, which is a deadlock. On Android the blocked thread is usually
the main thread, so it surfaces to users as an ANR rather than a hang.

```java
// Wrong: the lock is held while finish() captures the transaction and runs event processors,
// which take their own lock and then call back into this class.
try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
  final @Nullable ITransaction transaction = ownedTransaction;
  if (transaction != null && !transaction.isFinished()) {
    transaction.finish(SpanStatus.OK);
  }
}

// Right: read the field under the lock, call finish() outside it.
final @Nullable ITransaction transaction;
try (final @NotNull ISentryLifecycleToken ignored = lock.acquire()) {
  transaction = ownedTransaction;
}
if (transaction != null && !transaction.isFinished()) {
  transaction.finish(SpanStatus.OK);
}
```

The same applies to logging through `options.getLogger()`, invoking a listener, and any
`ISpan`/`IScopes` call reachable from a component that locks.

Moving the call out can break a compound operation that was atomic only because the lock spanned
it. When that happens, do not widen the original lock again — serialize the callers with a second
lock that the re-entrant path never acquires, and document the order the two are taken in.

Two more rules that catch most of the rest:

- **Mark a field `volatile` when it is written on one thread and read on another without a lock.**
  A plain field read is a data race, not merely a stale value.
- **Read mutable shared state once per operation.** Re-reading the same field for several
  decisions in one pass lets it change mid-pass, so the results disagree with each other.

**Which lock to use depends on the module.** In JVM and shared modules, including `sentry` core,
use `AutoClosableReentrantLock`: `synchronized` pins virtual threads on JDK 21–23. In Android-only
modules (`sentry-android-*`), use `synchronized`, since Android has no virtual threads. Don't rewrite
existing locks only to switch between the two.

### Measuring Time

**New code that reads a clock uses `io.sentry.time`**, not `System.currentTimeMillis()`,
`System.nanoTime()`, `SystemClock`, `DateUtils.getCurrentDateTime()`, a `SentryDateProvider`, or an
`ICurrentDateProvider`. Those are legacy, not a precedent to follow.

Pick the type by what the number is for:

| You need | Use |
|---|---|
| An instant that leaves the process (event, breadcrumb, session) | `EpochClock` → `Timestamp`. Never subtract two of them |
| How long something took | `Stopwatch` |
| Whether a window has elapsed (TTL, backoff, timeout) | `Deadline` |
| Several instants compared with each other (spans of a transaction) | `AnchoredClock` |
| A raw tick, when none of the above fits | `MonotonicTicker` |

Get the clock from `options.getEpochClock()` or `options.getMonotonicTicker()`, not a
`getInstance()`: on Android the ticker keeps counting through device suspend, and `System.nanoTime()`
does not. Take it as a constructor parameter; tests use `TestMonotonicTicker` instead of sleeping.

If none of these fits, propose a new type, and the clock bug it makes impossible, before writing
call sites against it. Don't inline raw tick arithmetic as a stopgap.

### Testing Requirements
- Write comprehensive unit tests for new features
- Android modules require both unit tests and instrumented tests where applicable
- End-to-end tests run in the module they test, against `MockSentryServer`. Samples have no tests
- **Assertions**: New tests use [Google Truth](https://truth.dev/) (`com.google.common.truth.Truth.assertThat`) for assertions, even when the rest of the file uses `kotlin.test`. Keep `kotlin.test` for test structure (`@Test`, `assertFailsWith`). See `sentry/src/test/java/io/sentry/DsnTest.kt` for the style. Don't rewrite existing `kotlin.test` assertions solely to switch libraries.
- If the module or test suite doesn't have Truth yet, add `libs.google.truth` to its test dependencies in `build.gradle.kts`.

### Contributing Guidelines
1. Follow existing code style and language
2. Write comprehensive tests
3. New features must be **opt-in by default** - extend `SentryOptions` or similar Option classes with getters/setters
4. Consider backwards compatibility

### Third-Party Code Attribution
When adapting code from third-party libraries:
1. Add a license header at the top of the adapted file (before the `package` statement):
   ```java
   // Adapted from <Library Name>.
   // Copyright <year> <copyright holder>.
   // Licensed under the <License Name>.
   // <source URL>
   ```
2. Add a full attribution entry to `THIRD_PARTY_NOTICES.md` following the existing format (Source, License, Copyright, Scope, full license text)

3. Run the `check-code-attribution` skill locally or wait for it to be auto-run against your PR to check for required fields and verify new licenses against [Sentry's Open Source Legal Policy](https://open.sentry.io/licensing/).

### Getting PR Information

Use `gh pr view` to get PR details from the current branch. This is needed when adding changelog entries, which require the PR number.

```bash
# Get PR number for current branch
gh pr view --json number -q '.number'

# Get PR number for a specific branch
gh pr view <branch-name> --json number -q '.number'

# Get PR URL
gh pr view --json url -q '.url'
```

### Changelog

User-facing changes get an entry under the `## Unreleased` section of `CHANGELOG.md`, prefixed
with the product it affects, such as `Session Replay:`, `Android:`, `Backend:` or `Core:`. The
Changelog section of `CONTRIBUTING.md` lists every prefix. The `create-java-pr` skill is the source
of truth for the full changelog and PR workflow, including subsection selection and the rebase and
merge caveat when a release renames `## Unreleased`.

### After Merging `main` or Resolving Conflicts

Before you commit the merge, format and regenerate (workflow rule 7) and check the changelog entry
(the `create-java-pr` rebase and merge caveat). Then compile and run the tests of the modules you
changed: `main` adds build checks over time, so code that passed before the merge can fail after it.

## Useful Resources

- Main SDK documentation: https://develop.sentry.dev/sdk/overview/
- Internal contributing guide: https://docs.sentry.io/internal/contributing/
- Git commit message conventions: https://develop.sentry.dev/engineering-practices/commit-messages/

This SDK is production-ready and used by thousands of applications. Changes should be thoroughly tested and maintain backwards compatibility.

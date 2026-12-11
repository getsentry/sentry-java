// The SDK runs inside customers' apps: it must not crash or hang them, hide its own bugs, or send
// personal data they did not opt into.
import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    unjustifiedBroadCatch: yesNo(
      "Do the new lines add a catch of `Throwable`, `Exception`, `RuntimeException`, or `Error` (in " +
        "Java, or Kotlin `catch (e: Exception)` and `runCatching`) that does not both call " +
        "`ExceptionUtils.rethrowIfFatal` first and carry a comment saying why the catch must be broad? A " +
        "catch whose comment says it must also catch `LinkageError` (such as `NoSuchMethodError` from an " +
        "old optional dependency) does not need `rethrowIfFatal`, which would rethrow exactly that.",
      "A new broad catch is missing the `rethrowIfFatal` call, the comment explaining why it is broad, or both.",
      "No new broad catch, or every new broad catch rethrows fatal errors and explains why it is broad, or " +
        "its comment says it must also catch `LinkageError`.",
      "Catch the narrowest type the guarded code can throw. A broad catch is only for boundaries such as " +
        "public API entry points, calls into another process, or the body of a task submitted to an " +
        "executor; it must call `ExceptionUtils.rethrowIfFatal(t)` first and say in a comment why it is " +
        "broad and what happens on failure.",
    ),
    swallowedException: yesNo(
      "Do the new lines add a catch block that neither rethrows, logs through the SDK logger " +
        "(`options.getLogger()` or a logger field), nor handles the failure in a way a comment explains?",
      "A new catch block silently drops the exception.",
      "Every new catch block rethrows, logs through the SDK logger, or handles the failure with an explanation.",
      "Don't swallow the exception silently. Log it with `options.getLogger().log(...)` so the failure can " +
        "be diagnosed, and say what the customer sees when it fires.",
    ),
    lostExecutorException: yesNo(
      "Do the new lines submit or schedule a task (`execute`, `submit`, `schedule*`) on an executor where " +
        "an exception thrown by the task would be lost, because the task doesn't catch and log it and " +
        "nobody reads the returned `Future`?",
      "A task's exception would be lost: the task doesn't catch it, and nobody reads the returned `Future`.",
      "The new lines submit no task, or the task catches and logs its exceptions, or the `Future` is read.",
      "The executor keeps the exception in a `Future` nobody reads, so the failure vanishes and can leave " +
        "state broken. Catch inside the task and log through `options.getLogger()`. The task body is a " +
        "boundary, so the catch must call `ExceptionUtils.rethrowIfFatal(t)` first and say in a comment why " +
        "it is broad.",
    ),
    interruptedException: yesNo(
      "Do the new lines handle `InterruptedException` inside a broad catch, or catch it without calling " +
        "`Thread.currentThread().interrupt()`?",
      "`InterruptedException` is caught without restoring the interrupt flag, or only via a broad catch.",
      "The new lines do not catch `InterruptedException`, or catch it in its own clause and restore the flag.",
      "Catch `InterruptedException` in its own clause and call `Thread.currentThread().interrupt()`.",
    ),
    throwsBeforeTry: yesNo(
      "Do the new lines put code that can throw (`!!`, casts, parsing, lookups) just before a `try` block " +
        "that is meant to guard the same operation?",
      "Code that can throw sits outside the try block meant to guard it.",
      "No new throwing code sits just before the try block that guards it.",
      "Move the code that can throw inside the `try` block, or the failure escapes the guard.",
    ),
    capturesOwnFailure: yesNo(
      "Do the new lines call `captureException`, `captureMessage`, or `captureEvent` to report a failure " +
        "of the SDK itself, or an exception thrown inside a user callback such as `beforeSend`, " +
        "`beforeBreadcrumb`, or `tracesSampler`?",
      "The SDK captures its own failure or a user callback's exception as an event.",
      "The new lines do not capture the SDK's own failures or user callback exceptions.",
      "The SDK must never capture its own exceptions or exceptions from user callbacks; capturing here can " +
        "loop. Log through `options.getLogger()` instead. See " +
        "https://develop.sentry.dev/sdk/getting-started/principles/#never-capture-your-own-exceptions",
    ),
    piiWithoutOptIn: yesNo(
      "Do the new lines start collecting user-identifiable data (headers, cookies, request or response " +
        "bodies, URL query strings, IP addresses, usernames, file paths, device identifiers) without " +
        "checking `isSendDefaultPii()`?",
      "New personal data is collected without the `sendDefaultPii` opt-in.",
      "The new lines collect no new personal data, or only behind `isSendDefaultPii()`.",
      "Gate new personal data behind `options.isSendDefaultPii()`; it must not be sent by default.",
    ),
    scrubberFailsOpen: yesNo(
      "Do the new lines scrub or redact sensitive data in a way that passes the original value, or parts " +
        "of it, through when the input cannot be parsed?",
      "A scrubber passes data through when it cannot parse its input.",
      "The new lines add no scrubbing, or the scrubbing redacts the whole value when parsing fails.",
      "Fail closed: when the input cannot be parsed reliably, redact the whole value.",
    ),
    optionalDependencyProbe: yesNo(
      "Do the new lines guard a call into an optional (`compileOnly`) dependency with a broad catch, or " +
        "with try/catch at each call site, instead of checking once whether the class is available and " +
        "catching the specific `LinkageError` subclass?",
      "An optional dependency is probed with a broad catch or per-call try/catch.",
      "No optional dependency is probed in the new lines, or it is checked once with a specific LinkageError.",
      "Check availability once up front (`LoadClass`, `Platform`) and catch the specific `LinkageError` " +
        "subclass (`NoClassDefFoundError`, `NoSuchMethodError`). A broad catch with `rethrowIfFatal` " +
        "rethrows every `LinkageError` and crashes the app when the dependency is missing.",
    ),
  },
} satisfies Suite;

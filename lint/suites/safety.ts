// The SDK runs inside customers' apps: it must not crash or hang them, hide its own bugs, or send
// personal data they did not opt into.
import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    // One rule for every catch block, so one bad catch gets one finding with one piece of advice.
    catchBlock: {
      prompt:
        "Which best describes the catch blocks the new lines add? If several apply, pick the first in this " +
        "list. `ExceptionUtils.rethrowIfFatal` rethrows `VirtualMachineError`, `ThreadDeath`, and every " +
        "`LinkageError`, and restores the interrupt flag of an `InterruptedException`.",
      values: [
        {
          value: "OPTIONAL_DEPENDENCY_BROAD",
          description:
            "A call into an optional (`compileOnly`) dependency is guarded by a broad catch that calls " +
            "`rethrowIfFatal`, which rethrows the `LinkageError` thrown when the dependency is missing.",
          report:
            "Check once whether the dependency is available (`LoadClass`, `Platform`) and catch the specific " +
            "`LinkageError` subclass (`NoClassDefFoundError`, `NoSuchMethodError`). `rethrowIfFatal` " +
            "rethrows it and crashes the app when the dependency is missing.",
          severity: "warn",
        },
        {
          value: "BROAD_UNJUSTIFIED",
          description:
            "A new catch of `Throwable`, `Exception`, `RuntimeException`, or `Error` (or Kotlin " +
            "`runCatching`) doesn't call `rethrowIfFatal` first, or has no comment saying why it must be " +
            "broad. A catch whose comment says it must also catch `LinkageError` needs no `rethrowIfFatal`.",
          report:
            "Catch the narrowest type the guarded code can throw. A broad catch is only for boundaries such " +
            "as public API entry points, calls into another process, or the body of a task submitted to an " +
            "executor; it must call `ExceptionUtils.rethrowIfFatal(t)` first and say in a comment why it is " +
            "broad and what happens on failure.",
          severity: "warn",
        },
        {
          value: "INTERRUPT_LOST",
          description:
            "A new catch of `InterruptedException` neither calls `Thread.currentThread().interrupt()` nor " +
            "`rethrowIfFatal`, nor rethrows it.",
          report: "Call `Thread.currentThread().interrupt()` so callers up the stack see the interrupt.",
          severity: "warn",
        },
        {
          value: "SILENT",
          description:
            "A new catch neither rethrows nor handles the failure, and no comment says what the customer " +
            "sees when it fires. Logging alone is not handling: the SDK logger is silent unless `debug` is on.",
          report:
            "Say in a comment what the customer sees when this fires (event dropped, feature disabled, ...), " +
            "or handle the failure. Log through `options.getLogger()` too, so it can be diagnosed with " +
            "`debug` on.",
          severity: "warn",
        },
        {
          value: "FINE",
          description:
            "The new lines add no catch block, or every new catch is narrow or justified as above and " +
            "rethrows, handles, or explains its failure.",
        },
      ],
    },
    lostExecutorException: yesNo(
      "Do the new lines submit or schedule a task (`submit`, `schedule*`) on an executor and discard the " +
        "returned `Future` (not stored, returned, or passed on), with a task body shown in the lines that " +
        "doesn't catch its exceptions?",
      "A task's exception would be lost: the task doesn't catch it, and nobody reads the returned `Future`.",
      "The new lines submit no task, or the task catches and logs its exceptions, or the `Future` is read.",
      "The executor keeps the exception in a `Future` nobody reads, so the failure vanishes and can leave " +
        "state broken. Catch inside the task, which is a boundary where a broad catch is allowed.",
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
      "Do the new lines scrub, redact, or mask sensitive data in a way that passes the original value, or " +
        "parts of it, through when the input cannot be parsed or inspected (for example when reflection " +
        "fails)?",
      "A scrubber or mask passes data through when it cannot parse or inspect its input.",
      "The new lines add no scrubbing or masking, or they redact the whole value when parsing or " +
        "inspection fails.",
      "Fail closed: when the input cannot be parsed or inspected reliably, redact or mask the whole value.",
    ),
  },
} satisfies Suite;

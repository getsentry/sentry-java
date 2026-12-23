// The SDK runs inside customers' apps: it must not crash or hang them, hide its own bugs, or send
// personal data they did not opt into.
import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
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
  },
} satisfies Suite;

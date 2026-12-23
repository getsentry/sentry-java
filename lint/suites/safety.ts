// The SDK runs inside customers' apps, so it must not crash them.
import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    throwsBeforeTry: yesNo(
      "Do the new lines put code that can throw (`!!`, casts, parsing, lookups) just before a `try` block " +
        "that is meant to guard the same operation?",
      "Code that can throw sits outside the try block meant to guard it.",
      "No new throwing code sits just before the try block that guards it.",
      "Move the code that can throw inside the `try` block, or the failure escapes the guard.",
    ),
  },
} satisfies Suite;

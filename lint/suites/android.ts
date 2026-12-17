// Whether code needs `@RequiresApi` depends on its callers, so the `java-sdk-review` skill checks that.
import type { Suite } from "@sentry/decision-model-linter";

import { yesNo } from "../yes-no.ts";

export default {
  files: [
    "sentry-android*/**/src/main/**/*.java",
    "sentry-android*/**/src/main/**/*.kt",
    "sentry-launchdarkly-android/src/main/**/*.java",
    "sentry-launchdarkly-android/src/main/**/*.kt",
    "sentry-compose/src/androidMain/**/*.kt",
  ],
  rules: {
    redundantNewApiSuppression: yesNo(
      "Do the new lines add `@SuppressLint(\"NewApi\")` or `@SuppressWarnings(\"NewApi\")` to code where an " +
        "SDK version check shown in the lines guards every call the suppression covers?",
      "A NewApi suppression is added where a version check already guards the call.",
      "The new lines add no NewApi suppression, or no version check shown guards the call.",
      "Remove the suppression. The version check already satisfies Lint, and the suppression would hide " +
        "future unguarded calls.",
    ),
  },
} satisfies Suite;

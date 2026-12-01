import type { Suite } from "@sentry/decision-model-linter";

import { yesNo } from "../yes-no.ts";

export default {
  files: ["sentry-android*/**/src/main/**/*.java", "sentry-android*/**/src/main/**/*.kt"],
  context: { minSdk: "The SDK's minSdk is 21." },
  rules: {
    missingRequiresApi: yesNo(
      "Do the new lines add a class or method that calls Android APIs newer than `minSdk` and only runs " +
        "on those API levels, without `@RequiresApi`?",
      "Code that only runs above minSdk is missing `@RequiresApi`.",
      "The new lines call no API newer than minSdk, or are annotated `@RequiresApi`.",
      "Annotate it with `@RequiresApi(...)` so Lint catches callers that don't check the SDK version.",
    ),
    redundantNewApiSuppression: yesNo(
      "Do the new lines add `@SuppressLint(\"NewApi\")` or `@SuppressWarnings(\"NewApi\")` to code where an " +
        "SDK version check already guards the call?",
      "A NewApi suppression is added where a version check already guards the call.",
      "The new lines add no NewApi suppression, or the suppression is needed.",
      "Remove the suppression. The version check already satisfies Lint, and the suppression would hide " +
        "future unguarded calls.",
    ),
  },
} satisfies Suite;

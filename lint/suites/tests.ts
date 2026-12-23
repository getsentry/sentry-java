// The `java-sdk-review` skill checks what tests assert and whether they are flaky.
import type { Suite } from "@sentry/decision-model-linter";

import { TEST_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: [
    ...TEST_SOURCES,
    // A `com.android.test` module keeps its tests in `src/main`.
    "sentry-android-integration-tests/sentry-uitest-android-macrobenchmark/src/main/**/*.kt",
  ],
  // The config ignores the UI test modules and the test helpers for the SDK suites; lint their tests
  // again here. Matching only `src` keeps build outputs ignored.
  ignores: ["!sentry-android-integration-tests/*/src/**", "!sentry-test-support/src/test/**"],
  rules: {
    leakedExecutor: yesNo(
      "Do the new lines create a real executor, thread, or timer in a test without closing or shutting it " +
        "down in that test or its teardown?",
      "A test starts an executor, thread, or timer and never stops it.",
      "The new lines start no executor, thread, or timer, or stop each one they start.",
      "Shut it down in the test or in teardown, so it does not leak into other tests.",
    ),
  },
} satisfies Suite;

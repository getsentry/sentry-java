// Warden never reviews test files, so every test rule lives here.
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
    hollowAssertion: yesNo(
      "Does a new or changed test have assertions that would still pass if the behavior its name " +
        "describes did not happen, for example asserting only that nothing was thrown, asserting on a " +
        "payload without checking the newly added data, or setting up a fake clock, ticker, or scheduler " +
        "and never advancing it, so time-dependent behavior is never exercised?",
      "A test's assertions don't prove what its name claims.",
      "Every new or changed test asserts the behavior it names.",
      "Assert the behavior the test names. A test that passes without that behavior protects nothing.",
    ),
    leakedExecutor: yesNo(
      "Do the new lines create a real executor, thread, or timer in a test without closing or shutting it " +
        "down in that test or its teardown?",
      "A test starts an executor, thread, or timer and never stops it.",
      "The new lines start no executor, thread, or timer, or stop each one they start.",
      "Shut it down in the test or in teardown, so it does not leak into other tests.",
    ),
    // A bounded poll is the only option for state nothing signals, such as a thread parking.
    flakyWait: yesNo(
      "Do the new lines wait by sleeping a fixed time and assuming the work is done by then, by looping " +
        "with no deadline, or by assuming thread ordering, or poll for a condition that a `Future`, " +
        "latch, idling resource, fake clock, or the executor's own completion could signal instead?",
      "The test sleeps a fixed time, waits without a bound, or polls where a deterministic signal exists.",
      "The new lines wait on a deterministic signal, poll with a deadline for state nothing signals, or " +
        "don't wait.",
      "Wait on a deterministic signal: a `Future`, a `CountDownLatch`, an idling resource, a fake " +
        "clock, or the executor's own completion. Poll only for state nothing signals, and bound the " +
        "poll with a deadline.",
    ),
  },
} satisfies Suite;

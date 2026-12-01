// Warden never reviews test files, so every test rule lives here.
import type { Suite } from "@sentry/decision-model-linter";

import { TEST_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: TEST_SOURCES,
  rules: {
    hollowAssertion: yesNo(
      "Does a new or changed test have assertions that would still pass if the behavior its name " +
        "describes did not happen, for example asserting only that nothing was thrown, or asserting on a " +
        "payload without checking the newly added data?",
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
    flakyWait: yesNo(
      "Do the new lines wait with `Thread.sleep`, a polling loop, a wall-clock timeout, or an assumption " +
        "about thread ordering, instead of a `Future`, latch, or fake clock?",
      "The test waits on time or ordering instead of a deterministic signal.",
      "The new lines don't wait on time or ordering.",
      "Wait on a deterministic signal: a `Future`, a `CountDownLatch`, or a fake clock.",
    ),
  },
} satisfies Suite;

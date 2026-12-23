// Resources, time, and code that will be misread without a comment.
import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    leakOnPartialRelease: yesNo(
      "Do the new lines release several resources (streams, files, executors, receivers, callbacks) in one " +
        "block so that a failure releasing one leaves the others unreleased?",
      "A failure releasing one resource leaks the rest.",
      "The new lines release each resource independently, or release at most one.",
      "Release each resource in its own `finally` (or try-with-resources), so one failure does not leak the others.",
    ),
    timeoutOnWorkerExecutor: yesNo(
      "Do the new lines schedule a timeout or deadline (a callback that fires if something hasn't " +
        "happened in time) on `getExecutorService()` rather than `getTimerExecutorService()`?",
      "A timeout is scheduled on the worker executor.",
      "The new lines schedule no timeout, or schedule it on `getTimerExecutorService()`.",
      "Schedule timeouts on `InternalServices.getTimerExecutorService()`. On the worker executor they queue behind " +
        "cached envelopes and other work, and fire late.",
      // jev also reports delayed work that isn't a timeout, such as a batch flush, but below 0.9.
      { threshold: 0.9 },
    ),
    unexplainedWorkaround: yesNo(
      "Do the new lines add code whose reason is not obvious and that a future maintainer would likely " +
        "revert or simplify by mistake (a workaround, a `WeakReference`, resetting state, holding a " +
        "redundant reference, disabling a cache) without a comment explaining why?",
      "Non-obvious code has no comment explaining why it is there.",
      "The new lines are self-explanatory, or carry a comment explaining why.",
      "Add a comment explaining why this is needed, so it is not reverted later.",
    ),
  },
} satisfies Suite;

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
    replacedCloseableNotClosed: yesNo(
      "Do the new lines add a setter or assignment that replaces a closeable resource (executor, stream, " +
        "transport) without closing the old one or documenting that the caller must?",
      "A closeable resource is replaced without closing the old one.",
      "The new lines replace no closeable resource, or close or document the old one.",
      "Close the resource being replaced, or document that the caller owns it.",
    ),
    heldSdkExecutor: yesNo(
      "Do the new lines store the SDK's executor (`getExecutorService()` or `getTimerExecutorService()`) " +
        "in a field, or capture it in a long-lived object, instead of reading it from the options each " +
        "time it is used?",
      "The SDK's executor is held instead of read from the options when used.",
      "The new lines don't hold the SDK's executor, or only read it into a local variable before using it.",
      "Read the executor from the options each time. The options replace the no-op executor when the SDK " +
        "starts, and re-init closes and replaces it, so a held reference can run nothing or a closed executor.",
    ),
    timeoutOnWorkerExecutor: yesNo(
      "Do the new lines schedule a timeout or deadline (a callback that fires if something hasn't " +
        "happened in time) on `getExecutorService()` rather than `getTimerExecutorService()`?",
      "A timeout is scheduled on the worker executor.",
      "The new lines schedule no timeout, or schedule it on `getTimerExecutorService()`.",
      "Schedule timeouts on `options.getTimerExecutorService()`. On the worker executor they queue behind " +
        "cached envelopes and other work, and fire late.",
    ),
    unitlessQuantity: yesNo(
      "Do the new lines add a numeric field, parameter, or method for a time or size whose name has no " +
        "unit (`Ms`, `Millis`, `Nanos`, `Seconds`, `Bytes`) and whose type does not carry one?",
      "A time or size quantity has no unit in its name or type.",
      "Every new time or size quantity names its unit, or there are none.",
      "Add the unit to the name, for example `timeoutMs` or `maxSizeBytes`.",
    ),
    unclearClock: yesNo(
      "Do the new lines add a timestamp or duration without making clear (by name, type, or comment) " +
        "whether it comes from the wall clock or a monotonic clock?",
      "A new time value leaves its clock type unclear.",
      "The new lines add no time values, or each one makes its clock clear.",
      "Use `EpochClock` for wall-clock timestamps and `MonotonicTicker` for durations, and make the clock " +
        "clear in the name.",
    ),
    unexplainedWorkaround: yesNo(
      "Do the new lines add code whose reason is not obvious and that a future maintainer would likely " +
        "revert or simplify by mistake (a workaround, a `WeakReference`, resetting state, holding a " +
        "redundant reference, disabling a cache) without a comment explaining why?",
      "Non-obvious code has no comment explaining why it is there.",
      "The new lines are self-explanatory, or carry a comment explaining why.",
      "Add a comment explaining why this is needed, so it is not reverted later.",
      // High threshold: "needs a comment" is easy to over-report.
      { threshold: 0.9 },
    ),
  },
} satisfies Suite;

import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_KOTLIN, MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    firstHeaderValueOnly: yesNo(
      "Do the new lines read an HTTP header that may appear more than once (such as `Cookie`, " +
        "`Set-Cookie`, or `baggage`) and use only its first value?",
      "Only the first value of a header that can repeat is processed.",
      "The new lines read no repeatable header, or process every value.",
      "Process every value of this header; it can appear more than once.",
    ),
    replacesThirdPartyBaggage: yesNo(
      "Do the new lines remove or overwrite the whole `baggage` header when adding Sentry's entries, " +
        "instead of merging with existing third-party entries?",
      "Third-party baggage entries are dropped when Sentry's are added.",
      "The new lines don't touch baggage, or merge with existing entries.",
      "Merge Sentry's entries into the existing `baggage` header instead of replacing it.",
    ),
    coroutineCancellationAsError: yesNo(
      "Do the new lines, in coroutine instrumentation, treat `CancellationException` as an error (mark the " +
        "span as errored or capture it) instead of setting `SpanStatus.CANCELLED` and rethrowing?",
      "Coroutine cancellation is treated as an error.",
      "The new lines don't handle coroutine cancellation, or handle it as cancellation.",
      "Handle `CancellationException` separately: set `SpanStatus.CANCELLED` and rethrow it.",
      { files: MAIN_KOTLIN },
    ),
    wastedWork: yesNo(
      "Do the new lines do measurement, allocation, or other expensive work on a hot path (per span, per " +
        "event, per frame, per request) before checking whether the result is needed, for example when " +
        "there is no active span or the feature's option is disabled?",
      "Work is done on a hot path even when its result is thrown away.",
      "The new lines check whether the work is needed first, or are not on a hot path.",
      "Check first, and skip the work when its result would be discarded.",
    ),
  },
} satisfies Suite;

// Whether new API needs `@ApiStatus.Internal` depends on who calls it, so the `java-sdk-review` skill
// checks that.
import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    testOnlyWithoutAnnotation: yesNo(
      "Do the new lines add a constructor, method, or setter that is evidently there only for tests " +
        "(named or commented as such) without `@TestOnly`?",
      "Test-only code in production sources is missing `@TestOnly`.",
      "The new lines add no test-only code, or it is annotated `@TestOnly`.",
      "Annotate it with `@TestOnly`, or inject the collaborator through the constructor instead.",
    ),
  },
} satisfies Suite;

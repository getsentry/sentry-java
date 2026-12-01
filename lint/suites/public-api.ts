import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_SOURCES } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_SOURCES,
  rules: {
    missingApiStatus: yesNo(
      "Do the new lines add a public class, interface, or method that is not meant for customers (for " +
        "example in a `util` or `internal` package according to the file path) without " +
        "`@ApiStatus.Internal`, or new API described as unstable without `@ApiStatus.Experimental`?",
      "New public API is missing `@ApiStatus.Internal` or `@ApiStatus.Experimental`.",
      "New public API is annotated as intended, or the new lines add no public API.",
      "Mark API not meant for customers `@ApiStatus.Internal`, and unstable API `@ApiStatus.Experimental`. " +
        "Anything else becomes public API we must keep binary compatible.",
    ),
    undocumentedNull: yesNo(
      "Do the new lines add a `@Nullable` parameter or return value to an interface or public method " +
        "without documenting what `null` means?",
      "A new nullable parameter or return value has no documented meaning for null.",
      "Every new nullable parameter or return value documents what null means, or there are none.",
      "Document what `null` means here, or make it `@NotNull`.",
    ),
    testOnlyWithoutAnnotation: yesNo(
      "Do the new lines add a constructor, method, or setter that is evidently there only for tests " +
        "(named or commented as such) without `@TestOnly`?",
      "Test-only code in production sources is missing `@TestOnly`.",
      "The new lines add no test-only code, or it is annotated `@TestOnly`.",
      "Annotate it with `@TestOnly`, or inject the collaborator through the constructor instead.",
    ),
  },
} satisfies Suite;

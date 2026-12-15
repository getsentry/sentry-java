import type { Suite } from "@sentry/decision-model-linter";

import { MAIN_JAVA } from "../files.ts";
import { yesNo } from "../yes-no.ts";

export default {
  files: MAIN_JAVA,
  rules: {
    mismatchedAccessors: yesNo(
      "Do the new lines add or change a Java getter or setter whose pair, also shown in the lines, uses a " +
        "different type (boxed versus primitive, such as `Boolean` and `boolean`) or a name that doesn't " +
        "match (`isX` with `setY`, `getX` with `setX` taking another type)? A pair that isn't shown is " +
        "not a finding.",
      "A getter and setter pair don't match, so Kotlin can't combine them into one property.",
      "Every new getter and setter shown matches its pair, or there are none.",
      "Use the same type and matching names for the getter and setter, so Kotlin callers get a single " +
        "property instead of a getter and a separate `setX(...)` call.",
    ),
  },
} satisfies Suite;

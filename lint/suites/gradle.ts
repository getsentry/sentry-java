// Banned calls such as `afterEvaluate`, `tasks.create`, or string dependency coordinates belong in
// detekt, not here: a parser decides them without a model.
import type { Suite } from "@sentry/decision-model-linter";

import { yesNo } from "../yes-no.ts";

const BUILD_SCRIPTS = ["**/*.gradle.kts", "build-logic/**/*.kt", "buildSrc/**/*.kt"];

export default {
  files: BUILD_SCRIPTS,
  // The config ignores build logic for the SDK suites; lint it again here.
  ignores: ["!build-logic/**", "!buildSrc/**"],
  rules: {
    // Configuration cache problems are left to Gradle: `gradle.properties` turns the cache on, so the
    // build fails on them.
    machineSpecificPath: yesNo(
      "Do the new lines hard-code a path that exists only on some machines, such as `~/.m2`, a user's home " +
        "directory, or an absolute path outside the repository?",
      "Build logic hard-codes a machine-specific path.",
      "The new lines hard-code no machine-specific path.",
      "Resolve the path from the project (`layout`, `rootProject.layout`) or a provider " +
        "(`providers.gradleProperty`, `providers.environmentVariable`), so the build works on every machine.",
    ),
  },
} satisfies Suite;

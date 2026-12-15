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
    configurationCacheHazard: yesNo(
      "Do the new lines read a hard-coded local path (such as `~/.m2` or a user directory), or read " +
        "`project`, system properties, or environment variables at execution time in a way that breaks " +
        "the configuration cache?",
      "Build logic reads local paths or breaks the configuration cache.",
      "The new lines read no local paths and stay configuration-cache compatible.",
      "Use providers (`providers.environmentVariable`, `layout`) and avoid machine-specific paths.",
    ),
    raisedSupportFloor: yesNo(
      "Do the new lines raise `minSdk`, the Java or JVM target level, or the lowest supported version of " +
        "a framework the SDK integrates with?",
      "A support floor is raised.",
      "No support floor is raised.",
      "Raising a support floor drops customers. Make sure the PR calls it out and `CHANGELOG.md` (and " +
        "`MIGRATION.md` if needed) says so.",
      // `minSdk` and most library versions are set in the version catalog.
      { files: [...BUILD_SCRIPTS, "gradle/libs.versions.toml"] },
    ),
  },
} satisfies Suite;

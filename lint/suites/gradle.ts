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

// Questions a decision model answers about each changed file on a pull request. Rules here need only
// the changed lines of one file, and need judgment: anything a parser can decide (banned calls or
// imports, formatting, unused code) belongs in Spotless, detekt, Error Prone, or Android Lint. Rules
// that need reading across files belong in the Warden `java-sdk-review` skill.
import type { Config, Model } from "@sentry/decision-model-linter";

import android from "./suites/android.ts";
import gradle from "./suites/gradle.ts";
import instrumentation from "./suites/instrumentation.ts";
import kotlinInterop from "./suites/kotlin-interop.ts";
import publicApi from "./suites/public-api.ts";
import resources from "./suites/resources.ts";
import safety from "./suites/safety.ts";
import tests from "./suites/tests.ts";

const jev = {
  provider: "openrouter",
  name: "typesafe/jev-1.13",
  apiKey: process.env.OPENROUTER_API_KEY,
  maxInputTokens: 32_768,
} satisfies Model;

export default {
  model: jev,
  threshold: 0.7,
  // A file the model could not check is reported, so it never looks like a clean pass. It stays a
  // warning while every rule does: otherwise an outage or a spent key would be the only thing that
  // fails the check. Raise it to `error` with the first rule.
  unchecked: "warn",
  ignores: [
    "**/build/**",
    "**/generated/**",
    // Samples and test helpers ship no SDK code.
    "sentry-samples/**",
    "sentry-android-integration-tests/**",
    "sentry-test-support/**",
    // Build logic is not SDK code; only the gradle suite lints it again.
    "build-logic/**",
    "buildSrc/**",
  ],
  suites: { safety, tests, publicApi, kotlinInterop, android, instrumentation, resources, gradle },
} satisfies Config;

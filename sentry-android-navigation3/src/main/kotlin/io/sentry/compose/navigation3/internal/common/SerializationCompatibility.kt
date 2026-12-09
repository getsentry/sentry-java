package io.sentry.compose.navigation3.internal.common

/**
 * The oldest `kotlinx-serialization-core` version the built-in `BackStackEntryMapper`s support.
 *
 * Must match `kotlinxSerialization-floor` in `gradle/dependency-matrix.versions.toml`.
 */
internal const val MIN_KOTLINX_SERIALIZATION_VERSION = "1.7.3"

/** Advice logged when the app's kotlinx.serialization version may be incompatible. */
internal const val INCOMPATIBLE_KOTLINX_ADVICE =
  "Requires kotlinx.serialization $MIN_KOTLINX_SERIALIZATION_VERSION or later. " +
    "Upgrade kotlinx.serialization or the Sentry SDK. If both are current, report this at " +
    "https://github.com/getsentry/sentry-java/issues/new/choose. Use a custom " +
    "BackStackEntryMapper as a workaround."

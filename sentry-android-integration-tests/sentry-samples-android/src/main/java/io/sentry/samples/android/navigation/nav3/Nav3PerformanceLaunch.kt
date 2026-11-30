package io.sentry.samples.android.navigation.nav3

import android.content.Intent

/**
 * A performance run requested through [Nav3Activity]'s intent extras, so runs can be started with
 * `adb shell am start` instead of through the UI.
 *
 * Each extra takes an enum constant's name, case-insensitively. All are optional; [preset] is
 * applied first, then [mapperMode] and [integrationMode], then [run] starts. For example:
 * ```
 * adb shell am start -n io.sentry.samples.android.debug/io.sentry.samples.android.navigation.nav3.Nav3Activity \
 *   --es nav3_perf_preset capture_100_of_100 --es nav3_perf_mapper_mode serial_name \
 *   --es nav3_perf_run ab_comparison
 * ```
 *
 * The results are logged under the `NavPerformance` tag, between `NAV_PERF_DIAGNOSTICS_START` and
 * `NAV_PERF_DIAGNOSTICS_END`.
 */
internal data class Nav3PerformanceLaunch(
  val preset: Nav3PerformancePreset?,
  val mapperMode: Nav3PerformanceMapperMode?,
  val integrationMode: Nav3PerformanceIntegrationMode?,
  val run: Nav3PerformanceRun?,
)

/** Returns the requested performance run, or null if the intent requests none. */
internal fun Intent.nav3PerformanceLaunch(): Nav3PerformanceLaunch? {
  val launch =
    Nav3PerformanceLaunch(
      preset = enumExtra(EXTRA_PERFORMANCE_PRESET),
      mapperMode = enumExtra(EXTRA_PERFORMANCE_MAPPER_MODE),
      integrationMode = enumExtra(EXTRA_PERFORMANCE_INTEGRATION_MODE),
      run = enumExtra(EXTRA_PERFORMANCE_RUN),
    )
  return if (launch == Nav3PerformanceLaunch(null, null, null, null)) null else launch
}

// Fails on an unknown value, since a script that silently ran a different configuration would
// report misleading numbers.
private inline fun <reified T : Enum<T>> Intent.enumExtra(name: String): T? {
  val value = getStringExtra(name) ?: return null
  return enumValues<T>().firstOrNull { it.name.equals(value, ignoreCase = true) }
    ?: throw IllegalArgumentException(
      "Unknown $name '$value'. Expected one of: " +
        enumValues<T>().joinToString { it.name.lowercase() },
    )
}

private const val EXTRA_PERFORMANCE_PRESET = "nav3_perf_preset"
private const val EXTRA_PERFORMANCE_MAPPER_MODE = "nav3_perf_mapper_mode"
private const val EXTRA_PERFORMANCE_INTEGRATION_MODE = "nav3_perf_integration_mode"
private const val EXTRA_PERFORMANCE_RUN = "nav3_perf_run"

package io.sentry.samples.android.navigation.nav3

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import io.sentry.compose.navigation3.internal.sagp.SentryNavAutoInstrumentation
import io.sentry.samples.android.BuildConfig

/*
 * Lets the sample be built two ways to exercise Nav3 instrumentation, mirroring the SQLite sample's
 * `USE_SAGP` split:
 *
 *   ./gradlew ...:assembleDebug            → manual: the sample installs SentryNavEffect itself.
 *   ./gradlew ...:assembleDebug -PuseSagp  → auto: the Sentry Android Gradle Plugin wires
 *                                            navigation instrumentation, so the sample must not.
 *
 * Read the split through BuildConfig.USE_SAGP, the same flag the SQLite sample uses.
 */

/**
 * Renders the Nav3 back stack through the exact entry point the Sentry Android Gradle Plugin
 * redirects `NavDisplay`'s internal `rememberDecoratedNavEntries` call to, so a SAGP build can
 * exercise the auto-instrumentation shim before a plugin release targets it.
 *
 * [entryDecorators][SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries] matches the
 * default `NavDisplay(backStack = ...)` passes, so per-entry `rememberSaveable` state is scoped the
 * same way a manual build scopes it.
 *
 * TODO: once a Sentry Android Gradle Plugin release redirects the call, delete this and render a
 *   plain `NavDisplay(backStack = ...)`, which the plugin then rewrites.
 */
@Composable
internal fun rememberSagpSimulatedNavEntries(
  backStack: List<Nav3Route>,
  entryProvider: (Nav3Route) -> NavEntry<Nav3Route>,
): List<NavEntry<Nav3Route>> =
  SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
    backStack = backStack,
    entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
    entryProvider = entryProvider,
  )

/** Shows which build this is, so a tester knows where Nav3 instrumentation comes from. */
@Composable
internal fun SagpBuildPill(modifier: Modifier = Modifier) {
  val useSagp = BuildConfig.USE_SAGP
  Surface(
    shape = RoundedCornerShape(percent = 50),
    color =
      if (useSagp) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
      } else {
        MaterialTheme.colorScheme.onBackground.copy(alpha = 0.1f)
      },
    modifier = modifier,
  ) {
    Text(
      text = if (useSagp) "SAGP auto-instrument (shim)" else "Manual SentryNavEffect",
      style = MaterialTheme.typography.labelSmall,
      color =
        if (useSagp) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground,
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
    )
  }
}

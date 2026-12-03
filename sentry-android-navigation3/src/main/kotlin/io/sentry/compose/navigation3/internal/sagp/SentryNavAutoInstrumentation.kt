package io.sentry.compose.navigation3.internal.sagp

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import io.sentry.IScopes
import io.sentry.ScopesAdapter
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.SentryNavEffectInternal
import io.sentry.compose.navigation3.internal.backstack.defaultNavLeaseCoordinator
import io.sentry.compose.navigation3.internal.lifecycle.ContributorKind
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseCoordinator
import org.jetbrains.annotations.ApiStatus

/**
 * Entry point for the Sentry Android Gradle Plugin's (SAGP) Nav3 auto-instrumentation. Not for use
 * by apps; call [SentryNavEffect] instead.
 *
 * SAGP refers to this object, its package, and its `@ApiStatus.Internal` members by their binary
 * names. See this package's README for important binary compatibility rules this file must
 * maintain.
 */
@ApiStatus.Internal
public object SentryNavAutoInstrumentation {

  /**
   * SAGP entry point that lets us wrap the `rememberDecoratedNavEntries(backStack, entryDecorators,
   * entryProvider)` call inside navigation3-ui's `NavDisplay(backStack = ...)` so that it also
   * invokes [SentryNavEffect].
   *
   * Applies [BackStackEntryMapper.SerialName] and default [SentryNavOptions]. Exceptions thrown by
   * the app's `entryProvider` propagate unchanged.
   *
   * **Method signature**
   *
   * Mirrors the original's parameters, including the default value of [entryDecorators], so that
   * both compile to `(List, List, Function1, Composer, int, int) -> List`. The default produces the
   * trailing `$default` parameter; without it, redirected calls would fail with
   * `NoSuchMethodError`.
   */
  @ApiStatus.Internal
  @JvmStatic
  @Composable
  public fun <T : Any> rememberSentryDecoratedNavEntries(
    backStack: List<T>,
    entryDecorators: List<@JvmSuppressWildcards NavEntryDecorator<T>> = listOf(),
    entryProvider: (key: T) -> NavEntry<T>,
  ): List<NavEntry<T>> =
    rememberSentryDecoratedNavEntries(
      backStack = backStack,
      entryDecorators = entryDecorators,
      entryProvider = entryProvider,
      scopes = ScopesAdapter.getInstance(),
      coordinator = defaultNavLeaseCoordinator,
    )

  @VisibleForTesting
  @Composable
  internal fun <T : Any> rememberSentryDecoratedNavEntries(
    backStack: List<T>,
    entryDecorators: List<NavEntryDecorator<T>>,
    entryProvider: (key: T) -> NavEntry<T>,
    scopes: IScopes,
    coordinator: NavLeaseCoordinator,
  ): List<NavEntry<T>> {
    // Start observing before building the entries, as instructed by SentryNavEffect.
    // Ensures spans emitted by the initial destination are captured in its nav transaction.
    SentryNavEffectInternal(
      backStack = backStack,
      backStackEntryMapper = autoBackStackEntryMapper(),
      options = autoNavOptions,
      scopes = scopes,
      coordinator = coordinator,
      kind = ContributorKind.AUTO,
    )
    return rememberDecoratedNavEntries(backStack, entryDecorators, entryProvider)
  }
}

/**
 * Chooses how auto-instrumented back stack entries are named. The only place that decides what
 * auto-instrumented apps record, so it can later follow a runtime option (e.g., a Data Collection
 * setting) without changing the plugin's bytecode.
 */
private fun autoBackStackEntryMapper(): BackStackEntryMapper<Any> = BackStackEntryMapper.SerialName

/** A single instance, so recompositions don't recreate the effect's observer. */
private val autoNavOptions: SentryNavOptions = SentryNavOptions()

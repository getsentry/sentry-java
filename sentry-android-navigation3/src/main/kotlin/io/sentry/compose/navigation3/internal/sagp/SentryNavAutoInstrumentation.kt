package io.sentry.compose.navigation3.internal.sagp

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import io.sentry.IScopes
import io.sentry.ScopesAdapter
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavEffect
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackInput
import io.sentry.compose.navigation3.internal.backstack.BackStackInputEffect
import io.sentry.compose.navigation3.internal.backstack.BackStackInputRouter
import io.sentry.compose.navigation3.internal.backstack.defaultBackStackInputRouter
import org.jetbrains.annotations.ApiStatus

/**
 * Entry point for the Nav3 auto-instrumentation of the Sentry Android Gradle Plugin (SAGP). Not for
 * use by apps, which should call [SentryNavEffect] instead.
 *
 * SAGP refers to this object and its public methods by their binary names, so they must not be
 * renamed, moved, or given another signature. This package's README states the rules in full.
 */
@ApiStatus.Internal
public object SentryNavAutoInstrumentation {

  /**
   * Observes [backStack] on behalf of the `NavDisplay` that displays it, and returns what
   * navigation3-runtime's `rememberDecoratedNavEntries` returns for the same arguments.
   *
   * SAGP redirects the `rememberDecoratedNavEntries` call inside navigation3-ui's
   * `NavDisplay(backStack = ...)` to this method.
   *
   * Exceptions thrown by the host app's [entryProvider] propagate unchanged.
   *
   * **Method signature**
   *
   * The parameters must mirror those of `rememberDecoratedNavEntries(backStack, entryDecorators,
   * entryProvider)`, including the default value of [entryDecorators]. The default value is what
   * makes Compose add the trailing `$default` parameter, so that both methods compile to `(List,
   * List, Function1, Composer, int, int) -> List`. Otherwise, redirected calls would fail with a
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
      router = defaultBackStackInputRouter,
    )

  @VisibleForTesting
  @Composable
  internal fun <T : Any> rememberSentryDecoratedNavEntries(
    backStack: List<T>,
    entryDecorators: List<NavEntryDecorator<T>>,
    entryProvider: (key: T) -> NavEntry<T>,
    scopes: IScopes,
    router: BackStackInputRouter,
  ): List<NavEntry<T>> {
    // Must come before the entries are built, so that the spans of the initial destination are
    // captured in its nav transaction. SentryNavEffect's KDoc asks the same of manual callers.
    if (!LocalIsInInstrumentedNavDisplay.current) {
      AutoNavEffect(backStack, scopes, router)
    }

    val nestingDecorator = remember {
      NavEntryDecorator<T> { entry ->
        CompositionLocalProvider(LocalIsInInstrumentedNavDisplay provides true) { entry.Content() }
      }
    }
    // The key must be a copy, because an observable list mutates in place and would always equal
    // itself. The nesting decorator comes first, which makes it the outermost one, so that it also
    // applies to a NavDisplay shown by one of the host app's decorators.
    val decorators =
      remember(entryDecorators.toList(), nestingDecorator) {
        listOf(nestingDecorator) + entryDecorators
      }

    return rememberDecoratedNavEntries(backStack, decorators, entryProvider)
  }
}

/**
 * The auto-instrumented counterpart of [SentryNavEffect].
 *
 * **Owner**
 *
 * The effect belongs to the Activity or Fragment that hosts the composition, which it finds through
 * the View tree. It must not use `LocalLifecycleOwner` as [SentryNavEffect] does. The app decides
 * where to call a `SentryNavEffect`, but auto-instrumentation adds this effect wherever there's a
 * `NavDisplay`, e.g., in a Navigation 2 destination. There, `LocalLifecycleOwner` belongs to the
 * destination, and pauses whenever navigation animates or an overlay is shown.
 *
 * If the View tree has no `LifecycleOwner`, the effect records nothing.
 */
@Composable
private fun <T : Any> AutoNavEffect(
  backStack: List<T>,
  scopes: IScopes,
  router: BackStackInputRouter,
) {
  val lifecycleOwner = LocalView.current.findViewTreeLifecycleOwner()
  if (lifecycleOwner == null) {
    DisposableEffect(scopes) {
      scopes.options.logger.log(
        SentryLevel.DEBUG,
        "Nav3 auto-instrumentation skipped a NavDisplay whose View tree has no LifecycleOwner. " +
          "Call SentryNavEffect to record it.",
      )
      onDispose {}
    }
    return
  }

  BackStackInputEffect(
    backStack = backStack,
    backStackEntryMapper = autoBackStackEntryMapper,
    options = autoNavOptions,
    scopes = scopes,
    router = router,
    lifecycleOwner = lifecycleOwner,
  ) { owner, _ ->
    BackStackInput.Auto(scopes, owner)
  }
}

/**
 * Whether the caller is in an entry of an auto-instrumented `NavDisplay`.
 *
 * A `NavDisplay` nested in another one's entry must not get an [AutoNavEffect] of its own, because
 * the outermost `NavDisplay` is the one to record. The value depends only on the `NavDisplay`'s
 * place in the composition, and so doesn't change with the order in which Compose composes or
 * disposes the two.
 *
 * Also `true` in a `Dialog` or `Popup` shown from an entry.
 */
private val LocalIsInInstrumentedNavDisplay = staticCompositionLocalOf { false }

/**
 * The mapper used for auto-instrumented back stacks.
 *
 * Changing it changes the nav data that every auto-instrumented app sends, without those apps
 * opting in. In particular, it must not be a mapper that records arguments, such as
 * [BackStackEntryMapper.SerialNameAndProperties], because arguments may contain sensitive data.
 */
private val autoBackStackEntryMapper: BackStackEntryMapper<Any> = BackStackEntryMapper.SerialName

private val autoNavOptions: SentryNavOptions = SentryNavOptions()

package io.sentry.compose.navigation3.internal

import androidx.compose.runtime.Composable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.IScopes
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import io.sentry.SentryTracer
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline
import io.sentry.compose.navigation3.internal.sagp.SentryNavAutoInstrumentation
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Composes manual and auto nav effects that share SDK state, and holds what they record. */
internal class NavRecording {

  private val options =
    SentryOptions().apply {
      dsn = "http://key@localhost/proj"
      setTracesSampleRate(1.0)
      isEnableScreenTracking = true
      idleTimeout = null
      deadlineTimeout = 0
    }

  val scope = Scope(options)
  private val scopes = mock<IScopes>()
  private val registry = NavEffectRegistry(NavStatePipeline())

  val breadcrumbs = mutableListOf<Breadcrumb>()
  val transactions = mutableListOf<SentryTracer>()

  /** The screens for which a breadcrumb was recorded. */
  val recordedScreens: List<Any?>
    get() = breadcrumbs.map { it.data["to"] }

  init {
    whenever(scopes.options).thenReturn(options)
    whenever(scopes.getSpan()).thenAnswer { scope.span }
    doAnswer {
        (it.arguments[0] as ScopeCallback).run(scope)
        null
      }
      .whenever(scopes)
      .configureScope(any())
    doAnswer {
        val transactionContext = it.arguments[0] as TransactionContext
        val transactionOptions = it.arguments[1] as TransactionOptions
        SentryTracer(transactionContext, scopes, transactionOptions).also(transactions::add)
      }
      .whenever(scopes)
      .startTransaction(any<TransactionContext>(), any<TransactionOptions>())
    doAnswer {
        breadcrumbs += it.arguments[0] as Breadcrumb
        null
      }
      .whenever(scopes)
      .addBreadcrumb(any<Breadcrumb>(), any<Hint>())
  }

  /** The `SentryNavEffect` that a host app calls. */
  @Composable
  fun ManualNavEffect(
    backStack: List<Any>,
    mapper: BackStackEntryMapper<Any> = BackStackEntryMapper.SerialName,
    options: SentryNavOptions = SentryNavOptions(),
  ) {
    TestNavEffect(backStack, mapper, options, scopes, registry)
  }

  /** What an auto-instrumented `NavDisplay` calls in place of `rememberDecoratedNavEntries`. */
  @Composable
  fun rememberAutoNavEntries(
    backStack: List<Any>,
    entryDecorators: List<NavEntryDecorator<Any>> = emptyList(),
    entryProvider: (Any) -> NavEntry<Any> = { key -> NavEntry(key) {} },
  ): List<NavEntry<Any>> =
    SentryNavAutoInstrumentation.rememberSentryDecoratedNavEntries(
      backStack = backStack,
      entryDecorators = entryDecorators,
      entryProvider = entryProvider,
      scopes = scopes,
      registry = registry,
    )

  /**
   * A real `NavDisplay`, instrumented as the Sentry Android Gradle Plugin would. The plugin doesn't
   * rewrite unit tests, so `NavDisplay(backStack = ...)` isn't instrumented here.
   */
  @Composable
  fun InstrumentedNavDisplay(
    backStack: List<Any>,
    entryDecorators: List<NavEntryDecorator<Any>> = emptyList(),
    content: @Composable (Any) -> Unit = {},
  ) {
    NavDisplay(
      entries =
        rememberAutoNavEntries(backStack, entryDecorators) { key ->
          NavEntry(key) { content(it) }
        },
      onBack = {},
    )
  }
}

/** Composes [content] in a subcomposition, i.e., during layout, as a `Scaffold` does. */
@Composable
internal fun Subcomposed(content: @Composable () -> Unit) {
  SubcomposeLayout { constraints ->
    val placeables = subcompose(Unit, content).map { it.measure(constraints) }
    layout(constraints.minWidth, constraints.minHeight) { placeables.forEach { it.place(0, 0) } }
  }
}

package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.IScopes
import io.sentry.ITransaction
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import io.sentry.SpanStatus
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Covers what [NavScopes] does with its nav effect's registration. [NavStatePipelineTest] covers
 * the registration itself, e.g., when the nav state written via `configureScope()` is published.
 */
class NavScopesTest {

  @Test
  fun `the first back stack update publishes the nav state written since NavScopes was created`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes
    navScopes.configureScope { it.screen = "Home" }
    check(fixture.scope.screen == null)

    navScopes.onBackStackUpdate()

    assertThat(fixture.scope.screen).isEqualTo("Home")
  }

  @Test
  fun `addBreadcrumb() - records a breadcrumb immediately while the nav effect isn't published`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes
    val breadcrumb = Breadcrumb()
    val hint = Hint()

    // The nav effect isn't published before its first back stack update.
    navScopes.addBreadcrumb(breadcrumb, hint)

    verify(fixture.scopes).addBreadcrumb(breadcrumb, hint)
  }

  @Test
  fun `dispose() - unpublishes the nav state and finishes the nav transaction`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes
    navScopes.onBackStackUpdate()
    navScopes.configureScope {
      it.screen = "Home"
      it.startNavTransaction(NavTransactionRequest("/Home", newOptions = ::TransactionOptions))
    }
    val navTransaction = fixture.startedTransactions.single()

    navScopes.dispose()

    assertThat(fixture.scope.screen).isNull()
    verify(navTransaction).finish(SpanStatus.OK)
    assertThat(fixture.scope.transaction).isNull()
  }

  private class Fixture private constructor() {
    val scope = Scope(SentryOptions())
    val startedTransactions = mutableListOf<ITransaction>()

    val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.options).thenReturn(scope.options)
        doAnswer {
            (it.arguments[0] as ScopeCallback).run(scope)
            null
          }
          .whenever(scopes)
          .configureScope(any())
        whenever(scopes.startTransaction(any<TransactionContext>(), any<TransactionOptions>()))
          .thenAnswer { mock<ITransaction>().also(startedTransactions::add) }
      }

    /** Kept here because `LifecycleRegistry` holds its owner weakly. */
    private val lifecycleOwner =
      object : LifecycleOwner {
        override val lifecycle: LifecycleRegistry =
          LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
      }

    /** The [NavScopes] of a nav effect with a resumed owner. */
    val navScopes =
      NavScopes(
        scopes,
        NavStatePipeline(),
        NavEffectOwner(lifecycleOwner, hostActivity = null).toPlacement(),
      )

    companion object {
      fun create(): Fixture = Fixture()
    }
  }
}

package io.sentry.compose.navigation3.internal.lifecycle

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.Breadcrumb
import io.sentry.Hint
import io.sentry.ILogger
import io.sentry.IScopes
import io.sentry.ITransaction
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.ScopeObserverAdapter
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.SpanStatus
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.protocol.Contexts
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NavScopesTest {

  @Test
  fun `attach() - lets the first back stack update publish the nav state`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())

    navScopes.onBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isTrue()
  }

  @Test
  fun `attach() - does nothing for the lifecycle that's already attached`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val lifecycleOwner = fixture.lifecycleOwner()
    navScopes.attach(NavEffectOwner(lifecycleOwner, hostActivity = null).toPlacement())

    navScopes.attach(NavEffectOwner(lifecycleOwner, hostActivity = null).toPlacement())

    assertThat(lifecycleOwner.lifecycle.observerCount).isEqualTo(1)
    verify(fixture.logger, never()).log(eq(SentryLevel.WARNING), any<String>())
  }

  @Test
  fun `attach() - ignores a second, different lifecycle`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val first = fixture.lifecycleOwner()
    val second = fixture.lifecycleOwner()
    navScopes.attach(NavEffectOwner(first, hostActivity = null).toPlacement())

    navScopes.attach(NavEffectOwner(second, hostActivity = null).toPlacement())

    assertThat(first.lifecycle.observerCount).isEqualTo(1)
    assertThat(second.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `attach() - logs a warning for a second, different lifecycle`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())

    navScopes.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())

    verify(fixture.logger).log(eq(SentryLevel.WARNING), any<String>())
  }

  @Test
  fun `attach() - ignores a destroyed lifecycle`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val lifecycleOwner = fixture.lifecycleOwner(Lifecycle.State.DESTROYED)

    navScopes.attach(NavEffectOwner(lifecycleOwner, hostActivity = null).toPlacement())
    navScopes.onBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isFalse()
  }

  @Test
  fun `attach() - accepts a lifecycle after ignoring a destroyed one`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.DESTROYED), hostActivity = null)
        .toPlacement(),
    )

    navScopes.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())
    navScopes.onBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isTrue()
  }

  @Test
  fun `attach() - accepts a new lifecycle after the attached one is destroyed`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val first = fixture.lifecycleOwner(Lifecycle.State.RESUMED)
    navScopes.attach(NavEffectOwner(first, hostActivity = null).toPlacement())
    navScopes.onBackStackUpdate()
    first.lifecycle.currentState = Lifecycle.State.DESTROYED
    val second = fixture.lifecycleOwner(Lifecycle.State.RESUMED)

    navScopes.attach(NavEffectOwner(second, hostActivity = null).toPlacement())
    navScopes.onBackStackUpdate()

    assertThat(second.lifecycle.observerCount).isEqualTo(1)
    assertThat(fixture.isPublished(navScopes)).isTrue()
  }

  @Test
  fun `onBackStackUpdate() - doesn't publish the nav state before attach()`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()

    navScopes.onBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isFalse()
  }

  @Test
  fun `configureScope() - publishes a screen written through the nav scope while published`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null)
        .toPlacement(),
    )
    navScopes.onBackStackUpdate()

    navScopes.configureScope { it.screen = "Profile" }

    assertThat(fixture.scope.screen).isEqualTo("Profile")
  }

  @Test
  fun `configureScope() - stages a screen written through the nav scope while unpublished`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null)
        .toPlacement(),
    )
    fixture.scope.screen = "Host"

    navScopes.configureScope { it.screen = "Profile" }

    var stagedScreen: String? = null
    navScopes.configureScope { stagedScreen = it.screen }
    assertThat(stagedScreen).isEqualTo("Profile")
    assertThat(fixture.scope.screen).isEqualTo("Host")
  }

  @Test
  fun `addBreadcrumb() - records breadcrumbs immediately while unpublished`() {
    val fixture = Fixture.create()
    val published = fixture.navScopes()
    published.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())
    published.onBackStackUpdate()
    val other = fixture.navScopes()
    other.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())
    check(!fixture.isPublished(other))
    val breadcrumb = Breadcrumb()
    val hint = Hint()

    other.addBreadcrumb(breadcrumb, hint)

    verify(fixture.scopes).addBreadcrumb(breadcrumb, hint)
  }

  @Test
  fun `dispose() - unpublishes the nav state and finishes the nav transaction`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null)
        .toPlacement(),
    )
    navScopes.onBackStackUpdate()
    navScopes.configureScope { it.screen = "Home" }
    navScopes.startNavTransaction("/Home")
    val started = fixture.startedTransaction("/Home")

    navScopes.dispose()

    assertThat(fixture.scope.screen).isNull()
    verify(started).finish(SpanStatus.OK)
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `dispose() - finishes an unpublished nav effect's nav transaction and keeps the published one's bound`() {
    val fixture = Fixture.create()
    val covered = fixture.coveredNavScopes(startedRoute = "/Home")
    fixture.incoming.startNavTransaction("/Incoming")
    val coveredTransaction = fixture.startedTransaction("/Home")
    val incomingTransaction = fixture.startedTransaction("/Incoming")

    covered.dispose()

    verify(coveredTransaction).finish(SpanStatus.OK)
    assertThat(fixture.scope.transaction).isSameInstanceAs(incomingTransaction)
  }

  @Test
  fun `dispose() - discards a nav transaction deferred while attached`() {
    val fixture = Fixture.create()
    val covered = fixture.coveredNavScopes()
    covered.startNavTransaction("/Result")

    covered.dispose()

    // Publishing the nav state again would start a nav transaction that's still deferred.
    covered.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null)
        .toPlacement(),
    )
    covered.onBackStackUpdate()
    assertThat(fixture.isPublished(covered)).isTrue()
    assertThat(fixture.startedTransactions).isEmpty()
  }

  @Test
  fun `dispose() - discards a nav transaction deferred before attach()`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.startNavTransaction("/Home")

    navScopes.dispose()

    navScopes.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null)
        .toPlacement(),
    )
    navScopes.onBackStackUpdate()
    assertThat(fixture.isPublished(navScopes)).isTrue()
    assertThat(fixture.startedTransactions).isEmpty()
  }

  @Test
  fun `dispose() - starts no nav transaction that's requested afterwards`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavEffectOwner(fixture.lifecycleOwner(), hostActivity = null).toPlacement())
    navScopes.onBackStackUpdate()

    navScopes.dispose()

    navScopes.startNavTransaction("/Home")
    assertThat(fixture.startedTransactions).isEmpty()
  }

  @Test
  fun `dispose() - doesn't finish the nav transaction without a scope`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(
      NavEffectOwner(fixture.lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null)
        .toPlacement(),
    )
    navScopes.onBackStackUpdate()
    navScopes.startNavTransaction("/Home")
    val started = fixture.startedTransaction("/Home")
    fixture.isEnabled = false

    navScopes.dispose()

    verify(started, never()).finish(any())
  }

  @Test
  fun `dispose() - finishes the nav transaction when publishing the next nav effect throws`() {
    val fixture = Fixture.create()
    val covered = fixture.coveredNavScopes()
    covered.configureScope { it.screen = "/Result" }
    fixture.incoming.startNavTransaction("/Incoming")
    val incomingTransaction = fixture.startedTransaction("/Incoming")
    val failure = IllegalStateException("observer failure")
    fixture.scope.options.addScopeObserver(
      object : ScopeObserverAdapter() {
        override fun setContexts(contexts: Contexts) {
          throw failure
        }
      },
    )

    fixture.incoming.dispose()

    assertThat(fixture.scopeFailures).containsExactly(failure)
    verify(incomingTransaction).finish(SpanStatus.OK)
  }

  /** Starts a nav transaction for [name] through the [INavScope] handed out by [NavScopes]. */
  private fun NavScopes.startNavTransaction(name: String) {
    configureScope { it.startNavTransaction(navTransactionRequest(name)) }
  }

  private class TestLifecycleOwner(initialState: Lifecycle.State = Lifecycle.State.CREATED) :
    LifecycleOwner {
    override val lifecycle: LifecycleRegistry =
      LifecycleRegistry.createUnsafe(this).apply {
        // A lifecycle must be created before it can be destroyed.
        currentState = Lifecycle.State.CREATED
        currentState = initialState
      }
  }

  private class Fixture private constructor() {
    var isEnabled = true
    val scope = Scope(SentryOptions())
    val logger = mock<ILogger>()
    val pipeline = NavStatePipeline()

    /**
     * The exceptions that `configureScope` callbacks threw, in order. `Scopes` logs these
     * exceptions instead of rethrowing them.
     */
    val scopeFailures = mutableListOf<Throwable>()

    /** Runs `configureScope` callbacks and catches what they throw, as `Scopes` does. */
    val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.options)
          .thenReturn(
            SentryOptions().apply {
              setLogger(this@Fixture.logger)
              isDebug = true
            },
          )
        doAnswer {
            if (isEnabled) {
              try {
                (it.arguments[0] as ScopeCallback).run(scope)
              } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
                scopeFailures += t
              }
            }
            null
          }
          .whenever(scopes)
          .configureScope(any())
        whenever(scopes.startTransaction(any<TransactionContext>(), any<TransactionOptions>()))
          .thenAnswer {
            val name = (it.arguments[0] as TransactionContext).name
            mock<ITransaction>()
              .also { transaction -> whenever(transaction.name).thenReturn(name) }
              .also(startedTransactions::add)
          }
      }

    val startedTransactions = mutableListOf<ITransaction>()

    /**
     * The resumed, published instance that covers the [NavScopes] returned by [coveredNavScopes].
     */
    lateinit var incoming: NavScopes

    /**
     * `LifecycleRegistry` holds its owner weakly and throws once it's collected, so the fixture
     * keeps the owners created by [lifecycleOwner] alive for the test.
     */
    private val lifecycleOwners = mutableListOf<LifecycleOwner>()

    fun navScopes(): NavScopes = NavScopes(scopes, pipeline)

    fun lifecycleOwner(state: Lifecycle.State = Lifecycle.State.CREATED): TestLifecycleOwner =
      TestLifecycleOwner(state).also(lifecycleOwners::add)

    fun startedTransaction(name: String): ITransaction = startedTransactions.single {
      it.name == name
    }

    /**
     * Returns a resumed [NavScopes] that applied its first back stack update, started a nav
     * transaction for [startedRoute] if given, and was then unpublished in favor of the resumed
     * [incoming] one. It's published again when [incoming] is disposed.
     */
    fun coveredNavScopes(startedRoute: String? = null): NavScopes {
      val covered = navScopes()
      covered.attach(
        NavEffectOwner(lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null).toPlacement(),
      )
      covered.onBackStackUpdate()
      if (startedRoute != null) {
        covered.configureScope { it.startNavTransaction(navTransactionRequest(startedRoute)) }
      }
      incoming = navScopes()
      incoming.attach(
        NavEffectOwner(lifecycleOwner(Lifecycle.State.RESUMED), hostActivity = null).toPlacement(),
      )
      incoming.onBackStackUpdate()
      check(!isPublished(covered))
      return covered
    }

    private var publicationProbeCount = 0

    /**
     * Whether [navScopes] is published, observed through whether a screen name it sets reaches the
     * real [scope]. Overwrites the scope's screen.
     */
    fun isPublished(navScopes: NavScopes): Boolean {
      val probe = "publication probe ${++publicationProbeCount}"
      navScopes.configureScope { it.screen = probe }
      return scope.screen == probe
    }

    companion object {
      fun create(): Fixture = Fixture()
    }
  }
}

private fun navTransactionRequest(name: String): NavTransactionRequest =
  NavTransactionRequest(
    name = name,
    newOptions = ::TransactionOptions,
  )

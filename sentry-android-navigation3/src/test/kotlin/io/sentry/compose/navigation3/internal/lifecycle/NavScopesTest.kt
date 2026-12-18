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
import io.sentry.ScopeObserverAdapter
import io.sentry.SentryOptions
import io.sentry.SpanStatus
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.protocol.Contexts
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NavScopesTest {

  @Test
  fun `attach() - lets the first back stack update publish it`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavRootInfo(fixture.lifecycle(), activity = null))

    navScopes.applyFirstBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isTrue()
  }

  @Test
  fun `attach() - does nothing for the lifecycle that's already attached`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val lifecycle = fixture.lifecycle()
    navScopes.attach(NavRootInfo(lifecycle, activity = null))

    navScopes.attach(NavRootInfo(lifecycle, activity = null))

    assertThat(lifecycle.observerCount).isEqualTo(1)
  }

  @Test
  fun `attach() - ignores a second, different lifecycle`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val first = TestLifecycleOwner()
    val second = TestLifecycleOwner()
    navScopes.attach(NavRootInfo(first.lifecycle, activity = null))

    navScopes.attach(NavRootInfo(second.lifecycle, activity = null))

    assertThat(first.lifecycle.observerCount).isEqualTo(1)
    assertThat(second.lifecycle.observerCount).isEqualTo(0)
  }

  @Test
  fun `attach() - ignores a destroyed lifecycle`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val lifecycle = fixture.lifecycle(Lifecycle.State.DESTROYED)

    navScopes.attach(NavRootInfo(lifecycle, activity = null))
    navScopes.applyFirstBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isFalse()
  }

  @Test
  fun `attach() - accepts a new lifecycle after the attached one is destroyed`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    val first = fixture.lifecycle(Lifecycle.State.RESUMED)
    navScopes.attach(NavRootInfo(first, activity = null))
    navScopes.applyFirstBackStackUpdate()
    first.currentState = Lifecycle.State.DESTROYED
    val second = fixture.lifecycle(Lifecycle.State.RESUMED)

    navScopes.attach(NavRootInfo(second, activity = null))
    navScopes.applyFirstBackStackUpdate()

    assertThat(second.observerCount).isEqualTo(1)
    assertThat(fixture.isPublished(navScopes)).isTrue()
  }

  @Test
  fun `onBackStackUpdate() - doesn't publish it before attach`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()

    navScopes.applyFirstBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isFalse()
  }

  @Test
  fun `configureScope() - publishes a screen written through the nav scope while published`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavRootInfo(fixture.lifecycle(Lifecycle.State.RESUMED), activity = null))
    navScopes.applyFirstBackStackUpdate()

    navScopes.configureScope { it.screen = "Profile" }

    assertThat(fixture.scope.screen).isEqualTo("Profile")
  }

  @Test
  fun `configureScope() - stages a screen written through the nav scope while unpublished`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavRootInfo(fixture.lifecycle(Lifecycle.State.RESUMED), activity = null))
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
    published.attach(NavRootInfo(TestLifecycleOwner().lifecycle, activity = null))
    published.applyFirstBackStackUpdate()
    val other = fixture.navScopes()
    other.attach(NavRootInfo(TestLifecycleOwner().lifecycle, activity = null))
    val breadcrumb = Breadcrumb()
    val hint = Hint()

    other.addBreadcrumb(breadcrumb, hint)

    assertThat(fixture.isPublished(other)).isFalse()
    verify(fixture.scopes).addBreadcrumb(breadcrumb, hint)
  }

  @Test
  fun `dispose() - finishes an unpublished owner's nav transaction and keeps the published one's bound`() {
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
  fun `dispose() - finishes the nav transaction when publishing the next nav root throws`() {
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

  @Test
  fun `dispose() - doesn't finish the nav transaction without a scope`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavRootInfo(fixture.lifecycle(Lifecycle.State.RESUMED), activity = null))
    navScopes.applyFirstBackStackUpdate()
    navScopes.startNavTransaction("/Home")
    val started = fixture.startedTransaction("/Home")
    fixture.isEnabled = false

    navScopes.dispose()

    verify(started, never()).finish(any())
  }

  @Test
  fun `dispose() - forgets a nav transaction staged while never attached`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.startNavTransaction("/Home")

    navScopes.dispose()
    navScopes.attach(NavRootInfo(fixture.lifecycle(Lifecycle.State.RESUMED), activity = null))
    navScopes.applyFirstBackStackUpdate()

    assertThat(fixture.isPublished(navScopes)).isTrue()
    assertThat(fixture.startedTransactions).isEmpty()
  }

  @Test
  fun `startNavTransaction() - starts no nav transaction after dispose`() {
    val fixture = Fixture.create()
    val navScopes = fixture.navScopes()
    navScopes.attach(NavRootInfo(fixture.lifecycle(), activity = null))
    navScopes.applyFirstBackStackUpdate()
    navScopes.dispose()

    navScopes.startNavTransaction("/Home")

    assertThat(fixture.startedTransactions).isEmpty()
  }

  @Test
  fun `a preloaded owner's deferred transaction starts when the owner resumes`() {
    val fixture = Fixture.create()
    val current = fixture.navScopes()
    current.attach(NavRootInfo(fixture.lifecycle(Lifecycle.State.RESUMED), activity = null))
    current.applyFirstBackStackUpdate()
    val preloaded = fixture.navScopes()
    val preloadedLifecycle = fixture.lifecycle(Lifecycle.State.STARTED)
    preloaded.attach(NavRootInfo(preloadedLifecycle, activity = null))
    preloaded.applyFirstBackStackUpdate()
    preloaded.startNavTransaction("/PageB")
    check(!fixture.isPublished(preloaded))

    preloadedLifecycle.currentState = Lifecycle.State.RESUMED

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/PageB"))
  }

  @Test
  fun `a started deferred transaction is finished on dispose`() {
    val fixture = Fixture.create()
    val covered = fixture.coveredNavScopes()
    covered.startNavTransaction("/Result")
    fixture.incoming.dispose()
    val started = fixture.startedTransaction("/Result")

    covered.dispose()

    verify(started).finish(any())
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `a deferred transaction does not start after dispose`() {
    val fixture = Fixture.create()
    val covered = fixture.coveredNavScopes()
    covered.startNavTransaction("/Result")

    covered.dispose()
    fixture.incoming.dispose()

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isNull()
  }

  /** Starts a nav transaction for [name] through the [INavScope] handed out by [NavScopes]. */
  private fun NavScopes.startNavTransaction(name: String) {
    configureScope { it.startNavTransaction(navTransactionRequest(name)) }
  }

  private fun NavScopes.applyFirstBackStackUpdate() {
    onBackStackUpdate()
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
    val eventSource = NavEventSource()

    /**
     * The exceptions that `configureScope` callbacks threw, in order. `Scopes` logs these
     * exceptions instead of rethrowing them.
     */
    val scopeFailures = mutableListOf<Throwable>()

    /** Runs `configureScope` callbacks and catches what they throw, as `Scopes` does. */
    val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.options).thenReturn(SentryOptions())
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
     * keeps the owners created by [lifecycle] alive for the test.
     */
    private val lifecycleOwners = mutableListOf<LifecycleOwner>()

    fun navScopes(): NavScopes = NavScopes(scopes, eventSource)

    fun lifecycle(state: Lifecycle.State = Lifecycle.State.CREATED): LifecycleRegistry =
      TestLifecycleOwner(state).also(lifecycleOwners::add).lifecycle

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
      covered.attach(NavRootInfo(lifecycle(Lifecycle.State.RESUMED), activity = null))
      covered.onBackStackUpdate()
      if (startedRoute != null) {
        covered.configureScope { it.startNavTransaction(navTransactionRequest(startedRoute)) }
      }
      incoming = navScopes()
      incoming.attach(NavRootInfo(lifecycle(Lifecycle.State.RESUMED), activity = null))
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

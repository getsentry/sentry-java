package io.sentry.compose.navigation3.internal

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
import io.sentry.SentryTracer
import io.sentry.SpanContext
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.backstack.BackStackSnapshot
import io.sentry.compose.navigation3.internal.backstack.ForwardingBackStackEntryMapper
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectRegistration
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline
import io.sentry.compose.navigation3.internal.lifecycle.toPlacement
import io.sentry.protocol.TransactionNameSource
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class CoordinatedBackStackObserverTest {

  @Test
  fun `onBackStackChanged() - reports the back stack update to the nav state pipeline before applying it`() {
    val realPipeline = NavStatePipeline()
    val pipeline = mock<NavStatePipeline>()
    val fixture = Fixture(pipeline)
    val breadcrumbCountsWhenReported = mutableListOf<Int>()
    whenever(pipeline.register(any(), any())).thenAnswer {
      val registration = realPipeline.register(it.getArgument(0), it.getArgument(1))
      object : NavEffectRegistration by registration {
        override fun onBackStackUpdate() {
          breadcrumbCountsWhenReported += fixture.breadcrumbs.size
          registration.onBackStackUpdate()
        }
      }
    }
    val observer = fixture.getSut()

    observer.onBackStackChanged(listOf("Home"))

    // Applying a back stack update records its breadcrumb, whether or not the nav effect is
    // published.
    assertThat(breadcrumbCountsWhenReported).containsExactly(0)
    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
  }

  @Test
  fun `a resumed nav effect doesn't rebind a nav transaction it retired by navigating while unpublished`() {
    val fixture = Fixture()
    val homeLifecycle = fixture.resumedLifecycle()
    val homeObserver = fixture.getSut(homeLifecycle)
    val pickerObserver = fixture.getSut()
    homeObserver.onBackStackChanged(listOf("Home"))
    val homeTransaction = fixture.startedTransaction("/Home")
    // A pending child span keeps the nav transaction, which waits for its children, unfinished.
    homeTransaction.startChild("http.client")
    homeLifecycle.currentState = Lifecycle.State.STARTED
    pickerObserver.onBackStackChanged(listOf("Picker"))
    homeObserver.onBackStackChanged(listOf("Home", "Result"))
    check(!homeTransaction.isFinished)

    homeLifecycle.currentState = Lifecycle.State.RESUMED

    assertThat(fixture.scope.screen).isEqualTo("/Result")
    // "/Result" was reached while unpublished, so its nav transaction starts when the nav effect
    // is published again, rather than the one retired by navigating to it being rebound.
    assertThat(fixture.scope.transaction).isNotSameInstanceAs(homeTransaction)
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `a page swiped to starts its nav transaction when it resumes`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle, arguments = { mapOf("page" to it) })
    pageA.onBackStackChanged(listOf("PageA"))
    // Page B is preloaded while page A is resumed, so it isn't published.
    pageB.onBackStackChanged(listOf("PageB"))
    check(fixture.startedTransactions.map { it.name } == listOf("/PageA"))

    // The swipe settles: ViewPager2 resumes page B and pauses page A.
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    val pageBTransaction = fixture.startedTransaction("/PageB")
    assertThat(fixture.scope.transaction).isSameInstanceAs(pageBTransaction)
    assertThat(pageBTransaction.getData("arguments")).isEqualTo(mapOf("page" to "PageB"))
    assertThat(pageBTransaction.contexts.app?.viewNames).containsExactly("/PageB")
    assertThat(pageBTransaction.contexts[NAVIGATION_CONTEXT_KEY])
      .isEqualTo(
        mapOf(
          "back_stack" to
            listOf(mapOf("entry" to "/PageB", "entry_arguments" to mapOf("page" to "PageB"))),
        ),
      )
    assertThat(fixture.scope.screen).isEqualTo("/PageB")
  }

  @Test
  fun `a page swiped to starts its nav transaction when the previous page pauses before it resumes`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))

    pageALifecycle.currentState = Lifecycle.State.STARTED
    pageBLifecycle.currentState = Lifecycle.State.RESUMED

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/PageB"))
    assertThat(fixture.scope.screen).isEqualTo("/PageB")
  }

  @Test
  fun `a page swiped to records no breadcrumb beyond its first back stack update when it resumes`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))

    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/PageA", "/PageB")
      .inOrder()
  }

  @Test
  fun `a page preloaded during a host transaction starts its nav transaction when swiped to after it finishes`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    // E.g., the Activity's ui.load transaction, still running while the pager's pages load.
    val hostTransaction = hostTransaction()
    fixture.scope.transaction = hostTransaction
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))
    whenever(hostTransaction.isFinished).thenReturn(true)

    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.startedTransactions.map { it.name }).containsExactly("/PageB")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/PageB"))
  }

  @Test
  fun `pages whose nav transactions a host transaction blocked start them when swiped to after it finishes`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    val hostTransaction = hostTransaction()
    fixture.scope.transaction = hostTransaction
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED
    check(fixture.startedTransactions.isEmpty())
    whenever(hostTransaction.isFinished).thenReturn(true)

    // Swipe back to page A, then to page B again.
    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    // Neither page could start a nav transaction while the host transaction was bound, so each
    // starts one when it's returned to.
    assertThat(fixture.startedTransactions.map { it.name })
      .containsExactly("/PageA", "/PageB")
      .inOrder()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/PageB"))
    assertThat(fixture.scope.screen).isEqualTo("/PageB")
  }

  @Test
  fun `a page that navigates while offscreen starts only its latest destination's nav transaction when swiped to`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))
    pageB.onBackStackChanged(listOf("PageB", "Detail"))

    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.startedTransactions.map { it.name })
      .containsExactly("/PageA", "/Detail")
      .inOrder()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Detail"))
  }

  @Test
  fun `swiping back to a page restores its unfinished nav transaction instead of starting another`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("PageA"))
    val pageATransaction = fixture.startedTransaction("/PageA")
    // A pending child span keeps the nav transaction, which waits for its children, unfinished.
    pageATransaction.startChild("http.client")
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.scope.transaction).isSameInstanceAs(pageATransaction)
    assertThat(fixture.startedTransactions.map { it.name })
      .containsExactly("/PageA", "/PageB")
      .inOrder()
  }

  @Test
  fun `swiping back to a page whose nav transaction finished starts a new nav transaction for it`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("PageA"))
    val pageATransaction = fixture.startedTransaction("/PageA")
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED
    pageATransaction.finish()

    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.startedTransactions.map { it.name })
      .containsExactly("/PageA", "/PageB", "/PageA")
      .inOrder()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransactions.last())
    assertThat(fixture.scope.screen).isEqualTo("/PageA")
    assertThat(fixture.breadcrumbs.map { it.data["to"] })
      .containsExactly("/PageA", "/PageB")
      .inOrder()
  }

  @Test
  fun `the new nav transaction started when swiping back to a page reflects the page's nav data`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle, arguments = { mapOf("page" to it) })
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("Home", "PageA"))
    fixture.startedTransaction("/PageA").finish()
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED

    val restarted = fixture.startedTransactions.last()
    assertThat(restarted.name).isEqualTo("/PageA")
    assertThat(restarted.transactionNameSource).isEqualTo(TransactionNameSource.ROUTE)
    assertThat(restarted.operation).isEqualTo("navigation")
    assertThat(restarted.spanContext.origin).isEqualTo("auto.navigation.nav3")
    assertThat(restarted.getData("arguments")).isEqualTo(mapOf("page" to "PageA"))
    assertThat(restarted.contexts.app?.viewNames).containsExactly("/PageA")
    assertThat(restarted.contexts[NAVIGATION_CONTEXT_KEY])
      .isEqualTo(
        mapOf(
          "back_stack" to
            listOf(
              mapOf("entry" to "/PageA", "entry_arguments" to mapOf("page" to "PageA")),
              mapOf("entry" to "/Home", "entry_arguments" to mapOf("page" to "Home")),
            ),
        ),
      )
  }

  @Test
  fun `the new nav transaction started when swiping back to a page reflects its updated back stack`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    val pageATop = "PageA"
    pageA.onBackStackChanged(listOf("Home", pageATop))
    fixture.startedTransaction("/PageA").finish()
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED
    // Changes the entries below the top while page A is offscreen.
    pageA.onBackStackChanged(listOf("Settings", pageATop))

    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED

    val restarted = fixture.startedTransactions.last()
    assertThat(restarted.name).isEqualTo("/PageA")
    assertThat(restarted.contexts[NAVIGATION_CONTEXT_KEY])
      .isEqualTo(
        mapOf("back_stack" to listOf(mapOf("entry" to "/PageA"), mapOf("entry" to "/Settings"))),
      )
  }

  @Test
  fun `swiping back to a page whose back stack became empty starts no nav transaction`() {
    val fixture = Fixture()
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle)
    val pageB = fixture.getSut(pageBLifecycle)
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED
    pageA.onBackStackChanged(emptyList())

    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.startedTransactions.map { it.name })
      .containsExactly("/PageA", "/PageB")
      .inOrder()
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `with nav transactions disabled, swiping back to a page starts no nav transaction`() {
    val fixture = Fixture()
    val options = SentryNavOptions { enableNavigationTransactions = false }
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle, options)
    val pageB = fixture.getSut(pageBLifecycle, options)
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))
    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    pageALifecycle.currentState = Lifecycle.State.RESUMED
    pageBLifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `with nav transactions disabled, a page swiped to starts no nav transaction`() {
    val fixture = Fixture()
    val options = SentryNavOptions { enableNavigationTransactions = false }
    val pageALifecycle = fixture.resumedLifecycle()
    val pageBLifecycle = fixture.resumedLifecycle().apply { currentState = Lifecycle.State.STARTED }
    val pageA = fixture.getSut(pageALifecycle, options)
    val pageB = fixture.getSut(pageBLifecycle, options)
    pageA.onBackStackChanged(listOf("PageA"))
    pageB.onBackStackChanged(listOf("PageB"))

    pageBLifecycle.currentState = Lifecycle.State.RESUMED
    pageALifecycle.currentState = Lifecycle.State.STARTED

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.scope.screen).isEqualTo("/PageB")
  }

  @Test
  fun `dispose() - clears the nav data it published`() {
    val fixture = Fixture()
    val sut = fixture.getSut()
    sut.onBackStackChanged(listOf("Home"))

    sut.dispose()

    assertThat(fixture.scope.screen).isNull()
  }

  @Test
  fun `dispose() - while unpublished, leaves the published nav effect's nav state alone`() {
    val fixture = Fixture()
    val homeObserver = fixture.getSut()
    val settingsObserver = fixture.getSut()
    homeObserver.onBackStackChanged(listOf("Home"))
    // The settings observer's nav effect is also resumed, so it's published instead of the home
    // observer's.
    settingsObserver.onBackStackChanged(listOf("Settings"))
    val settingsTransaction = fixture.startedTransaction("/Settings")

    homeObserver.dispose()

    assertThat(fixture.scope.screen).isEqualTo("/Settings")
    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY])
      .isEqualTo(mapOf("back_stack" to listOf(mapOf("entry" to "/Settings"))))
    assertThat(fixture.scope.transaction).isSameInstanceAs(settingsTransaction)
    assertThat(settingsTransaction.isFinished).isFalse()
  }

  @Test
  fun `dispose() - once its lifecycle is destroyed, leaves the published nav effect's nav state alone`() {
    val fixture = Fixture()
    val homeLifecycle = fixture.resumedLifecycle()
    val homeObserver = fixture.getSut(homeLifecycle)
    val settingsObserver = fixture.getSut()
    homeObserver.onBackStackChanged(listOf("Home"))
    homeLifecycle.currentState = Lifecycle.State.STARTED
    settingsObserver.onBackStackChanged(listOf("Settings"))
    val settingsTransaction = fixture.startedTransaction("/Settings")
    // Destroying the lifecycle before the composition is disposed unregisters the home observer's
    // nav effect from the nav state pipeline before the home observer's dispose() call.
    homeLifecycle.currentState = Lifecycle.State.DESTROYED

    homeObserver.dispose()

    assertThat(fixture.scope.screen).isEqualTo("/Settings")
    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY])
      .isEqualTo(mapOf("back_stack" to listOf(mapOf("entry" to "/Settings"))))
    assertThat(fixture.scope.transaction).isSameInstanceAs(settingsTransaction)
    assertThat(settingsTransaction.isFinished).isFalse()
  }

  @Test
  fun `a nav effect whose owner is already destroyed records its breadcrumb but publishes no nav state`() {
    val fixture = Fixture()
    val destroyedLifecycle = fixture.resumedLifecycle()
    destroyedLifecycle.currentState = Lifecycle.State.DESTROYED
    val observer = fixture.getSut(destroyedLifecycle)

    observer.onBackStackChanged(listOf("Home"))

    assertThat(fixture.breadcrumbs.map { it.data["to"] }).containsExactly("/Home")
    assertThat(fixture.scope.screen).isNull()
    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY]).isNull()
    assertThat(fixture.startedTransactions).isEmpty()
  }

  /** A back stack whose snapshots all have the same mapper and options. */
  private class ObservedBackStack(
    private val observer: CoordinatedBackStackObserver,
    private val entryMapper: ForwardingBackStackEntryMapper<String>,
    private val options: SentryNavOptions,
  ) {

    fun onBackStackChanged(entries: List<String>) =
      observer.onBackStackChanged(BackStackSnapshot(entries, entryMapper, options))

    fun dispose() = observer.dispose()
  }

  private class Fixture(val pipeline: NavStatePipeline = NavStatePipeline()) {
    val scope =
      Scope(
        SentryOptions.empty().apply {
          dsn = "http://key@localhost/proj"
          tracesSampleRate = 1.0
          idleTimeout = null
          deadlineTimeout = 0
        },
      )
    val startedTransactions = mutableListOf<SentryTracer>()
    val breadcrumbs = mutableListOf<Breadcrumb>()
    private val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.options).thenReturn(scope.options)
        doAnswer {
            breadcrumbs += it.arguments[0] as Breadcrumb
            null
          }
          .whenever(scopes)
          .addBreadcrumb(any<Breadcrumb>(), any<Hint>())
        doAnswer {
            (it.arguments[0] as ScopeCallback).run(scope)
            null
          }
          .whenever(scopes)
          .configureScope(any())
        doAnswer {
            val transactionContext = it.arguments[0] as TransactionContext
            val transactionOptions = it.arguments[1] as TransactionOptions
            SentryTracer(transactionContext, scopes, transactionOptions)
              .also(startedTransactions::add)
          }
          .whenever(scopes)
          .startTransaction(any<TransactionContext>(), any<TransactionOptions>())
      }

    fun startedTransaction(name: String): SentryTracer = startedTransactions.single {
      it.name == name
    }

    fun getSut(
      lifecycle: Lifecycle = resumedLifecycle(),
      options: SentryNavOptions = SentryNavOptions(),
      arguments: (String) -> Map<String, Any?>? = { null },
    ): ObservedBackStack {
      val owner =
        NavEffectOwner(lifecycleOwners.single { it.lifecycle === lifecycle }, hostActivity = null)
      return ObservedBackStack(
        observer = CoordinatedBackStackObserver(scopes, pipeline, owner.toPlacement()),
        entryMapper =
          ForwardingBackStackEntryMapper {
            BackStackEntryMapper { SentryBackStackEntry(it, arguments(it)) }
          },
        options = options,
      )
    }

    /**
     * Owners of the lifecycles created by [resumedLifecycle]. `LifecycleRegistry` holds its owner
     * weakly and throws once it's collected, so the fixture keeps them alive for the test. [getSut]
     * creates its observer for the owner of the lifecycle passed to it.
     */
    private val lifecycleOwners = mutableListOf<LifecycleOwner>()

    fun resumedLifecycle(): LifecycleRegistry =
      object : LifecycleOwner {
          override val lifecycle =
            LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        }
        .also(lifecycleOwners::add)
        .lifecycle
  }
}

/** A transaction the host app bound to the scope, as identified by its manual origin. */
private fun hostTransaction(): ITransaction =
  mock<ITransaction>().also { whenever(it.spanContext).thenReturn(SpanContext("host")) }

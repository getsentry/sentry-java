package io.sentry.compose.navigation3.internal.backstack

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.common.truth.Truth.assertThat
import io.sentry.ITransaction
import io.sentry.Scope
import io.sentry.ScopeType
import io.sentry.Scopes
import io.sentry.SentryClient
import io.sentry.SentryOptions
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.SentryNavOptions
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import io.sentry.compose.navigation3.internal.lifecycle.NavEffectOwner
import io.sentry.compose.navigation3.internal.lifecycle.NavScopes
import io.sentry.compose.navigation3.internal.lifecycle.NavStatePipeline
import io.sentry.compose.navigation3.internal.lifecycle.toPlacement
import io.sentry.protocol.Contexts
import io.sentry.protocol.SentryTransaction
import io.sentry.transport.ITransport
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * Covers the nav context of the nav transactions sent by a real [SentryClient], which adds the
 * scope's contexts to each transaction, when several [BackStackObserver]s record through one
 * [NavStatePipeline].
 *
 * In the test names, "capture" is back stack capture ([SentryNavOptions.captureBackStack]), and a
 * "transaction" is a nav transaction. A transaction inherits a back stack if it's sent with the
 * back stack that another nav effect published to the scope.
 */
class SentNavTransactionIntegrationTest {

  private val captureEnabled = SentryNavOptions { captureBackStack = true }
  private val captureDisabled = SentryNavOptions { captureBackStack = false }

  private val homeBackStack = listOf(mapOf("entry" to "/Home"))
  private val dialogBackStack = listOf(mapOf("entry" to "/Dialog"))

  @Test
  fun `with capture disabled, a transaction finished by its owner's destruction inherits no back stack`() {
    val fixture = Fixture()
    val dialogOwner = TestLifecycleOwner()
    fixture.publishNavEffect("Home", captureEnabled)
    fixture.publishNavEffect("Dialog", captureDisabled, dialogOwner)

    dialogOwner.lifecycle.currentState = Lifecycle.State.DESTROYED

    check(fixture.scope.contexts.backStack == homeBackStack)
    assertThat(fixture.sentTransaction("/Dialog").contexts.backStack).isNull()
  }

  @Test
  fun `with capture disabled, a transaction finished after its nav effect pauses inherits no back stack`() {
    val fixture = Fixture()
    val dialogOwner = TestLifecycleOwner()
    fixture.publishNavEffect("Home", captureEnabled)
    val dialogTransaction = fixture.publishNavEffect("Dialog", captureDisabled, dialogOwner)
    dialogOwner.lifecycle.currentState = Lifecycle.State.STARTED
    check(fixture.scope.contexts.backStack == homeBackStack)

    dialogTransaction.finish()

    assertThat(fixture.sentTransaction("/Dialog").contexts.backStack).isNull()
  }

  @Test
  fun `with capture disabled, a transaction that finishes leaves another nav effect's nav context in the scope`() {
    val fixture = Fixture()
    val dialogOwner = TestLifecycleOwner()
    fixture.publishNavEffect("Home", captureEnabled)
    val dialogTransaction = fixture.publishNavEffect("Dialog", captureDisabled, dialogOwner)
    dialogOwner.lifecycle.currentState = Lifecycle.State.STARTED

    dialogTransaction.finish()

    assertThat(fixture.scope.contexts.backStack).isEqualTo(homeBackStack)
  }

  @Test
  fun `with capture disabled, a transaction is sent without a nav context if the scope has none when it finishes`() {
    val fixture = Fixture()
    val dialogTransaction = fixture.publishNavEffect("Dialog", captureDisabled)
    check(!fixture.scope.contexts.containsKey(NAVIGATION_CONTEXT_KEY))

    dialogTransaction.finish()

    assertThat(fixture.sentTransaction("/Dialog").contexts[NAVIGATION_CONTEXT_KEY]).isNull()
  }

  @Test
  fun `with capture disabled, a transaction is sent with the nav context set on it by the host app`() {
    val fixture = Fixture()
    val dialogOwner = TestLifecycleOwner()
    val hostNavContext = mapOf("source" to "host app")
    fixture.publishNavEffect("Home", captureEnabled)
    val dialogTransaction = fixture.publishNavEffect("Dialog", captureDisabled, dialogOwner)
    dialogTransaction.setContext(NAVIGATION_CONTEXT_KEY, hostNavContext)
    dialogOwner.lifecycle.currentState = Lifecycle.State.STARTED
    check(fixture.scope.contexts.backStack == homeBackStack)

    dialogTransaction.finish()

    assertThat(fixture.sentTransaction("/Dialog").contexts[NAVIGATION_CONTEXT_KEY])
      .isEqualTo(hostNavContext)
  }

  @Test
  fun `with capture enabled, a transaction finished after its nav effect pauses is sent with its own back stack`() {
    val fixture = Fixture()
    val dialogOwner = TestLifecycleOwner()
    fixture.publishNavEffect("Home", captureEnabled)
    val dialogTransaction = fixture.publishNavEffect("Dialog", captureEnabled, dialogOwner)
    dialogOwner.lifecycle.currentState = Lifecycle.State.STARTED
    check(fixture.scope.contexts.backStack == homeBackStack)

    dialogTransaction.finish()

    assertThat(fixture.sentTransaction("/Dialog").contexts.backStack).isEqualTo(dialogBackStack)
  }

  private val Contexts.backStack: Any?
    get() = (this[NAVIGATION_CONTEXT_KEY] as Map<*, *>?)?.get("back_stack")

  private class TestLifecycleOwner : LifecycleOwner {
    override val lifecycle: LifecycleRegistry =
      LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
  }

  private class Fixture {
    private val sentTransactions = mutableListOf<SentryTransaction>()
    private val options =
      SentryOptions().apply {
        dsn = "http://key@localhost/proj"
        defaultScopeType = ScopeType.CURRENT
        tracesSampleRate = 1.0
        idleTimeout = null
        deadlineTimeout = 0
        setTransportFactory { _, _ -> mock<ITransport>() }
        setBeforeSendTransaction { transaction, _ -> transaction.also(sentTransactions::add) }
      }

    val scope = Scope(options)
    private val scopes =
      Scopes(scope, Scope(options), Scope(options), "sent nav transaction test").also {
        it.bindClient(SentryClient(options))
      }
    private val pipeline = NavStatePipeline()

    /** `LifecycleRegistry` holds its owner weakly, so the fixture keeps the owners alive. */
    private val owners = mutableListOf<LifecycleOwner>()

    /**
     * Records a back stack containing only [entry] for a new nav effect owned by [owner], which
     * must be resumed. Returns the nav transaction started for [entry].
     */
    fun publishNavEffect(
      entry: String,
      navOptions: SentryNavOptions,
      owner: LifecycleOwner = TestLifecycleOwner(),
    ): ITransaction {
      owners += owner
      val placement = NavEffectOwner(owner, hostActivity = null).toPlacement()
      val entryMapper =
        ForwardingBackStackEntryMapper<String> {
          BackStackEntryMapper { SentryBackStackEntry(it) }
        }
      BackStackObserver(NavScopes(scopes, pipeline, placement))
        .onBackStackChanged(BackStackSnapshot(listOf(entry), entryMapper, navOptions))
      return checkNotNull(scope.transaction).also { check(it.name == "/$entry") }
    }

    fun sentTransaction(name: String): SentryTransaction = sentTransactions.single {
      it.transaction == name
    }
  }
}

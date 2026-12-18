package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.ITransaction
import io.sentry.NoOpTransaction
import io.sentry.Scope
import io.sentry.ScopeObserverAdapter
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.SpanContext
import io.sentry.SpanStatus
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import io.sentry.protocol.App
import io.sentry.protocol.Contexts
import io.sentry.time.MonotonicTicker
import io.sentry.time.TestMonotonicTicker
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@Suppress("LargeClass")
class StagedNavStateTest {

  private val navigationContext = mapOf("route" to "Profile")

  private val finishedTransaction =
    mock<ITransaction>().also { whenever(it.isFinished).thenReturn(true) }
  private val hostTransaction = transactionWithOrigin("manual")
  private val uiLoadTransaction = transactionWithOrigin(ACTIVITY_UI_LOAD_ORIGIN)

  @Test
  fun `publishTo() - starts and binds a deferred nav transaction`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions.map { it.name }).containsExactly("/Result")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `publishTo() - starts a deferred nav transaction from its request`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(
      fixture.scope,
      navTransactionRequest("/Result", data = mapOf("arguments" to "id=1")),
    )

    stagedNavState.publishTo(fixture.scope)

    verify(fixture.startedTransaction("/Result")).setData("arguments", "id=1")
  }

  @Test
  fun `publishTo() - copies the scope's app context into a deferred nav transaction as it is then`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.contexts.setApp(App().apply { appVersion = "1.0.0" })
    stagedNavState.startNavTransaction(
      fixture.scope,
      navTransactionRequest("/Result", viewNames = listOf("/Result")),
    )
    fixture.scope.contexts.setApp(App().apply { appVersion = "2.0.0" })

    stagedNavState.publishTo(fixture.scope)

    val app = fixture.startedTransaction("/Result").contexts.app
    assertThat(app?.appVersion).isEqualTo("2.0.0")
    assertThat(app?.viewNames).containsExactly("/Result")
  }

  @Test
  fun `publishTo() - rotates the propagation context although the deferred nav transaction is declined`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    val realContext = fixture.scope.propagationContext
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.declinesTransactions = true

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isNull()
    assertThat(fixture.scope.propagationContext).isNotSameInstanceAs(realContext)
  }

  @Test
  fun `publishTo() - publishes the nav data before binding the nav transaction`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    stagedNavState.unpublishFrom(fixture.scope)
    stagedNavState.setScreen(fixture.scope, "Home")
    val screensAtBinding = mutableListOf<String?>()
    fixture.scope.options.addScopeObserver(
      object : ScopeObserverAdapter() {
        override fun setTransaction(transaction: String?) {
          if (transaction == "/Home") screensAtBinding += fixture.scope.screen
        }
      },
    )

    stagedNavState.publishTo(fixture.scope)

    assertThat(screensAtBinding).containsExactly("Home")
  }

  @Test
  fun `publishTo() - binds an unpublished unfinished nav transaction again`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    stagedNavState.unpublishFrom(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Home"))
  }

  @Test
  fun `publishTo() - starts no new nav transaction while the nav transaction is unfinished`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    val started = fixture.startedTransaction("/Home")
    stagedNavState.unpublishFrom(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions).containsExactly(started)
  }

  @Test
  fun `publishTo() - binds a started deferred nav transaction again`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    stagedNavState.publishTo(fixture.scope)
    val started = fixture.startedTransaction("/Result")
    stagedNavState.unpublishFrom(fixture.scope)
    check(fixture.scope.transaction == null)

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(started)
    assertThat(fixture.startedTransactions).containsExactly(started)
  }

  @Test
  fun `publishTo() - logs no blocked start when it binds a started nav transaction again`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    stagedNavState.publishTo(fixture.scope)
    stagedNavState.unpublishFrom(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    verify(fixture.logger, never()).log(eq(SentryLevel.DEBUG), any<String>(), eq("/Result"))
  }

  @Test
  fun `publishTo() - starts a new nav transaction for the request once the nav transaction finished`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    val finished = fixture.startedTransaction("/Home")
    stagedNavState.unpublishFrom(fixture.scope)
    whenever(finished.isFinished).thenReturn(true)

    stagedNavState.publishTo(fixture.scope)

    val restarted = fixture.startedTransactions.last()
    assertThat(fixture.startedTransactions).hasSize(2)
    assertThat(restarted).isNotSameInstanceAs(finished)
    assertThat(restarted.name).isEqualTo("/Home")
    assertThat(fixture.scope.transaction).isSameInstanceAs(restarted)
  }

  @Test
  fun `publishTo() - starts a nav transaction whose start another transaction blocked while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = hostTransaction
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    stagedNavState.unpublishFrom(fixture.scope)
    check(fixture.startedTransactions.isEmpty())
    fixture.scope.clearTransaction()

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Home"))
  }

  @Test
  fun `publishTo() - starts a deferred nav transaction once another transaction is unbound`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = hostTransaction
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    fixture.scope.clearTransaction()

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Profile"))
  }

  @Test
  fun `publishTo() - starts a deferred nav transaction that another transaction blocked last time`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.scope.transaction = hostTransaction
    stagedNavState.publishTo(fixture.scope)
    check(fixture.startedTransactions.isEmpty())
    fixture.scope.clearTransaction()
    stagedNavState.unpublishFrom(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `publishTo() - doesn't start a deferred nav transaction while another transaction is bound`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.scope.transaction = hostTransaction

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isSameInstanceAs(hostTransaction)
  }

  @Test
  fun `publishTo() - logs the route of a deferred nav transaction that another transaction blocks`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.scope.transaction = hostTransaction

    stagedNavState.publishTo(fixture.scope)

    verify(fixture.logger).log(eq(SentryLevel.DEBUG), any<String>(), eq("/Result"))
  }

  @Test
  fun `publishTo() - starts a deferred nav transaction in place of a finished bound transaction`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.scope.transaction = finishedTransaction

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `publishTo() - starts a nav transaction deferred while a finished transaction is bound`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = finishedTransaction
    stagedNavState.startNavTransaction(fixture.scope, "/Result")

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `publishTo() - starts no nav transaction without a nav transaction request`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `publishTo() - marks the nav state published even if a scope observer throws`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.setScreen(fixture.scope, "Profile")
    fixture.contextsObserverThrows = true

    assertThrows(ThrowingScopeObserverException::class.java) {
      stagedNavState.publishTo(fixture.scope)
    }

    assertThat(stagedNavState.isPublished).isTrue()
  }

  @Test
  fun `publishTo() - starts a deferred nav transaction on the next call after publishing nav data throws`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.setScreen(fixture.scope, "/Result")
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.contextsObserverThrows = true
    assertThrows(ThrowingScopeObserverException::class.java) {
      stagedNavState.publishTo(fixture.scope)
    }
    check(fixture.startedTransactions.isEmpty())
    fixture.contextsObserverThrows = false
    stagedNavState.unpublishFrom(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    assertThat(stagedNavState.isPublished).isTrue()
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `retryTransactionPublication() - starts a nav transaction once the blocking ui load leaves the scope`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    fixture.scope.transaction = uiLoadTransaction
    stagedNavState.publishTo(fixture.scope)
    check(fixture.startedTransactions.isEmpty())
    fixture.scope.clearTransaction()

    stagedNavState.retryTransactionPublication(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Result"))
  }

  @Test
  fun `unpublishFrom() - clears the published nav data and unbinds the nav transaction`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.setScreen(fixture.scope, "Profile")
    stagedNavState.setNavigationContext(fixture.scope, navigationContext)
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    stagedNavState.unpublishFrom(fixture.scope)

    assertThat(stagedNavState.isPublished).isFalse()
    assertThat(fixture.scope.screen).isNull()
    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY]).isNull()
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `unpublishFrom() - unbinds the nav transaction without finishing it`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    val started = fixture.startedTransaction("/Home")

    stagedNavState.unpublishFrom(fixture.scope)

    assertThat(fixture.scope.transaction).isNull()
    verify(started, never()).finish(any())
  }

  @Test
  fun `onUnregistered() - calls the callback and marks the nav state unpublished`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState

    stagedNavState.onUnregistered(fixture.scope)

    assertThat(fixture.unregisteredCallbackCount).isEqualTo(1)
    assertThat(stagedNavState.isPublished).isFalse()
  }

  @Test
  fun `onUnregistered() - finishes and unbinds the nav transaction given a scope`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    val started = fixture.startedTransaction("/Home")

    stagedNavState.onUnregistered(fixture.scope)

    verify(started).finish(SpanStatus.OK)
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `onUnregistered() - doesn't finish the nav transaction without a scope`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    val started = fixture.startedTransaction("/Home")

    stagedNavState.onUnregistered(null)

    verify(started, never()).finish(any())
  }

  @Test
  fun `screen() - reads the scope's screen while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.setScreen(fixture.scope, "Staged")
    fixture.scope.screen = "Host"

    val screen = stagedNavState.screen(fixture.scope)

    assertThat(screen).isEqualTo("Host")
  }

  @Test
  fun `screen() - reads the staged screen while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.screen = "Host"
    stagedNavState.setScreen(fixture.scope, "Staged")

    val screen = stagedNavState.screen(fixture.scope)

    assertThat(screen).isEqualTo("Staged")
  }

  @Test
  fun `setScreen() - publishes the screen while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState

    stagedNavState.setScreen(fixture.scope, "Profile")

    assertThat(fixture.scope.screen).isEqualTo("Profile")
  }

  @Test
  fun `setScreen() - stages the screen until published`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.screen = "Host"

    stagedNavState.setScreen(fixture.scope, "Profile")
    assertThat(fixture.scope.screen).isEqualTo("Host")

    stagedNavState.publishTo(fixture.scope)
    assertThat(fixture.scope.screen).isEqualTo("Profile")
  }

  @Test
  fun `setNavigationContext() - publishes the nav context while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState

    stagedNavState.setNavigationContext(fixture.scope, navigationContext)

    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY]).isSameInstanceAs(navigationContext)
  }

  @Test
  fun `setNavigationContext() - clears the published nav context given null while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.setNavigationContext(fixture.scope, navigationContext)

    stagedNavState.setNavigationContext(fixture.scope, null)

    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY]).isNull()
  }

  @Test
  fun `setNavigationContext() - stages the nav context until published`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    val hostContext = mapOf("route" to "Host")
    fixture.scope.setContexts(NAVIGATION_CONTEXT_KEY, hostContext)

    stagedNavState.setNavigationContext(fixture.scope, navigationContext)
    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY]).isSameInstanceAs(hostContext)

    stagedNavState.publishTo(fixture.scope)
    assertThat(fixture.scope.contexts[NAVIGATION_CONTEXT_KEY]).isSameInstanceAs(navigationContext)
  }

  @Test
  fun `rotatePropagationContext() - replaces the scope's propagation context while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    val realContext = fixture.scope.propagationContext

    stagedNavState.rotatePropagationContext(fixture.scope)

    assertThat(fixture.scope.propagationContext).isNotSameInstanceAs(realContext)
  }

  @Test
  fun `rotatePropagationContext() - defers the rotation until published`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    val realContext = fixture.scope.propagationContext

    stagedNavState.rotatePropagationContext(fixture.scope)
    assertThat(fixture.scope.propagationContext).isSameInstanceAs(realContext)

    stagedNavState.publishTo(fixture.scope)
    assertThat(fixture.scope.propagationContext).isNotSameInstanceAs(realContext)
  }

  @Test
  fun `updateNavTransactionRequest() - makes a deferred nav transaction start from the updated request`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(
      fixture.scope,
      navTransactionRequest("/Result", data = mapOf("arguments" to "id=1")),
    )

    stagedNavState.updateNavTransactionRequest(
      navTransactionRequest("/Result", data = mapOf("arguments" to "id=2")),
    )
    stagedNavState.publishTo(fixture.scope)

    val started = fixture.startedTransaction("/Result")
    verify(started).setData("arguments", "id=2")
    verify(started, never()).setData("arguments", "id=1")
  }

  @Test
  fun `startNavTransaction() - starts and binds a nav transaction while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState

    stagedNavState.startNavTransaction(fixture.scope, "/Home")

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Home"))
  }

  @Test
  fun `startNavTransaction() - starts and binds a nav transaction once the previous one is finished`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    stagedNavState.finishNavTransaction(fixture.scope)

    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Profile"))
  }

  @Test
  fun `startNavTransaction() - binds no transaction when the scopes decline the start while published`() {
    val fixture = Fixture.create(isPublished = true, declinesTransactions = true)
    val stagedNavState = fixture.stagedNavState

    stagedNavState.startNavTransaction(fixture.scope, "/Home")

    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `startNavTransaction() - starts none and keeps another bound transaction while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = hostTransaction

    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isSameInstanceAs(hostTransaction)
  }

  @Test
  fun `startNavTransaction() - logs the route when another transaction blocks the start while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = hostTransaction

    stagedNavState.startNavTransaction(fixture.scope, "/Home")

    verify(fixture.logger).log(eq(SentryLevel.DEBUG), any<String>(), eq("/Home"))
  }

  @Test
  fun `startNavTransaction() - replaces a finished bound transaction while published`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = finishedTransaction

    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Profile"))
  }

  @Test
  fun `startNavTransaction() - starts none while its unfinished previous nav transaction is bound`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    val previous = fixture.startedTransaction("/Profile")

    stagedNavState.startNavTransaction(fixture.scope, "/Settings")

    verify(previous, never()).finish(any())
    assertThat(fixture.startedTransactions).containsExactly(previous)
    assertThat(fixture.scope.transaction).isSameInstanceAs(previous)
  }

  @Test
  fun `startNavTransaction() - starts none while another transaction is bound after the previous one finishes`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    val previous = fixture.startedTransaction("/Profile")
    fixture.scope.transaction = hostTransaction
    stagedNavState.finishNavTransaction(fixture.scope)

    stagedNavState.startNavTransaction(fixture.scope, "/Settings")

    verify(previous).finish(SpanStatus.OK)
    assertThat(fixture.startedTransactions).containsExactly(previous)
    assertThat(fixture.scope.transaction).isSameInstanceAs(hostTransaction)
  }

  @Test
  fun `startNavTransaction() - defers the nav transaction start while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState

    stagedNavState.startNavTransaction(fixture.scope, "/Result")

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `startNavTransaction() - defers a propagation context rotation until published`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    val realContext = fixture.scope.propagationContext

    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    assertThat(fixture.scope.propagationContext).isSameInstanceAs(realContext)

    stagedNavState.publishTo(fixture.scope)
    assertThat(fixture.scope.propagationContext).isNotSameInstanceAs(realContext)
  }

  @Test
  fun `startNavTransaction() - defers the start despite another bound transaction while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = hostTransaction

    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isSameInstanceAs(hostTransaction)
  }

  @Test
  fun `startNavTransaction() - defers the start despite another nav root's nav transaction while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    val otherTransaction = fixture.startAnotherNavRootsNavTransaction()

    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    assertThat(fixture.startedTransactions).containsExactly(otherTransaction)
    assertThat(fixture.scope.transaction).isSameInstanceAs(otherTransaction)
  }

  @Test
  fun `startNavTransaction() - defers the start and keeps a finished bound transaction while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = finishedTransaction

    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isSameInstanceAs(finishedTransaction)
  }

  @Test
  fun `startNavTransaction() - replaces the previous deferred nav transaction while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    stagedNavState.startNavTransaction(fixture.scope, "/Settings")
    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions.map { it.name }).containsExactly("/Settings")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Settings"))
  }

  @Test
  fun `startNavTransaction() - replaces the previous deferred nav transaction while another transaction is bound`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    fixture.scope.transaction = hostTransaction

    stagedNavState.startNavTransaction(fixture.scope, "/Settings")
    fixture.scope.clearTransaction()
    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions.map { it.name }).containsExactly("/Settings")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Settings"))
  }

  @Test
  fun `startNavTransaction() - replaces a finished deferred nav transaction while unpublished`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    stagedNavState.finishNavTransaction(fixture.scope)

    stagedNavState.startNavTransaction(fixture.scope, "/Receipt")
    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions.map { it.name }).containsExactly("/Receipt")
    assertThat(fixture.scope.transaction).isSameInstanceAs(fixture.startedTransaction("/Receipt"))
  }

  @Test
  fun `finishNavTransaction() - finishes and unbinds the nav transaction`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    val started = fixture.startedTransaction("/Profile")

    stagedNavState.finishNavTransaction(fixture.scope)

    verify(started).finish(SpanStatus.OK)
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `finishNavTransaction() - finishes the nav transaction only once`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    val started = fixture.startedTransaction("/Home")
    stagedNavState.finishNavTransaction(fixture.scope)

    stagedNavState.finishNavTransaction(fixture.scope)

    verify(started, times(1)).finish(any())
  }

  @Test
  fun `finishNavTransaction() - keeps another bound transaction`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    fixture.scope.transaction = hostTransaction

    stagedNavState.finishNavTransaction(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(hostTransaction)
  }

  @Test
  fun `finishNavTransaction() - finishes an unpublished nav transaction and keeps another nav root's bound`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    val started = fixture.startedTransaction("/Profile")
    stagedNavState.unpublishFrom(fixture.scope)
    val otherTransaction = fixture.startAnotherNavRootsNavTransaction()

    stagedNavState.finishNavTransaction(fixture.scope)

    verify(started).finish(SpanStatus.OK)
    assertThat(fixture.scope.transaction).isSameInstanceAs(otherTransaction)
  }

  @Test
  fun `finishNavTransaction() - keeps another nav root's nav transaction while the nav transaction is deferred`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    val otherTransaction = fixture.startAnotherNavRootsNavTransaction()
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")

    stagedNavState.finishNavTransaction(fixture.scope)

    assertThat(fixture.scope.transaction).isSameInstanceAs(otherTransaction)
    verify(otherTransaction, never()).finish(any())
  }

  @Test
  fun `finishNavTransaction() - does nothing without a nav transaction`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    fixture.scope.transaction = hostTransaction

    stagedNavState.finishNavTransaction(fixture.scope)

    verify(hostTransaction, never()).finish(any())
    assertThat(fixture.scope.transaction).isSameInstanceAs(hostTransaction)
  }

  @Test
  fun `finishNavTransaction() - forgets the nav transaction when unbinding it throws`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Profile")
    val started = fixture.startedTransaction("/Profile")
    fixture.transactionObserverThrows = true

    assertThrows(ThrowingScopeObserverException::class.java) {
      stagedNavState.finishNavTransaction(fixture.scope)
    }
    stagedNavState.finishNavTransaction(fixture.scope)

    // Finished once: the second call has no nav transaction left to finish.
    verify(started).finish(SpanStatus.OK)
  }

  @Test
  fun `finishNavTransaction() - finishes an unpublished nav transaction so that publishing never binds it`() {
    val fixture = Fixture.create(isPublished = true)
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Home")
    stagedNavState.unpublishFrom(fixture.scope)
    // The mock keeps reporting itself unfinished, like a transaction waiting for its child spans.
    stagedNavState.finishNavTransaction(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions).hasSize(1)
    assertThat(fixture.scope.transaction).isNull()
  }

  @Test
  fun `finishNavTransaction() - discards a deferred nav transaction so that publishing never starts it`() {
    val fixture = Fixture.create()
    val stagedNavState = fixture.stagedNavState
    stagedNavState.startNavTransaction(fixture.scope, "/Result")
    stagedNavState.finishNavTransaction(fixture.scope)

    stagedNavState.publishTo(fixture.scope)

    assertThat(fixture.startedTransactions).isEmpty()
    assertThat(fixture.scope.transaction).isNull()
  }

  private fun StagedNavState.startNavTransaction(scope: IScope, name: String) {
    startNavTransaction(scope, navTransactionRequest(name))
  }

  private fun transactionWithOrigin(origin: String): ITransaction =
    mock<ITransaction>().also {
      whenever(it.spanContext).thenReturn(SpanContext("op").apply { this.origin = origin })
    }

  /** Thrown by a scope observer, to stand in for one the host app registered. */
  private class ThrowingScopeObserverException : RuntimeException()

  private class Fixture private constructor() {
    val scope = Scope(SentryOptions())
    val logger = mock<ILogger>()

    /** Measures the retry window of [stagedNavState]'s nav transaction. */
    val ticker = TestMonotonicTicker()

    /** Whether [scopes] declines to start transactions, returning a no-op transaction instead. */
    var declinesTransactions = false
    val startedTransactions = mutableListOf<ITransaction>()

    /** Whether a scope observer throws when the scope's contexts change, e.g., its screen. */
    var contextsObserverThrows = false

    /** Whether a scope observer throws when the scope's transaction is bound or unbound. */
    var transactionObserverThrows = false

    /** The number of times [stagedNavState] has called its `onUnregistered` callback. */
    var unregisteredCallbackCount = 0

    val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.options)
          .thenReturn(
            object : SentryOptions() {
                override fun getMonotonicTicker(): MonotonicTicker = ticker
              }
              .apply {
                setLogger(this@Fixture.logger)
                isDebug = true
              },
          )
        whenever(scopes.startTransaction(any<TransactionContext>(), any<TransactionOptions>()))
          .thenAnswer {
            if (declinesTransactions) {
              NoOpTransaction.getInstance()
            } else {
              val name = (it.arguments[0] as TransactionContext).name
              val contexts = Contexts()
              mock<ITransaction>()
                .also { transaction ->
                  whenever(transaction.name).thenReturn(name)
                  whenever(transaction.contexts).thenReturn(contexts)
                }
                .also(startedTransactions::add)
            }
          }
      }

    val stagedNavState = StagedNavState(scopes, onUnregistered = { unregisteredCallbackCount++ })

    init {
      scope.options.addScopeObserver(
        object : ScopeObserverAdapter() {
          override fun setContexts(contexts: Contexts) {
            if (contextsObserverThrows) {
              throw ThrowingScopeObserverException()
            }
          }

          override fun setTransaction(transaction: String?) {
            if (transactionObserverThrows) {
              throw ThrowingScopeObserverException()
            }
          }
        },
      )
    }

    fun startedTransaction(name: String): ITransaction = startedTransactions.single {
      it.name == name
    }

    /**
     * Publishes the nav state of another nav root, which shares [scope], starts a nav transaction
     * for it, and returns the transaction.
     */
    fun startAnotherNavRootsNavTransaction(): ITransaction {
      val other = StagedNavState(scopes, onUnregistered = {})
      other.publishTo(scope)
      other.startNavTransaction(scope, navTransactionRequest("/Other"))
      return startedTransaction("/Other")
    }

    companion object {
      /**
       * [declinesTransactions] can also be changed later, e.g., once a nav transaction was
       * deferred.
       */
      fun create(isPublished: Boolean = false, declinesTransactions: Boolean = false): Fixture =
        Fixture().also {
          it.declinesTransactions = declinesTransactions
          if (isPublished) {
            it.stagedNavState.publishTo(it.scope)
          }
        }
    }
  }
}

private fun navTransactionRequest(
  name: String,
  data: Map<String, Any> = emptyMap(),
  viewNames: List<String>? = null,
): NavTransactionRequest =
  NavTransactionRequest(
    name = name,
    newOptions = ::TransactionOptions,
    data = data,
    viewNames = viewNames,
  )

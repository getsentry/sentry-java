package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.ITransaction
import io.sentry.NoOpTransaction
import io.sentry.Scope
import io.sentry.ScopeCallback
import io.sentry.SentryOptions
import io.sentry.TransactionContext
import io.sentry.TransactionOptions
import io.sentry.compose.navigation3.internal.contract.NAVIGATION_CONTEXT_KEY
import io.sentry.protocol.App
import io.sentry.protocol.Contexts
import io.sentry.protocol.TransactionNameSource
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NavTransactionRequestTest {

  private val navigationContext = mapOf("back_stack" to listOf(mapOf("entry" to "/Checkout")))

  private val scope = Scope(SentryOptions())

  @Test
  fun `forDestination() - reads transaction options when each transaction starts`() {
    val fixture = Fixture.create()
    val options = SentryOptions().apply { idleTimeout = 100L }
    val request =
      NavTransactionRequest.forDestination(
        name = "/Checkout",
        data = emptyMap(),
        contexts = emptyMap(),
        viewNames = null,
        options = options,
      )

    options.idleTimeout = 200L
    request.start(fixture.scopes, scope)
    options.idleTimeout = 300L
    request.start(fixture.scopes, scope)

    assertThat(fixture.startedOptions.map { it.idleTimeout }).containsExactly(200L, 300L).inOrder()
    assertThat(fixture.startedOptions.map { it.origin })
      .containsExactly("auto.navigation.nav3", "auto.navigation.nav3")
  }

  @Test
  fun `forDestination() - sets the given data on each transaction`() {
    val fixture = Fixture.create()
    val request =
      NavTransactionRequest.forDestination(
        name = "/unknown",
        data = mapOf("arguments" to mapOf("id" to "1"), "unknown_entry_reason" to "unmapped"),
        contexts = emptyMap(),
        viewNames = null,
        options = SentryOptions(),
      )

    request.start(fixture.scopes, scope)
    request.start(fixture.scopes, scope)

    assertThat(fixture.startedTransactions).hasSize(2)
    fixture.startedTransactions.forEach { transaction ->
      verify(transaction).setData("arguments", mapOf("id" to "1"))
      verify(transaction).setData("unknown_entry_reason", "unmapped")
    }
  }

  @Test
  fun `forDestination() - sets no data on transactions when given empty data`() {
    val fixture = Fixture.create()
    val request =
      NavTransactionRequest.forDestination(
        name = "/Checkout",
        data = emptyMap(),
        contexts = emptyMap(),
        viewNames = null,
        options = SentryOptions(),
      )

    val transaction = request.start(fixture.scopes, scope)!!

    verify(transaction, never()).setData(any(), any())
  }

  @Test
  fun `start() - starts a navigation transaction named by route with the request's name`() {
    val fixture = Fixture.create()
    val request = fixture.request()

    val transaction = request.start(fixture.scopes, scope)

    val context = fixture.startedContexts.single()
    assertThat(transaction).isSameInstanceAs(fixture.startedTransactions.single())
    assertThat(context.name).isEqualTo("/Checkout")
    assertThat(context.transactionNameSource).isEqualTo(TransactionNameSource.ROUTE)
    assertThat(context.operation).isEqualTo("navigation")
  }

  @Test
  fun `start() - starts each transaction with a new transaction context`() {
    val fixture = Fixture.create()
    val request = fixture.request()

    request.start(fixture.scopes, scope)
    request.start(fixture.scopes, scope)

    val (first, second) = fixture.startedContexts
    assertThat(second).isNotSameInstanceAs(first)
    assertThat(second.spanId).isNotEqualTo(first.spanId)
    assertThat(second.traceId).isNotEqualTo(first.traceId)
  }

  @Test
  fun `start() - starts each transaction with new options from the options factory`() {
    val fixture = Fixture.create()
    val createdOptions = mutableListOf<TransactionOptions>()
    val request = fixture.request(newOptions = { TransactionOptions().also(createdOptions::add) })

    request.start(fixture.scopes, scope)
    request.start(fixture.scopes, scope)

    assertThat(createdOptions).hasSize(2)
    assertThat(fixture.startedOptions).containsExactlyElementsIn(createdOptions).inOrder()
    assertThat(createdOptions[1]).isNotSameInstanceAs(createdOptions[0])
  }

  @Test
  fun `start() - sets the request's data on the transaction`() {
    val fixture = Fixture.create()
    val request = fixture.request(data = mapOf("arguments" to mapOf("id" to "1")))

    val transaction = request.start(fixture.scopes, scope)!!

    verify(transaction).setData("arguments", mapOf("id" to "1"))
  }

  @Test
  fun `start() - sets the request's contexts on the transaction`() {
    val fixture = Fixture.create()
    val request = fixture.request(contexts = mapOf(NAVIGATION_CONTEXT_KEY to navigationContext))

    val transaction = request.start(fixture.scopes, scope)!!

    verify(transaction).setContext(NAVIGATION_CONTEXT_KEY, navigationContext)
  }

  @Test
  fun `start() - excludes the scope's nav context from the finishing transaction if the request has none`() {
    val fixture = Fixture.create(scope = scope)
    val request = fixture.request(contexts = emptyMap())
    scope.setContexts(NAVIGATION_CONTEXT_KEY, navigationContext)

    val transaction = request.start(fixture.scopes, scope)!!
    fixture.runFinishedCallback(transaction)

    // An empty value of its own keeps the transaction from inheriting the scope's nav context.
    assertThat(transaction.contexts[NAVIGATION_CONTEXT_KEY]).isEqualTo(emptyMap<String, Any>())
    assertThat(scope.contexts[NAVIGATION_CONTEXT_KEY]).isEqualTo(navigationContext)
  }

  @Test
  fun `start() - sets no nav context on the finishing transaction if neither the request nor the scope has one`() {
    val fixture = Fixture.create(scope = scope)
    val request = fixture.request(contexts = emptyMap())

    val transaction = request.start(fixture.scopes, scope)!!
    fixture.runFinishedCallback(transaction)

    assertThat(transaction.contexts.containsKey(NAVIGATION_CONTEXT_KEY)).isFalse()
  }

  @Test
  fun `start() - keeps a nav context that the host app set on the transaction when the transaction finishes`() {
    val fixture = Fixture.create(scope = scope)
    val request = fixture.request(contexts = emptyMap())
    scope.setContexts(NAVIGATION_CONTEXT_KEY, navigationContext)
    val hostContext = mapOf("route" to "Host")

    val transaction = request.start(fixture.scopes, scope)!!
    transaction.setContext(NAVIGATION_CONTEXT_KEY, hostContext)
    fixture.runFinishedCallback(transaction)

    assertThat(transaction.contexts[NAVIGATION_CONTEXT_KEY]).isEqualTo(hostContext)
  }

  @Test
  fun `start() - keeps the request's nav context on the transaction when the transaction finishes`() {
    val fixture = Fixture.create(scope = scope)
    val request = fixture.request(contexts = mapOf(NAVIGATION_CONTEXT_KEY to navigationContext))
    scope.setContexts(NAVIGATION_CONTEXT_KEY, mapOf("route" to "Later"))

    val transaction = request.start(fixture.scopes, scope)!!
    fixture.runFinishedCallback(transaction)

    assertThat(transaction.contexts[NAVIGATION_CONTEXT_KEY]).isEqualTo(navigationContext)
  }

  @Test
  fun `start() - sets the view names on a copy of the scope's app context`() {
    val fixture = Fixture.create()
    val scopeApp =
      App().apply {
        appName = "Sample"
        appVersion = "1.2.3"
        viewNames = listOf("/Previous")
      }
    scope.contexts.setApp(scopeApp)
    val request = fixture.request(viewNames = listOf("/Checkout"))

    val transaction = request.start(fixture.scopes, scope)!!

    val transactionApp = transaction.contexts.app
    assertThat(transactionApp).isNotSameInstanceAs(scopeApp)
    assertThat(transactionApp?.viewNames).containsExactly("/Checkout")
    assertThat(transactionApp?.appName).isEqualTo("Sample")
    assertThat(transactionApp?.appVersion).isEqualTo("1.2.3")
    assertThat(scope.contexts.app?.viewNames).containsExactly("/Previous")
  }

  @Test
  fun `start() - copies the scope's app context anew for each transaction`() {
    val fixture = Fixture.create()
    val request = fixture.request(viewNames = listOf("/Checkout"))
    scope.contexts.setApp(App().apply { appVersion = "1.0.0" })
    request.start(fixture.scopes, scope)
    scope.contexts.setApp(App().apply { appVersion = "2.0.0" })

    val transaction = request.start(fixture.scopes, scope)!!

    assertThat(transaction.contexts.app?.appVersion).isEqualTo("2.0.0")
  }

  @Test
  fun `start() - sets the view names on a new app context when the scope has none`() {
    val fixture = Fixture.create()
    val request = fixture.request(viewNames = listOf("/Checkout"))

    val transaction = request.start(fixture.scopes, scope)!!

    assertThat(transaction.contexts.app?.viewNames).containsExactly("/Checkout")
    assertThat(scope.contexts.app).isNull()
  }

  @Test
  fun `start() - leaves the transaction's app context alone without view names`() {
    val fixture = Fixture.create()
    scope.contexts.setApp(App().apply { appName = "Sample" })
    val request = fixture.request(viewNames = null)

    val transaction = request.start(fixture.scopes, scope)!!

    assertThat(transaction.contexts.app).isNull()
  }

  @Test
  fun `start() - returns null when the scopes start a no-op transaction`() {
    val fixture = Fixture.create(declinesTransactions = true)
    val request =
      fixture.request(
        data = mapOf("arguments" to "id=1"),
        contexts = mapOf(NAVIGATION_CONTEXT_KEY to navigationContext),
        viewNames = listOf("/Checkout"),
      )

    val transaction = request.start(fixture.scopes, scope)

    assertThat(transaction).isNull()
  }

  @Test
  fun `start() - sets nothing on a no-op transaction`() {
    val fixture = Fixture.create()
    val noOpTransaction =
      mock<ITransaction>().also {
        whenever(it.isNoOp).thenReturn(true)
        whenever(fixture.scopes.startTransaction(any<TransactionContext>(), any())).thenReturn(it)
      }
    val request = fixture.request(data = mapOf("arguments" to "id=1"))

    request.start(fixture.scopes, scope)

    verify(noOpTransaction, never()).setData(any(), any())
  }

  private class Fixture private constructor(scope: IScope?) {
    /** Whether [scopes] declines to start transactions, returning a no-op transaction instead. */
    var declinesTransactions = false

    val startedContexts = mutableListOf<TransactionContext>()
    val startedOptions = mutableListOf<TransactionOptions>()
    val startedTransactions = mutableListOf<ITransaction>()

    val scopes =
      mock<IScopes>().also { scopes ->
        whenever(scopes.startTransaction(any<TransactionContext>(), any<TransactionOptions>()))
          .thenAnswer {
            if (declinesTransactions) {
              NoOpTransaction.getInstance()
            } else {
              startedContexts += it.arguments[0] as TransactionContext
              startedOptions += it.arguments[1] as TransactionOptions
              val contexts = Contexts()
              mock<ITransaction>()
                .also { transaction ->
                  whenever(transaction.contexts).thenReturn(contexts)
                  doAnswer { call -> contexts.put(call.getArgument(0), call.getArgument<Any>(1)) }
                    .whenever(transaction)
                    .setContext(any(), any())
                }
                .also(startedTransactions::add)
            }
          }
        if (scope != null) {
          doAnswer { (it.arguments[0] as ScopeCallback).run(scope) }
            .whenever(scopes)
            .configureScope(any())
        }
      }

    /**
     * Calls the finished callback in the options that [transaction] was started with, if there is
     * one, as a transaction does while it's finishing.
     */
    fun runFinishedCallback(transaction: ITransaction) {
      val options = startedOptions[startedTransactions.indexOf(transaction)]
      options.transactionFinishedCallback?.execute(transaction)
    }

    fun request(
      newOptions: () -> TransactionOptions = ::TransactionOptions,
      data: Map<String, Any> = emptyMap(),
      contexts: Map<String, Any> = emptyMap(),
      viewNames: List<String>? = null,
    ): NavTransactionRequest =
      NavTransactionRequest(
        name = "/Checkout",
        newOptions = newOptions,
        data = data,
        contexts = contexts,
        viewNames = viewNames,
      )

    companion object {
      /** [scope] is the scope that `configureScope()` passes to its callback, if any. */
      fun create(declinesTransactions: Boolean = false, scope: IScope? = null): Fixture =
        Fixture(scope).also { it.declinesTransactions = declinesTransactions }
    }
  }
}

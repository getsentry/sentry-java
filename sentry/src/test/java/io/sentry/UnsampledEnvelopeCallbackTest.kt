package io.sentry

import com.google.common.truth.Truth.assertThat
import io.sentry.clientreport.ClientReportTestHelper
import io.sentry.clientreport.DiscardReason
import io.sentry.clientreport.DiscardedEvent
import io.sentry.protocol.SentryId
import io.sentry.protocol.SentryTransaction
import io.sentry.test.createTestScopes
import io.sentry.transport.ITransport
import kotlin.test.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

class UnsampledEnvelopeCallbackTest {

  private val transport = mock<ITransport>()
  private val received = mutableListOf<SentryEnvelope>()
  private val options =
    SentryOptions().apply {
      dsn = "https://key@sentry.io/proj"
      sampleRate = 0.0
      tracesSampleRate = 0.0
      setTransportFactory { _, _ -> transport }
      spanFactory = DefaultSpanFactory()
      setUnsampledEnvelopeCallback { envelope, _ -> received.add(envelope) }
    }

  private fun createScopes(): IScopes =
    createTestScopes(options).also { it.bindClient(SentryClient(options)) }

  private fun verifyNothingSentToSentry() {
    verify(transport, never()).send(any(), anyOrNull())
    verify(transport, never()).send(any())
  }

  private fun assertLost(vararg expected: Pair<DataCategory, Long>) {
    ClientReportTestHelper.assertClientReport(
      options.clientReportRecorder,
      expected.map { (category, count) ->
        DiscardedEvent(DiscardReason.SAMPLE_RATE.reason, category.category, count)
      },
    )
  }

  private fun captureTransactionWithChild() {
    val transaction = createScopes().startTransaction("name", "op")
    transaction.startChild("child").finish()
    transaction.finish()
  }

  @Test
  fun `receives unsampled errors, which are not sent to Sentry`() {
    val eventId = createScopes().captureException(RuntimeException("unsampled"))

    assertThat(eventId).isEqualTo(SentryId.EMPTY_ID)
    assertThat(received.single().items.single().header.type).isEqualTo(SentryItemType.Event)
    verifyNothingSentToSentry()
    assertLost(DataCategory.Error to 1)
  }

  @Test
  fun `receives unsampled transactions with their spans, which are not sent to Sentry`() {
    captureTransactionWithChild()

    val transaction: SentryTransaction? =
      received.single().items.single().getTransaction(options.serializer)
    assertThat(transaction!!.spans.map { it.op }).containsExactly("child")
    verifyNothingSentToSentry()
    assertLost(DataCategory.Transaction to 1, DataCategory.Span to 1)
  }

  @Test
  fun `does not receive what beforeSend and beforeSendTransaction drop`() {
    options.setBeforeSend { _, _ -> null }
    options.setBeforeSendTransaction { _, _ -> null }

    captureTransactionWithChild()

    assertThat(received).isEmpty()
    assertLost(DataCategory.Transaction to 1, DataCategory.Span to 1)
  }

  @Test
  fun `does not process unsampled transactions without a callback`() {
    var isProcessed = false
    options.unsampledEnvelopeCallback = null
    options.setBeforeSendTransaction { transaction, _ ->
      isProcessed = true
      transaction
    }

    captureTransactionWithChild()

    assertThat(isProcessed).isFalse()
    assertLost(DataCategory.Transaction to 1, DataCategory.Span to 1)
  }

  @Test
  fun `does not receive sampled errors and transactions`() {
    options.sampleRate = 1.0
    options.tracesSampleRate = 1.0

    createScopes().captureException(RuntimeException("sampled"))
    captureTransactionWithChild()

    assertThat(received).isEmpty()
  }

  @Test
  fun `receives transactions without a traces sample rate, which do not count as lost`() {
    options.tracesSampleRate = null

    captureTransactionWithChild()

    val transaction: SentryTransaction? =
      received.single().items.single().getTransaction(options.serializer)
    assertThat(transaction!!.spans.map { it.op }).containsExactly("child")
    verifyNothingSentToSentry()
    assertLost()
  }

  @Test
  fun `records no transactions without a traces sample rate and a callback`() {
    options.tracesSampleRate = null
    options.unsampledEnvelopeCallback = null

    assertThat(createScopes().startTransaction("name", "op").isNoOp).isTrue()
    assertThat(createScopes().continueTrace(null, null)).isNull()
  }

  @Test
  fun `trace headers have no sampling decision without a traces sample rate`() {
    options.tracesSampleRate = null
    val transaction =
      createScopes()
        .startTransaction(TransactionContext("name", "op", TracesSamplingDecision(true, 1.0)))

    assertThat(transaction.toSentryTrace().isSampled).isNull()
    assertThat(transaction.startChild("child").toSentryTrace().isSampled).isNull()
    val baggage = transaction.toBaggageHeader(null)!!.value
    assertThat(baggage).contains("sentry-sample_rand=")
    assertThat(baggage).doesNotContain("sentry-sampled=")
    assertThat(baggage).doesNotContain("sentry-sample_rate=")
  }

  @Test
  fun `trace headers keep the incoming decision without a traces sample rate`() {
    options.tracesSampleRate = null
    val traceId = "bc6d53f15eb88f4320054569b8c553d4"
    val incoming = "sentry-trace_id=$traceId,sentry-sampled=true,sentry-sample_rate=1"
    val scopes = createScopes()
    val context = scopes.continueTrace("$traceId-b72fa28504b07285-1", listOf(incoming))

    val transaction = scopes.startTransaction(context!!)

    assertThat(transaction.toSentryTrace().traceId.toString()).isEqualTo(traceId)
    assertThat(transaction.toSentryTrace().isSampled).isTrue()
    assertThat(transaction.startChild("child").toSentryTrace().isSampled).isTrue()
    assertThat(transaction.toBaggageHeader(null)!!.value).contains("sentry-sampled=true")
    transaction.finish()
    assertThat(received).hasSize(1)
    verifyNothingSentToSentry()
    assertLost()
  }
}

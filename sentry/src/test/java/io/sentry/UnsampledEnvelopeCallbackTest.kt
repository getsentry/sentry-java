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
}

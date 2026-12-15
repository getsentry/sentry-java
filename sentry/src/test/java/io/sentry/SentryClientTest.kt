package io.sentry

import com.google.common.truth.Truth.assertThat
import io.sentry.Scope.IWithPropagationContext
import io.sentry.SentryLevel.WARNING
import io.sentry.Session.State.Crashed
import io.sentry.cache.IEnvelopeCache
import io.sentry.clientreport.ClientReportTestHelper.Companion.assertClientReport
import io.sentry.clientreport.DiscardReason
import io.sentry.clientreport.DiscardedEvent
import io.sentry.exception.SentryEnvelopeException
import io.sentry.hints.AbnormalExit
import io.sentry.hints.ApplyScopeData
import io.sentry.hints.Backfillable
import io.sentry.hints.Cached
import io.sentry.hints.DiskFlushNotification
import io.sentry.hints.TransactionEnd
import io.sentry.internal.eventprocessor.SentryEventProcessor
import io.sentry.internal.hints.NonErrored
import io.sentry.logger.ILoggerBatchProcessor
import io.sentry.logger.ILoggerBatchProcessorFactory
import io.sentry.metrics.IMetricsBatchProcessor
import io.sentry.metrics.IMetricsBatchProcessorFactory
import io.sentry.protocol.Contexts
import io.sentry.protocol.DebugImage
import io.sentry.protocol.DebugMeta
import io.sentry.protocol.Feedback
import io.sentry.protocol.Mechanism
import io.sentry.protocol.Message
import io.sentry.protocol.Request
import io.sentry.protocol.SdkVersion
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryId
import io.sentry.protocol.SentryTransaction
import io.sentry.protocol.User
import io.sentry.protocol.ViewHierarchy
import io.sentry.test.callMethod
import io.sentry.test.getProperty
import io.sentry.test.injectForField
import io.sentry.transport.ITransport
import io.sentry.transport.ITransportGate
import io.sentry.util.HintUtils
import io.sentry.util.JsonSerializationUtils
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.Arrays
import java.util.LinkedList
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.check
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.msgpack.core.MessagePack

class SentryClientTest {

  @get:Rule val tmpDir = TemporaryFolder()

  class Fixture {
    var transport = mock<ITransport>()
    var factory = mock<ITransportFactory>()
    var loggerBatchProcessor = mock<ILoggerBatchProcessor>()
    var loggerBatchProcessorFactory = mock<ILoggerBatchProcessorFactory>()
    var metricsBatchProcessor = mock<IMetricsBatchProcessor>()
    var metricsBatchProcessorFactory = mock<IMetricsBatchProcessorFactory>()
    val logger = mock<ILogger>()
    val maxAttachmentSize: Long = (5 * 1024 * 1024).toLong()
    val scopes = mock<IScopes>()
    val sentryTracer: SentryTracer
    val profileChunk: ProfileChunk
    val profilingTraceFile = Files.createTempFile("trace", ".trace").toFile()

    var sentryOptions: SentryOptions =
      SentryOptions().apply {
        dsn = dsnString
        sdkVersion = SdkVersion("test", "1.2.3")
        isDebug = true
        setDiagnosticLevel(SentryLevel.DEBUG)
        setSerializer(JsonSerializer(this))
        setLogger(this@Fixture.logger)
        maxAttachmentSize = this@Fixture.maxAttachmentSize
        setTransportFactory(factory)
        logs.setLoggerBatchProcessorFactory(loggerBatchProcessorFactory)
        metrics.setMetricsBatchProcessorFactory(metricsBatchProcessorFactory)
        release = "0.0.1"
      }

    init {
      whenever(factory.create(any(), any())).thenReturn(transport)
      whenever(loggerBatchProcessorFactory.create(any(), any())).thenReturn(loggerBatchProcessor)
      whenever(metricsBatchProcessorFactory.create(any(), any())).thenReturn(metricsBatchProcessor)
      whenever(scopes.options).thenReturn(sentryOptions)
      sentryTracer =
        SentryTracer(
          TransactionContext("a-transaction", "op", TracesSamplingDecision(true)),
          scopes,
        )
      sentryTracer.startChild("a-span", "span 1").finish()
      profileChunk =
        ProfileChunk(
          SentryId(),
          SentryId(),
          profilingTraceFile,
          emptyMap(),
          1.0,
          ProfileChunk.PLATFORM_ANDROID,
          sentryOptions,
        )
    }

    var attachment = Attachment("hello".toByteArray(), "hello.txt", "text/plain", true)
    var attachment2 = Attachment("hello2".toByteArray(), "hello2.txt", "text/plain", true)
    var attachment3 = Attachment("hello3".toByteArray(), "hello3.txt", "text/plain", true)
    var profilingTraceData = ProfilingTraceData(profilingTraceFile, sentryTracer)
    var profilingNonExistingTraceData = ProfilingTraceData(File("non_existent.trace"), sentryTracer)

    fun getSut(optionsCallback: ((SentryOptions) -> Unit)? = null): SentryClient {
      optionsCallback?.invoke(sentryOptions)
      profilingTraceFile.writeText("sampledProfile")
      return SentryClient(sentryOptions)
    }
  }

  private val fixture = Fixture()

  @Test
  fun `when fixture is unchanged, client is enabled`() {
    val sut = fixture.getSut()
    assertTrue(sut.isEnabled)
  }

  @Test
  fun `when client is created, batch processors are created`() {
    val sut = fixture.getSut()

    verify(fixture.loggerBatchProcessorFactory).create(fixture.sentryOptions, sut)
    verify(fixture.metricsBatchProcessorFactory).create(fixture.sentryOptions, sut)
  }

  @Test
  fun `when dsn is an invalid string, client throws`() {
    fixture.sentryOptions.dsn = "invalid-dsn"
    assertFailsWith<IllegalArgumentException> { fixture.getSut() }
  }

  @Test
  fun `when dsn is null, client throws`() {
    fixture.sentryOptions.dsn = null
    assertFailsWith<IllegalArgumentException> { fixture.getSut() }
  }

  @Test
  fun `when dsn without private key is valid, client is enabled`() {
    fixture.sentryOptions.dsn = dsnString
    val sut = fixture.getSut()
    assertTrue(sut.isEnabled)
  }

  @Test
  fun `when dsn with secret is valid, client is enabled`() {
    fixture.sentryOptions.dsn = dsnStringLegacy
    val sut = fixture.getSut()
    assertTrue(sut.isEnabled)
  }

  @Test
  fun `when client is closed with isRestarting false, transport waits`() {
    val sut = fixture.getSut()
    assertTrue(sut.isEnabled)
    sut.close(false)
    assertNotEquals(0, fixture.sentryOptions.shutdownTimeoutMillis)
    verify(fixture.transport).flush(eq(fixture.sentryOptions.shutdownTimeoutMillis))
    verify(fixture.loggerBatchProcessor).flush(eq(fixture.sentryOptions.shutdownTimeoutMillis))
    verify(fixture.metricsBatchProcessor).flush(eq(fixture.sentryOptions.shutdownTimeoutMillis))
    verify(fixture.transport).close(eq(false))
    verify(fixture.loggerBatchProcessor).close(eq(false))
    verify(fixture.metricsBatchProcessor).close(eq(false))
  }

  @Test
  fun `when client is closed with isRestarting true, transport does not wait`() {
    val sut = fixture.getSut()
    assertTrue(sut.isEnabled)
    sut.close(true)
    verify(fixture.transport).flush(eq(0))
    verify(fixture.loggerBatchProcessor).flush(eq(0))
    verify(fixture.metricsBatchProcessor).flush(eq(0))
    verify(fixture.transport).close(eq(true))
    verify(fixture.loggerBatchProcessor).close(eq(true))
    verify(fixture.metricsBatchProcessor).close(eq(true))
  }

  @Test
  fun `when client is closed, client gets disabled`() {
    val sut = fixture.getSut()
    assertTrue(sut.isEnabled)
    sut.close()
    assertFalse(sut.isEnabled)
  }

  @Test
  fun `when beforeSend is set, callback is invoked`() {
    var invoked = false
    fixture.sentryOptions.setBeforeSend { e, _ ->
      invoked = true
      e
    }
    val sut = fixture.getSut()
    sut.captureEvent(SentryEvent())
    assertTrue(invoked)
  }

  @Test
  fun `when beforeSend is returns null, event is dropped`() {
    fixture.sentryOptions.setBeforeSend { _: SentryEvent, _: Any? -> null }
    val sut = fixture.getSut()
    val event = SentryEvent()
    sut.captureEvent(event)
    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Error.category, 1)),
    )
  }

  @Test
  fun `when beforeSend is returns new instance, new instance is sent`() {
    val expected = SentryEvent().apply { setTag("test", "test") }
    fixture.sentryOptions.setBeforeSend { _, _ -> expected }
    val sut = fixture.getSut()
    val actual = SentryEvent()
    sut.captureEvent(actual)
    verify(fixture.transport)
      .send(
        check {
          val event = getEventFromData(it.items.first().data)
          assertEquals("test", event.tags!!["test"])
        },
        anyOrNull(),
      )
    verifyNoMoreInteractions(fixture.transport)
  }

  @Test
  fun `when beforeSend throws an exception, event is dropped`() {
    val exception = Exception("test")
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()

    fixture.sentryOptions.setBeforeSend { _, _ -> throw exception }
    fixture.sentryOptions.onDiscard = onDiscardMock
    val sut = fixture.getSut()
    val actual = SentryEvent()
    val id = sut.captureEvent(actual)

    assertEquals(SentryId.EMPTY_ID, id)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Error.category, 1)),
    )
    verify(onDiscardMock).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Error, 1)
  }

  @Test
  fun `when beforeSend captures another event, the nested capture is dropped and does not recurse`() {
    var invocations = 0
    lateinit var sut: SentryClient
    fixture.sentryOptions.setBeforeSend { e, _ ->
      invocations++
      sut.captureEvent(SentryEvent())
      e
    }
    sut = fixture.getSut()

    sut.captureEvent(SentryEvent())

    // Callback runs only for the outer event; the nested capture is dropped before its callback.
    assertEquals(1, invocations)
    verify(fixture.transport, times(1)).send(any(), anyOrNull())
  }

  @Test
  fun `when beforeSend captures a log, the nested log is dropped`() {
    val scope = createScope()
    lateinit var sut: SentryClient
    fixture.sentryOptions.setBeforeSend { e, _ ->
      sut.captureLog(
        SentryLogEvent(SentryId(), SentryNanotimeDate(), "nested", SentryLogLevel.WARN),
        scope,
      )
      e
    }
    sut = fixture.getSut()

    sut.captureEvent(SentryEvent())

    // The shared guard spans capture types: a log emitted from beforeSend is dropped too.
    verify(fixture.loggerBatchProcessor, never()).add(any())
    verify(fixture.transport, times(1)).send(any(), anyOrNull())
  }

  @Test
  fun `when beforeSendLog logs again, the nested log is dropped and does not recurse`() {
    val scope = createScope()
    var invocations = 0
    lateinit var sut: SentryClient
    fixture.sentryOptions.logs.setBeforeSend { l ->
      invocations++
      sut.captureLog(
        SentryLogEvent(SentryId(), SentryNanotimeDate(), "nested", SentryLogLevel.WARN),
        scope,
      )
      l
    }
    sut = fixture.getSut()

    sut.captureLog(
      SentryLogEvent(SentryId(), SentryNanotimeDate(), "outer", SentryLogLevel.WARN),
      scope,
    )

    assertEquals(1, invocations)
    verify(fixture.loggerBatchProcessor, times(1)).add(any())
  }

  @Test
  fun `when beforeSend captures feedback before an event, the guard is not cleared prematurely`() {
    val scope = createScope()
    var invocations = 0
    lateinit var sut: SentryClient
    fixture.sentryOptions.setBeforeSend { e, _ ->
      invocations++
      // Capturing feedback must not clear the re-entrancy guard for captures that follow it in the
      // same callback, otherwise the captureEvent below would recurse.
      sut.captureFeedback(Feedback("feedback"), null, scope)
      sut.captureEvent(SentryEvent())
      e
    }
    sut = fixture.getSut()

    sut.captureEvent(SentryEvent())

    assertEquals(1, invocations)
    verify(fixture.transport, times(1)).send(any(), anyOrNull())
  }

  @Test
  fun `when beforeSendFeedback captures feedback again, the nested capture is dropped and does not recurse`() {
    val scope = createScope()
    var invocations = 0
    lateinit var sut: SentryClient
    fixture.sentryOptions.setBeforeSendFeedback { e, _ ->
      invocations++
      sut.captureFeedback(Feedback("nested"), null, scope)
      e
    }
    sut = fixture.getSut()

    sut.captureFeedback(Feedback("outer"), null, scope)

    assertEquals(1, invocations)
  }

  @Test
  fun `when beforeSendLog is set, callback is invoked`() {
    val scope = createScope()
    var invoked = false
    fixture.sentryOptions.logs.setBeforeSend { l ->
      invoked = true
      l
    }
    val sut = fixture.getSut()
    sut.captureLog(
      SentryLogEvent(SentryId(), SentryNanotimeDate(), "message", SentryLogLevel.WARN),
      scope,
    )
    assertTrue(invoked)
  }

  @Test
  fun `when beforeSendLog returns null, log is dropped`() {
    val scope = createScope()
    fixture.sentryOptions.logs.setBeforeSend { _: SentryLogEvent -> null }
    val sut = fixture.getSut()
    sut.captureLog(
      SentryLogEvent(SentryId(), SentryNanotimeDate(), "message", SentryLogLevel.WARN),
      scope,
    )
    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.LogItem.category, 1),
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.LogByte.category, 109),
      ),
    )
  }

  @Test
  fun `when beforeSendLog throws an exception, log is dropped`() {
    val scope = createScope()
    val exception = Exception("test")
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()

    fixture.sentryOptions.logs.setBeforeSend { _ -> throw exception }
    fixture.sentryOptions.onDiscard = onDiscardMock
    val sut = fixture.getSut()
    sut.captureLog(
      SentryLogEvent(SentryId(), SentryNanotimeDate(), "message", SentryLogLevel.WARN),
      scope,
    )

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.LogItem.category, 1),
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.LogByte.category, 109),
      ),
    )
    verify(onDiscardMock).execute(DiscardReason.CALLBACK_ERROR, DataCategory.LogItem, 1)
    verify(onDiscardMock).execute(DiscardReason.CALLBACK_ERROR, DataCategory.LogByte, 109)
  }

  @Test
  fun `when log is dropped by event processor, log byte discard is recorded`() {
    val scope = createScope()
    val logEvent = SentryLogEvent(SentryId(), SentryNanotimeDate(), "message", SentryLogLevel.WARN)
    val logEventNumberOfBytes =
      JsonSerializationUtils.byteSizeOf(
        fixture.sentryOptions.serializer,
        fixture.sentryOptions.logger,
        logEvent,
      )
    scope.addEventProcessor(
      object : EventProcessor {
        override fun process(event: SentryLogEvent): SentryLogEvent? = null
      },
    )

    val sut = fixture.getSut()
    sut.captureLog(logEvent, scope)

    verify(fixture.loggerBatchProcessor, never()).add(any())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.LogItem.category, 1),
        DiscardedEvent(
          DiscardReason.EVENT_PROCESSOR.reason,
          DataCategory.LogByte.category,
          logEventNumberOfBytes,
        ),
      ),
    )
  }

  @Test
  fun `throwing log processor drops log and stops callbacks`() {
    val scope = createScope()
    val logEvent = SentryLogEvent(SentryId(), SentryNanotimeDate(), "message", SentryLogLevel.WARN)
    val logEventNumberOfBytes =
      JsonSerializationUtils.byteSizeOf(
        fixture.sentryOptions.serializer,
        fixture.sentryOptions.logger,
        logEvent,
      )
    val throwingProcessor = mock<EventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.Logs.BeforeSendLogCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    whenever(throwingProcessor.process(any<SentryLogEvent>()))
      .thenThrow(IllegalStateException("test"))
    scope.addEventProcessor(throwingProcessor)
    scope.addEventProcessor(nextProcessor)
    fixture.sentryOptions.logs.beforeSend = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard

    fixture.getSut().captureLog(logEvent, scope)

    verify(nextProcessor, never()).process(any<SentryLogEvent>())
    verify(beforeSend, never()).execute(any())
    verify(fixture.loggerBatchProcessor, never()).add(any())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.LogItem.category, 1),
        DiscardedEvent(
          DiscardReason.CALLBACK_ERROR.reason,
          DataCategory.LogByte.category,
          logEventNumberOfBytes,
        ),
      ),
    )
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.LogItem, 1)
    verify(onDiscard)
      .execute(DiscardReason.CALLBACK_ERROR, DataCategory.LogByte, logEventNumberOfBytes)
  }

  @Test
  fun `when beforeSendLog is returns new instance, new instance is sent`() {
    val scope = createScope()
    val expected =
      SentryLogEvent(SentryId(), SentryNanotimeDate(), "expected message", SentryLogLevel.WARN)
    fixture.sentryOptions.logs.setBeforeSend { _ -> expected }
    val sut = fixture.getSut()
    val batchProcessor = mock<ILoggerBatchProcessor>()
    sut.injectForField("loggerBatchProcessor", batchProcessor)
    val actual =
      SentryLogEvent(SentryId(), SentryNanotimeDate(), "actual message", SentryLogLevel.WARN)
    sut.captureLog(actual, scope)
    verify(batchProcessor).add(check { assertEquals("expected message", it.body) })
    verifyNoMoreInteractions(batchProcessor)
  }

  @Test
  fun `when beforeSendMetric is set, callback is invoked`() {
    val scope = createScope()
    var invoked = false
    fixture.sentryOptions.metrics.setBeforeSend { m, hint ->
      invoked = true
      m
    }
    val sut = fixture.getSut()
    sut.captureMetric(
      SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "name", "gauge", 123.0),
      scope,
      null,
    )
    assertTrue(invoked)
  }

  @Test
  fun `when beforeSendMetric returns null, metric is dropped`() {
    val scope = createScope()
    fixture.sentryOptions.metrics.setBeforeSend { _: SentryMetricsEvent, hint -> null }
    val sut = fixture.getSut()
    sut.captureMetric(
      SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "name", "gauge", 123.0),
      scope,
      null,
    )
    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.TraceMetric.category, 1),
        DiscardedEvent(
          DiscardReason.BEFORE_SEND.reason,
          DataCategory.TraceMetricByte.category,
          120,
        ),
      ),
    )
  }

  @Test
  fun `when beforeSendMetric throws an exception, metric is dropped`() {
    val scope = createScope()
    val exception = Exception("test")
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()

    fixture.sentryOptions.metrics.setBeforeSend { _, _ -> throw exception }
    fixture.sentryOptions.onDiscard = onDiscardMock
    val sut = fixture.getSut()
    sut.captureMetric(
      SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "name", "gauge", 123.0),
      scope,
      null,
    )

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.TraceMetric.category, 1),
        DiscardedEvent(
          DiscardReason.CALLBACK_ERROR.reason,
          DataCategory.TraceMetricByte.category,
          120,
        ),
      ),
    )
    verify(onDiscardMock).execute(DiscardReason.CALLBACK_ERROR, DataCategory.TraceMetric, 1)
    verify(onDiscardMock).execute(DiscardReason.CALLBACK_ERROR, DataCategory.TraceMetricByte, 120)
  }

  @Test
  fun `when metric is dropped by event processor, metric byte discard is recorded`() {
    val scope = createScope()
    val metricsEvent = SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "name", "gauge", 123.0)
    val metricsEventNumberOfBytes =
      JsonSerializationUtils.byteSizeOf(
        fixture.sentryOptions.serializer,
        fixture.sentryOptions.logger,
        metricsEvent,
      )
    scope.addEventProcessor(
      object : EventProcessor {
        override fun process(event: SentryMetricsEvent, hint: Hint): SentryMetricsEvent? = null
      },
    )

    val sut = fixture.getSut()
    sut.captureMetric(metricsEvent, scope, null)

    verify(fixture.metricsBatchProcessor, never()).add(any())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.TraceMetric.category, 1),
        DiscardedEvent(
          DiscardReason.EVENT_PROCESSOR.reason,
          DataCategory.TraceMetricByte.category,
          metricsEventNumberOfBytes,
        ),
      ),
    )
  }

  @Test
  fun `throwing metric processor drops metric and stops callbacks`() {
    val scope = createScope()
    val metricsEvent = SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "name", "gauge", 123.0)
    val metricsEventNumberOfBytes =
      JsonSerializationUtils.byteSizeOf(
        fixture.sentryOptions.serializer,
        fixture.sentryOptions.logger,
        metricsEvent,
      )
    val throwingProcessor = mock<EventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.Metrics.BeforeSendMetricCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    whenever(throwingProcessor.process(any<SentryMetricsEvent>(), anyOrNull()))
      .thenThrow(IllegalStateException("test"))
    scope.addEventProcessor(throwingProcessor)
    scope.addEventProcessor(nextProcessor)
    fixture.sentryOptions.metrics.beforeSend = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard

    fixture.getSut().captureMetric(metricsEvent, scope, null)

    verify(nextProcessor, never()).process(any<SentryMetricsEvent>(), anyOrNull())
    verify(beforeSend, never()).execute(any(), anyOrNull())
    verify(fixture.metricsBatchProcessor, never()).add(any())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(
          DiscardReason.CALLBACK_ERROR.reason,
          DataCategory.TraceMetric.category,
          1,
        ),
        DiscardedEvent(
          DiscardReason.CALLBACK_ERROR.reason,
          DataCategory.TraceMetricByte.category,
          metricsEventNumberOfBytes,
        ),
      ),
    )
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.TraceMetric, 1)
    verify(onDiscard)
      .execute(
        DiscardReason.CALLBACK_ERROR,
        DataCategory.TraceMetricByte,
        metricsEventNumberOfBytes,
      )
  }

  @Test
  fun `when beforeSendMetric is returns new instance, new instance is sent`() {
    val scope = createScope()
    val expected =
      SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "expected name", "gauge", 123.0)
    fixture.sentryOptions.metrics.setBeforeSend { _, hint -> expected }
    val sut = fixture.getSut()
    val batchProcessor = mock<IMetricsBatchProcessor>()
    sut.injectForField("metricsBatchProcessor", batchProcessor)
    val actual =
      SentryMetricsEvent(SentryId(), SentryNanotimeDate(), "actual name", "counter", 97.0)
    sut.captureMetric(actual, scope, null)
    verify(batchProcessor).add(check { assertEquals("expected name", it.name) })
    verifyNoMoreInteractions(batchProcessor)
  }

  @Test
  fun `when event captured with hint, hint passed to connection`() {
    val event = SentryEvent()
    fixture.sentryOptions.environment = "not to be applied"
    val sut = fixture.getSut()

    val hints = HintUtils.createWithTypeCheckHint(Object())
    sut.captureEvent(event, hints)
    verify(fixture.transport).send(any(), eq(hints))
  }

  @Test
  fun `when captureMessage is called, sentry event contains formatted message`() {
    var sentEvent: SentryEvent? = null
    fixture.sentryOptions.setBeforeSend { e, _ ->
      sentEvent = e
      e
    }
    val sut = fixture.getSut()
    val actual = "actual message"
    sut.callMethod(
      "captureMessage",
      parameterTypes = arrayOf(String::class.java, SentryLevel::class.java, IScope::class.java),
      actual,
      null,
      null,
    )
    assertEquals(actual, sentEvent!!.message!!.formatted)
  }

  @Test
  fun `when captureMessage is called, sentry event contains level`() {
    var sentEvent: SentryEvent? = null
    fixture.sentryOptions.setBeforeSend { e, _ ->
      sentEvent = e
      e
    }
    val sut = fixture.getSut()
    sut.callMethod(
      "captureMessage",
      parameterTypes = arrayOf(String::class.java, SentryLevel::class.java),
      null,
      SentryLevel.DEBUG,
    )
    assertEquals(SentryLevel.DEBUG, sentEvent!!.level)
  }

  @Test
  fun `when event has release, value from options not applied`() {
    val event = SentryEvent()
    val expected = "original"
    fixture.sentryOptions.environment = "not to be applied"
    event.release = expected
    val sut = fixture.getSut()
    sut.captureEvent(event)
    assertEquals(expected, event.release)
  }

  @Test
  fun `when event doesn't have release, value from options applied`() {
    val event = SentryEvent()
    val expected = "original"
    fixture.sentryOptions.release = expected
    val sut = fixture.getSut()
    sut.captureEvent(event)
    assertEquals(expected, event.release)
  }

  @Test
  fun `when scope has environment, it takes precedence over options`() {
    val event = SentryEvent()
    val scope = createScope()
    scope.environment = "from-scope"
    fixture.sentryOptions.environment = "from-options"
    val sut = fixture.getSut()
    sut.captureEvent(event, scope)
    assertEquals("from-scope", event.environment)
  }

  @Test
  fun `when event has environment, scope environment not applied`() {
    val event = SentryEvent()
    event.environment = "from-event"
    val scope = createScope()
    scope.environment = "from-scope"
    val sut = fixture.getSut()
    sut.captureEvent(event, scope)
    assertEquals("from-event", event.environment)
  }

  @Test
  fun `when scope has no environment, value from options applied`() {
    val event = SentryEvent()
    val scope = createScope()
    fixture.sentryOptions.environment = "from-options"
    val sut = fixture.getSut()
    sut.captureEvent(event, scope)
    assertEquals("from-options", event.environment)
  }

  @Test
  fun `when captureEvent with scope, event should have its data if not set`() {
    val event = SentryEvent()
    val scope = createScope()

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)
    assertEquals("message", event.breadcrumbs!![0].message)
    assertNotNull(event.extras) { assertEquals("extra", it["extra"]) }
    assertEquals("tags", event.tags!!["tags"])
    assertNotNull(event.fingerprints) { assertEquals("fp", it[0]) }
    assertNotNull(event.user) { assertEquals("id", it.id) }
    assertEquals(SentryLevel.FATAL, event.level)
    assertNotNull(event.request) { assertEquals("post", it.method) }
  }

  @Test
  fun `when captureEvent applies scope tags and extras, event map containers are copied`() {
    val event = SentryEvent()
    val scope = createScope()

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)
    val eventTags = event.tags!!
    val eventExtras = event.extras!!

    scope.setTag("newTag", "newValue")
    scope.setExtra("newExtra", "newValue")

    assertFalse(eventTags.containsKey("newTag"))
    assertFalse(eventExtras.containsKey("newExtra"))
  }

  @Test
  fun `when breadcrumbs are not empty, sort them out by date`() {
    val b1 = Breadcrumb(DateUtils.getDateTime("2020-03-27T08:52:58.001Z"))
    val b2 = Breadcrumb(DateUtils.getDateTime("2020-03-27T08:52:58.002Z"))
    val scope =
      Scope(SentryOptions()).apply {
        addBreadcrumb(b2)
        addBreadcrumb(b1)
      }

    val sut = fixture.getSut()

    val b3 = Breadcrumb(DateUtils.getDateTime("2020-03-27T08:52:58.003Z"))
    val event = SentryEvent().apply { breadcrumbs = mutableListOf(b3) }

    sut.captureEvent(event, scope)

    assertNotNull(event.breadcrumbs) {
      assertSame(b1, it[0])
      assertSame(b2, it[1])
      assertSame(b3, it[2])
    }
  }

  @Test
  fun `when event is cached, scope breadcrumbs are not merged into the event breadcrumbs`() {
    val scopeCrumb = Breadcrumb(DateUtils.getDateTime("2020-03-27T08:52:58.001Z"))
    val scope = Scope(SentryOptions()).apply { addBreadcrumb(scopeCrumb) }

    val sut = fixture.getSut()

    val eventCrumb = Breadcrumb(DateUtils.getDateTime("2020-03-27T08:52:58.003Z"))
    val event = SentryEvent().apply { breadcrumbs = mutableListOf(eventCrumb) }

    val hints = HintUtils.createWithTypeCheckHint(CachedHint())
    sut.captureEvent(event, scope, hints)

    assertNotNull(event.breadcrumbs) {
      assertEquals(1, it.size)
      assertSame(eventCrumb, it[0])
    }
  }

  @Test
  fun `when transaction is cached, scope breadcrumbs are not merged into the transaction breadcrumbs`() {
    val sut = fixture.getSut()
    val scope = Scope(fixture.sentryOptions)
    scope.addBreadcrumb(Breadcrumb("from scope"))

    val transaction = SentryTransaction(fixture.sentryTracer)
    transaction.breadcrumbs = mutableListOf(Breadcrumb("from transaction"))

    val hints = HintUtils.createWithTypeCheckHint(CachedHint())
    sut.captureTransaction(transaction, scope, hints)

    verify(fixture.transport)
      .send(
        check { envelope ->
          val sent = envelope.items.first().getTransaction(fixture.sentryOptions.serializer)
          assertNotNull(sent) {
            assertNotNull(it.breadcrumbs) { breadcrumbs ->
              assertEquals(1, breadcrumbs.size)
              assertEquals("from transaction", breadcrumbs.first().message)
            }
          }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `when captureEvent with scope, event data has priority over scope but level and it should append extras, tags and breadcrumbs`() {
    val event = createEvent()

    val scope = createScope()

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)

    // breadcrumbs are appending
    assertNotNull(event.breadcrumbs) {
      assertEquals("eventMessage", it[0].message)
      assertEquals("message", it[1].message)
    }

    // extras are appending
    assertNotNull(event.extras) {
      assertEquals("eventExtra", it["eventExtra"])
      assertEquals("extra", it["extra"])
    }

    // tags are appending
    assertNotNull(event.tags) {
      assertEquals("eventTag", it["eventTag"])
      assertEquals("tags", it["tags"])
    }

    // fingerprint is replaced
    assertNotNull(event.fingerprints) {
      assertEquals("eventFp", it[0])
      assertEquals(1, it.size)
    }

    assertEquals("eventTransaction", event.transaction)

    assertNotNull(event.user) { assertEquals("eventId", it.id) }

    assertEquals(SentryLevel.FATAL, event.level)
  }

  @Test
  fun `when captureEvent with scope, event extras and tags are only append if key is absent`() {
    val event = createEvent()

    val scope = createScope()
    scope.setExtra("eventExtra", "extra")
    scope.setTag("eventTag", "tags")

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)

    // extras are appending
    assertNotNull(event.extras) { assertEquals("eventExtra", it["eventExtra"]) }

    // tags are appending
    assertNotNull(event.tags) { assertEquals("eventTag", it["eventTag"]) }
  }

  @Test
  fun `when captureEvent with scope, event should have its level if set`() {
    val event = SentryEvent()
    event.level = SentryLevel.DEBUG
    val scope = createScope()

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)
    assertEquals(SentryLevel.FATAL, event.level)
  }

  @Test
  fun `when captureEvent with sampling, some events not captured`() {
    fixture.sentryOptions.sampleRate = 0.000000001
    val sut = fixture.getSut()

    val allEvents = 10
    (0..allEvents).forEach { _ -> sut.captureEvent(SentryEvent()) }
    assertTrue(allEvents > mockingDetails(fixture.transport).invocations.size)
  }

  @Test
  fun `events dropped by sampling are recorded as lost`() {
    fixture.sentryOptions.sampleRate = 0.000000001
    val sut = fixture.getSut()

    sut.captureEvent(SentryEvent())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.SAMPLE_RATE.reason, DataCategory.Error.category, 1)),
    )
  }

  @Test
  fun `when captureEvent without sampling, all events are captured`() {
    fixture.sentryOptions.sampleRate = null
    val sut = fixture.getSut()

    val allEvents = 10
    (0..allEvents).forEach { _ -> sut.captureEvent(SentryEvent()) }
    assertEquals(
      allEvents,
      mockingDetails(fixture.transport).invocations.size - 1,
    ) // 1 extra invocation outside .send()
  }

  @Test
  fun `when captureEvent with attachments`() {
    val event = createEvent()

    fixture.getSut().captureEvent(event, createScopeWithAttachments())

    verifyAttachmentsInEnvelope(event.eventId)
  }

  @Test
  fun `when captureCheckIn, envelope is sent`() {
    val sut = fixture.getSut()

    sut.captureCheckIn(checkIn, null, null)

    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(checkIn.checkInId, actual.header.eventId)
          assertEquals(fixture.sentryOptions.sdkVersion, actual.header.sdkVersion)

          assertEquals(1, actual.items.count())
          val item = actual.items.first()
          assertEquals(SentryItemType.CheckIn, item.header.type)
          assertEquals("application/json", item.header.contentType)

          assertEnvelopeItemDataForCheckIn(item)
        },
        any<Hint>(),
      )
  }

  @Test
  fun `when captureCheckIn, scope environment takes precedence over options`() {
    val scope = Scope(fixture.sentryOptions).apply { environment = "scope-environment" }
    val sut = fixture.getSut { it.environment = "options-environment" }

    sut.captureCheckIn(checkIn, scope, null)

    assertEquals("scope-environment", checkIn.environment)
  }

  @Test
  fun `when captureCheckIn, envelope is sent if ignored slug does not match`() {
    val sut = fixture.getSut { options -> options.setIgnoredCheckIns(listOf("non_matching_slug")) }

    sut.captureCheckIn(checkIn, null, null)

    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(checkIn.checkInId, actual.header.eventId)
          assertEquals(fixture.sentryOptions.sdkVersion, actual.header.sdkVersion)

          assertEquals(1, actual.items.count())
          val item = actual.items.first()
          assertEquals(SentryItemType.CheckIn, item.header.type)
          assertEquals("application/json", item.header.contentType)

          assertEnvelopeItemDataForCheckIn(item)
        },
        any<Hint>(),
      )
  }

  @Test
  fun `when captureCheckIn, envelope is not sent if slug is ignored`() {
    val sut = fixture.getSut { options -> options.setIgnoredCheckIns(listOf("some_slug")) }

    sut.captureCheckIn(checkIn, null, null)

    verify(fixture.transport, never()).send(any(), any<Hint>())
  }

  private fun assertEnvelopeItemDataForCheckIn(item: SentryEnvelopeItem) {
    val stream = ByteArrayOutputStream()
    val writer = stream.bufferedWriter(Charset.forName("UTF-8"))
    fixture.sentryOptions.serializer.serialize(checkIn, writer)
    val expectedData = stream.toByteArray()
    assertTrue(Arrays.equals(expectedData, item.data))
  }

  @Test
  fun `when captureCheckIn and connection throws, log exception`() {
    val sut = fixture.getSut()

    val exception = IOException("No connection")
    whenever(fixture.transport.send(any(), any())).thenThrow(exception)

    val logger = mock<ILogger>()
    fixture.sentryOptions.setLogger(logger)

    sut.captureCheckIn(checkIn, null, null)

    verify(logger)
      .log(SentryLevel.WARNING, exception, "Capturing check-in %s failed.", checkIn.checkInId)
  }

  @Test
  fun `when hint is Cached, scope is not applied`() {
    val sut = fixture.getSut()

    val event = SentryEvent()
    val scope = Scope(SentryOptions())
    scope.level = SentryLevel.FATAL

    val hints = HintUtils.createWithTypeCheckHint(mock<Cached>())
    sut.captureEvent(event, scope, hints)

    assertNotEquals(scope.level, event.level)
  }

  @Test
  fun `when hint is not Cached, scope is applied`() {
    val sut = fixture.getSut()

    val event = SentryEvent()
    val scope = Scope(SentryOptions())
    scope.level = SentryLevel.FATAL

    val hints = HintUtils.createWithTypeCheckHint(Object())
    sut.captureEvent(event, scope, hints)

    assertEquals(scope.level, event.level)
  }

  @Test
  fun `when hint is ApplyScopeData, scope is applied`() {
    val sut = fixture.getSut()

    val event = SentryEvent()
    val scope = Scope(SentryOptions())
    scope.level = SentryLevel.FATAL

    val hints = HintUtils.createWithTypeCheckHint(mock<ApplyScopeData>())
    sut.captureEvent(event, scope, hints)

    assertEquals(scope.level, event.level)
  }

  @Test
  fun `when hint is Cached but also ApplyScopeData, scope is applied`() {
    val sut = fixture.getSut()

    val event = SentryEvent()
    val scope = Scope(SentryOptions())
    scope.level = SentryLevel.FATAL

    val hints = HintUtils.createWithTypeCheckHint(CustomCachedApplyScopeDataHint())
    sut.captureEvent(event, scope, hints)

    assertEquals(scope.level, event.level)
  }

  @Test
  fun `when hint is Cached, scope attachments are not added to avoid duplication`() {
    val sut = fixture.getSut()

    val event = createEvent()
    val scope = createScopeWithAttachments()

    val hints = HintUtils.createWithTypeCheckHint(CustomCachedApplyScopeDataHint())
    sut.captureEvent(event, scope, hints)

    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(0, actual.items.count { it.header.type == SentryItemType.Attachment })
        },
        anyOrNull(),
      )
  }

  @Test
  fun `when transport factory is NoOp, it should initialize it`() {
    fixture.sentryOptions.setTransportFactory(NoOpTransportFactory.getInstance())
    fixture.getSut()
    assertTrue(fixture.sentryOptions.transportFactory is AsyncHttpTransportFactory)
  }

  @Test
  fun `a client built on reused options uses its own envelope cache, not the previous client's`() {
    val sentryOptions = SentryOptions().apply { dsn = dsnString }
    SentryClient(sentryOptions, mock<IEnvelopeCache>())
    val envelopeCache = mock<IEnvelopeCache>()

    val sut = SentryClient(sentryOptions, envelopeCache)

    val transport = sut.getProperty<ITransport>("transport")
    assertSame(envelopeCache, transport.getProperty<IEnvelopeCache>("envelopeCache"))
  }

  @Test
  fun `when transport factory is set on options, it should use the custom transport factory`() {
    val sentryOptions: SentryOptions = SentryOptions().apply { dsn = dsnString }
    val transportFactory = mock<ITransportFactory>()
    sentryOptions.setTransportFactory(transportFactory)

    SentryClient(sentryOptions)

    assertEquals(transportFactory, sentryOptions.transportFactory)
  }

  @Test
  fun `when transport gate is set on options, it should use the custom transport gate`() {
    val sentryOptions: SentryOptions = SentryOptions().apply { dsn = dsnString }
    val transportGate = CustomTransportGate()
    sentryOptions.setTransportGate(transportGate)

    SentryClient(sentryOptions)

    assertEquals(transportGate, sentryOptions.transportGate)
  }

  @Test
  fun `when transport gate is null, it should init an always on transport gate`() {
    val sentryOptions: SentryOptions = SentryOptions().apply { dsn = dsnString }

    SentryClient(sentryOptions)

    assertNotNull(sentryOptions.transportGate)
    assertTrue(sentryOptions.transportGate.isConnected)
  }

  @Test
  fun `when scope has event processors, they should be applied`() {
    val event = SentryEvent()
    val scope = createScope()
    val processor = mock<EventProcessor>()
    whenever(processor.process(any<SentryEvent>(), anyOrNull())).thenReturn(event)
    scope.addEventProcessor(processor)

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)
    verify(processor).process(eq(event), anyOrNull())
  }

  @Test
  fun `when scope has event processors, apply for transactions`() {
    val transaction = SentryTransaction(fixture.sentryTracer)
    val scope = createScope()
    val processor = mock<EventProcessor>()
    whenever(processor.process(any<SentryTransaction>(), anyOrNull())).thenReturn(transaction)
    scope.addEventProcessor(processor)

    val sut = fixture.getSut()

    sut.captureTransaction(transaction, scope, null)
    verify(processor).process(eq(transaction), anyOrNull())
  }

  @Test
  fun `when options have event processors, they should be applied`() {
    val processor = mock<EventProcessor>()
    fixture.sentryOptions.addEventProcessor(processor)

    val event = SentryEvent()

    fixture.getSut().captureEvent(event)
    verify(processor).process(eq(event), anyOrNull())
  }

  @Test
  fun `when options have event processors, apply for transactions`() {
    val processor = mock<EventProcessor>()
    fixture.sentryOptions.addEventProcessor(processor)

    val transaction = SentryTransaction(fixture.sentryTracer)

    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())
    verify(processor).process(eq(transaction), anyOrNull())
  }

  @Test
  fun `transaction dropped by global event processor is recorded`() {
    fixture.sentryOptions.addEventProcessor(DropEverythingEventProcessor())

    val transaction = SentryTransaction(fixture.sentryTracer)

    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Span.category, 2),
      ),
    )
  }

  @Test
  fun `throwing transaction processor drops transaction and stops callbacks`() {
    val throwingProcessor = mock<EventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.BeforeSendTransactionCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    whenever(throwingProcessor.process(any<SentryTransaction>(), anyOrNull()))
      .thenThrow(IllegalStateException("test"))
    fixture.sentryOptions.addEventProcessor(throwingProcessor)
    fixture.sentryOptions.addEventProcessor(nextProcessor)
    fixture.sentryOptions.beforeSendTransaction = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard

    val id =
      fixture
        .getSut()
        .captureTransaction(
          SentryTransaction(fixture.sentryTracer),
          fixture.sentryTracer.traceContext(),
        )

    assertThat(id).isEqualTo(SentryId.EMPTY_ID)
    verify(nextProcessor, never()).process(any<SentryTransaction>(), anyOrNull())
    verify(beforeSend, never()).execute(any(), anyOrNull())
    verify(fixture.transport, never()).send(any(), anyOrNull())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Span.category, 2),
      ),
    )
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Transaction, 1)
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Span, 2)
  }

  @Test
  fun `transaction dropped by ignoredTransactions is recorded`() {
    fixture.sentryOptions.setIgnoredTransactions(listOf("a-transaction"))

    val transaction = SentryTransaction(fixture.sentryTracer)

    val eventId =
      fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Span.category, 2),
      ),
    )

    assertEquals(SentryId.EMPTY_ID, eventId)
  }

  @Test
  fun `transaction dropped by ignoredTransactions with regex is recorded`() {
    fixture.sentryOptions.setIgnoredTransactions(listOf("a.*action"))

    val transaction = SentryTransaction(fixture.sentryTracer)

    val eventId =
      fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Span.category, 2),
      ),
    )

    assertEquals(SentryId.EMPTY_ID, eventId)
  }

  @Test
  fun `server transaction with default ignored HTTP status is dropped before callbacks`() {
    val processor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.BeforeSendTransactionCallback>()
    val replayController = mock<ReplayController>()
    fixture.sentryOptions.addEventProcessor(processor)
    fixture.sentryOptions.beforeSendTransaction = beforeSend
    fixture.sentryOptions.setReplayController(replayController)
    val transaction = createServerTransaction(404)

    val eventId =
      fixture
        .getSut()
        .captureTransaction(
          transaction,
          fixture.sentryTracer.traceContext(),
          null,
          null,
          fixture.profilingTraceData,
        )

    assertThat(eventId).isEqualTo(SentryId.EMPTY_ID)
    assertThat(fixture.profilingTraceFile.exists()).isFalse()
    verify(processor, never()).process(any<SentryTransaction>(), anyOrNull())
    verify(beforeSend, never()).execute(any(), anyOrNull())
    verifyNoInteractions(replayController)
    verify(fixture.transport, never()).send(any(), anyOrNull())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Span.category, 2),
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Profile.category, 1),
      ),
    )
  }

  @Test
  fun `default HTTP status filter drops the default ranges`() {
    val sut = fixture.getSut()

    listOf(301, 305, 399, 401, 404).forEach {
      val eventId =
        sut.captureTransaction(createServerTransaction(it), fixture.sentryTracer.traceContext())
      assertThat(eventId).isEqualTo(SentryId.EMPTY_ID)
    }

    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `default HTTP status filter retains statuses outside the default ranges`() {
    val sut = fixture.getSut()

    listOf(200, 300, 302, 303, 304, 400, 405).forEach {
      sut.captureTransaction(createServerTransaction(it), fixture.sentryTracer.traceContext())
    }

    verify(fixture.transport, times(7)).send(any(), anyOrNull())
  }

  @Test
  fun `custom HTTP status range replaces default and accepts OTel long value`() {
    fixture.sentryOptions.setTraceIgnoreStatusCodes(listOf(HttpStatusCodeRange(500, 599)))
    val sut = fixture.getSut()

    val ignoredEventId =
      sut.captureTransaction(createServerTransaction(503L), fixture.sentryTracer.traceContext())
    val retainedEventId =
      sut.captureTransaction(createServerTransaction(404), fixture.sentryTracer.traceContext())

    assertThat(ignoredEventId).isEqualTo(SentryId.EMPTY_ID)
    assertThat(retainedEventId).isNotEqualTo(SentryId.EMPTY_ID)
    verify(fixture.transport).send(any(), anyOrNull())
  }

  @Test
  fun `HTTP status filter is disabled for an empty configuration`() {
    fixture.sentryOptions.setTraceIgnoreStatusCodes(emptyList())

    fixture
      .getSut()
      .captureTransaction(createServerTransaction(404), fixture.sentryTracer.traceContext())

    verify(fixture.transport).send(any(), anyOrNull())
  }

  @Test
  fun `default HTTP status filter only applies to server transactions`() {
    val clientTransaction = createServerTransaction(404)
    clientTransaction.contexts.trace!!.data[SpanDataConvention.SENTRY_KIND_KEY] = "client"
    val missingKindTransaction = createServerTransaction(404)
    missingKindTransaction.contexts.trace!!.data.remove(SpanDataConvention.SENTRY_KIND_KEY)
    val sut = fixture.getSut()

    sut.captureTransaction(clientTransaction, fixture.sentryTracer.traceContext())
    sut.captureTransaction(missingKindTransaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport, times(2)).send(any(), anyOrNull())
  }

  @Test
  fun `default HTTP status filter ignores missing and invalid root status values`() {
    val invalidStatusValues = listOf("404", 404.0, 404.5f, 99, 600, Long.MAX_VALUE)
    val sut = fixture.getSut()

    invalidStatusValues.forEach { statusCode ->
      sut.captureTransaction(
        createServerTransaction(statusCode),
        fixture.sentryTracer.traceContext(),
      )
    }
    val missingStatusTransaction = createServerTransaction(200)
    missingStatusTransaction.contexts.trace!!.data.remove(SpanDataConvention.HTTP_STATUS_CODE_KEY)
    sut.captureTransaction(missingStatusTransaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport, times(invalidStatusValues.size + 1)).send(any(), anyOrNull())
  }

  @Test
  fun `default HTTP status filter does not read child span attributes`() {
    val tracer =
      SentryTracer(
        TransactionContext("child-status-transaction", "op", TracesSamplingDecision(true)),
        fixture.scopes,
      )
    tracer.startChild("child").apply {
      setData(SpanDataConvention.SENTRY_KIND_KEY, "server")
      setData(SpanDataConvention.HTTP_STATUS_CODE_KEY, 404)
      finish()
    }
    val transaction = SentryTransaction(tracer)

    fixture.getSut().captureTransaction(transaction, tracer.traceContext())

    verify(fixture.transport).send(any(), anyOrNull())
  }

  @Test
  fun `profiling trace deletion failure for default ignored transaction is logged`() {
    val traceFile = mock<File>()
    whenever(traceFile.delete()).thenReturn(false)
    whenever(traceFile.path).thenReturn("undeletable.trace")
    val profilingTraceData = ProfilingTraceData(traceFile, fixture.sentryTracer)

    fixture
      .getSut()
      .captureTransaction(
        createServerTransaction(404),
        fixture.sentryTracer.traceContext(),
        null,
        null,
        profilingTraceData,
      )

    verify(traceFile).delete()
    verify(fixture.logger)
      .log(
        SentryLevel.WARNING,
        "Failed to delete profiling trace file %s for an ignored transaction",
        "undeletable.trace",
      )
  }

  @Test
  fun `backfillable events are only wired through backfilling processors`() {
    val backfillingProcessor = mock<BackfillingEventProcessor>()
    val nonBackfillingProcessor = mock<EventProcessor>()
    fixture.sentryOptions.addEventProcessor(backfillingProcessor)
    fixture.sentryOptions.addEventProcessor(nonBackfillingProcessor)

    val event = SentryEvent()
    val hint = HintUtils.createWithTypeCheckHint(BackfillableHint())

    fixture.getSut().captureEvent(event, hint)

    verify(backfillingProcessor).process(eq(event), eq(hint))
    verify(nonBackfillingProcessor, never()).process(any<SentryEvent>(), anyOrNull())
  }

  @Test
  fun `scope is not applied to backfillable events`() {
    val event = SentryEvent()
    val hint = HintUtils.createWithTypeCheckHint(BackfillableHint())
    val scope = createScope()

    fixture.getSut().captureEvent(event, scope, hint)

    assertNull(event.user)
    assertNull(event.level)
    assertNull(event.breadcrumbs)
    assertNull(event.request)
  }

  @Test
  fun `tracingContext values are derived from backfillable events`() {
    val traceId = SentryId(UUID.randomUUID())
    val event =
      SentryEvent().apply {
        environment = "release"
        release = "io.sentry.samples@22.1.1"
        contexts[Contexts.REPLAY_ID] = "64cf554cc8d74c6eafa3e08b7c984f6d"
        contexts.setTrace(SpanContext(traceId, SpanId(), "ui.load", null, null))
        transaction = "MainActivity"
      }
    val hint = HintUtils.createWithTypeCheckHint(BackfillableHint())
    val scope = createScope()

    fixture.getSut().captureEvent(event, scope, hint)

    verify(fixture.transport)
      .send(
        check {
          assertEquals("release", it.header.traceContext!!.environment)
          assertEquals("io.sentry.samples@22.1.1", it.header.traceContext!!.release)
          assertEquals(traceId, it.header.traceContext!!.traceId)
          assertEquals("MainActivity", it.header.traceContext!!.transaction)
          assertEquals(
            SentryId("64cf554cc8d74c6eafa3e08b7c984f6d"),
            it.header.traceContext!!.replayId,
          )
        },
        anyOrNull(),
      )
  }

  @Test
  fun `non-backfillable events are only wired through regular processors`() {
    val backfillingProcessor = mock<BackfillingEventProcessor>()
    val nonBackfillingProcessor = mock<EventProcessor>()
    fixture.sentryOptions.addEventProcessor(backfillingProcessor)
    fixture.sentryOptions.addEventProcessor(nonBackfillingProcessor)

    val event = SentryEvent()

    fixture.getSut().captureEvent(event)

    verify(backfillingProcessor, never()).process(any<SentryEvent>(), anyOrNull())
    verify(nonBackfillingProcessor).process(eq(event), anyOrNull())
  }

  @Test
  fun `transaction dropped by beforeSendTransaction is recorded`() {
    fixture.sentryOptions.setBeforeSendTransaction { transaction, hint -> null }

    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val transaction = SentryTransaction(fixture.sentryTracer)

    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Span.category, 2),
      ),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.BEFORE_SEND, DataCategory.Transaction, 1)
    verify(onDiscardMock).execute(DiscardReason.BEFORE_SEND, DataCategory.Span, 2)
  }

  @Test
  fun `transaction dropped by scope event processor is recorded`() {
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val transaction = SentryTransaction(fixture.sentryTracer)
    val scope = createScope()
    scope.addEventProcessor(DropEverythingEventProcessor())

    val sut = fixture.getSut()

    sut.captureTransaction(transaction, scope, null)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Span.category, 2),
      ),
    )

    verify(onDiscardMock, times(1))
      .execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Transaction, 1)
    verify(onDiscardMock).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Span, 2)
  }

  @Test
  fun `span dropped by event processor is recorded`() {
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    fixture.sentryTracer.startChild("dropped span", "span1").finish()
    fixture.sentryTracer.startChild("dropped span", "span2").finish()
    val transaction = SentryTransaction(fixture.sentryTracer)
    val scope = createScope()
    scope.addEventProcessor(
      object : EventProcessor {
        override fun process(transaction: SentryTransaction, hint: Hint): SentryTransaction? {
          // we are removing span1 and a-span from the fixture
          transaction.spans.removeIf { it.description != "span2" }
          return transaction
        }
      },
    )

    fixture.getSut().captureTransaction(transaction, scope, null)

    verify(fixture.transport).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Span.category, 2)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Span, 2)
  }

  @Test
  fun `event dropped by global event processor is recorded`() {
    fixture.sentryOptions.addEventProcessor(DropEverythingEventProcessor())
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val event = SentryEvent()

    fixture.getSut().captureEvent(event)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Error, 1)
  }

  @Test
  fun `event dropped by scope event processor is recorded`() {
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Error.category, 0)),
    )
    val event = SentryEvent()
    val scope = createScope()
    scope.addEventProcessor(DropEverythingEventProcessor())

    val sut = fixture.getSut()

    sut.captureEvent(event, scope)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Error, 1)
  }

  @Test
  fun `when beforeSendTransaction is set, callback is invoked`() {
    var invoked = false
    fixture.sentryOptions.setBeforeSendTransaction { t, _ ->
      invoked = true
      t
    }

    val transaction = SentryTransaction(fixture.sentryTracer)
    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    assertTrue(invoked)
  }

  @Test
  fun `when beforeSendTransaction is returns null, event is dropped`() {
    fixture.sentryOptions.setBeforeSendTransaction { _: SentryTransaction, _: Any? -> null }
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val transaction = SentryTransaction(fixture.sentryTracer)
    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Span.category, 2),
      ),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.BEFORE_SEND, DataCategory.Transaction, 1)
    verify(onDiscardMock).execute(DiscardReason.BEFORE_SEND, DataCategory.Span, 2)
  }

  @Test
  fun `when beforeSendTransaction returns new instance, new instance is sent`() {
    val expected = SentryTransaction(fixture.sentryTracer).apply { setTag("test", "test") }
    fixture.sentryOptions.setBeforeSendTransaction { _, _ -> expected }

    val transaction = SentryTransaction(fixture.sentryTracer)
    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport)
      .send(
        check {
          val tx = getTransactionFromData(it.items.first().data)
          assertEquals("test", tx.tags!!["test"])
        },
        anyOrNull(),
      )
    verifyNoMoreInteractions(fixture.transport)
  }

  @Test
  fun `when beforeSendTransaction throws an exception, transaction is dropped`() {
    val exception = Exception("test")

    exception.stackTrace.toString()
    fixture.sentryOptions.setBeforeSendTransaction { _, _ -> throw exception }

    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val transaction = SentryTransaction(fixture.sentryTracer)
    val id = fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    assertEquals(SentryId.EMPTY_ID, id)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Transaction.category, 1),
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Span.category, 2),
      ),
    )

    verify(onDiscardMock, times(1))
      .execute(DiscardReason.CALLBACK_ERROR, DataCategory.Transaction, 1)
    verify(onDiscardMock).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Span, 2)
  }

  @Test
  fun `when beforeSendTransaction drops a span, dropped span is recorded`() {
    fixture.sentryTracer.startChild("dropped span", "span1").finish()
    fixture.sentryTracer.startChild("dropped span", "span2").finish()
    fixture.sentryOptions.setBeforeSendTransaction { t: SentryTransaction, _: Any? ->
      t.apply {
        // we are removing span1 and a-span from the fixture
        spans.removeIf { it.description != "span2" }
      }
    }

    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val transaction = SentryTransaction(fixture.sentryTracer)
    fixture.getSut().captureTransaction(transaction, fixture.sentryTracer.traceContext())

    verify(fixture.transport).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Span.category, 2)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.BEFORE_SEND, DataCategory.Span, 2)
  }

  @Test
  fun `captureProfileChunk ignores beforeSend`() {
    var invoked = false
    fixture.sentryOptions.setBeforeSendTransaction { t, _ ->
      invoked = true
      t
    }
    fixture.getSut().captureProfileChunk(fixture.profileChunk, mock())
    assertFalse(invoked)
  }

  @Test
  fun `captureProfileChunk ignores Event Processors`() {
    val mockProcessor = mock<EventProcessor>()
    fixture.sentryOptions.addEventProcessor(mockProcessor)
    fixture.getSut().captureProfileChunk(fixture.profileChunk, mock())
    verifyNoInteractions(mockProcessor)
  }

  @Test
  fun `when captureSession and no release is set, do nothing`() {
    fixture.getSut().captureSession(createSession(""))
    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `when captureSession and release is set, send an envelope`() {
    fixture.getSut().captureSession(createSession())
    verify(fixture.transport).send(any(), anyOrNull())
  }

  @Test
  fun `when captureSession, sdkInfo should be in the envelope header`() {
    fixture.getSut().captureSession(createSession())
    verify(fixture.transport).send(check { assertNotNull(it.header.sdkVersion) }, anyOrNull())
  }

  @Test
  fun `when capturing the event throws, the hint is marked as capture failed`() {
    whenever(fixture.transport.send(any(), anyOrNull())).thenThrow(IOException())

    val hint = Hint()
    val sentryId = fixture.getSut().captureEvent(SentryEvent(), hint)

    assertEquals(SentryId.EMPTY_ID, sentryId)
    assertTrue(HintUtils.isCaptureFailed(hint))
  }

  @Test
  fun `when the event is dropped, the hint is not marked as capture failed`() {
    fixture.sentryOptions.setBeforeSend { _, _ -> null }

    val hint = Hint()
    val sentryId = fixture.getSut().captureEvent(SentryEvent(), hint)

    assertEquals(SentryId.EMPTY_ID, sentryId)
    assertFalse(HintUtils.isCaptureFailed(hint))
  }

  @Test
  fun `when captureEnvelope and thres an exception, returns empty sentryId`() {
    whenever(fixture.transport.send(any(), anyOrNull())).thenThrow(IOException())

    val envelope = SentryEnvelope(SentryId(UUID.randomUUID()), null, setOf())
    val sentryId = fixture.getSut().captureEnvelope(envelope)
    assertEquals(SentryId.EMPTY_ID, sentryId)
  }

  @Test
  fun `when captureEnvelope and theres no exception, returns envelope header id`() {
    val expectedSentryId = SentryId(UUID.randomUUID())
    val envelope = SentryEnvelope(expectedSentryId, null, setOf())
    val sentryId = fixture.getSut().captureEnvelope(envelope)
    assertEquals(expectedSentryId, sentryId)
  }

  @Test
  fun `When event is non handled, mark session as Crashed`() {
    val scope = Scope(fixture.sentryOptions)
    scope.startSession()

    val event = SentryEvent().apply { exceptions = createNonHandledException() }
    fixture.getSut().updateSessionData(event, Hint(), scope)
    scope.withSession { assertEquals(Session.State.Crashed, it!!.status) }
  }

  @Test
  fun `When event is non handled, end the session`() {
    val scope = Scope(fixture.sentryOptions)
    scope.startSession()

    val event = SentryEvent().apply { exceptions = createNonHandledException() }
    fixture.getSut().updateSessionData(event, Hint(), scope)
    scope.withSession {
      assertEquals(Session.State.Crashed, it!!.status)
      assertNotNull(it.duration)
    }
  }

  @Test
  fun `When event is handled, keep level as it is`() {
    val scope = Scope(fixture.sentryOptions)
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      val session = it.current
      val level = session.status
      val event = SentryEvent()
      fixture.getSut().updateSessionData(event, Hint(), scope)
      assertEquals(level, session.status)
    }
  }

  @Test
  fun `When event is non handled, increase errorCount`() {
    val scope = Scope(fixture.sentryOptions)
    scope.startSession()
    val event = SentryEvent().apply { exceptions = createNonHandledException() }
    fixture.getSut().updateSessionData(event, Hint(), scope)
    scope.withSession { assertEquals(1, it!!.errorCount()) }
  }

  @Test
  fun `When event is Errored, increase errorCount`() {
    val scope = Scope(fixture.sentryOptions)
    scope.startSession()
    val exceptions = mutableListOf<SentryException>()
    exceptions.add(SentryException())
    val event = SentryEvent().apply { setExceptions(exceptions) }
    fixture.getSut().updateSessionData(event, Hint(), scope)
    scope.withSession { assertEquals(1, it!!.errorCount()) }
  }

  @Test
  fun `When event has an exception and a NonErrored hint, do not increase errorCount`() {
    val scope = Scope(fixture.sentryOptions)
    scope.startSession()
    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    fixture
      .getSut()
      .updateSessionData(event, HintUtils.createWithTypeCheckHint(NonErroredHint()), scope)
    scope.withSession { assertEquals(0, it!!.errorCount()) }
  }

  @Test
  fun `When event is handled and not errored, do not increase errorsCount`() {
    val scope = Scope(fixture.sentryOptions)
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      val session = it.current
      val errorCount = session.errorCount()
      val event = SentryEvent()
      fixture.getSut().updateSessionData(event, Hint(), scope)
      assertEquals(errorCount, session.errorCount())
    }
  }

  @Test
  fun `when event has abnormal hint, sets abnormalMechanism and changes status to abnormal`() {
    val scope = givenScopeWithStartedSession()
    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    val hint = HintUtils.createWithTypeCheckHint(AbnormalHint("anr_foreground"))

    fixture.getSut().updateSessionData(event, hint, scope)

    scope.withSession {
      assertEquals(Session.State.Abnormal, it!!.status)
      assertEquals("anr_foreground", it.abnormalMechanism)
    }
  }

  @Test
  fun `when event has abnormal hint, increases errorCrount`() {
    val scope = givenScopeWithStartedSession()
    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    val hint = HintUtils.createWithTypeCheckHint(AbnormalHint("anr_foreground"))

    fixture.getSut().updateSessionData(event, hint, scope)

    scope.withSession { assertEquals(1, it!!.errorCount()) }
  }

  @Test
  fun `When event has userAgent, set it into session`() {
    val scope = Scope(fixture.sentryOptions)
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      val event =
        SentryEvent().apply {
          request = Request().apply { headers = mutableMapOf("user-agent" to "jamesBond") }
        }
      fixture.getSut().updateSessionData(event, Hint(), scope)
      scope.withSession { assertEquals("jamesBond", it!!.userAgent) }
    }
  }

  @Test
  fun `When event has no userAgent, keep as it is`() {
    val scope = Scope(fixture.sentryOptions)
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      val session = it.current
      val userAgent = session.userAgent
      val event = SentryEvent().apply { request = Request().apply { headers = mutableMapOf() } }
      fixture.getSut().updateSessionData(event, Hint(), scope)
      assertEquals(userAgent, session.userAgent)
    }
  }

  @Test
  fun `When capture an event and there's no session, do nothing`() {
    val scope = Scope(fixture.sentryOptions)
    val event = SentryEvent()
    fixture.getSut().updateSessionData(event, Hint(), scope)
    scope.withSession { assertNull(it) }
  }

  @Test
  fun `when captureEvent with sampling, session is still updated`() {
    fixture.sentryOptions.sampleRate = 1.0
    val sut = fixture.getSut()

    val event = SentryEvent().apply { exceptions = createNonHandledException() }
    val scope = Scope(fixture.sentryOptions)
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      sut.captureEvent(event, scope, null)
      scope.withSession {
        assertEquals(Session.State.Crashed, it!!.status)
        assertEquals(1, it.errorCount())
      }
    }
  }

  @Test
  fun `when context property is missing on the event, property from scope contexts is applied`() {
    val sut = fixture.getSut()

    val scope = Scope(fixture.sentryOptions)
    scope.setContexts("key", "abc")
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      sut.captureEvent(SentryEvent(), scope, null)
      verify(fixture.transport)
        .send(
          check {
            val event = getEventFromData(it.items.first().data)
            val map = event.contexts["key"] as Map<*, *>
            assertEquals("abc", map["value"])
          },
          anyOrNull(),
        )
    }
  }

  @Test
  fun `when session is in terminal state, does not send session update`() {
    val sut = fixture.getSut()

    val event = SentryEvent().apply { exceptions = createNonHandledException() }
    val scope = Scope(fixture.sentryOptions)
    val sessionPair = scope.startSession()
    scope.withSession { it!!.update(Crashed, null, false) }

    assertNotNull(sessionPair) {
      sut.captureEvent(event, scope, null)
      verify(fixture.transport)
        .send(
          check {
            assertNull(it.items.find { item -> item.header.type == SentryItemType.Session })
          },
          anyOrNull(),
        )
    }
  }

  @Test
  fun `when contexts property is set on the event, property from scope contexts is not applied`() {
    val sut = fixture.getSut()

    val event = SentryEvent()
    event.contexts["key"] = "event value"
    val scope = Scope(fixture.sentryOptions)
    scope.setContexts("key", "scope value")
    val sessionPair = scope.startSession()
    assertNotNull(sessionPair) {
      sut.captureEvent(event, scope, null)
      verify(fixture.transport)
        .send(
          check {
            val eventFromData = getEventFromData(it.items.first().data)
            assertEquals("event value", eventFromData.contexts["key"])
          },
          anyOrNull(),
        )
    }
  }

  @Test
  fun `when contexts are not objects, wrap it up within a value object`() {
    val sut = fixture.getSut()

    val event = SentryEvent()
    val scope = Scope(fixture.sentryOptions)
    scope.setContexts("boolean", true)
    scope.setContexts("string", "test")
    scope.setContexts("number", 1)
    scope.setContexts("collection", listOf("a", "b"))
    scope.setContexts("array", arrayOf("a", "b"))
    scope.setContexts("char", 'a')

    sut.captureEvent(event, scope, null)
    verify(fixture.transport)
      .send(
        check {
          val contexts = getEventFromData(it.items.first().data).contexts

          val bolKey = contexts["boolean"] as Map<*, *>
          assertTrue(bolKey["value"] as Boolean)

          val strKey = contexts["string"] as Map<*, *>
          assertEquals("test", strKey["value"])

          val numKey = contexts["number"] as Map<*, *>
          assertEquals(1, numKey["value"])

          val listKey = contexts["collection"] as Map<*, *>
          assertEquals("a", (listKey["value"] as List<*>)[0])
          assertEquals("b", (listKey["value"] as List<*>)[1])

          val arrKey = contexts["array"] as Map<*, *>
          assertEquals("a", (arrKey["value"] as List<*>)[0])
          assertEquals("b", (arrKey["value"] as List<*>)[1])

          val charKey = contexts["char"] as Map<*, *>
          assertEquals("a", charKey["value"])
        },
        anyOrNull(),
      )
  }

  @Test
  fun `exception thrown by an event processor drops event and stops callbacks`() {
    val throwingProcessor = mock<EventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.BeforeSendCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    whenever(throwingProcessor.process(any<SentryEvent>(), anyOrNull()))
      .thenThrow(IllegalStateException("test"))
    fixture.sentryOptions.addEventProcessor(throwingProcessor)
    fixture.sentryOptions.addEventProcessor(nextProcessor)
    fixture.sentryOptions.beforeSend = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard

    val id = fixture.getSut().captureEvent(SentryEvent())

    assertThat(id).isEqualTo(SentryId.EMPTY_ID)
    verify(nextProcessor, never()).process(any<SentryEvent>(), anyOrNull())
    verify(beforeSend, never()).execute(any(), anyOrNull())
    verify(fixture.transport, never()).send(any(), anyOrNull())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Error.category, 1)),
    )
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Error, 1)
  }

  @Test
  fun `transactions are sent using connection`() {
    val sut = fixture.getSut()
    sut.captureTransaction(
      SentryTransaction(fixture.sentryTracer),
      Scope(fixture.sentryOptions),
      null,
    )
    verify(fixture.transport)
      .send(
        check {
          val transaction = it.items.first().getTransaction(fixture.sentryOptions.serializer)
          assertNotNull(transaction)
          assertEquals("a-transaction", transaction.transaction)
        },
        anyOrNull(),
      )
  }

  @Test
  fun `when captureTransaction with attachments`() {
    val transaction = SentryTransaction(fixture.sentryTracer)
    fixture.getSut().captureTransaction(transaction, createScopeWithAttachments(), null)

    verifyAttachmentsInEnvelope(transaction.eventId)
    assertFails { verifyProfilingTraceInEnvelope(SentryId(fixture.profilingTraceData.profileId)) }
  }

  @Test
  fun `when captureEnvelope with ProfilingTraceData`() {
    val client = fixture.getSut()
    val options = fixture.sentryOptions
    val envelope =
      SentryEnvelope.from(
        options.serializer,
        fixture.profilingTraceData,
        options.maxTraceFileSize,
        options.sdkVersion,
      )
    client.captureEnvelope(envelope)
    verifyProfilingTraceInEnvelope(SentryId(fixture.profilingTraceData.profileId))
  }

  @Test
  fun `when capture profile with empty trace file, profile is not sent`() {
    val client = fixture.getSut()
    val options = fixture.sentryOptions
    val envelope =
      SentryEnvelope.from(
        options.serializer,
        fixture.profilingTraceData,
        options.maxTraceFileSize,
        options.sdkVersion,
      )
    client.captureEnvelope(envelope)
    fixture.profilingTraceFile.writeText("")
    assertFails { verifyProfilingTraceInEnvelope(SentryId(fixture.profilingTraceData.profileId)) }
  }

  @Test
  fun `when capture profile with non existing profiling trace file, profile is not sent`() {
    val client = fixture.getSut()
    val options = fixture.sentryOptions
    val envelope =
      SentryEnvelope.from(
        options.serializer,
        fixture.profilingNonExistingTraceData,
        options.maxTraceFileSize,
        options.sdkVersion,
      )
    client.captureEnvelope(envelope)
    assertFails {
      verifyProfilingTraceInEnvelope(SentryId(fixture.profilingNonExistingTraceData.profileId))
    }
  }

  @Test
  fun `when captureProfileChunk`() {
    val client = fixture.getSut()
    client.captureProfileChunk(fixture.profileChunk, mock())
    verifyProfileChunkInEnvelope(fixture.profileChunk.chunkId)
  }

  @Test
  fun `captureProfileChunk applies the scope environment`() {
    fixture.sentryOptions.environment = "options-env"
    val scope = Scope(fixture.sentryOptions).apply { environment = "scope-env" }

    fixture.getSut().captureProfileChunk(fixture.profileChunk, scope)

    assertEquals("scope-env", fixture.profileChunk.environment)
  }

  @Test
  fun `captureProfileChunk keeps the chunk environment when the scope has none`() {
    val environmentAtCreation = fixture.profileChunk.environment

    fixture.getSut().captureProfileChunk(fixture.profileChunk, Scope(fixture.sentryOptions))

    assertEquals(environmentAtCreation, fixture.profileChunk.environment)
  }

  @Test
  fun `captureTransaction applies the scope environment to the profiling trace data`() {
    fixture.sentryOptions.environment = "options-env"
    val scope = Scope(fixture.sentryOptions).apply { environment = "scope-env" }

    fixture
      .getSut()
      .captureTransaction(
        SentryTransaction(fixture.sentryTracer),
        null,
        scope,
        null,
        fixture.profilingTraceData,
      )

    assertEquals("scope-env", fixture.profilingTraceData.environment)
  }

  @Test
  fun `captureProfileChunk adds options proguard debug meta`() {
    fixture.sentryOptions.proguardUuid = "current-uuid"

    val client = fixture.getSut()
    client.captureProfileChunk(fixture.profileChunk, mock())

    verify(fixture.transport)
      .send(
        check { actual ->
          val profileChunk = getProfileChunkFromEnvelope(actual)
          val images = profileChunk.debugMeta!!.images!!

          assertEquals(1, images.size)
          assertEquals(DebugImage.PROGUARD, images[0].type)
          assertEquals("current-uuid", images[0].uuid)
        },
      )
  }

  @Test
  fun `captureProfileChunk preserves existing proguard debug meta`() {
    fixture.sentryOptions.proguardUuid = "current-uuid"
    fixture.profileChunk.debugMeta =
      DebugMeta().apply {
        images =
          listOf(
            DebugImage().apply {
              type = DebugImage.PROGUARD
              uuid = "previous-uuid"
            },
          )
      }

    val client = fixture.getSut()
    client.captureProfileChunk(fixture.profileChunk, mock())

    verify(fixture.transport)
      .send(
        check { actual ->
          val profileChunk = getProfileChunkFromEnvelope(actual)
          val images = profileChunk.debugMeta!!.images!!

          assertEquals(1, images.size)
          assertEquals(DebugImage.PROGUARD, images[0].type)
          assertEquals("previous-uuid", images[0].uuid)
        },
      )
  }

  @Test
  fun `when captureProfileChunk with empty trace file, profile chunk is not sent`() {
    val client = fixture.getSut()
    fixture.profilingTraceFile.writeText("")
    client.captureProfileChunk(fixture.profileChunk, mock())
    assertFails { verifyProfilingTraceInEnvelope(fixture.profileChunk.chunkId) }
  }

  @Test
  fun `when captureProfileChunk with non existing profiling trace file, profile chunk is not sent`() {
    val client = fixture.getSut()
    fixture.profilingTraceFile.delete()
    client.captureProfileChunk(fixture.profileChunk, mock())
    assertFails { verifyProfilingTraceInEnvelope(fixture.profileChunk.chunkId) }
  }

  @Test
  fun `when captureTransaction with attachments not added to transaction`() {
    val transaction = SentryTransaction(fixture.sentryTracer)
    val scope = createScopeWithAttachments()
    scope.addAttachment(Attachment("hello".toByteArray(), "application/octet-stream"))
    fixture.getSut().captureTransaction(transaction, scope, null)

    verifyAttachmentsInEnvelope(transaction.eventId)
  }

  @Test
  fun `when captureTransaction scope is applied to transaction`() {
    val sut = fixture.getSut()
    val scope = Scope(fixture.sentryOptions)
    scope.setTag("tag1", "value1")
    scope.setContexts("context-key", "context-value")
    scope.request = Request().apply { url = "/url" }
    scope.addBreadcrumb(Breadcrumb("message"))
    scope.setExtra("a", "b")

    sut.captureTransaction(SentryTransaction(fixture.sentryTracer), scope, null)
    verify(fixture.transport)
      .send(
        check { envelope ->
          val transaction = envelope.items.first().getTransaction(fixture.sentryOptions.serializer)
          assertNotNull(transaction) {
            assertEquals("value1", it.getTag("tag1"))
            assertEquals(mapOf("value" to "context-value"), it.contexts["context-key"])
            assertNotNull(it.request) { request -> assertEquals("/url", request.url) }
            assertNotNull(it.breadcrumbs) { breadcrumbs ->
              assertEquals("message", breadcrumbs.first().message)
            }
            assertEquals("b", it.getExtra("a"))
          }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `when captureTransaction with scope, transaction should use user data`() {
    val scopes: IScopes = mock()
    whenever(scopes.options).thenReturn(SentryOptions())
    val transaction = SentryTransaction(SentryTracer(TransactionContext("tx", "op"), scopes))
    val scope = createScope()

    val sut = fixture.getSut()

    sut.captureTransaction(transaction, scope, null)
    assertNotNull(transaction.user) { assertEquals("id", it.id) }
  }

  @Test
  fun `when scope's active span is a transaction, transaction context is applied to an event`() {
    val event = SentryEvent()
    val sut = fixture.getSut()
    val scope = createScope()
    val transaction = fixture.sentryTracer
    scope.setTransaction(transaction)
    transaction.finish()
    sut.captureEvent(event, scope)
    assertNotNull(event.contexts.trace)
    assertThat(event.contexts.trace!!.traceId).isEqualTo(transaction.root.spanContext.traceId)
    assertThat(event.contexts.trace!!.spanId).isEqualTo(transaction.root.spanContext.spanId)
    assertThat(event.contexts.trace!!.status).isEqualTo(SpanStatus.OK)
    assertThat(transaction.root.spanContext.status).isNull()
  }

  @Test
  fun `when scope's active span is a span, span is applied to an event`() {
    val event = SentryEvent()
    val sut = fixture.getSut()
    val scope = createScope()
    val transaction = SentryTracer(TransactionContext("a-transaction", "op"), fixture.scopes)
    scope.setTransaction(transaction)
    val span = transaction.startChild("op")
    sut.captureEvent(event, scope)
    assertNotNull(event.contexts.trace)
    assertThat(event.contexts.trace!!.traceId).isEqualTo(span.spanContext.traceId)
    assertThat(event.contexts.trace!!.spanId).isEqualTo(span.spanContext.spanId)
    assertThat(event.contexts.trace!!.status).isEqualTo(SpanStatus.OK)
    assertThat(span.spanContext.status).isNull()
  }

  @Test
  fun `when scope has an active transaction, trace state is set on the envelope`() {
    val event = SentryEvent()
    val sut = fixture.getSut()
    val scope = createScope()
    val transaction = fixture.sentryTracer
    scope.setTransaction(transaction)
    transaction.finish()
    sut.captureEvent(event, scope)
    verify(fixture.transport)
      .send(
        check {
          assertNotNull(it.header.traceContext) {
            assertEquals(transaction.spanContext.traceId, it.traceId)
          }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `when scope does not have an active transaction, trace state is set on the envelope from scope`() {
    val sut = fixture.getSut()
    val scope = createScope()
    sut.captureEvent(SentryEvent(), scope)
    verify(fixture.transport)
      .send(
        check {
          assertNotNull(it.header.traceContext)
          assertEquals(scope.propagationContext.traceId, it.header.traceContext?.traceId)
        },
        anyOrNull(),
      )
  }

  @Test
  fun `when transaction is captured, trace state is set on the envelope`() {
    val sut = fixture.getSut()
    val transaction = SentryTransaction(fixture.sentryTracer)
    val traceContext = fixture.sentryTracer.traceContext()
    sut.captureTransaction(transaction, traceContext)
    verify(fixture.transport)
      .send(check { assertEquals(traceContext, it.header.traceContext) }, anyOrNull())
  }

  @Test
  fun `when transaction does not have environment and release set, and the environment is set on options, options values are applied to transactions`() {
    fixture.sentryOptions.release = "optionsRelease"
    fixture.sentryOptions.environment = "optionsEnvironment"
    val sut = fixture.getSut()
    val transaction = SentryTransaction(fixture.sentryTracer)
    sut.captureTransaction(transaction, fixture.sentryTracer.traceContext())
    assertEquals("optionsRelease", transaction.release)
    assertEquals("optionsEnvironment", transaction.environment)
  }

  @Test
  fun `when transaction has environment and release set, and the environment is set on options, options values are not applied to transactions`() {
    fixture.sentryOptions.release = "optionsRelease"
    fixture.sentryOptions.environment = "optionsEnvironment"
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    transaction.release = "transactionRelease"
    transaction.environment = "transactionEnvironment"
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals("transactionRelease", transaction.release)
    assertEquals("transactionEnvironment", transaction.environment)
  }

  @Test
  fun `when transaction does not have SDK version set, and the SDK version is set on options, options values are applied to transactions`() {
    fixture.sentryOptions.sdkVersion = SdkVersion("sdk.name", "version")
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals(fixture.sentryOptions.sdkVersion, transaction.sdk)
  }

  @Test
  fun `when transaction has SDK version set, and the SDK version is set on options, options values are not applied to transactions`() {
    fixture.sentryOptions.sdkVersion = SdkVersion("sdk.name", "version")
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    val sdkVersion = SdkVersion("transaction.sdk.name", "version")
    transaction.sdk = sdkVersion
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals(sdkVersion, transaction.sdk)
  }

  @Test
  fun `when transaction does not have tags, and tags are set on options, options values are applied to transactions`() {
    fixture.sentryOptions.setTag("tag1", "value1")
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals(mapOf("tag1" to "value1"), transaction.tags)
  }

  @Test
  fun `when transaction has tags, and tags are set on options, options tags are added to transactions`() {
    fixture.sentryOptions.setTag("tag1", "value1")
    fixture.sentryOptions.setTag("tag2", "value2")
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    transaction.setTag("tag3", "value3")
    transaction.setTag("tag2", "transaction-tag")
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals(
      mapOf("tag1" to "value1", "tag2" to "transaction-tag", "tag3" to "value3"),
      transaction.tags,
    )
  }

  @Test
  fun `captured transactions without a platform, have the default platform set`() {
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals("java", transaction.platform)
  }

  @Test
  fun `captured transactions with a platform, do not get the platform overwritten`() {
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    transaction.platform = "abc"
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals("abc", transaction.platform)
  }

  @Test
  fun `captureTransaction registers trace ID with replay controller`() {
    var registeredTraceId: SentryId? = null
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun registerTraceId(traceId: SentryId) {
          registeredTraceId = traceId
        }

        override fun registerSegmentName(segmentName: String) {}
      },
    )
    val sut = fixture.getSut()
    val sentryTracer = SentryTracer(TransactionContext("name", "op"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals(sentryTracer.spanContext.traceId, registeredTraceId)
  }

  @Test
  fun `captureTransaction registers segment name with replay controller`() {
    var registeredSegmentName: String? = null
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun registerSegmentName(segmentName: String) {
          registeredSegmentName = segmentName
        }
      },
    )
    val sut = fixture.getSut()
    val sentryTracer =
      SentryTracer(TransactionContext("CheckoutActivity", "ui.load"), fixture.scopes)
    val transaction = SentryTransaction(sentryTracer)
    sut.captureTransaction(transaction, sentryTracer.traceContext())
    assertEquals("CheckoutActivity", registeredSegmentName)
  }

  @Test
  fun `when exception type is ignored, capturing event does not send it`() {
    fixture.sentryOptions.addIgnoredExceptionForType(IllegalStateException::class.java)
    val sut = fixture.getSut()
    sut.captureException(IllegalStateException())
    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `when event message matches string in ignoredErrors, capturing event does not send it`() {
    fixture.sentryOptions.addIgnoredError("hello")
    val sut = fixture.getSut()
    val event = SentryEvent()
    val message = Message()
    message.message = "hello"
    event.setMessage(message)
    sut.captureEvent(event)
    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `when event message matches regex pattern in ignoredErrors, capturing event does not send it`() {
    fixture.sentryOptions.addIgnoredError("hello .*")
    val sut = fixture.getSut()
    val event = SentryEvent()
    val message = Message()
    message.message = "hello world"
    event.setMessage(message)
    sut.captureEvent(event)
    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `when event message does not match regex pattern in ignoredErrors, capturing event sends it`() {
    fixture.sentryOptions.addIgnoredError("hello .*")
    val sut = fixture.getSut()
    val event = SentryEvent()
    val message = Message()
    message.message = "test"
    event.setMessage(message)
    sut.captureEvent(event)
    verify(fixture.transport).send(any(), anyOrNull())
  }

  @Test
  fun `when exception message matches regex pattern in ignoredErrors, capturing event does not send it`() {
    fixture.sentryOptions.addIgnoredError(".*hello .*")
    val sut = fixture.getSut()
    sut.captureException(RuntimeException("hello world"))
    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `when class matches regex pattern in ignoredErrors, capturing event does not send it`() {
    fixture.sentryOptions.addIgnoredError("java\\.lang\\..*")
    val sut = fixture.getSut()
    sut.captureException(RuntimeException("hello world"))
    verify(fixture.transport, never()).send(any(), anyOrNull())
  }

  @Test
  fun `when ignoredExceptionsForType and ignoredErrors are not explicitly specified, capturing event sends event`() {
    val sut = fixture.getSut()
    sut.captureException(RuntimeException("test"))
    verify(fixture.transport).send(any(), anyOrNull())
  }

  @Test
  fun `screenshot is added to the envelope from the hint`() {
    val sut = fixture.getSut()
    val attachment = Attachment.fromScreenshot(byteArrayOf())
    val hint = Hint().also { it.screenshot = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(
        check { envelope ->
          val screenshot = envelope.items.last()
          assertNotNull(screenshot) {
            assertEquals(attachment.filename, screenshot.header.fileName)
          }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `screenshot is dropped from hint via before send`() {
    fixture.sentryOptions.beforeSend = CustomBeforeSendCallback()
    val sut = fixture.getSut()
    val attachment = Attachment.fromScreenshot(byteArrayOf())
    val hint = Hint().also { it.screenshot = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(check { envelope -> assertEquals(1, envelope.items.count()) }, anyOrNull())
  }

  @Test
  fun `view hierarchy is added to the envelope from the hint`() {
    val sut = fixture.getSut()
    val attachment = Attachment.fromViewHierarchy(ViewHierarchy("android_view_system", emptyList()))
    val hint = Hint().also { it.viewHierarchy = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(
        check { envelope ->
          val viewHierarchy = envelope.items.last()
          assertNotNull(viewHierarchy) {
            assertEquals(attachment.filename, viewHierarchy.header.fileName)
          }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `view hierarchy is dropped from hint via before send`() {
    fixture.sentryOptions.beforeSend = CustomBeforeSendCallback()
    val sut = fixture.getSut()
    val attachment = Attachment.fromViewHierarchy(ViewHierarchy("android_view_system", emptyList()))
    val hint = Hint().also { it.viewHierarchy = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(check { envelope -> assertEquals(1, envelope.items.count()) }, anyOrNull())
  }

  @Test
  fun `thread dump is added to the envelope from the hint`() {
    val sut = fixture.getSut()
    val attachment = Attachment.fromThreadDump(byteArrayOf())
    val hint = Hint().also { it.threadDump = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(
        check { envelope ->
          val threadDump = envelope.items.last()
          assertNotNull(threadDump) {
            assertEquals(attachment.filename, threadDump.header.fileName)
          }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `thread dump is dropped from hint via before send`() {
    fixture.sentryOptions.beforeSend = CustomBeforeSendCallback()
    val sut = fixture.getSut()
    val attachment = Attachment.fromThreadDump(byteArrayOf())
    val hint = Hint().also { it.threadDump = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(check { envelope -> assertEquals(1, envelope.items.count()) }, anyOrNull())
  }

  @Test
  fun `tombstone is added to the envelope from the hint`() {
    val sut = fixture.getSut()
    val attachment = Attachment.fromTombstone(byteArrayOf())
    val hint = Hint().also { it.tombstone = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(
        check { envelope ->
          val tombstone = envelope.items.last()
          assertNotNull(tombstone) { assertEquals(attachment.filename, tombstone.header.fileName) }
        },
        anyOrNull(),
      )
  }

  @Test
  fun `tombstone is dropped from hint via before send`() {
    fixture.sentryOptions.beforeSend = CustomBeforeSendCallback()
    val sut = fixture.getSut()
    val attachment = Attachment.fromTombstone(byteArrayOf())
    val hint = Hint().also { it.tombstone = attachment }

    sut.captureEvent(SentryEvent(), hint)

    verify(fixture.transport)
      .send(check { envelope -> assertEquals(1, envelope.items.count()) }, anyOrNull())
  }

  @Test
  fun `capturing an error updates session and sends event + session`() {
    val sut = fixture.getSut()
    val scope = givenScopeWithStartedSession()

    sut.captureEvent(SentryEvent().apply { exceptions = createHandledException() }, scope)

    thenSessionIsErrored(scope)
    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1)
  }

  @Test
  fun `dropping a captured error from beforeSend has no effect on session and does not send anything`() {
    val sut = fixture.getSut { options ->
      options.beforeSend = SentryOptions.BeforeSendCallback { _, _ -> null }
    }
    val scope = givenScopeWithStartedSession()

    sut.captureEvent(SentryEvent().apply { exceptions = createHandledException() }, scope)

    thenSessionIsStillOK(scope)
    thenNothingIsSent()
  }

  @Test
  fun `dropping a captured error from eventProcessor has no effect on session and does not send anything`() {
    val sut = fixture.getSut { options ->
      options.addEventProcessor(DropEverythingEventProcessor())
    }
    val scope = givenScopeWithStartedSession()

    sut.captureEvent(SentryEvent().apply { exceptions = createHandledException() }, scope)

    thenSessionIsStillOK(scope)
    thenNothingIsSent()
  }

  @Test
  fun `dropping a captured error via sampling updates the session and only sends the session for a new session`() {
    val sut = fixture.getSut { options -> options.sampleRate = 0.000000000001 }
    val scope = givenScopeWithStartedSession()

    sut.captureEvent(SentryEvent().apply { exceptions = createHandledException() }, scope)

    thenSessionIsErrored(scope)
    thenEnvelopeIsSentWith(eventCount = 0, sessionCount = 1)
  }

  @Test
  fun `dropping a captured error via sampling updates the session and does not send anything for an errored session`() {
    val sut = fixture.getSut { options -> options.sampleRate = 0.000000000001 }
    val scope = givenScopeWithStartedSession(errored = true)

    sut.captureEvent(SentryEvent().apply { exceptions = createHandledException() }, scope)

    thenSessionIsErrored(scope)
    thenNothingIsSent()
  }

  @Test
  fun `dropping a captured error via sampling updates the session and does not send anything for a crashed session`() {
    val sut = fixture.getSut { options -> options.sampleRate = 0.000000000001 }
    val scope = givenScopeWithStartedSession(crashed = true)

    sut.captureEvent(SentryEvent().apply { exceptions = createHandledException() }, scope)

    thenSessionIsCrashed(scope)
    thenNothingIsSent()
  }

  @Test
  fun `dropping a captured crash via sampling updates the session and only sends the session for a new session`() {
    val sut = fixture.getSut { options -> options.sampleRate = 0.000000000001 }
    val scope = givenScopeWithStartedSession()

    sut.captureEvent(SentryEvent().apply { exceptions = createNonHandledException() }, scope)

    thenSessionIsCrashed(scope)
    thenEnvelopeIsSentWith(eventCount = 0, sessionCount = 1)
  }

  @Test
  fun `dropping a captured crash via sampling updates the session and sends the session for an errored session`() {
    val sut = fixture.getSut { options -> options.sampleRate = 0.000000000001 }
    val scope = givenScopeWithStartedSession(errored = true)

    sut.captureEvent(SentryEvent().apply { exceptions = createNonHandledException() }, scope)

    thenSessionIsCrashed(scope)
    thenEnvelopeIsSentWith(eventCount = 0, sessionCount = 1)
  }

  @Test
  fun `dropping a captured crash via sampling updates the session and does not send anything for a crashed session`() {
    val sut = fixture.getSut { options -> options.sampleRate = 0.000000000001 }
    val scope = givenScopeWithStartedSession(crashed = true)

    sut.captureEvent(SentryEvent().apply { exceptions = createNonHandledException() }, scope)

    thenSessionIsCrashed(scope)
    thenNothingIsSent()
  }

  @Test
  fun `ignored exceptions are checked before other filter mechanisms`() {
    val beforeSendMock = mock<SentryOptions.BeforeSendCallback>()
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    val scopedEventProcessorMock = mock<EventProcessor>()
    val globalEventProcessorMock = mock<EventProcessor>()

    whenever(scopedEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).thenReturn(null)
    whenever(globalEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).thenReturn(null)
    whenever(beforeSendMock.execute(any(), anyOrNull())).thenReturn(null)

    fixture.sentryOptions.onDiscard = onDiscardMock

    val sut = fixture.getSut { options ->
      options.sampleRate = 0.000000000001
      options.addIgnoredExceptionForType(NegativeArraySizeException::class.java)
      options.beforeSend = beforeSendMock
      options.addEventProcessor(globalEventProcessorMock)
    }
    val scope = givenScopeWithStartedSession()
    scope.addEventProcessor(scopedEventProcessorMock)

    sut.captureException(NegativeArraySizeException(), scope)

    verify(scopedEventProcessorMock, never()).process(any<SentryEvent>(), anyOrNull())
    verify(globalEventProcessorMock, never()).process(any<SentryEvent>(), anyOrNull())
    verify(beforeSendMock, never()).execute(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Error, 1)
  }

  @Test
  fun `sampling is last filter mechanism`() {
    val beforeSendMock = mock<SentryOptions.BeforeSendCallback>()
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    val scopedEventProcessorMock = mock<EventProcessor>()
    val globalEventProcessorMock = mock<EventProcessor>()

    fixture.sentryOptions.onDiscard = onDiscardMock

    whenever(scopedEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).doAnswer {
      it.arguments.first() as SentryEvent
    }
    whenever(globalEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).doAnswer {
      it.arguments.first() as SentryEvent
    }
    whenever(beforeSendMock.execute(any(), anyOrNull())).doAnswer {
      it.arguments.first() as SentryEvent
    }

    val sut = fixture.getSut { options ->
      options.sampleRate = 0.000000000001
      options.addIgnoredExceptionForType(NegativeArraySizeException::class.java)
      options.beforeSend = beforeSendMock
      options.addEventProcessor(globalEventProcessorMock)
    }
    val scope = givenScopeWithStartedSession()
    scope.addEventProcessor(scopedEventProcessorMock)

    sut.captureException(IllegalStateException(), scope)

    val order = inOrder(scopedEventProcessorMock, globalEventProcessorMock, beforeSendMock)

    order.verify(scopedEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(globalEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(beforeSendMock, times(1)).execute(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.SAMPLE_RATE.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.SAMPLE_RATE, DataCategory.Error, 1)
  }

  @Test
  fun `filter mechanism order check for beforeSend`() {
    val beforeSendMock = mock<SentryOptions.BeforeSendCallback>()
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    val scopedEventProcessorMock = mock<EventProcessor>()
    val globalEventProcessorMock = mock<EventProcessor>()

    fixture.sentryOptions.onDiscard = onDiscardMock

    whenever(scopedEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).doAnswer {
      it.arguments.first() as SentryEvent
    }
    whenever(globalEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).doAnswer {
      it.arguments.first() as SentryEvent
    }
    whenever(beforeSendMock.execute(any(), anyOrNull())).thenReturn(null)

    val sut = fixture.getSut { options ->
      options.sampleRate = 0.000000000001
      options.addIgnoredExceptionForType(NegativeArraySizeException::class.java)
      options.beforeSend = beforeSendMock
      options.addEventProcessor(globalEventProcessorMock)
    }
    val scope = givenScopeWithStartedSession()
    scope.addEventProcessor(scopedEventProcessorMock)

    sut.captureException(IllegalStateException(), scope)

    val order = inOrder(scopedEventProcessorMock, globalEventProcessorMock, beforeSendMock)

    order.verify(scopedEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(globalEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(beforeSendMock, times(1)).execute(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.BEFORE_SEND, DataCategory.Error, 1)
  }

  @Test
  fun `filter mechanism order check for scoped eventProcessor`() {
    val beforeSendMock = mock<SentryOptions.BeforeSendCallback>()
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    val scopedEventProcessorMock = mock<EventProcessor>()
    val globalEventProcessorMock = mock<EventProcessor>()

    fixture.sentryOptions.onDiscard = onDiscardMock

    whenever(scopedEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).thenReturn(null)
    whenever(globalEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).thenReturn(null)
    whenever(beforeSendMock.execute(any(), anyOrNull())).thenReturn(null)

    val sut = fixture.getSut { options ->
      options.sampleRate = 0.000000000001
      options.addIgnoredExceptionForType(NegativeArraySizeException::class.java)
      options.beforeSend = beforeSendMock
      options.addEventProcessor(globalEventProcessorMock)
    }
    val scope = givenScopeWithStartedSession()
    scope.addEventProcessor(scopedEventProcessorMock)

    sut.captureException(IllegalStateException(), scope)

    val order = inOrder(scopedEventProcessorMock, globalEventProcessorMock, beforeSendMock)

    order.verify(scopedEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(globalEventProcessorMock, never()).process(any<SentryEvent>(), anyOrNull())
    order.verify(beforeSendMock, never()).execute(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Error, 1)
  }

  @Test
  fun `filter mechanism order check for global eventProcessor`() {
    val beforeSendMock = mock<SentryOptions.BeforeSendCallback>()
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    val scopedEventProcessorMock = mock<EventProcessor>()
    val globalEventProcessorMock = mock<EventProcessor>()

    fixture.sentryOptions.onDiscard = onDiscardMock

    whenever(scopedEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).doAnswer {
      it.arguments.first() as SentryEvent
    }
    whenever(globalEventProcessorMock.process(any<SentryEvent>(), anyOrNull())).thenReturn(null)
    whenever(beforeSendMock.execute(any(), anyOrNull())).thenReturn(null)

    val sut = fixture.getSut { options ->
      options.sampleRate = 0.000000000001
      options.addIgnoredExceptionForType(NegativeArraySizeException::class.java)
      options.beforeSend = beforeSendMock
      options.addEventProcessor(globalEventProcessorMock)
    }
    val scope = givenScopeWithStartedSession()
    scope.addEventProcessor(scopedEventProcessorMock)

    sut.captureException(IllegalStateException(), scope)

    val order = inOrder(scopedEventProcessorMock, globalEventProcessorMock, beforeSendMock)

    order.verify(scopedEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(globalEventProcessorMock, times(1)).process(any<SentryEvent>(), anyOrNull())
    order.verify(beforeSendMock, never()).execute(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Error.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Error, 1)
  }

  @Test
  fun `can pass an attachment via hints`() {
    val sut = fixture.getSut()

    sut.captureException(IllegalStateException(), Hint.withAttachment(fixture.attachment))

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 0, attachmentCount = 1)
  }

  @Test
  fun `an attachment passed via hint is used with scope attachments`() {
    val sut = fixture.getSut()

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)
    sut.captureException(IllegalStateException(), scope, Hint.withAttachment(fixture.attachment))

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 2)
  }

  @Test
  fun `can add to attachments in beforeSend`() {
    val sut = fixture.getSut { options ->
      options.setBeforeSend { event, hints ->
        assertEquals(listOf(fixture.attachment, fixture.attachment2), hints.attachments)
        hints.addAttachment(fixture.attachment3)
        event
      }
    }

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)
    sut.captureException(IllegalStateException(), scope, Hint.withAttachment(fixture.attachment))

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 3)
  }

  @Test
  fun `can replace attachments in beforeSend`() {
    val sut = fixture.getSut { options ->
      options.setBeforeSend { event, hints ->
        hints.replaceAttachments(listOf(fixture.attachment3))
        event
      }
    }

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)
    sut.captureException(IllegalStateException(), scope, Hint.withAttachment(fixture.attachment))

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 1)
  }

  @Test
  fun `can add to attachments in eventProcessor`() {
    val sut = fixture.getSut { options ->
      options.addEventProcessor(
        object : EventProcessor {
          override fun process(event: SentryEvent, hint: Hint): SentryEvent? {
            assertEquals(listOf(fixture.attachment, fixture.attachment2), hint.attachments)
            hint.addAttachment(fixture.attachment3)
            return event
          }

          override fun process(transaction: SentryTransaction, hint: Hint): SentryTransaction? {
            return transaction
          }
        },
      )
    }

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)
    sut.captureException(IllegalStateException(), scope, Hint.withAttachment(fixture.attachment))

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 3)
  }

  @Test
  fun `can replace attachments in eventProcessor`() {
    val sut = fixture.getSut { options ->
      options.addEventProcessor(
        object : EventProcessor {
          override fun process(event: SentryEvent, hint: Hint): SentryEvent? {
            hint.replaceAttachments(listOf(fixture.attachment3))
            return event
          }

          override fun process(transaction: SentryTransaction, hint: Hint): SentryTransaction? {
            return transaction
          }
        },
      )
    }

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)
    sut.captureException(IllegalStateException(), scope, Hint.withAttachment(fixture.attachment))

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 1)
  }

  @Test
  fun `can pass an attachment via hints for transactions`() {
    val sut = fixture.getSut()
    val scope = createScope()

    sut.captureTransaction(
      SentryTransaction(fixture.sentryTracer),
      scope,
      Hint.withAttachment(fixture.attachment),
    )

    thenEnvelopeIsSentWith(
      eventCount = 0,
      sessionCount = 0,
      attachmentCount = 1,
      transactionCount = 1,
    )
  }

  @Test
  fun `an attachment passed via hint is used with scope attachments for transactions`() {
    val sut = fixture.getSut()

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)

    sut.captureTransaction(
      SentryTransaction(fixture.sentryTracer),
      scope,
      Hint.withAttachment(fixture.attachment),
    )

    thenEnvelopeIsSentWith(
      eventCount = 0,
      sessionCount = 0,
      attachmentCount = 2,
      transactionCount = 1,
    )
  }

  @Test
  fun `can add to attachments in eventProcessor for transactions`() {
    val sut = fixture.getSut { options ->
      options.addEventProcessor(
        object : EventProcessor {
          override fun process(event: SentryEvent, hint: Hint): SentryEvent? {
            return event
          }

          override fun process(transaction: SentryTransaction, hint: Hint): SentryTransaction? {
            assertEquals(listOf(fixture.attachment, fixture.attachment2), hint.attachments)
            hint.addAttachment(fixture.attachment3)
            return transaction
          }
        },
      )
    }

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)

    sut.captureTransaction(
      SentryTransaction(fixture.sentryTracer),
      scope,
      Hint.withAttachment(fixture.attachment),
    )

    thenEnvelopeIsSentWith(
      eventCount = 0,
      sessionCount = 0,
      attachmentCount = 3,
      transactionCount = 1,
    )
  }

  @Test
  fun `can replace attachments in eventProcessor for transactions`() {
    val sut = fixture.getSut { options ->
      options.addEventProcessor(
        object : EventProcessor {
          override fun process(event: SentryEvent, hint: Hint): SentryEvent? {
            return event
          }

          override fun process(transaction: SentryTransaction, hint: Hint): SentryTransaction? {
            hint.replaceAttachments(listOf(fixture.attachment3))
            return transaction
          }
        },
      )
    }

    val scope = givenScopeWithStartedSession()
    scope.addAttachment(fixture.attachment2)

    sut.captureTransaction(
      SentryTransaction(fixture.sentryTracer),
      scope,
      Hint.withAttachment(fixture.attachment),
    )

    thenEnvelopeIsSentWith(
      eventCount = 0,
      sessionCount = 0,
      attachmentCount = 1,
      transactionCount = 1,
    )
  }

  @Test
  fun `passing attachments via hint into breadcrumb ignores them`() {
    val sut = fixture.getSut { options ->
      options.setBeforeBreadcrumb { breadcrumb, hints -> breadcrumb }
    }

    val scope = givenScopeWithStartedSession()
    scope.addBreadcrumb(
      Breadcrumb.info("hello from breadcrumb"),
      Hint.withAttachment(fixture.attachment),
    )

    sut.captureException(IllegalStateException(), scope)

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 0)
  }

  @Test
  fun `adding attachments in beforeBreadcrumb ignores them`() {
    val sut = fixture.getSut { options ->
      options.setBeforeBreadcrumb { breadcrumb, hints ->
        hints.addAttachment(fixture.attachment)
        breadcrumb
      }
    }

    val scope = givenScopeWithStartedSession()
    scope.addBreadcrumb(Breadcrumb.info("hello from breadcrumb"))

    sut.captureException(IllegalStateException(), scope)

    thenEnvelopeIsSentWith(eventCount = 1, sessionCount = 1, attachmentCount = 0)
  }

  @Test
  fun `TransactionEnds automatically trigger force-stop of any running transaction`() {
    val sut = fixture.getSut()

    // build up a running transaction
    val spanContext = SpanContext("op.load")
    val transaction = mock<ITransaction>()
    whenever(transaction.name).thenReturn("transaction")
    whenever(transaction.spanContext).thenReturn(spanContext)

    // scope
    val scope = mock<IScope>()
    whenever(scope.transaction).thenReturn(transaction)
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    val scopePropagationContext = PropagationContext()
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    val transactionEnd = object : TransactionEnd {}
    val transactionEndHint = HintUtils.createWithTypeCheckHint(transactionEnd)

    sut.captureEvent(SentryEvent(), scope, transactionEndHint)

    verify(transaction).forceFinish(SpanStatus.ABORTED, false, null)
    verify(fixture.transport).send(check { assertEquals(1, it.items.count()) }, any())
  }

  @Test
  fun `when event has DiskFlushNotification, TransactionEnds set transaction id as flushable`() {
    val sut = fixture.getSut()

    // build up a running transaction
    val spanContext = SpanContext("op.load")
    val transaction = mock<ITransaction>()
    whenever(transaction.name).thenReturn("transaction")
    whenever(transaction.eventId).thenReturn(SentryId())
    whenever(transaction.spanContext).thenReturn(spanContext)

    // scope
    val scope = mock<Scope>()
    whenever(scope.transaction).thenReturn(transaction)
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    whenever(scope.replayId).thenReturn(SentryId.EMPTY_ID)
    val scopePropagationContext = PropagationContext()
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    var capturedEventId: SentryId? = null
    val transactionEnd =
      object : TransactionEnd, DiskFlushNotification {
        override fun markFlushed() {}

        override fun isFlushable(eventId: SentryId?): Boolean = true

        override fun setFlushable(eventId: SentryId) {
          capturedEventId = eventId
        }
      }
    val transactionEndHint = HintUtils.createWithTypeCheckHint(transactionEnd)

    sut.captureEvent(SentryEvent(), scope, transactionEndHint)

    assertEquals(transaction.eventId, capturedEventId)
    verify(transaction).forceFinish(SpanStatus.ABORTED, false, transactionEndHint)
    verify(fixture.transport).send(check { assertEquals(1, it.items.count()) }, any())
  }

  @Test
  fun `attaches trace context from span if none present yet`() {
    val sut = fixture.getSut()

    // build up a running transaction
    val spanContext = SpanContext("op.load")
    val transaction = mock<ITransaction>()
    whenever(transaction.name).thenReturn("transaction")
    whenever(transaction.spanContext).thenReturn(spanContext)

    // scope
    val scope = mock<IScope>()
    whenever(scope.transaction).thenReturn(transaction)
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    val scopePropagationContext = PropagationContext()
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    whenever(scope.span).thenReturn(transaction)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    val sentryEvent = SentryEvent()
    sut.captureEvent(sentryEvent, scope)

    verify(fixture.transport).send(check { assertEquals(1, it.items.count()) }, any())

    assertEquals(spanContext.traceId, sentryEvent.contexts.trace!!.traceId)
    assertEquals(spanContext.spanId, sentryEvent.contexts.trace!!.spanId)
    assertThat(sentryEvent.contexts.trace!!.status).isEqualTo(SpanStatus.OK)
    assertThat(spanContext.status).isNull()
    assertNotEquals(scopePropagationContext.traceId, sentryEvent.contexts.trace!!.traceId)
    assertNotEquals(scopePropagationContext.spanId, sentryEvent.contexts.trace!!.spanId)
  }

  @Test
  fun `attaches trace context from scope if none present yet and no span on scope`() {
    val sut = fixture.getSut()

    // scope
    val scope = mock<IScope>()
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    whenever(scope.replayId).thenReturn(SentryId())
    val scopePropagationContext = PropagationContext()
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    val sentryEvent = SentryEvent()
    sut.captureEvent(sentryEvent, scope)

    verify(fixture.transport).send(check { assertEquals(1, it.items.count()) }, any())

    assertEquals(scopePropagationContext.traceId, sentryEvent.contexts.trace!!.traceId)
    assertEquals(scopePropagationContext.spanId, sentryEvent.contexts.trace!!.spanId)
  }

  @Test
  fun `keeps existing trace context if already present`() {
    val sut = fixture.getSut()

    // build up a running transaction
    val spanContext = SpanContext("op.load")
    val transaction = mock<ITransaction>()
    whenever(transaction.name).thenReturn("transaction")
    whenever(transaction.spanContext).thenReturn(spanContext)

    // scope
    val scope = mock<IScope>()
    whenever(scope.transaction).thenReturn(transaction)
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    val scopePropagationContext = PropagationContext()
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    val preExistingSpanContext = SpanContext("op.load")

    val sentryEvent = SentryEvent()
    sentryEvent.contexts.setTrace(preExistingSpanContext)
    sut.captureEvent(sentryEvent, scope)

    verify(fixture.transport).send(check { assertEquals(1, it.items.count()) }, any())

    assertEquals(preExistingSpanContext.traceId, sentryEvent.contexts.trace!!.traceId)
    assertEquals(preExistingSpanContext.spanId, sentryEvent.contexts.trace!!.spanId)
    assertNotEquals(spanContext.traceId, sentryEvent.contexts.trace!!.traceId)
    assertNotEquals(spanContext.spanId, sentryEvent.contexts.trace!!.spanId)
    assertNotEquals(scopePropagationContext.traceId, sentryEvent.contexts.trace!!.traceId)
    assertNotEquals(scopePropagationContext.spanId, sentryEvent.contexts.trace!!.spanId)
  }

  @Test
  fun `uses propagation context on scope for trace header if no transaction is on scope`() {
    val sut = fixture.getSut()

    // scope
    val scope = mock<IScope>()
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    val replayId = SentryId()
    whenever(scope.replayId).thenReturn(replayId)
    val scopePropagationContext = PropagationContext()
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    val sentryEvent = SentryEvent()
    sut.captureEvent(sentryEvent, scope)

    verify(fixture.transport)
      .send(
        check {
          assertNotNull(it.header.traceContext)
          assertEquals(scopePropagationContext.traceId, it.header.traceContext!!.traceId)
          assertEquals(replayId, it.header.traceContext!!.replayId)
        },
        any(),
      )
  }

  @Test
  fun `uses trace context on transaction for trace header if a transaction is on scope`() {
    val sut = fixture.getSut()

    // build up a running transaction
    val spanContext = SpanContext("op.load")
    val transaction = mock<ITransaction>()
    whenever(transaction.name).thenReturn("transaction")
    whenever(transaction.spanContext).thenReturn(spanContext)
    val transactionTraceContext = TraceContext(SentryId(), "pubkey")
    whenever(transaction.traceContext()).thenReturn(transactionTraceContext)

    // scope
    val scope = mock<IScope>()
    whenever(scope.transaction).thenReturn(transaction)
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    val scopePropagationContext = PropagationContext()
    whenever(scope.propagationContext).thenReturn(scopePropagationContext)
    doAnswer {
        (it.arguments[0] as IWithPropagationContext).accept(scopePropagationContext)
        scopePropagationContext
      }
      .whenever(scope)
      .withPropagationContext(any())

    val preExistingSpanContext = SpanContext("op.load")

    val sentryEvent = SentryEvent()
    sentryEvent.contexts.setTrace(preExistingSpanContext)
    sut.captureEvent(sentryEvent, scope)

    verify(fixture.transport)
      .send(
        check {
          assertNotNull(it.header.traceContext)
          assertEquals(transactionTraceContext.traceId, it.header.traceContext!!.traceId)
        },
        any(),
      )
  }

  @Test
  fun `beforeEnvelopeCallback is executed`() {
    var beforeEnvelopeCalled = false
    val sut = fixture.getSut { options ->
      options.beforeEnvelopeCallback = SentryOptions.BeforeEnvelopeCallback { _, _ ->
        beforeEnvelopeCalled = true
      }
    }

    sut.captureEvent(SentryEvent(), Hint())

    assertTrue(beforeEnvelopeCalled)
  }

  @Test
  fun `when beforeEnvelopeCallback captures another event, the nested capture is dropped and does not recurse`() {
    var invocations = 0
    lateinit var sut: SentryClient
    val options = { options: SentryOptions ->
      options.beforeEnvelopeCallback = SentryOptions.BeforeEnvelopeCallback { _, _ ->
        invocations++
        sut.captureEvent(SentryEvent())
      }
    }
    sut = fixture.getSut(options)

    sut.captureEvent(SentryEvent(), Hint())

    assertEquals(1, invocations)
    verify(fixture.transport, times(1)).send(any(), anyOrNull())
  }

  @Test
  fun `when beforeEnvelopeCallback captures an envelope, the nested envelope is dropped and does not recurse`() {
    var invocations = 0
    lateinit var sut: SentryClient
    val options = { options: SentryOptions ->
      options.beforeEnvelopeCallback = SentryOptions.BeforeEnvelopeCallback { _, _ ->
        invocations++
        sut.captureEnvelope(SentryEnvelope(SentryId(UUID.randomUUID()), null, setOf()))
      }
    }
    sut = fixture.getSut(options)

    sut.captureEvent(SentryEvent(), Hint())

    // Callback runs only for the outer envelope; the nested captureEnvelope is dropped in
    // sendEnvelope before its callback would run.
    assertEquals(1, invocations)
    verify(fixture.transport, times(1)).send(any(), anyOrNull())
  }

  @Test
  fun `beforeEnvelopeCallback may fail, but the transport is still sends the envelope `() {
    val sut = fixture.getSut { options ->
      options.beforeEnvelopeCallback = SentryOptions.BeforeEnvelopeCallback { _, _ ->
        RuntimeException("hook failed")
      }
    }

    sut.captureEvent(SentryEvent(), Hint())
    verify(fixture.transport).send(anyOrNull(), anyOrNull())
  }

  // region Replay

  @Test
  fun `when captureReplayEvent, envelope is sent`() {
    val sut = fixture.getSut()
    val replayEvent = createReplayEvent()

    sut.captureReplayEvent(replayEvent, null, null)

    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(replayEvent.eventId, actual.header.eventId)
          assertEquals(fixture.sentryOptions.sdkVersion, actual.header.sdkVersion)

          assertEquals(1, actual.items.count())
          val item = actual.items.first()
          assertEquals(SentryItemType.ReplayVideo, item.header.type)

          val unpacker = MessagePack.newDefaultUnpacker(item.data)
          val mapSize = unpacker.unpackMapHeader()
          assertEquals(1, mapSize)
        },
        any<Hint>(),
      )
  }

  @Test
  fun `when captureReplayEvent with recording, adds it to payload`() {
    val sut = fixture.getSut()
    val replayEvent = createReplayEvent()

    val hint = Hint().apply { replayRecording = createReplayRecording() }
    sut.captureReplayEvent(replayEvent, null, hint)

    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(replayEvent.eventId, actual.header.eventId)
          assertEquals(fixture.sentryOptions.sdkVersion, actual.header.sdkVersion)

          assertEquals(1, actual.items.count())
          val item = actual.items.first()
          assertEquals(SentryItemType.ReplayVideo, item.header.type)

          val unpacker = MessagePack.newDefaultUnpacker(item.data)
          val mapSize = unpacker.unpackMapHeader()
          assertEquals(2, mapSize)
        },
        any<Hint>(),
      )
  }

  @Test
  fun `when captureReplayEvent, omits breadcrumbs and extras from scope`() {
    val sut = fixture.getSut()
    val replayEvent = createReplayEvent()

    sut.captureReplayEvent(replayEvent, createScope(), null)

    verify(fixture.transport)
      .send(
        check { actual ->
          val item = actual.items.first()

          val unpacker = MessagePack.newDefaultUnpacker(item.data)
          val mapSize = unpacker.unpackMapHeader()
          for (i in 0 until mapSize) {
            val key = unpacker.unpackString()
            when (key) {
              SentryItemType.ReplayEvent.itemType -> {
                val replayEventLength = unpacker.unpackBinaryHeader()
                val replayEventBytes = unpacker.readPayload(replayEventLength)
                val actualReplayEvent =
                  fixture.sentryOptions.serializer.deserialize(
                    InputStreamReader(replayEventBytes.inputStream()),
                    SentryReplayEvent::class.java,
                  )
                // sanity check
                assertEquals("id", actualReplayEvent!!.user!!.id)

                assertNull(actualReplayEvent.breadcrumbs)
                assertNull(actualReplayEvent.extras)
              }
            }
          }
        },
        any<Hint>(),
      )
  }

  @Test
  fun `when replay event is dropped, captures client report with datacategory replay`() {
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()

    fixture.sentryOptions.onDiscard = onDiscardMock

    fixture.sentryOptions.addEventProcessor(DropEverythingEventProcessor())
    val sut = fixture.getSut()
    val replayEvent = createReplayEvent()

    sut.captureReplayEvent(replayEvent, createScope(), null)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Replay.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Replay, 1)
  }

  @Test
  fun `throwing replay processor drops replay and stops callbacks`() {
    val throwingProcessor = mock<EventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.BeforeSendReplayCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    whenever(throwingProcessor.process(any<SentryReplayEvent>(), anyOrNull()))
      .thenThrow(IllegalStateException("test"))
    fixture.sentryOptions.addEventProcessor(throwingProcessor)
    fixture.sentryOptions.addEventProcessor(nextProcessor)
    fixture.sentryOptions.beforeSendReplay = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard

    val id = fixture.getSut().captureReplayEvent(createReplayEvent(), createScope(), null)

    assertThat(id).isEqualTo(SentryId.EMPTY_ID)
    verify(nextProcessor, never()).process(any<SentryReplayEvent>(), anyOrNull())
    verify(beforeSend, never()).execute(any(), anyOrNull())
    verify(fixture.transport, never()).send(any(), anyOrNull())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Replay.category, 1)),
    )
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Replay, 1)
  }

  @Test
  fun `throwing SDK replay processor keeps replay and runs remaining callbacks`() {
    val processor = mock<SentryEventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.BeforeSendReplayCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    val logger = mock<ILogger>()
    val failure = IllegalStateException("SDK processor failed")
    val replay = createReplayEvent()
    whenever(processor.process(any<SentryReplayEvent>(), any())).thenThrow(failure)
    whenever(nextProcessor.process(any<SentryReplayEvent>(), any())).thenAnswer { it.arguments[0] }
    whenever(beforeSend.execute(any(), any())).thenAnswer { it.arguments[0] }
    fixture.sentryOptions.addEventProcessor(processor)
    fixture.sentryOptions.addEventProcessor(nextProcessor)
    fixture.sentryOptions.beforeSendReplay = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard
    fixture.sentryOptions.setLogger(logger)

    val id = fixture.getSut().captureReplayEvent(replay, createScope(), null)

    assertThat(id).isEqualTo(replay.eventId)
    verify(nextProcessor).process(eq(replay), any())
    verify(beforeSend).execute(eq(replay), any())
    verify(fixture.transport)
      .send(
        check {
          assertThat(it.header.eventId).isEqualTo(id)
          assertThat(it.items.first().header.type).isEqualTo(SentryItemType.ReplayVideo)
        },
        anyOrNull(),
      )
    verify(logger)
      .log(
        eq(SentryLevel.ERROR),
        eq(failure),
        eq("An exception occurred while processing replay event by processor: %s"),
        eq(processor.javaClass.name),
      )
    assertClientReport(fixture.sentryOptions.clientReportRecorder, emptyList())
    verifyNoInteractions(onDiscard)
  }

  @Test
  fun `calls captureReplay on replay controller for error events`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })
    assertTrue(called)
  }

  @Test
  fun `does not call captureReplay for error events with a NonErrored hint`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(
      SentryEvent().apply { exceptions = listOf(SentryException()) },
      HintUtils.createWithTypeCheckHint(NonErroredHint()),
    )
    assertFalse(called)
  }

  @Test
  fun `calls captureReplay on replay controller for crash events and sets isTerminating`() {
    var terminated: Boolean? = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          terminated = isTerminating
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(
      SentryEvent().apply {
        exceptions =
          listOf(SentryException().apply { mechanism = Mechanism().apply { isHandled = false } })
      },
    )
    assertTrue(terminated == true)
  }

  @Test
  fun `sets replayId on frozen transaction baggage after captureReplay for error events`() {
    val replayId = SentryId()
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId = replayId
      },
    )
    val sut = fixture.getSut()

    val baggage = Baggage(fixture.sentryOptions.logger)
    baggage.traceId = SentryId().toString()
    baggage.freeze()

    val spanContext = SpanContext("op.load")
    spanContext.baggage = baggage
    val transaction = mock<ITransaction>()
    whenever(transaction.spanContext).thenReturn(spanContext)
    whenever(transaction.traceContext()).thenReturn(baggage.toTraceContext())

    val scope = mock<IScope>()
    whenever(scope.transaction).thenReturn(transaction)
    whenever(scope.span).thenReturn(transaction)
    whenever(scope.replayId).thenReturn(replayId)
    whenever(scope.breadcrumbs).thenReturn(LinkedList<Breadcrumb>())
    whenever(scope.extras).thenReturn(emptyMap())
    whenever(scope.contexts).thenReturn(Contexts())
    whenever(scope.propagationContext).thenReturn(PropagationContext())

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) }, scope)

    assertEquals(replayId.toString(), baggage.getReplayId())
  }

  @Test
  fun `cleans up replay folder for Backfillable replay events`() {
    val dir = File(tmpDir.newFolder().absolutePath)
    val sut = fixture.getSut()
    val replayEvent =
      createReplayEvent().apply { videoFile = File(dir, "hello.txt").apply { writeText("hello") } }

    sut.captureReplayEvent(
      replayEvent,
      createScope(),
      HintUtils.createWithTypeCheckHint(BackfillableHint()),
    )

    verify(fixture.transport)
      .send(
        check { actual ->
          val item = actual.items.first()
          item.data
          assertFalse(dir.exists())
        },
        any<Hint>(),
      )
  }

  @Test
  fun `does not captureReplay for backfillable events`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(
      SentryEvent().apply {
        exceptions =
          listOf(SentryException().apply { mechanism = Mechanism().apply { isHandled = false } })
      },
      HintUtils.createWithTypeCheckHint(BackfillableHint()),
    )
    assertFalse(called)
  }

  @Test
  fun `does not captureReplay for cached events`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(
      SentryEvent().apply {
        exceptions =
          listOf(SentryException().apply { mechanism = Mechanism().apply { isHandled = false } })
      },
      HintUtils.createWithTypeCheckHint(CachedHint()),
    )
    assertFalse(called)
  }

  @Test
  fun `when beforeErrorSampling captures another event, the nested capture is dropped and does not recurse`() {
    var invocations = 0
    lateinit var sut: SentryClient
    fixture.sentryOptions.sessionReplay.beforeErrorSampling =
      SentryReplayOptions.BeforeErrorSamplingCallback { _, _ ->
        invocations++
        sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })
        true
      }
    sut = fixture.getSut()

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })

    assertEquals(1, invocations)
    verify(fixture.transport, times(1)).send(any(), anyOrNull())
  }

  @Test
  fun `beforeErrorSampling returning false skips captureReplay`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    fixture.sentryOptions.sessionReplay.beforeErrorSampling =
      SentryReplayOptions.BeforeErrorSamplingCallback { _, _ ->
        false
      }
    val sut = fixture.getSut()

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })
    assertFalse(called)
  }

  @Test
  fun `beforeErrorSampling returning true proceeds with captureReplay`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    fixture.sentryOptions.sessionReplay.beforeErrorSampling =
      SentryReplayOptions.BeforeErrorSamplingCallback { _, _ ->
        true
      }
    val sut = fixture.getSut()

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })
    assertTrue(called)
  }

  @Test
  fun `beforeErrorSampling not set proceeds with captureReplay`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })
    assertTrue(called)
  }

  @Test
  fun `beforeErrorSampling throwing exception skips replay but still sends errors and crashes`() {
    val replayController = mock<ReplayController>()
    whenever(replayController.replayId).thenReturn(SentryId())
    whenever(replayController.captureReplay(anyOrNull())).thenReturn(SentryId.EMPTY_ID)
    fixture.sentryOptions.setReplayController(replayController)
    val logger = mock<ILogger>()
    fixture.sentryOptions.setLogger(logger)
    val exception = RuntimeException("test")
    fixture.sentryOptions.sessionReplay.beforeErrorSampling =
      SentryReplayOptions.BeforeErrorSamplingCallback { _, _ ->
        throw exception
      }
    val sut = fixture.getSut()
    val events =
      listOf(true, false).map { handled ->
        SentryEvent().apply {
          exceptions =
            listOf(
              SentryException().apply { mechanism = Mechanism().apply { isHandled = handled } },
            )
        }
      }

    events.forEach { event ->
      assertThat(sut.captureEvent(event)).isEqualTo(event.eventId)
    }

    verify(replayController, never()).captureReplay(anyOrNull())
    val envelopes = argumentCaptor<SentryEnvelope>()
    verify(fixture.transport, times(2)).send(envelopes.capture(), anyOrNull())
    assertThat(envelopes.allValues.map { getEventFromData(it.items.first().data).eventId })
      .containsExactlyElementsIn(events.map { it.eventId })
      .inOrder()
    verify(logger, times(2))
      .log(
        SentryLevel.ERROR,
        "The beforeErrorSampling callback threw an exception. Skipping replay capture.",
        exception,
      )
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Replay.category, 2)),
    )
  }

  @Test
  fun `beforeErrorSampling throwing exception does not prevent replay capture for subsequent events`() {
    val replayController = mock<ReplayController>()
    whenever(replayController.replayId).thenReturn(SentryId.EMPTY_ID)
    whenever(replayController.captureReplay(anyOrNull())).thenReturn(SentryId.EMPTY_ID)
    fixture.sentryOptions.setReplayController(replayController)
    var invocations = 0
    fixture.sentryOptions.sessionReplay.beforeErrorSampling =
      SentryReplayOptions.BeforeErrorSamplingCallback { _, _ ->
        invocations++
        if (invocations == 1) {
          throw RuntimeException("test")
        }
        true
      }
    val sut = fixture.getSut()

    sut.captureEvent(SentryEvent().apply { exceptions = listOf(SentryException()) })
    verify(replayController, never()).captureReplay(anyOrNull())

    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    assertThat(sut.captureEvent(event)).isEqualTo(event.eventId)

    assertThat(invocations).isEqualTo(2)
    verify(replayController).captureReplay(false)
    verify(fixture.transport, times(2)).send(any(), anyOrNull())
    assertClientReport(fixture.sentryOptions.clientReportRecorder, emptyList())
  }

  @Test
  fun `beforeErrorSampling receives correct event and hint`() {
    var receivedEvent: SentryEvent? = null
    var receivedHint: Hint? = null
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId = SentryId.EMPTY_ID
      },
    )
    fixture.sentryOptions.sessionReplay.beforeErrorSampling =
      SentryReplayOptions.BeforeErrorSamplingCallback { event, hint ->
        receivedEvent = event
        receivedHint = hint
        true
      }
    val sut = fixture.getSut()

    val event = SentryEvent().apply { exceptions = listOf(SentryException()) }
    val hint = Hint()
    sut.captureEvent(event, hint)
    assertSame(event, receivedEvent)
    assertSame(hint, receivedHint)
  }

  @Test
  fun `captures replay for cached events with apply scope`() {
    var called = false
    fixture.sentryOptions.setReplayController(
      object : ReplayController by NoOpReplayController.getInstance() {
        override fun captureReplay(isTerminating: Boolean?): SentryId {
          called = true
          return SentryId.EMPTY_ID
        }
      },
    )
    val sut = fixture.getSut()

    sut.captureEvent(
      SentryEvent().apply {
        exceptions =
          listOf(SentryException().apply { mechanism = Mechanism().apply { isHandled = false } })
      },
      HintUtils.createWithTypeCheckHint(CachedWithApplyScopeHint()),
    )
    assertTrue(called)
  }

  @Test
  fun `when beforeSendReplay is set, callback is invoked`() {
    var invoked = false
    fixture.sentryOptions.setBeforeSendReplay { replay: SentryReplayEvent, _: Hint ->
      invoked = true
      replay
    }

    fixture.getSut().captureReplayEvent(SentryReplayEvent(), Scope(fixture.sentryOptions), Hint())

    assertTrue(invoked)
  }

  @Test
  fun `when captureReplayEvent, scope environment overrides options`() {
    var capturedEnvironment: String? = null
    fixture.sentryOptions.environment = "from-options"
    fixture.sentryOptions.setBeforeSendReplay { replay: SentryReplayEvent, _: Hint ->
      capturedEnvironment = replay.environment
      replay
    }
    val scope = Scope(fixture.sentryOptions).apply { environment = "from-scope" }

    fixture.getSut().captureReplayEvent(SentryReplayEvent(), scope, Hint())

    assertEquals("from-scope", capturedEnvironment)
  }

  @Test
  fun `when beforeSendReplay returns null, event is dropped`() {
    fixture.sentryOptions.setBeforeSendReplay { replay: SentryReplayEvent, _: Hint -> null }

    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    fixture.getSut().captureReplayEvent(SentryReplayEvent(), Scope(fixture.sentryOptions), Hint())

    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Replay.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.BEFORE_SEND, DataCategory.Replay, 1)
  }

  @Test
  fun `when beforeSendReplay returns new instance, new instance is sent`() {
    val expected = SentryReplayEvent().apply { tags = mapOf("test" to "test") }
    fixture.sentryOptions.setBeforeSendReplay { _, _ -> expected }

    fixture.getSut().captureReplayEvent(SentryReplayEvent(), Scope(fixture.sentryOptions), Hint())

    verify(fixture.transport)
      .send(
        check {
          val replay = getReplayFromData(it.items.first().data)
          assertEquals("test", replay!!.tags!!["test"])
        },
        anyOrNull(),
      )
    verifyNoMoreInteractions(fixture.transport)
  }

  @Test
  fun `when beforeSendReplay throws an exception, replay is dropped`() {
    val exception = Exception("test")

    exception.stackTrace.toString()
    fixture.sentryOptions.setBeforeSendReplay { _, _ -> throw exception }

    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val id =
      fixture.getSut().captureReplayEvent(SentryReplayEvent(), Scope(fixture.sentryOptions), Hint())

    assertEquals(SentryId.EMPTY_ID, id)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Replay.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Replay, 1)
  }

  // endregion

  // region Feedback

  @Test
  fun `when captureFeedback is called, sentry event contains feedback in contexts and header type`() {
    var sentEvent: SentryEvent? = null
    fixture.sentryOptions.setBeforeSendFeedback { e, _ ->
      sentEvent = e
      e
    }
    val sut = fixture.getSut()
    val scope = createScope()
    sut.captureFeedback(Feedback("message"), null, scope)

    val sentFeedback = sentEvent!!.contexts.feedback
    assertNotNull(sentFeedback)
    assertEquals("message", sentFeedback.message)
    assertNull(sentFeedback.replayId)
    assertNull(sentFeedback.url)

    verify(fixture.transport)
      .send(
        check { assertEquals(SentryItemType.Feedback, it.items.first().header.type) },
        anyOrNull(),
      )
  }

  @Test
  fun `when captureFeedback, scope data is attached to feedback`() {
    var sentEvent: SentryEvent? = null
    fixture.sentryOptions.setBeforeSendFeedback { e, _ ->
      sentEvent = e
      e
    }
    val sut = fixture.getSut()
    val scope = createScope()
    val scopeReplayId = SentryId()
    scope.contexts.setTrace(SpanContext("test"))
    scope.environment = "scope-environment"
    scope.setContexts("context-key", "context-value")
    scope.screen = "screen"
    scope.replayId = scopeReplayId
    sut.captureFeedback(Feedback("message"), null, scope)

    val sentFeedback = sentEvent!!.contexts.feedback
    assertNotNull(sentFeedback)
    // User, tags and contexts are applied to the feedback
    assertEquals(scope.user, sentEvent!!.user)
    assertEquals("scope-environment", sentEvent!!.environment)
    assertEquals("tags", sentEvent!!.tags!!["tags"])
    assertEquals(
      scope.contexts.trace!!.traceId.toString(),
      sentEvent!!.contexts.trace!!.traceId.toString(),
    )
    assertEquals(mapOf("value" to "context-value"), sentEvent!!.contexts["context-key"])
    // currently running replay id set in scope is applied to feedback
    assertEquals(scopeReplayId, sentFeedback.replayId)
    // screen set to scope is applied as url
    assertEquals("screen", sentFeedback.url)
    // extras and breadcrumbs are not applied to feedback
    assertNull(sentEvent!!.extras)
    assertNull(sentEvent!!.breadcrumbs)
  }

  @Test
  fun `when captureFeedback, replay controller is stopped if no replay id is provided`() {
    var sentEvent: SentryEvent? = null
    fixture.sentryOptions.setBeforeSendFeedback { e, _ ->
      sentEvent = e
      e
    }
    val replayController = mock<ReplayController>()
    val replayId = SentryId()
    val scope = createScope()
    whenever(replayController.captureReplay(any())).thenReturn(replayId)
    val sut = fixture.getSut { it.setReplayController(replayController) }
    // When there is no replay id in the feedback
    sut.captureFeedback(Feedback("message"), null, scope)

    // Then the replay controller captures the replay
    verify(replayController).captureReplay(eq(false))

    val sentFeedback = sentEvent!!.contexts.feedback
    assertNotNull(sentFeedback)
    // And the replay id returned by the replay controller is set
    assertEquals(replayId, sentFeedback.replayId)
  }

  @Test
  fun `when captureFeedback, replay controller is not stopped if replay id is provided`() {
    var sentEvent: SentryEvent? = null
    fixture.sentryOptions.setBeforeSendFeedback { e, _ ->
      sentEvent = e
      e
    }
    val replayController = mock<ReplayController>()
    val replayId = SentryId()
    val scope = createScope()
    whenever(replayController.captureReplay(any())).thenReturn(replayId)
    val sut = fixture.getSut { it.setReplayController(replayController) }
    // When there is replay id in the feedback
    val feedback = Feedback("message")
    feedback.setReplayId(SentryId())
    sut.captureFeedback(feedback, null, scope)

    // Then the replay controller doesn't capture the replay
    verify(replayController, never()).captureReplay(any())

    val sentFeedback = sentEvent!!.contexts.feedback
    assertNotNull(sentFeedback)
    // And the replay id is set to the one from the scope (coming from the replay controller)
    assertNotNull(sentFeedback.replayId)
    assertNotEquals(replayId, sentFeedback.replayId)
  }

  @Test
  fun `when beforeSendFeedback is set, callback is invoked`() {
    var invoked = false
    fixture.sentryOptions.setBeforeSendFeedback { event: SentryEvent, _: Hint ->
      invoked = true
      event
    }
    fixture.getSut().captureFeedback(Feedback("message"), null, createScope())
    assertTrue(invoked)
  }

  @Test
  fun `when beforeSendFeedback returns null, feedback is dropped`() {
    fixture.sentryOptions.setBeforeSendFeedback { event: SentryEvent, _: Hint -> null }
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    fixture.getSut().captureFeedback(Feedback("message"), null, createScope())
    verify(fixture.transport, never()).send(any(), anyOrNull())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(DiscardedEvent(DiscardReason.BEFORE_SEND.reason, DataCategory.Feedback.category, 1)),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.BEFORE_SEND, DataCategory.Feedback, 1)
  }

  @Test
  fun `when beforeSendFeedback returns new instance, new instance is sent`() {
    val expected = SentryEvent().apply { contexts.setFeedback(Feedback("expected")) }
    fixture.sentryOptions.setBeforeSendFeedback { _, _ -> expected }

    fixture.getSut().captureFeedback(Feedback("sent"), null, Scope(fixture.sentryOptions))

    verify(fixture.transport)
      .send(
        check {
          val event = getEventFromData(it.items.first().data)
          assertEquals("expected", event.contexts.feedback!!.message)
        },
        anyOrNull(),
      )
    verifyNoMoreInteractions(fixture.transport)
  }

  @Test
  fun `when beforeSendFeedback throws an exception, feedback is dropped`() {
    val exception = Exception("test")
    fixture.sentryOptions.setBeforeSendFeedback { _, _ -> throw exception }

    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val id =
      fixture.getSut().captureFeedback(Feedback("message"), null, Scope(fixture.sentryOptions))
    assertEquals(SentryId.EMPTY_ID, id)

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Feedback.category, 1),
      ),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Feedback, 1)
  }

  @Test
  fun `when feedback is dropped, captures client report with datacategory feedback`() {
    fixture.sentryOptions.addEventProcessor(DropEverythingEventProcessor())
    val onDiscardMock = mock<SentryOptions.OnDiscardCallback>()
    fixture.sentryOptions.onDiscard = onDiscardMock

    val sut = fixture.getSut()
    sut.captureFeedback(Feedback("message"), null, createScope())

    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.EVENT_PROCESSOR.reason, DataCategory.Feedback.category, 1),
      ),
    )

    verify(onDiscardMock, times(1)).execute(DiscardReason.EVENT_PROCESSOR, DataCategory.Feedback, 1)
  }

  @Test
  fun `throwing feedback processor drops feedback and stops callbacks`() {
    val throwingProcessor = mock<EventProcessor>()
    val nextProcessor = mock<EventProcessor>()
    val beforeSend = mock<SentryOptions.BeforeSendCallback>()
    val onDiscard = mock<SentryOptions.OnDiscardCallback>()
    whenever(throwingProcessor.process(any<SentryEvent>(), anyOrNull()))
      .thenThrow(IllegalStateException("test"))
    fixture.sentryOptions.addEventProcessor(throwingProcessor)
    fixture.sentryOptions.addEventProcessor(nextProcessor)
    fixture.sentryOptions.beforeSendFeedback = beforeSend
    fixture.sentryOptions.onDiscard = onDiscard

    val id = fixture.getSut().captureFeedback(Feedback("message"), null, createScope())

    assertThat(id).isEqualTo(SentryId.EMPTY_ID)
    verify(nextProcessor, never()).process(any<SentryEvent>(), anyOrNull())
    verify(beforeSend, never()).execute(any(), anyOrNull())
    verify(fixture.transport, never()).send(any(), anyOrNull())
    assertClientReport(
      fixture.sentryOptions.clientReportRecorder,
      listOf(
        DiscardedEvent(DiscardReason.CALLBACK_ERROR.reason, DataCategory.Feedback.category, 1),
      ),
    )
    verify(onDiscard).execute(DiscardReason.CALLBACK_ERROR, DataCategory.Feedback, 1)
  }

  // endregion

  private fun givenScopeWithStartedSession(
    errored: Boolean = false,
    crashed: Boolean = false,
  ): IScope {
    val scope = createScope(fixture.sentryOptions)
    scope.startSession()

    if (errored) {
      scope.withSession { it?.update(Session.State.Ok, "some-user-agent", true) }
    }

    if (crashed) {
      scope.withSession { it?.update(Session.State.Crashed, "some-user-agent", true) }
    }

    return scope
  }

  private fun thenNothingIsSent() {
    verify(fixture.transport, never()).send(anyOrNull(), anyOrNull())
  }

  private fun thenEnvelopeIsSentWith(
    eventCount: Int,
    sessionCount: Int,
    attachmentCount: Int = 0,
    transactionCount: Int = 0,
  ) {
    val argumentCaptor = argumentCaptor<SentryEnvelope>()
    verify(fixture.transport, times(1)).send(argumentCaptor.capture(), anyOrNull())

    val envelope = argumentCaptor.firstValue
    val envelopeItemTypes = envelope.items.map { it.header.type }
    assertEquals(eventCount, envelopeItemTypes.count { it == SentryItemType.Event })
    assertEquals(sessionCount, envelopeItemTypes.count { it == SentryItemType.Session })
    assertEquals(attachmentCount, envelopeItemTypes.count { it == SentryItemType.Attachment })
    assertEquals(transactionCount, envelopeItemTypes.count { it == SentryItemType.Transaction })
  }

  private fun thenSessionIsStillOK(scope: IScope) {
    val sessionAfterCapture = scope.withSession {}!!
    assertEquals(0, sessionAfterCapture.errorCount())
    assertEquals(Session.State.Ok, sessionAfterCapture.status)
  }

  private fun thenSessionIsErrored(scope: IScope) {
    val sessionAfterCapture = scope.withSession {}!!
    assertTrue(sessionAfterCapture.errorCount() > 0)
    assertEquals(Session.State.Ok, sessionAfterCapture.status)
  }

  private fun thenSessionIsCrashed(scope: IScope) {
    val sessionAfterCapture = scope.withSession {}!!
    assertTrue(sessionAfterCapture.errorCount() > 0)
    assertEquals(Session.State.Crashed, sessionAfterCapture.status)
  }

  class CustomBeforeSendCallback : SentryOptions.BeforeSendCallback {
    override fun execute(event: SentryEvent, hint: Hint): SentryEvent? {
      hint.screenshot = null
      hint.viewHierarchy = null
      hint.threadDump = null
      hint.tombstone = null
      return event
    }
  }

  private fun createReplayEvent(): SentryReplayEvent =
    SentryReplayEvent().apply {
      replayId = SentryId("f715e1d64ef64ea3ad7744b5230813c3")
      segmentId = 0
      timestamp = DateUtils.getDateTimeWithMillisPrecision("987654321.123")
      replayStartTimestamp = DateUtils.getDateTimeWithMillisPrecision("987654321.123")
      urls = listOf("ScreenOne")
      errorIds = listOf("ab3a347a4cc14fd4b4cf1dc56b670c5b")
      traceIds = listOf("340cfef948204549ac07c3b353c81c50")
    }

  private fun createReplayRecording(): ReplayRecording =
    ReplayRecording().apply {
      segmentId = 0
      payload = emptyList()
    }

  private fun createScope(options: SentryOptions = SentryOptions()): IScope {
    return Scope(options).apply {
      addBreadcrumb(Breadcrumb().apply { message = "message" })
      setExtra("extra", "extra")
      setTag("tags", "tags")
      fingerprint.add("fp")
      level = SentryLevel.FATAL
      user = User().apply { id = "id" }
      request = Request().apply { method = "post" }
    }
  }

  private fun createScopeWithAttachments(): IScope {
    return createScope().apply {
      addAttachment(fixture.attachment)
      addAttachment(fixture.attachment)

      val bytesTooBig = ByteArray((fixture.maxAttachmentSize + 1).toInt()) { 0 }
      addAttachment(
        Attachment(bytesTooBig, "will_get_dropped.txt", "application/octet-stream", true),
      )
    }
  }

  private fun createEvent(): SentryEvent {
    return SentryEvent().apply {
      addBreadcrumb(Breadcrumb().apply { message = "eventMessage" })
      setExtra("eventExtra", "eventExtra")
      setTag("eventTag", "eventTag")
      fingerprints = listOf("eventFp")
      transaction = "eventTransaction"
      level = SentryLevel.DEBUG
      user = User().apply { id = "eventId" }
    }
  }

  private fun createServerTransaction(statusCode: Any): SentryTransaction {
    return SentryTransaction(fixture.sentryTracer).apply {
      contexts.trace!!.data[SpanDataConvention.SENTRY_KIND_KEY] = "server"
      contexts.trace!!.data[SpanDataConvention.HTTP_STATUS_CODE_KEY] = statusCode
    }
  }

  private fun createSession(release: String = "rel"): Session {
    return Session("dis", User(), "env", release)
  }

  private val checkIn = CheckIn("some_slug", CheckInStatus.OK)

  internal class CustomTransportGate : ITransportGate {
    override fun isConnected(): Boolean = false
  }

  private fun createNonHandledException(): List<SentryException> {
    val exception = SentryException().apply { mechanism = Mechanism().apply { isHandled = false } }
    return listOf(exception)
  }

  private fun createHandledException(): List<SentryException> {
    return listOf(SentryException())
  }

  private fun getEventFromData(data: ByteArray): SentryEvent {
    val inputStream = InputStreamReader(ByteArrayInputStream(data))
    return fixture.sentryOptions.serializer.deserialize(inputStream, SentryEvent::class.java)!!
  }

  private fun getTransactionFromData(data: ByteArray): SentryTransaction {
    val inputStream = InputStreamReader(ByteArrayInputStream(data))
    return fixture.sentryOptions.serializer.deserialize(
      inputStream,
      SentryTransaction::class.java,
    )!!
  }

  private fun getProfileChunkFromData(data: ByteArray): ProfileChunk {
    val inputStream = InputStreamReader(ByteArrayInputStream(data))
    return fixture.sentryOptions.serializer.deserialize(inputStream, ProfileChunk::class.java)!!
  }

  private fun getProfileChunkFromEnvelope(envelope: SentryEnvelope): ProfileChunk {
    val profileChunkItem =
      envelope.items.first { item -> item.header.type == SentryItemType.ProfileChunk }
    return getProfileChunkFromData(profileChunkItem.data)
  }

  private fun getReplayFromData(data: ByteArray): SentryReplayEvent? {
    val unpacker = MessagePack.newDefaultUnpacker(data)
    val mapSize = unpacker.unpackMapHeader()
    for (i in 0 until mapSize) {
      val key = unpacker.unpackString()
      when (key) {
        SentryItemType.ReplayEvent.itemType -> {
          val replayEventLength = unpacker.unpackBinaryHeader()
          val replayEventBytes = unpacker.readPayload(replayEventLength)
          return fixture.sentryOptions.serializer.deserialize(
            InputStreamReader(replayEventBytes.inputStream()),
            SentryReplayEvent::class.java,
          )!!
        }
      }
    }
    return null
  }

  private fun verifyAttachmentsInEnvelope(eventId: SentryId?) {
    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(eventId, actual.header.eventId)

          assertEquals(fixture.sentryOptions.sdkVersion, actual.header.sdkVersion)

          assertEquals(4, actual.items.filter { it.header.type != SentryItemType.Profile }.count())
          val attachmentItems =
            actual.items.filter { item -> item.header.type == SentryItemType.Attachment }.toList()

          assertEquals(3, attachmentItems.size)

          val attachmentItem = attachmentItems.first()
          assertEquals(fixture.attachment.contentType, attachmentItem.header.contentType)
          assertEquals(fixture.attachment.filename, attachmentItem.header.fileName)
          assertEquals(fixture.attachment.bytes?.size, attachmentItem.header.length)

          val expectedBytes = fixture.attachment.bytes!!
          assertArrayEquals(expectedBytes, attachmentItem.data)

          val attachmentItemTooBig = attachmentItems.last()
          assertFailsWith<SentryEnvelopeException>(
            "Getting data from attachment should" +
              "throw an exception, because the attachment is too big.",
          ) {
            attachmentItemTooBig.data
          }
        },
        anyOrNull(),
      )
  }

  private fun verifyProfilingTraceInEnvelope(eventId: SentryId?) {
    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(eventId, actual.header.eventId)

          val profilingTraceItem =
            actual.items.firstOrNull { item -> item.header.type == SentryItemType.Profile }
          assertNotNull(profilingTraceItem?.data)
        },
        anyOrNull(),
      )
  }

  private fun verifyProfileChunkInEnvelope(eventId: SentryId?) {
    verify(fixture.transport)
      .send(
        check { actual ->
          assertEquals(eventId, actual.header.eventId)

          val profilingTraceItem =
            actual.items.firstOrNull { item -> item.header.type == SentryItemType.ProfileChunk }
          assertNotNull(profilingTraceItem?.data)
        },
      )
  }

  private class NonErroredHint : NonErrored

  private class AbnormalHint(private val mechanism: String? = null) : AbnormalExit {
    override fun mechanism(): String? = mechanism

    override fun ignoreCurrentThread(): Boolean = false

    override fun timestamp(): Long? = null
  }

  private class BackfillableHint : Backfillable {
    override fun shouldEnrich(): Boolean = false
  }

  private class CachedHint : Cached

  private class CachedWithApplyScopeHint : Cached, ApplyScopeData
}

class DropEverythingEventProcessor : EventProcessor {

  override fun process(event: SentryEvent, hint: Hint): SentryEvent? {
    return null
  }

  override fun process(transaction: SentryTransaction, hint: Hint): SentryTransaction? {
    return null
  }

  override fun process(event: SentryReplayEvent, hint: Hint): SentryReplayEvent? {
    return null
  }
}

package io.sentry

import com.google.common.truth.Truth.assertThat
import io.sentry.cache.EnvelopeCache
import io.sentry.hints.Retryable
import io.sentry.hints.SubmissionResult
import io.sentry.protocol.SentryId
import io.sentry.transport.RateLimiter
import io.sentry.util.HintUtils
import io.sentry.util.noFlushTimeout
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever

class EnvelopeSenderTest {
  private class Fixture {
    var scopes: IScopes? = mock()
    var logger: ILogger? = mock()
    var serializer: ISerializer? = mock()
    var options = SentryOptions().noFlushTimeout()

    init {
      options.setDebug(true)
      options.setLogger(logger)
    }

    fun getSut(onPriorityFilesProcessed: Runnable? = null): EnvelopeSender =
      EnvelopeSender(
        scopes!!,
        serializer!!,
        logger!!,
        options.flushTimeoutMillis,
        options.maxQueueSize,
        onPriorityFilesProcessed,
      )
  }

  private lateinit var tempDirectory: Path
  private val fixture = Fixture()

  @BeforeTest
  fun `before send`() {
    tempDirectory = Files.createTempDirectory("send-cached-event-test")
  }

  @AfterTest
  fun `after send`() {
    File(tempDirectory.toUri()).delete()
  }

  @Test
  fun `when directory doesn't exist, processDirectory logs and returns`() {
    val sut = fixture.getSut()
    sut.processDirectory(File("i don't exist"))
    verify(fixture.logger)!!.log(
      eq(SentryLevel.ERROR),
      eq("Cache dir %s is null or is not a directory."),
      any<Any>(),
    )
    verifyNoMoreInteractions(fixture.scopes)
  }

  @Test
  fun `when directory is actually a file, processDirectory logs and returns`() {
    val sut = fixture.getSut()
    val testFile =
      File(
        Files.createTempFile("send-cached-event-test", EnvelopeCache.SUFFIX_ENVELOPE_FILE).toUri(),
      )
    testFile.deleteOnExit()
    sut.processDirectory(testFile)
    verify(fixture.logger)!!.log(
      eq(SentryLevel.ERROR),
      eq("Cache dir %s is null or is not a directory."),
      any<Any>(),
    )
    verifyNoMoreInteractions(fixture.scopes)
  }

  @Test
  fun `when directory has non event files, processDirectory skips them`() {
    val sut = fixture.getSut()
    val testFile =
      File(
        Files.createTempFile(tempDirectory, "send-cached-event-test", ".not-right-suffix").toUri(),
      )
    sut.processDirectory(File(tempDirectory.toUri()))
    testFile.deleteOnExit()
    verify(fixture.logger)!!.log(
      eq(SentryLevel.DEBUG),
      eq("Processing %d items from cache dir %s"),
      eq(0),
      any<Any>(),
    )
    verify(fixture.scopes, never())!!.captureEnvelope(any(), anyOrNull())
  }

  @Test
  fun `when directory has event files, processDirectory captures with scopes`() {
    val event = SentryEvent()
    val envelope = SentryEnvelope.from(fixture.serializer!!, event, null)
    whenever(fixture.serializer!!.deserializeEnvelope(any())).thenReturn(envelope)
    val sut = fixture.getSut()
    val testFile =
      File(
        Files.createTempFile(
            tempDirectory,
            "send-cached-event-test",
            EnvelopeCache.SUFFIX_ENVELOPE_FILE,
          )
          .toUri(),
      )
    testFile.deleteOnExit()
    sut.processDirectory(File(tempDirectory.toUri()))
    verify(fixture.scopes)!!.captureEnvelope(eq(envelope), any())
  }

  @Test
  fun `when serializer throws, error is logged, file deleted`() {
    val expected = RuntimeException()
    whenever(fixture.serializer!!.deserializeEnvelope(any())).doThrow(expected)
    val sut = fixture.getSut()
    val testFile =
      File(
        Files.createTempFile(
            tempDirectory,
            "send-cached-event-test",
            EnvelopeCache.SUFFIX_ENVELOPE_FILE,
          )
          .toUri(),
      )
    testFile.deleteOnExit()

    val hints = HintUtils.createWithTypeCheckHint(mock<Retryable>())
    sut.processFile(testFile, hints)
    verify(fixture.logger)!!.log(
      eq(SentryLevel.ERROR),
      eq(expected),
      eq("Failed to capture cached envelope %s"),
      eq(testFile.absolutePath),
    )
    verifyNoMoreInteractions(fixture.scopes)
    assertFalse(testFile.exists())
  }

  @Test
  fun `when scopes throws, file gets deleted`() {
    val expected = RuntimeException()
    whenever(fixture.serializer!!.deserializeEnvelope(any())).doThrow(expected)
    val sut = fixture.getSut()
    val testFile =
      File(
        Files.createTempFile(
            tempDirectory,
            "send-cached-event-test",
            EnvelopeCache.SUFFIX_ENVELOPE_FILE,
          )
          .toUri(),
      )
    testFile.deleteOnExit()
    sut.processFile(testFile, Hint())
    verify(fixture.logger)!!.log(
      eq(SentryLevel.ERROR),
      eq(expected),
      eq("Failed to capture cached envelope %s"),
      eq(testFile.absolutePath),
    )
    verifyNoMoreInteractions(fixture.scopes)
  }

  @Test
  fun `processes crash envelopes before regular envelopes and invokes callback before regular ones`() {
    val regular1 = File(tempDirectory.toFile(), "a-regular${EnvelopeCache.SUFFIX_ENVELOPE_FILE}")
    val regular2 = File(tempDirectory.toFile(), "z-regular${EnvelopeCache.SUFFIX_ENVELOPE_FILE}")
    val crash1 =
      File(
        tempDirectory.toFile(),
        "${EnvelopeCache.PREFIX_CRASH_ENVELOPE_FILE}1${EnvelopeCache.SUFFIX_ENVELOPE_FILE}",
      )
    val crash2 =
      File(
        tempDirectory.toFile(),
        "${EnvelopeCache.PREFIX_CRASH_ENVELOPE_FILE}2${EnvelopeCache.SUFFIX_ENVELOPE_FILE}",
      )
    regular1.writeText("regular1")
    regular2.writeText("regular2")
    crash1.writeText("crash1")
    crash2.writeText("crash2")

    val events = mutableListOf<String>()
    val callbackCount = AtomicInteger(0)
    whenever(fixture.serializer!!.deserializeEnvelope(any())).thenAnswer { invocation ->
      val label = (invocation.arguments[0] as InputStream).bufferedReader().readText()
      SentryEnvelope(
        SentryEnvelopeHeader(SentryId(), io.sentry.protocol.SdkVersion(label, "1.0")),
        emptyList(),
      )
    }
    whenever(fixture.scopes!!.captureEnvelope(any(), any())).thenAnswer { invocation ->
      val env = invocation.arguments[0] as SentryEnvelope
      val hint = invocation.arguments[1] as Hint
      events.add(env.header.sdkVersion!!.name)
      HintUtils.runIfHasType(hint, SubmissionResult::class.java) { it.setResult(true) }
      SentryId()
    }

    val sut =
      fixture.getSut(
        onPriorityFilesProcessed =
          Runnable {
            callbackCount.incrementAndGet()
            events.add("CALLBACK")
          },
      )
    sut.processDirectory(tempDirectory.toFile())

    assertThat(callbackCount.get()).isEqualTo(1)
    assertThat(events).hasSize(5)
    assertThat(events.subList(0, 2)).containsExactly("crash1", "crash2")
    assertThat(events[2]).isEqualTo("CALLBACK")
    assertThat(events.subList(3, 5)).containsExactly("regular1", "regular2")
  }

  @Test
  fun `invokes priority callback before regular envelopes when no crash envelopes exist`() {
    val regular = File(tempDirectory.toFile(), "regular${EnvelopeCache.SUFFIX_ENVELOPE_FILE}")
    regular.writeText("regular")

    val events = mutableListOf<String>()
    val envelope = SentryEnvelope(SentryEnvelopeHeader(SentryId()), emptyList())
    whenever(fixture.serializer!!.deserializeEnvelope(any())).thenReturn(envelope)
    whenever(fixture.scopes!!.captureEnvelope(any(), any())).thenAnswer { invocation ->
      val hint = invocation.arguments[1] as Hint
      events.add("regular")
      HintUtils.runIfHasType(hint, SubmissionResult::class.java) { it.setResult(true) }
      SentryId()
    }

    val sut = fixture.getSut(onPriorityFilesProcessed = Runnable { events.add("CALLBACK") })
    sut.processDirectory(tempDirectory.toFile())

    assertThat(events).containsExactly("CALLBACK", "regular").inOrder()
  }

  @Test
  fun `invokes priority callback when directory is empty or missing`() {
    val emptyCallbackCount = AtomicInteger(0)
    fixture
      .getSut(onPriorityFilesProcessed = Runnable { emptyCallbackCount.incrementAndGet() })
      .processDirectory(tempDirectory.toFile())
    assertThat(emptyCallbackCount.get()).isEqualTo(1)

    val missingCallbackCount = AtomicInteger(0)
    fixture
      .getSut(onPriorityFilesProcessed = Runnable { missingCallbackCount.incrementAndGet() })
      .processDirectory(File(tempDirectory.toFile(), "does-not-exist"))
    assertThat(missingCallbackCount.get()).isEqualTo(1)
  }

  @Test
  fun `invokes priority callback when rate limiting stops processing`() {
    val crash =
      File(
        tempDirectory.toFile(),
        "${EnvelopeCache.PREFIX_CRASH_ENVELOPE_FILE}1${EnvelopeCache.SUFFIX_ENVELOPE_FILE}",
      )
    crash.writeText("crash")
    val rateLimiter = mock<RateLimiter> { whenever(it.isActiveForCategory(any())).thenReturn(true) }
    whenever(fixture.scopes!!.rateLimiter).thenReturn(rateLimiter)

    val callbackCount = AtomicInteger(0)
    fixture
      .getSut(onPriorityFilesProcessed = Runnable { callbackCount.incrementAndGet() })
      .processDirectory(tempDirectory.toFile())

    assertThat(callbackCount.get()).isEqualTo(1)
    verify(fixture.scopes, never())!!.captureEnvelope(any(), any())
  }
}

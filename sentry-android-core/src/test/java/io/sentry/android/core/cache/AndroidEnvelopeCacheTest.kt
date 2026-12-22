package io.sentry.android.core.cache

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.sentry.DateUtils
import io.sentry.Hint
import io.sentry.ISerializer
import io.sentry.NoOpLogger
import io.sentry.SentryEnvelope
import io.sentry.SentryEnvelopeItem
import io.sentry.SentryEnvelopeItemHeader
import io.sentry.SentryEvent
import io.sentry.SentryItemType
import io.sentry.SentryOptions
import io.sentry.SentryUUID
import io.sentry.Session
import io.sentry.Session.State.Abnormal
import io.sentry.Session.State.Ok
import io.sentry.UncaughtExceptionHandlerIntegration.UncaughtExceptionHint
import io.sentry.android.core.AnrV2Integration.AnrV2Hint
import io.sentry.android.core.MemoryLimiterIntegration.MemoryLimiterHint
import io.sentry.android.core.SentryAndroidOptions
import io.sentry.android.core.internal.time.AndroidMonotonicTicker
import io.sentry.android.core.performance.AppStartMetrics
import io.sentry.cache.EnvelopeCache
import io.sentry.protocol.SentryTransaction
import io.sentry.protocol.TransactionInfo
import io.sentry.time.Stopwatch
import io.sentry.time.TestMonotonicTicker
import io.sentry.util.HintUtils
import java.io.File
import java.lang.IllegalArgumentException
import java.time.Duration
import java.util.Date
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.same
import org.mockito.kotlin.whenever
import org.robolectric.shadows.ShadowSystemClock

@RunWith(AndroidJUnit4::class)
class AndroidEnvelopeCacheTest {
  @get:Rule val tmpDir = TemporaryFolder()

  private class Fixture {
    val envelope =
      mock<SentryEnvelope> {
        whenever(it.header).thenReturn(mock())
        val eventItem =
          mock<SentryEnvelopeItem> {
            whenever(it.header)
              .thenReturn(
                SentryEnvelopeItemHeader(SentryItemType.Event, 0, null, null, null, null, null),
              )
          }
        whenever(it.items).thenReturn(listOf(eventItem))
      }
    val options = SentryAndroidOptions()
    val ticker = TestMonotonicTicker()
    lateinit var startupCrashMarkerFile: File
    lateinit var lastReportedAnrFile: File
    lateinit var lastReportedMemoryLimiterFile: File

    fun getSut(
      dir: TemporaryFolder,
      sdkInitStarted: Boolean = false,
      optionsCallback: ((SentryOptions) -> Unit)? = null,
    ): AndroidEnvelopeCache {
      options.cacheDirPath = dir.newFolder("sentry-cache").absolutePath
      optionsCallback?.invoke(options)
      val outboxDir = File(options.outboxPath!!)
      outboxDir.mkdirs()

      startupCrashMarkerFile = File(outboxDir, EnvelopeCache.STARTUP_CRASH_MARKER_FILE)
      lastReportedAnrFile = File(options.cacheDirPath!!, AndroidEnvelopeCache.LAST_ANR_REPORT)
      lastReportedMemoryLimiterFile =
        File(options.cacheDirPath!!, AndroidEnvelopeCache.LAST_MEMORY_LIMITER_REPORT)

      if (sdkInitStarted) {
        AppStartMetrics.getInstance().setSdkInitStopwatch(Stopwatch.started(ticker))
      }

      return AndroidEnvelopeCache(options)
    }
  }

  private val fixture = Fixture()

  @BeforeTest
  fun `set up`() {
    AppStartMetrics.getInstance().clear()
  }

  @Test
  fun `when no uncaught hint exists, does not write startup crash file`() {
    val cache = fixture.getSut(tmpDir)

    cache.storeEnvelope(fixture.envelope, Hint())

    assertFalse(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `when sdk init has not started, does not write startup crash file`() {
    val cache = fixture.getSut(tmpDir)

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    assertFalse(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `when time since sdk init is more than duration threshold, does not write startup crash file`() {
    val cache = fixture.getSut(dir = tmpDir, sdkInitStarted = true)
    fixture.ticker.advance(4, SECONDS)

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    assertFalse(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `when the device slept through the threshold since sdk init, does not write startup crash file`() {
    val cache = fixture.getSut(dir = tmpDir)
    AppStartMetrics.getInstance()
      .setSdkInitStopwatch(Stopwatch.started(AndroidMonotonicTicker.getInstance()))
    ShadowSystemClock.simulateDeepSleep(Duration.ofHours(5))

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    assertFalse(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `when outbox dir is not set, does not write startup crash file`() {
    val cache = fixture.getSut(dir = tmpDir, sdkInitStarted = true)
    fixture.ticker.advance(1, SECONDS)

    fixture.options.cacheDirPath = null

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    assertFalse(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `when time since sdk init is less than duration threshold, writes startup crash file`() {
    val cache = fixture.getSut(dir = tmpDir, sdkInitStarted = true)
    fixture.ticker.advance(1, SECONDS)

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    assertTrue(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `startup crash writes crash-prefixed envelope file and marker`() {
    val cache = fixture.getSut(dir = tmpDir, sdkInitStarted = true)
    fixture.ticker.advance(1, SECONDS)

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    val envelopeFiles =
      File(fixture.options.cacheDirPath!!).listFiles { _, name ->
        name.endsWith(EnvelopeCache.SUFFIX_ENVELOPE_FILE)
      }!!
    assertThat(envelopeFiles).hasLength(1)
    assertThat(envelopeFiles[0].name).startsWith(EnvelopeCache.PREFIX_CRASH_ENVELOPE_FILE)
    assertThat(fixture.startupCrashMarkerFile.exists()).isTrue()
  }

  @Test
  fun `transaction with uncaught hint does not get crash prefix or write startup crash marker`() {
    val cache = fixture.getSut(dir = tmpDir, sdkInitStarted = true)
    fixture.ticker.advance(1, SECONDS)

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    val txEnvelope =
      SentryEnvelope.from(
        fixture.options.serializer,
        SentryTransaction(
          "app.start",
          0.0,
          1.0,
          emptyList(),
          emptyMap(),
          TransactionInfo("custom"),
        ),
        null,
      )
    cache.storeEnvelope(txEnvelope, hints)

    val envelopeFiles =
      File(fixture.options.cacheDirPath!!).listFiles { _, name ->
        name.endsWith(EnvelopeCache.SUFFIX_ENVELOPE_FILE)
      }!!
    assertThat(envelopeFiles).hasLength(1)
    assertThat(envelopeFiles[0].name).doesNotContain(EnvelopeCache.PREFIX_CRASH_ENVELOPE_FILE)
    assertThat(fixture.startupCrashMarkerFile.exists()).isFalse()
  }

  @Test
  fun `when storing fails, does not write startup crash file`() {
    val serializer = mock<ISerializer>()
    val cache =
      fixture.getSut(dir = tmpDir, sdkInitStarted = true) { options ->
        options.setSerializer(serializer)
      }
    fixture.ticker.advance(1, SECONDS)
    whenever(serializer.serialize(same(fixture.envelope), any()))
      .thenThrow(RuntimeException("forced ex"))

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    val didStore = cache.storeEnvelope(fixture.envelope, hints)

    assertThat(didStore).isFalse()
    assertThat(fixture.startupCrashMarkerFile.exists()).isFalse()
  }

  @Test
  fun `hasStartupCrashMarker returns false when there is no marker`() {
    fixture.getSut(tmpDir)

    assertThat(AndroidEnvelopeCache.hasStartupCrashMarker(fixture.options)).isFalse()
  }

  @Test
  fun `hasStartupCrashMarker returns true and deletes the marker`() {
    fixture.getSut(tmpDir)
    fixture.startupCrashMarkerFile.createNewFile()

    assertThat(AndroidEnvelopeCache.hasStartupCrashMarker(fixture.options)).isTrue()
    assertThat(fixture.startupCrashMarkerFile.exists()).isFalse()
  }

  @Test
  fun `creates outbox dir when writing startup crash file and dir does not exist yet`() {
    val cache = fixture.getSut(dir = tmpDir, sdkInitStarted = true)
    fixture.ticker.advance(1, SECONDS)

    val outboxDir = File(fixture.options.outboxPath!!)
    assertTrue(outboxDir.deleteRecursively())
    assertFalse(outboxDir.exists())

    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())
    cache.storeEnvelope(fixture.envelope, hints)

    assertTrue(fixture.startupCrashMarkerFile.exists())
  }

  @Test
  fun `when no AnrV2 hint exists, does not write last anr report file`() {
    val cache = fixture.getSut(tmpDir)

    cache.storeEnvelope(fixture.envelope, Hint())

    assertFalse(fixture.lastReportedAnrFile.exists())
  }

  @Test
  fun `when cache dir is not set, does not write last anr report file`() {
    val cache = fixture.getSut(tmpDir)

    fixture.options.cacheDirPath = null

    val hints =
      HintUtils.createWithTypeCheckHint(
        AnrV2Hint(0, NoOpLogger.getInstance(), 12345678L, false, false),
      )
    cache.storeEnvelope(fixture.envelope, hints)

    assertFalse(fixture.lastReportedAnrFile.exists())
  }

  @Test
  fun `when AnrV2 hint exists, writes last anr report timestamp into file`() {
    val cache = fixture.getSut(tmpDir)

    val hints =
      HintUtils.createWithTypeCheckHint(
        AnrV2Hint(0, NoOpLogger.getInstance(), 12345678L, false, false),
      )
    cache.storeEnvelope(fixture.envelope, hints)

    assertTrue(fixture.lastReportedAnrFile.exists())
    assertEquals("12345678", fixture.lastReportedAnrFile.readText())
  }

  @Test
  fun `when cache dir is not set, throws upon reading last reported anr file`() {
    fixture.getSut(tmpDir)

    fixture.options.cacheDirPath = null

    try {
      AndroidEnvelopeCache.lastReportedAnr(fixture.options)
    } catch (e: Throwable) {
      assertTrue { e is IllegalArgumentException }
    }
  }

  @Test
  fun `when last reported anr file does not exist, returns null upon reading`() {
    fixture.getSut(tmpDir)

    val lastReportedAnr = AndroidEnvelopeCache.lastReportedAnr(fixture.options)

    assertEquals(null, lastReportedAnr)
  }

  @Test
  fun `when last reported anr file exists, returns timestamp from the file upon reading`() {
    fixture.getSut(tmpDir)
    fixture.lastReportedAnrFile.writeText("87654321")

    val lastReportedAnr = AndroidEnvelopeCache.lastReportedAnr(fixture.options)

    assertEquals(87654321L, lastReportedAnr)
  }

  @Test
  fun `when memory limiter hint exists, writes last memory limiter report timestamp into file`() {
    val cache = fixture.getSut(tmpDir)

    val hints =
      HintUtils.createWithTypeCheckHint(
        MemoryLimiterHint(0, NoOpLogger.getInstance(), 23456789L, false),
      )
    cache.storeEnvelope(fixture.envelope, hints)

    assertTrue(fixture.lastReportedMemoryLimiterFile.exists())
    assertEquals("23456789", fixture.lastReportedMemoryLimiterFile.readText())
  }

  @Test
  fun `memory limiter hint marks previous session abnormal at exit timestamp`() {
    val cache = fixture.getSut(tmpDir)
    val sessionStart = DateUtils.getCurrentDateTime()
    val exitTimestamp = sessionStart.time + 1_000
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    fixture.options.serializer.serialize(createSession(sessionStart), previousSessionFile.writer())
    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)

    cache.storeEnvelope(
      envelope,
      HintUtils.createWithTypeCheckHint(
        MemoryLimiterHint(0, NoOpLogger.getInstance(), exitTimestamp, true),
      ),
    )

    val updatedSession =
      fixture.options.serializer.deserialize(previousSessionFile.reader(), Session::class.java)!!
    assertThat(updatedSession.status).isEqualTo(Abnormal)
    assertThat(updatedSession.timestamp!!.time).isEqualTo(exitTimestamp)
    assertThat(updatedSession.abnormalMechanism).isEqualTo("memory_limiter")
  }

  // Protects against misbehaved clocks, stale cached state, or mismatched recovery data.
  @Test
  fun `memory limiter exit before previous session start does not mark session abnormal`() {
    val cache = fixture.getSut(tmpDir)
    val sessionStart = DateUtils.getCurrentDateTime()
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    fixture.options.serializer.serialize(createSession(sessionStart), previousSessionFile.writer())
    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)

    cache.storeEnvelope(
      envelope,
      HintUtils.createWithTypeCheckHint(
        MemoryLimiterHint(0, NoOpLogger.getInstance(), sessionStart.time - 1_000, true),
      ),
    )

    val updatedSession =
      fixture.options.serializer.deserialize(previousSessionFile.reader(), Session::class.java)!!
    assertThat(updatedSession.status).isEqualTo(Ok)
    assertThat(updatedSession.abnormalMechanism).isNull()
  }

  @Test
  fun `memory limiter and anr markers are stored independently`() {
    val cache = fixture.getSut(tmpDir)

    cache.storeEnvelope(
      fixture.envelope,
      HintUtils.createWithTypeCheckHint(
        AnrV2Hint(0, NoOpLogger.getInstance(), 12345678L, false, false),
      ),
    )
    cache.storeEnvelope(
      fixture.envelope,
      HintUtils.createWithTypeCheckHint(
        MemoryLimiterHint(0, NoOpLogger.getInstance(), 23456789L, false),
      ),
    )

    assertEquals("12345678", fixture.lastReportedAnrFile.readText())
    assertEquals("23456789", fixture.lastReportedMemoryLimiterFile.readText())
  }

  @Test
  fun `returns false if storing fails`() {
    val serializer = mock<ISerializer>()
    val cache = fixture.getSut(tmpDir) { options -> options.setSerializer(serializer) }
    whenever(serializer.serialize(same(fixture.envelope), any()))
      .thenThrow(RuntimeException("forced ex"))
    val hints = HintUtils.createWithTypeCheckHint(UncaughtHint())

    val didStore = cache.storeEnvelope(fixture.envelope, hints)
    assertFalse(didStore)
  }

  private fun createSession(started: Date): Session =
    Session(
      Ok,
      started,
      started,
      0,
      "distinct-id",
      SentryUUID.generateSentryId(),
      true,
      null,
      null,
      null,
      null,
      "environment",
      "release",
      null,
    )

  internal class UncaughtHint : UncaughtExceptionHint(0, NoOpLogger.getInstance())
}

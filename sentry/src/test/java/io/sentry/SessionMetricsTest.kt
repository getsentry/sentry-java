package io.sentry

import com.google.common.truth.Truth.assertThat
import io.sentry.UncaughtExceptionHandlerIntegration.UncaughtExceptionHint
import io.sentry.cache.EnvelopeCache
import io.sentry.exception.ExceptionMechanismException
import io.sentry.hints.AbnormalExit
import io.sentry.protocol.Geo
import io.sentry.protocol.Mechanism
import io.sentry.protocol.SdkVersion
import io.sentry.protocol.User
import io.sentry.test.createTestScopes
import io.sentry.transport.ITransport
import io.sentry.util.HintUtils
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock

class SessionMetricsTest {
  @get:Rule val tmpDir = TemporaryFolder()

  private val envelopes = mutableListOf<SentryEnvelope>()
  private lateinit var options: SentryOptions
  private lateinit var scopes: Scopes

  @BeforeTest
  fun setUp() {
    val transport =
      mock<ITransport> {
        on { send(any(), anyOrNull()) } doAnswer
          { invocation ->
            envelopes.add(invocation.getArgument(0))
            Unit
          }
      }
    options =
      SentryOptions().apply {
        dsn = "https://key@sentry.io/proj"
        release = "app@1.0.0"
        environment = "staging"
        distinctId = "device-1"
        sdkVersion = SdkVersion("sentry.java.android", "8.0.0")
        cacheDirPath = tmpDir.newFolder().absolutePath
        setTransportFactory { _, _ -> transport }
        metrics.isEnableSessionTracking = true
      }
    scopes = createTestScopes(options)
    options.setEnvelopeDiskCache(EnvelopeCache.create(options))
    scopes.bindClient(SentryClient(options))
    envelopes.clear()
  }

  @AfterTest
  fun tearDown() {
    Sentry.close()
  }

  @Test
  fun `sends no metrics when session tracking is disabled`() {
    options.metrics.isEnableSessionTracking = false

    scopes.startSession()
    scopes.endSession()

    assertThat(envelopes.map { it.types() })
      .containsExactly(listOf(SentryItemType.Session), listOf(SentryItemType.Session))
  }

  @Test
  fun `sends no metrics when automatic metrics are disabled`() {
    options.metrics.isEnabled = false

    scopes.startSession()

    assertThat(metrics()).isEmpty()
  }

  @Test
  fun `sends the start of a session next to the session update`() {
    scopes.setAttribute("tier", "gold")
    scopes.configureScope { it.user = userIn("DE") }

    scopes.startSession()

    val envelope = envelopes.single()
    // EnvelopeCache reads the session from the first item.
    assertThat(envelope.types())
      .containsExactly(SentryItemType.Session, SentryItemType.TraceMetric)
      .inOrder()
    val session = envelope.session()
    val metric = metrics().single()
    assertThat(metric.name).isEqualTo("session.started")
    assertThat(metric.type).isEqualTo("counter")
    assertThat(metric.value).isEqualTo(1.0)
    assertThat(metric.timestamp).isEqualTo(DateUtils.dateToSeconds(session.started!!))
    assertThat(metric.attributes!!.mapValues { it.value.value })
      .containsExactlyEntriesIn(
        mapOf(
          "sentry.origin" to "auto.session",
          "sentry.release" to "app@1.0.0",
          "sentry.environment" to "staging",
          "sentry.sdk.name" to "sentry.java.android",
          "sentry.sdk.version" to "8.0.0",
          "session.id" to session.sessionId,
          "user.id" to "device-1",
          "geo.country_code" to "DE",
          "tier" to "gold",
        ),
      )
  }

  @Test
  fun `sends status and duration when a session exits`() {
    scopes.startSession()
    envelopes.clear()

    scopes.endSession()

    val session = envelopes.single().session()
    val (ended, duration) = metrics()
    assertThat(ended.name).isEqualTo("session.ended")
    assertThat(ended.attribute("session.status")).isEqualTo("exited")
    assertThat(ended.attribute("session.errors")).isEqualTo(0)
    assertThat(duration.name).isEqualTo("session.duration")
    assertThat(duration.type).isEqualTo("distribution")
    assertThat(duration.unit).isEqualTo("second")
    assertThat(duration.value).isEqualTo(session.duration)
  }

  @Test
  fun `starting a session reports the end of the running one`() {
    scopes.startSession()
    envelopes.clear()

    scopes.startSession()

    assertThat(metrics().map { it.name })
      .containsExactly("session.ended", "session.duration", "session.started")
      .inOrder()
  }

  @Test
  fun `counts handled errors without ending the session`() {
    scopes.startSession()
    envelopes.clear()

    scopes.captureException(RuntimeException("handled"))
    assertThat(metrics()).isEmpty()

    scopes.endSession()
    val ended = metrics().first()
    assertThat(ended.attribute("session.status")).isEqualTo("exited")
    assertThat(ended.attribute("session.errors")).isEqualTo(1)
  }

  @Test
  fun `sends a crash in the envelope of the crash event and only once`() {
    scopes.startSession()
    envelopes.clear()

    captureCrash()
    scopes.endSession()

    assertThat(envelopes.first().types())
      .containsExactly(SentryItemType.Event, SentryItemType.Session, SentryItemType.TraceMetric)
    val ended = metrics().single()
    assertThat(ended.name).isEqualTo("session.ended")
    assertThat(ended.attribute("session.status")).isEqualTo("crashed")
    assertThat(ended.attribute("session.errors")).isEqualTo(1)
  }

  @Test
  fun `sends a crash when the crash event is sampled out`() {
    options.sampleRate = 0.0
    scopes.startSession()
    envelopes.clear()

    captureCrash()

    assertThat(envelopes.single().types())
      .containsExactly(SentryItemType.Session, SentryItemType.TraceMetric)
    assertThat(metrics().single().attribute("session.status")).isEqualTo("crashed")
  }

  @Test
  fun `reports an ANR once when the app recovers and ends the session`() {
    scopes.startSession()
    envelopes.clear()

    captureAnr()
    assertThat(metrics()).isEmpty()

    scopes.endSession()
    val ended = metrics().single()
    assertThat(ended.attribute("session.status")).isEqualTo("abnormal")
    assertThat(ended.attribute("session.abnormal_mechanism")).isEqualTo("anr_foreground")
  }

  @Test
  fun `reports an ANR on the next start when the app was killed`() {
    scopes.startSession()
    captureAnr()
    restartAndFinalize()

    val ended = metrics().single()
    assertThat(ended.name).isEqualTo("session.ended")
    assertThat(ended.attribute("session.status")).isEqualTo("abnormal")
  }

  @Test
  fun `reports a native crash with the release and environment of the crashed session`() {
    scopes.startSession()
    val session = envelopes.last().session()
    (options.envelopeDiskCache as EnvelopeCache).persistCurrentSession(session)
    val crashedAt = DateUtils.getTimestamp(session.started!!)
    File(options.cacheDirPath, EnvelopeCache.NATIVE_CRASH_MARKER_FILE).apply {
      parentFile.mkdirs()
      writeText(crashedAt)
    }
    options.release = "app@2.0.0"
    options.environment = "production"

    restartAndFinalize()

    val ended = metrics().single()
    assertThat(ended.attribute("session.status")).isEqualTo("crashed")
    assertThat(ended.attribute("session.id")).isEqualTo(session.sessionId)
    assertThat(ended.attribute("sentry.release")).isEqualTo("app@1.0.0")
    assertThat(ended.attribute("sentry.environment")).isEqualTo("staging")
    assertThat(ended.timestamp).isEqualTo(DateUtils.dateToSeconds(session.started!!))
  }

  @Test
  fun `beforeSend can drop session metrics but not the session`() {
    options.metrics.setBeforeSend { _, _ -> null }

    scopes.startSession()

    assertThat(envelopes.single().types()).containsExactly(SentryItemType.Session)
  }

  private fun restartAndFinalize() {
    envelopes.clear()
    val dir = options.cacheDirPath!!
    val cache = EnvelopeCache.create(options) as EnvelopeCache
    cache.movePreviousSession(
      EnvelopeCache.getCurrentSessionFile(dir),
      EnvelopeCache.getPreviousSessionFile(dir),
    )
    cache.flushPreviousSession()
    options.setEnvelopeDiskCache(cache)
    PreviousSessionFinalizer(options, scopes).run()
  }

  private fun captureCrash() {
    val mechanism = Mechanism().apply { isHandled = false }
    val throwable =
      ExceptionMechanismException(mechanism, RuntimeException("crash"), Thread.currentThread())
    scopes.captureEvent(
      SentryEvent(throwable),
      HintUtils.createWithTypeCheckHint(UncaughtExceptionHint(0, NoOpLogger.getInstance())),
    )
  }

  private fun captureAnr() {
    val hint =
      object : AbnormalExit {
        override fun mechanism() = "anr_foreground"

        override fun ignoreCurrentThread() = true

        override fun timestamp(): Long? = null
      }
    scopes.captureEvent(
      SentryEvent(RuntimeException("anr")),
      HintUtils.createWithTypeCheckHint(hint),
    )
  }

  private fun userIn(country: String) = User().apply { geo = Geo().apply { countryCode = country } }

  private fun metrics() =
    envelopes
      .flatMap { it.items }
      .filter { it.header.type == SentryItemType.TraceMetric }
      .flatMap { it.getMetrics(options.serializer)!!.items }

  private fun SentryEnvelope.types() = items.map { it.header.type }

  private fun SentryEnvelope.session() =
    options.serializer.deserialize(
      items.single { it.header.type == SentryItemType.Session }.data.inputStream().bufferedReader(),
      Session::class.java,
    )!!

  private fun SentryMetricsEvent.attribute(key: String) = attributes!![key]?.value
}

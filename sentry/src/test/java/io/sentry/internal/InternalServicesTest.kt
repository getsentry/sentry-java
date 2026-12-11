package io.sentry.internal

import com.google.common.truth.Truth.assertThat
import io.sentry.IAppStartExtender
import io.sentry.IDistributionApi
import io.sentry.ISentryExecutorService
import io.sentry.ISerializer
import io.sentry.NoOpLogger
import io.sentry.SentryFeedbackOptions
import io.sentry.SentryOptions
import io.sentry.cache.EnvelopeCache
import io.sentry.cache.IEnvelopeCache
import io.sentry.test.DeferredExecutorService
import io.sentry.time.EpochClock
import io.sentry.time.JavaMonotonicTicker
import io.sentry.time.MonotonicTicker
import io.sentry.time.SystemEpochClock
import io.sentry.transport.NoOpEnvelopeCache
import java.nio.file.Files
import java.util.concurrent.RejectedExecutionException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class InternalServicesTest {

  @Test
  fun `build creates a disk cache when a cache dir is set`() {
    val options =
      SentryOptions().apply { cacheDirPath = Files.createTempDirectory("sentry").toString() }

    val services = InternalServices.builder().build(options)

    assertThat(services.envelopeDiskCache).isInstanceOf(EnvelopeCache::class.java)
  }

  @Test
  fun `build uses a no-op disk cache without a cache dir`() {
    val services = InternalServices.builder().build(SentryOptions())

    assertThat(services.envelopeDiskCache).isSameInstanceAs(NoOpEnvelopeCache.getInstance())
  }

  @Test
  fun `the serializer is created on first use, not when it's read`() {
    var created = 0
    val services =
      InternalServices.builder()
        .lazySerializer {
          created++
          mock<ISerializer>()
        }
        .buildForTest()

    val serializer = services.serializer
    assertThat(created).isEqualTo(0)

    serializer.serialize(mapOf<String, Any>("a" to 1))
    serializer.serialize(mapOf<String, Any>("b" to 2))
    assertThat(created).isEqualTo(1)
  }

  @Test
  fun `close shuts the executor down`() {
    val executor = mock<ISentryExecutorService>()
    val services = InternalServices.builder().executorService(executor).buildForTest()

    services.close(false, 123, NoOpLogger.getInstance())

    verify(executor).close(123)
  }

  @Test
  fun `close on restart lets the executor finish its queued work first`() {
    val executor = spy(DeferredExecutorService())
    val queuedWork = mock<Runnable>()
    executor.submit(queuedWork)
    val services = InternalServices.builder().executorService(executor).buildForTest()

    services.close(true, 123, NoOpLogger.getInstance())
    verify(executor, never()).close(any())

    executor.runAll()
    inOrder(queuedWork, executor) {
      verify(queuedWork).run()
      verify(executor).close(123)
    }
  }

  @Test
  fun `close on restart shuts down right away when the executor rejects the shutdown task`() {
    val executor = mock<ISentryExecutorService>()
    whenever(executor.submit(any<Runnable>())).thenThrow(RejectedExecutionException())
    val services = InternalServices.builder().executorService(executor).buildForTest()

    services.close(true, 123, NoOpLogger.getInstance())

    verify(executor).close(123)
  }

  @Test
  fun `executorOrNew does not wait on the executor a re-init is closing`() {
    val closing = mock<ISentryExecutorService>()
    val options = SentryOptions().apply { executorService = closing }
    InternalServices.setCurrent(InternalServices.builder().executorService(closing).buildForTest())
    try {
      val executor = LegacyOptionsBridge.executorOrNew(options)

      assertThat(executor).isNotSameInstanceAs(closing)
      verify(closing, never()).isClosed
      executor.close(0)
    } finally {
      InternalServices.setCurrent(null)
    }
  }

  @Test
  fun `buildForTest fails on an internal service the test didn't set`() {
    val services = InternalServices.builder().envelopeDiskCache(mock()).buildForTest()

    val error = assertFailsWith<IllegalStateException> { services.executorService }
    assertThat(error).hasMessageThat().contains("executorService")
  }

  @Test
  fun `a cache set through the options setter wins over the platform's`() {
    val customerCache = mock<IEnvelopeCache>()
    val options = SentryOptions().apply { setEnvelopeDiskCache(customerCache) }

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().envelopeDiskCache(mock()),
        options,
      )

    assertThat(services.envelopeDiskCache).isSameInstanceAs(customerCache)
  }

  @Test
  fun `the options getters see the same internal services`() {
    val platformCache = mock<IEnvelopeCache>()
    val options = SentryOptions()

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().envelopeDiskCache(platformCache),
        options,
      )

    assertThat(options.envelopeDiskCache).isSameInstanceAs(platformCache)
    assertThat(options.executorService).isSameInstanceAs(services.executorService)
  }

  @Test
  fun `a closed executor from a previous init is replaced`() {
    val closed = mock<ISentryExecutorService>()
    whenever(closed.isClosed).thenReturn(true)
    val options = SentryOptions().apply { executorService = closed }

    val services = LegacyOptionsBridge.buildServices(InternalServices.builder(), options)

    assertThat(services.executorService).isNotSameInstanceAs(closed)
    services.executorService.close(0)
  }

  @Test
  fun `servicesOf reuses the internal services on the options`() {
    val executor = mock<ISentryExecutorService>()
    val cache = mock<IEnvelopeCache>()
    val options =
      SentryOptions().apply {
        executorService = executor
        setEnvelopeDiskCache(cache)
      }

    val services = LegacyOptionsBridge.servicesOf(options)

    assertThat(services.executorService).isSameInstanceAs(executor)
    assertThat(services.envelopeDiskCache).isSameInstanceAs(cache)
  }

  @Test
  fun `build uses the system clocks when none are set`() {
    val services = InternalServices.builder().executorService(mock()).build(SentryOptions())

    assertThat(services.epochClock).isSameInstanceAs(SystemEpochClock.getInstance())
    assertThat(services.monotonicTicker).isSameInstanceAs(JavaMonotonicTicker.getInstance())
  }

  @Test
  fun `buildForTest uses the system clocks when none are set`() {
    val services = InternalServices.builder().buildForTest()

    assertThat(services.epochClock).isSameInstanceAs(SystemEpochClock.getInstance())
    assertThat(services.monotonicTicker).isSameInstanceAs(JavaMonotonicTicker.getInstance())
  }

  @Test
  fun `clocks overridden on an options subclass win over the defaults`() {
    val epochClock = mock<EpochClock>()
    val ticker = mock<MonotonicTicker>()
    val options =
      object : SentryOptions() {
        override fun getEpochClock() = epochClock

        override fun getMonotonicTicker() = ticker
      }

    val services =
      LegacyOptionsBridge.buildServices(InternalServices.builder().executorService(mock()), options)

    assertThat(services.epochClock).isSameInstanceAs(epochClock)
    assertThat(services.monotonicTicker).isSameInstanceAs(ticker)
  }

  @Test
  fun `a ticker set by the platform wins over the options'`() {
    val platformTicker = mock<MonotonicTicker>()

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().executorService(mock()).monotonicTicker(platformTicker),
        SentryOptions(),
      )

    assertThat(services.monotonicTicker).isSameInstanceAs(platformTicker)
  }

  @Test
  fun `servicesOf reuses the clocks on the options`() {
    val epochClock = mock<EpochClock>()
    val ticker = mock<MonotonicTicker>()
    val options =
      object : SentryOptions() {
        override fun getEpochClock() = epochClock

        override fun getMonotonicTicker() = ticker
      }

    val services = LegacyOptionsBridge.servicesOf(options)

    assertThat(services.epochClock).isSameInstanceAs(epochClock)
    assertThat(services.monotonicTicker).isSameInstanceAs(ticker)
  }

  @Test
  fun `the platform's app start extender wins over the options'`() {
    val platformExtender = mock<IAppStartExtender>()
    val options = SentryOptions().apply { setAppStartExtender(mock()) }

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().executorService(mock()).appStartExtender(platformExtender),
        options,
      )

    assertThat(services.appStartExtender).isSameInstanceAs(platformExtender)
    assertThat(options.appStartExtender).isSameInstanceAs(platformExtender)
  }

  @Test
  fun `the options' app start extender is used when the platform sets none`() {
    val extender = mock<IAppStartExtender>()
    val options = SentryOptions().apply { setAppStartExtender(extender) }

    val services =
      LegacyOptionsBridge.buildServices(InternalServices.builder().executorService(mock()), options)

    assertThat(services.appStartExtender).isSameInstanceAs(extender)
    assertThat(LegacyOptionsBridge.servicesOf(options).appStartExtender).isSameInstanceAs(extender)
  }

  @Test
  fun `a distribution controller set through the options setter wins over the platform's`() {
    val customerController = mock<IDistributionApi>()
    val options = SentryOptions().apply { setDistributionController(customerController) }

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().executorService(mock()).distributionController(mock()),
        options,
      )

    assertThat(services.distributionController).isSameInstanceAs(customerController)
  }

  @Test
  fun `the options getter sees the platform's distribution controller`() {
    val platformController = mock<IDistributionApi>()
    val options = SentryOptions()

    LegacyOptionsBridge.buildServices(
      InternalServices.builder().executorService(mock()).distributionController(platformController),
      options,
    )

    assertThat(options.distributionController).isSameInstanceAs(platformController)
  }

  @Test
  fun `the platform's feedback form handler wins and the options getter sees it`() {
    val platformHandler = mock<SentryFeedbackOptions.IFormHandler>()
    val options = SentryOptions().apply { feedbackOptions.setFormHandler(mock()) }

    val services =
      LegacyOptionsBridge.buildServices(
        InternalServices.builder().executorService(mock()).feedbackFormHandler(platformHandler),
        options,
      )

    assertThat(services.feedbackFormHandler).isSameInstanceAs(platformHandler)
    assertThat(options.feedbackOptions.formHandler).isSameInstanceAs(platformHandler)
  }
}

package io.sentry.internal

import com.google.common.truth.Truth.assertThat
import io.sentry.ISentryExecutorService
import io.sentry.NoOpLogger
import io.sentry.SentryOptions
import io.sentry.test.DeferredExecutorService
import io.sentry.time.EpochClock
import io.sentry.time.JavaMonotonicTicker
import io.sentry.time.MonotonicTicker
import io.sentry.time.SystemEpochClock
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
  fun `close shuts the timer executor down`() {
    val timerExecutor = mock<ISentryExecutorService>()
    val services = InternalServices.builder().timerExecutorService(timerExecutor).buildForTest()

    services.close(false, 123, NoOpLogger.getInstance())

    verify(timerExecutor).close(123)
  }

  @Test
  fun `close on restart leaves the timer executor running`() {
    val timerExecutor = mock<ISentryExecutorService>()
    val services = InternalServices.builder().timerExecutorService(timerExecutor).buildForTest()

    services.close(true, 123, NoOpLogger.getInstance())

    verify(timerExecutor, never()).close(any())
  }

  @Test
  fun `buildForTest fails on an internal service the test didn't set`() {
    val services = InternalServices.builder().buildForTest()

    val error = assertFailsWith<IllegalStateException> { services.executorService }
    assertThat(error).hasMessageThat().contains("executorService")
  }

  @Test
  fun `the options getter sees the same executor`() {
    val options = SentryOptions()

    val services = LegacyOptionsBridge.buildServices(InternalServices.builder(), options)

    assertThat(options.executorService).isSameInstanceAs(services.executorService)
    assertThat(options.timerExecutorService).isSameInstanceAs(services.timerExecutorService)
    services.executorService.close(0)
    services.timerExecutorService.close(0)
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
  fun `a closed timer executor from a previous init is replaced`() {
    val closed = mock<ISentryExecutorService>()
    whenever(closed.isClosed).thenReturn(true)
    val options = SentryOptions().apply { setTimerExecutorService(closed) }

    val services = LegacyOptionsBridge.buildServices(InternalServices.builder(), options)

    assertThat(services.timerExecutorService).isNotSameInstanceAs(closed)
    services.timerExecutorService.close(0)
  }

  @Test
  fun `an open timer executor on the options is kept`() {
    val timerExecutor = mock<ISentryExecutorService>()
    val options = SentryOptions().apply { setTimerExecutorService(timerExecutor) }

    val services = LegacyOptionsBridge.buildServices(InternalServices.builder(), options)

    assertThat(services.timerExecutorService).isSameInstanceAs(timerExecutor)
  }

  @Test
  fun `servicesOf reuses the internal services on the options`() {
    val executor = mock<ISentryExecutorService>()
    val timerExecutor = mock<ISentryExecutorService>()
    val options =
      SentryOptions().apply {
        executorService = executor
        setTimerExecutorService(timerExecutor)
      }

    val services = LegacyOptionsBridge.servicesOf(options)

    assertThat(services.executorService).isSameInstanceAs(executor)
    assertThat(services.timerExecutorService).isSameInstanceAs(timerExecutor)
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
}

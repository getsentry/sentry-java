package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

class LoggerNavLeaseTracerTest {

  @Test
  fun `logs each line at debug level with the trace message template`() {
    val logger = mock<ILogger>()

    LoggerNavLeaseTracer.trace(options(logger, debug = true)) { "owner#1 resumed" }

    verify(logger).log(SentryLevel.DEBUG, "Nav3 lease: %s", "owner#1 resumed")
  }

  @Test
  fun `doesn't build or log a line while debug logging is off`() {
    val logger = mock<ILogger>()
    var built = false

    LoggerNavLeaseTracer.trace(options(logger, debug = false)) {
      built = true
      "owner#1 resumed"
    }

    assertThat(built).isFalse()
    verify(logger, never()).log(any(), any<String>(), any<Any>())
  }

  private fun options(logger: ILogger, debug: Boolean): SentryOptions =
    SentryOptions().apply {
      setLogger(logger)
      isDebug = debug
    }
}

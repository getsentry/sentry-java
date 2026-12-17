package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class DefaultNavRootDecisionLogTest {

  @Test
  fun `logs each line at debug level with the decision log's message template`() {
    val logger = mock<ILogger>()
    val decisionLog = DefaultNavRootDecisionLog { options(logger, debug = true) }

    decisionLog.log { "owner#1 resumed" }

    verify(logger).log(SentryLevel.DEBUG, "Nav3 root: %s", "owner#1 resumed")
  }

  @Test
  fun `doesn't build or log a line while debug logging is off`() {
    val logger = mock<ILogger>()
    val decisionLog = DefaultNavRootDecisionLog { options(logger, debug = false) }
    var built = false

    decisionLog.log {
      built = true
      "owner#1 resumed"
    }

    assertThat(built).isFalse()
    verify(logger, never()).log(any(), any<String>(), any<Any>())
  }

  @Test
  fun `logs each line with the options current when the line is logged`() {
    val loggerBeforeInit = mock<ILogger>()
    val loggerAfterInit = mock<ILogger>()
    var options = options(loggerBeforeInit, debug = true)
    val decisionLog = DefaultNavRootDecisionLog { options }

    decisionLog.log { "owner#1 resumed" }
    options = options(loggerAfterInit, debug = true)
    decisionLog.log { "owner#1 paused" }

    verify(loggerBeforeInit).log(SentryLevel.DEBUG, "Nav3 root: %s", "owner#1 resumed")
    verify(loggerAfterInit).log(SentryLevel.DEBUG, "Nav3 root: %s", "owner#1 paused")
  }

  @Test
  fun `ignores what the logger throws`() {
    val logger = mock<ILogger>()
    whenever(logger.isEnabled(any())).thenReturn(true)
    doThrow(IllegalStateException("The host app's logger failed"))
      .whenever(logger)
      .log(any(), any<String>(), any<Any>())
    val decisionLog = DefaultNavRootDecisionLog { options(logger, debug = true) }

    decisionLog.log { "owner#1 resumed" }

    verify(logger).log(SentryLevel.DEBUG, "Nav3 root: %s", "owner#1 resumed")
  }

  private fun options(logger: ILogger, debug: Boolean): SentryOptions =
    SentryOptions().apply {
      setLogger(logger)
      isDebug = debug
    }
}

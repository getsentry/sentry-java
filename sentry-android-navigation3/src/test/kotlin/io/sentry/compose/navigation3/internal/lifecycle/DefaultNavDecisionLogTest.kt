package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import kotlin.test.assertFailsWith
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** Covers [DefaultNavDecisionLog] and the `debugName` properties declared next to it. */
class DefaultNavDecisionLogTest {

  // region log()

  @Test
  fun `log() - logs the line at DEBUG level with the decision log's message template`() {
    val logger = mock<ILogger>()
    val decisionLog = DefaultNavDecisionLog { options(logger, debug = true) }

    decisionLog.log { "owner#1 resumed" }

    verify(logger).log(SentryLevel.DEBUG, "Nav3 effect: %s", "owner#1 resumed")
  }

  @Test
  fun `log() - doesn't build or log the line while the SDK's debug option is off`() {
    val logger = mock<ILogger>()
    val decisionLog = DefaultNavDecisionLog { options(logger, debug = false) }
    var built = false

    decisionLog.log {
      built = true
      "owner#1 resumed"
    }

    assertThat(built).isFalse()
    verify(logger, never()).log(any(), any<String>(), any<Any>())
  }

  @Test
  fun `log() - doesn't build or log the line while the SDK's diagnostic level is above DEBUG`() {
    val logger = mock<ILogger>()
    val decisionLog = DefaultNavDecisionLog {
      options(logger, debug = true, diagnosticLevel = SentryLevel.INFO)
    }
    var built = false

    decisionLog.log {
      built = true
      "owner#1 resumed"
    }

    assertThat(built).isFalse()
    verify(logger, never()).log(any(), any<String>(), any<Any>())
  }

  @Test
  fun `log() - logs each line with the options current when the line is logged`() {
    val loggerBeforeInit = mock<ILogger>()
    val loggerAfterInit = mock<ILogger>()
    var options = options(loggerBeforeInit, debug = true)
    val decisionLog = DefaultNavDecisionLog { options }

    decisionLog.log { "owner#1 resumed" }
    options = options(loggerAfterInit, debug = true)
    decisionLog.log { "owner#1 paused" }

    verify(loggerBeforeInit).log(SentryLevel.DEBUG, "Nav3 effect: %s", "owner#1 resumed")
    verify(loggerAfterInit).log(SentryLevel.DEBUG, "Nav3 effect: %s", "owner#1 paused")
  }

  @Test
  fun `log() - ignores what the logger throws`() {
    val logger = mock<ILogger>()
    doThrow(IllegalStateException("The host app's logger failed"))
      .whenever(logger)
      .log(any(), any<String>(), any<Any>())
    val decisionLog = DefaultNavDecisionLog { options(logger, debug = true) }

    decisionLog.log { "owner#1 resumed" }

    verify(logger).log(SentryLevel.DEBUG, "Nav3 effect: %s", "owner#1 resumed")
  }

  @Test
  fun `log() - rethrows a fatal error that the logger throws`() {
    val logger = mock<ILogger>()
    val fatalError = OutOfMemoryError("The host app's logger ran out of memory")
    doThrow(fatalError).whenever(logger).log(any(), any<String>(), any<Any>())
    val decisionLog = DefaultNavDecisionLog { options(logger, debug = true) }

    val thrown = assertFailsWith<OutOfMemoryError> { decisionLog.log { "owner#1 resumed" } }

    assertThat(thrown).isSameInstanceAs(fatalError)
  }

  // endregion

  // region debugName

  @Test
  fun `debugName - is the simple name of the receiver's class`() {
    val options = SentryOptions()

    assertThat(options.debugName).isEqualTo("SentryOptions")
  }

  @Test
  fun `debugName - is the full name of the receiver's class if that class is anonymous`() {
    val anonymous =
      object : Runnable {
        override fun run() = Unit
      }

    assertThat(anonymous.debugName).isEqualTo(anonymous.javaClass.name)
  }

  // endregion

  private fun options(
    logger: ILogger,
    debug: Boolean,
    diagnosticLevel: SentryLevel = SentryLevel.DEBUG,
  ): SentryOptions =
    SentryOptions().apply {
      setLogger(logger)
      isDebug = debug
      setDiagnosticLevel(diagnosticLevel)
    }
}

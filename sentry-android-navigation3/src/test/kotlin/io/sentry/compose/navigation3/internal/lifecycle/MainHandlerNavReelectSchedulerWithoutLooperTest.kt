package io.sentry.compose.navigation3.internal.lifecycle

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

/**
 * Covers [MainHandlerNavReelectScheduler] without Robolectric, where the stubbed Android framework
 * has no main Looper.
 */
class MainHandlerNavReelectSchedulerWithoutLooperTest {

  private val logger = mock<ILogger>()

  @Test
  fun `post() - without a main looper, runs each action before returning`() {
    val scheduler = MainHandlerNavReelectScheduler { logger }
    val ran = mutableListOf<String>()

    scheduler.post { ran += "first" }
    scheduler.post { ran += "second" }

    assertThat(ran).containsExactly("first", "second").inOrder()
  }

  @Test
  fun `post() - without a main looper, logs that it runs actions synchronously only once`() {
    val scheduler = MainHandlerNavReelectScheduler { logger }

    scheduler.post {}
    scheduler.post {}

    verify(logger, times(1))
      .log(SentryLevel.DEBUG, "No main Looper; running Nav3 reelections synchronously.")
  }
}

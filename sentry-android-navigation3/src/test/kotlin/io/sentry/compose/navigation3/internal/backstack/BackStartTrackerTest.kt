package io.sentry.compose.navigation3.internal.backstack

import com.google.common.truth.Truth.assertThat
import io.sentry.SentryDate
import io.sentry.SentryDateProvider
import io.sentry.SentryLongDate
import io.sentry.time.TestMonotonicTicker
import java.util.concurrent.TimeUnit
import org.junit.Test

class BackStartTrackerTest {

  private data class Route(val name: String)

  private val home = Route("home")
  private val profile = Route("profile")
  private val settings = Route("settings")

  private val backStartDate = SentryLongDate(1_000)
  private val laterBackStartDate = SentryLongDate(2_000)

  @Test
  fun `a pop to an entry below the top while the back navigation is in progress returns when it started`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isSameInstanceAs(backStartDate)
  }

  @Test
  fun `a pop to an entry further below the top returns when the back navigation started`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile, settings))

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isSameInstanceAs(backStartDate)
  }

  @Test
  fun `a pop within the settle window after the back navigation settles returns when it started`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))
    backStartTracker.onBackSettled()
    fixture.ticker.advance(
      TimeUnit.MILLISECONDS.toNanos(BACK_SETTLE_WINDOW_MILLIS) - 1,
      TimeUnit.NANOSECONDS,
    )

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isSameInstanceAs(backStartDate)
  }

  @Test
  fun `the settle window is measured from when the back navigation settles`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))
    fixture.ticker.advance(BACK_SETTLE_WINDOW_MILLIS * 10, TimeUnit.MILLISECONDS)
    backStartTracker.onBackSettled()
    fixture.ticker.advance(BACK_SETTLE_WINDOW_MILLIS - 1, TimeUnit.MILLISECONDS)

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isSameInstanceAs(backStartDate)
  }

  @Test
  fun `a pop exactly at the end of the settle window returns no back start`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))
    backStartTracker.onBackSettled()
    fixture.ticker.advance(BACK_SETTLE_WINDOW_MILLIS, TimeUnit.MILLISECONDS)

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isNull()
  }

  @Test
  fun `a pop after the settle window returns no back start`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))
    backStartTracker.onBackSettled()
    fixture.ticker.advance(BACK_SETTLE_WINDOW_MILLIS + 1, TimeUnit.MILLISECONDS)

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isNull()
  }

  @Test
  fun `a later back navigation replaces the earlier one`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home))
    backStartTracker.onBackSettled()
    fixture.ticker.advance(BACK_SETTLE_WINDOW_MILLIS, TimeUnit.MILLISECONDS)
    fixture.startBackAt(laterBackStartDate, listOf(home, profile))

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isSameInstanceAs(laterBackStartDate)
  }

  @Test
  fun `a back navigation started on an empty back stack records no back start`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, emptyList())

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isNull()
  }

  @Test
  fun `consumeStartOfPopTo() - returns no back start without a back navigation`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isNull()
  }

  @Test
  fun `consumeStartOfPopTo() - returns no back start for a new top that was not below the top`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))

    val start = backStartTracker.consumeStartOfPopTo(listOf(home, profile, settings))

    assertThat(start).isNull()
  }

  @Test
  fun `consumeStartOfPopTo() - returns no back start for a new top equal to but not the same as an entry below the top`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))

    val start = backStartTracker.consumeStartOfPopTo(listOf(Route("home")))

    assertThat(start).isNull()
  }

  @Test
  fun `consumeStartOfPopTo() - returns no back start for an empty back stack`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))

    val start = backStartTracker.consumeStartOfPopTo(emptyList())

    assertThat(start).isNull()
  }

  @Test
  fun `consumeStartOfPopTo() - keeps the back start while the top is unchanged`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))

    val unchangedTopStart = backStartTracker.consumeStartOfPopTo(listOf(settings, home, profile))
    val popStart = backStartTracker.consumeStartOfPopTo(listOf(settings, home))

    assertThat(unchangedTopStart).isNull()
    assertThat(popStart).isSameInstanceAs(backStartDate)
  }

  @Test
  fun `consumeStartOfPopTo() - consumes the back start once the top changes`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile, settings))
    backStartTracker.consumeStartOfPopTo(listOf(home, profile))

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isNull()
  }

  @Test
  fun `consumeStartOfPopTo() - consumes the back start once the top changes to an entry that was not below it`() {
    val fixture = Fixture.create()
    val backStartTracker = fixture.backStartTracker
    fixture.startBackAt(backStartDate, listOf(home, profile))
    backStartTracker.consumeStartOfPopTo(listOf(home, profile, settings))

    val start = backStartTracker.consumeStartOfPopTo(listOf(home))

    assertThat(start).isNull()
  }

  private class Fixture private constructor() {
    /** Measures the settle window. */
    val ticker = TestMonotonicTicker()

    /** What [backStartTracker]'s date provider returns as the current time. */
    var now: SentryDate = SentryLongDate(0)

    val backStartTracker =
      BackStartTracker<Route>(
        dateProvider = { SentryDateProvider { now } },
        ticker = { ticker },
      )

    /** Starts a back navigation on [backStack] at [date]. */
    fun startBackAt(date: SentryDate, backStack: List<Route>) {
      now = date
      backStartTracker.onBackStarted(backStack)
    }

    companion object {
      fun create(): Fixture = Fixture()
    }
  }
}

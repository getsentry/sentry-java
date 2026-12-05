package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseScenario.EffectKind.AUTO
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseScenario.EffectKind.MANUAL
import org.junit.Test

/**
 * Golden scenarios in which the Sentry Android Gradle Plugin's auto-instrumentation adds effects to
 * nav roots, alone or beside the host app's own `SentryNavEffect`. See [NavLeaseGoldenTest] for how
 * scenarios model Android.
 *
 * An auto-instrumented effect comes with each `NavDisplay`, and observes that `NavDisplay`'s back
 * stack. A manual effect the app calls for the same back stack sees the same navigation, so
 * scenarios navigate both.
 *
 * As on a device, an auto-instrumented effect attaches when its `NavDisplay` composes its entries,
 * after its host's lifecycle settles, so after any manual effect beside the `NavDisplay` (see
 * `NavLeaseScenario.step`). A manual effect called inside a `NavDisplay` entry isn't modeled.
 */
class NavLeaseSagpGoldenTest {

  @Test
  fun `auto-instrumented effect alone`() =
    leaseScenario(
      "sagp-auto-effect-alone",
      "One Activity whose NavDisplay is auto-instrumented, and which calls no SentryNavEffect, " +
        "launches, navigates, and goes to the background and back.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val (auto) = home.composeWith("Home", AUTO)
      home.navigate(listOf(auto), "Detail")
      home.pause()
      home.stop()
      home.start()
      home.resume()
    }

  @Test
  fun `manual effect before an auto-instrumented one`() =
    leaseScenario(
      "sagp-manual-then-auto",
      "One Activity calls SentryNavEffect before its auto-instrumented NavDisplay, for the same " +
        "back stack, then navigates.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val effects = home.composeWith("Home", MANUAL, AUTO)
      home.navigate(effects, "Detail")
    }

  @Test
  fun `manual effect after an auto-instrumented one`() =
    leaseScenario(
      "sagp-auto-then-manual",
      "One Activity calls SentryNavEffect after its auto-instrumented NavDisplay, for the same " +
        "back stack, then navigates. The NavDisplay composes its entries, which attaches its " +
        "effect, only after the Activity's content, so the manual effect still attaches first.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val effects = home.composeWith("Home", AUTO, MANUAL)
      home.navigate(effects, "Detail")
    }

  @Test
  fun `manual effect leaves while the auto-instrumented one stays`() =
    leaseScenario(
      "sagp-manual-leaves",
      "One Activity calls SentryNavEffect before its auto-instrumented NavDisplay, then stops " +
        "calling it, e.g., behind a condition, and navigates.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val (manual, auto) = home.composeWith("Home", MANUAL, AUTO)
      home.navigate(listOf(manual, auto), "Detail")
      manual.leave()
      home.navigate(listOf(auto), "Settings")
    }

  @Test
  fun `nested auto-instrumented NavDisplays`() =
    leaseScenario(
      "sagp-nested-auto-effects",
      "One Activity shows an auto-instrumented NavDisplay nested in another, e.g., tabs inside a " +
        "screen. The inner one navigates, then leaves, and the outer one navigates.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val (outer, inner) = home.composeWith("Home", AUTO, AUTO)
      home.navigate(listOf(inner), "Tab2")
      inner.leave()
      home.navigate(listOf(outer), "Detail")
    }

  @Test
  fun `auto-instrumented activity over a manual one`() =
    leaseScenario(
      "sagp-auto-activity-over-manual-activity",
      "An Activity with an auto-instrumented NavDisplay opens over one that calls SentryNavEffect, " +
        "then the user goes back.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.composeWith("Home", MANUAL)

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      detail.composeWith("Detail", AUTO)
      home.stop()

      detail.pause()
      home.start()
      home.resume()
      detail.stop()
      detail.destroy()
    }
}

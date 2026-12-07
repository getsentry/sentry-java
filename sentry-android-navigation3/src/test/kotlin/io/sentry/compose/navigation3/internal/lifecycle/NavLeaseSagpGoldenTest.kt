package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseScenario.EffectKind.AUTO
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseScenario.EffectKind.MANUAL
import io.sentry.compose.navigation3.internal.lifecycle.NavLeaseScenario.EffectKind.NESTED_AUTO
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
 * As on a device, an auto-instrumented effect attaches when its `NavDisplay` composes its entries.
 * A `NavDisplay` in a subcomposition, e.g., a `Scaffold`'s content, composes after its host's
 * lifecycle settles, so after any manual effect beside it (see `NavLeaseScenario.step`). A manual
 * effect called inside a `NavDisplay` entry isn't modeled.
 *
 * The pane scenarios match the sample's Multi-NavDisplay screen in a SAGP build, whose panes have
 * their `NavDisplay`s in a `Column`, not a subcomposition.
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
      val (outer, inner) = home.composeWith("Home", AUTO, NESTED_AUTO)
      home.navigate(listOf(inner), "Tab2")
      inner.leave()
      home.navigate(listOf(outer), "Detail")
    }

  @Test
  fun `manual effect joins and leaves a pane beside a resumed pane`() =
    leaseScenario(
      "sagp-manual-effect-in-pane-beside-leaseholder",
      "Two Fragment panes are resumed side by side, each with an auto-instrumented NavDisplay. " +
        "The detail pane composes last and holds the lease. The list pane's app starts calling " +
        "SentryNavEffect for its NavDisplay's back stack, navigates, stops calling it, and " +
        "navigates again. Nothing the user sees changes the list pane's place on screen.",
    ) {
      val (list, detail) = paneScenario()
      val (auto) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      val manual = list.join(MANUAL, "ListPane's app starts calling SentryNavEffect")
      list.navigate(listOf(manual, auto), "Item")
      manual.leave()
      list.navigate(listOf(auto), "Item 2")
    }

  @Test
  fun `sibling NavDisplay outlives the first in a pane beside a resumed pane`() =
    leaseScenario(
      "sagp-sibling-nav-display-in-pane-beside-leaseholder",
      "Two Fragment panes are resumed side by side, each with an auto-instrumented NavDisplay. " +
        "The detail pane composes last and holds the lease. The list pane shows a second " +
        "NavDisplay, which navigates, then stops showing its first, and the second navigates " +
        "again.",
    ) {
      val (list, detail) = paneScenario()
      val (first) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      val second = list.join(AUTO, "ListPane shows a second NavDisplay")
      list.navigate(listOf(second), "Item")
      first.leave()
      list.navigate(listOf(second), "Item 2")
    }

  @Test
  fun `leaseholder pane's manual effect joins and leaves`() =
    leaseScenario(
      "sagp-leaseholder-manual-effect-joins-and-leaves",
      "The detail pane is removed, so the list pane holds the lease as the only nav root, as in " +
        "a single-screen app. Its app starts calling SentryNavEffect for its NavDisplay's back " +
        "stack, navigates, stops calling it, and navigates again.",
    ) {
      val (list, detail) = paneScenario()
      val (auto) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      removePane(detail)
      val manual = list.join(MANUAL, "ListPane's app starts calling SentryNavEffect")
      list.navigate(listOf(manual, auto), "Item")
      manual.leave()
      list.navigate(listOf(auto), "Item 2")
    }

  @Test
  fun `leaseholder pane's recording NavDisplay leaves`() =
    leaseScenario(
      "sagp-leaseholder-first-nav-display-leaves",
      "The detail pane is removed, so the list pane holds the lease as the only nav root. It " +
        "shows a second NavDisplay, which navigates, then stops showing its first, which " +
        "recorded, and the second navigates again.",
    ) {
      val (list, detail) = paneScenario()
      val (first) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      removePane(detail)
      val second = list.join(AUTO, "ListPane shows a second NavDisplay")
      list.navigate(listOf(second), "Item")
      first.leave()
      list.navigate(listOf(second), "Item 2")
    }

  @Test
  fun `leaseholder pane's NavDisplay shows a nested NavDisplay`() =
    leaseScenario(
      "sagp-nested-nav-display-in-leaseholder",
      "The detail pane is removed, so the list pane holds the lease as the only nav root. Its " +
        "NavDisplay navigates to an entry with a NavDisplay of its own, as a screen with tabs " +
        "has, which navigates. Then the outer NavDisplay goes back, which disposes the entry.",
    ) {
      val (list, detail) = paneScenario()
      val (outer) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      removePane(detail)
      list.navigate(listOf(outer), "Tabs")
      val inner = list.join(NESTED_AUTO, "ListPane's Tabs entry composes its nested NavDisplay")
      list.navigate(listOf(inner), "Tab 2")
      list.navigate(listOf(outer), "List")
      inner.leave()
    }

  @Test
  fun `leaseholder pane's NavDisplay leaves while showing a nested NavDisplay`() =
    leaseScenario(
      "sagp-nested-nav-display-leaves-with-its-outer",
      "The detail pane is removed, so the list pane holds the lease as the only nav root. Its " +
        "NavDisplay navigates to an entry with a NavDisplay of its own, which navigates. Then " +
        "the list pane stops showing its NavDisplay, so both leave the composition in one " +
        "frame. On a device, Compose disposes the outer one's effect first.",
    ) {
      val (list, detail) = paneScenario()
      val (outer) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      removePane(detail)
      list.navigate(listOf(outer), "Tabs")
      val inner = list.join(NESTED_AUTO, "ListPane's Tabs entry composes its nested NavDisplay")
      list.navigate(listOf(inner), "Tab 2")
      leave("ListPane stops showing its NavDisplay", outer, inner)
    }

  @Test
  fun `leaseholder pane's sibling NavDisplays leave together`() =
    leaseScenario(
      "sagp-sibling-nav-displays-leave-together",
      "The detail pane is removed, so the list pane holds the lease as the only nav root. It " +
        "shows a second NavDisplay beside its first, which stays dormant. Then the list pane " +
        "stops showing both in one frame. On a device, Compose disposes the second one's effect " +
        "first, the reverse of the order they were composed in, so the gate never activates it.",
    ) {
      val (list, detail) = paneScenario()
      val (first) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      removePane(detail)
      val second = list.join(AUTO, "ListPane shows a second NavDisplay")
      leave("ListPane stops showing both NavDisplays", second, first)
    }

  @Test
  fun `pane host recreated with several effects in a pane`() =
    leaseScenario(
      "sagp-pane-host-recreated-with-several-effects",
      "The list pane's app calls SentryNavEffect beside its NavDisplay, and it shows a second " +
        "NavDisplay. Then the Activity is recreated, e.g., on a configuration change, which " +
        "restores both panes, the list pane with all three effects. The order in which Android " +
        "destroys the panes varies between runs.",
    ) {
      val (list, detail, home) = paneScenario()
      val (first) = list.composeWith("List", AUTO, navDisplaysSubcomposed = false)
      detail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
      // The app calls SentryNavEffect before its first NavDisplay.
      list.join(MANUAL, "ListPane's app starts calling SentryNavEffect", before = first)
      list.join(AUTO, "ListPane shows a second NavDisplay")

      home.pause()
      list.pause()
      detail.pause()
      home.stop()
      list.stop()
      detail.stop()
      home.destroy()

      val (recreatedList, recreatedDetail) = paneScenario()
      recreatedList.composeWith("List", MANUAL, AUTO, AUTO, navDisplaysSubcomposed = false)
      recreatedDetail.composeWith("Detail", AUTO, navDisplaysSubcomposed = false)
    }

  /** The list and detail panes of an Activity, [home]. */
  private data class Panes(
    val list: NavLeaseScenario.FragmentHandle,
    val detail: NavLeaseScenario.FragmentHandle,
    val home: NavLeaseScenario.ActivityHandle,
  )

  /** An Activity that shows two Fragment panes, both resumed, as the sample adds them at launch. */
  private fun NavLeaseScenario.paneScenario(): Panes {
    val home = activity(HomeActivity::class)
    home.create()
    home.start()
    home.resume()
    val list = home.fragment("ListPane")
    val detail = home.fragment("DetailPane")
    list.create()
    detail.create()
    list.start()
    detail.start()
    list.resume()
    detail.resume()
    return Panes(list, detail, home)
  }

  /** Removes [pane], as a `FragmentTransaction` does while its host stays resumed. */
  private fun removePane(pane: NavLeaseScenario.FragmentHandle) {
    pane.pause()
    pane.stop()
    pane.destroy()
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

package io.sentry.compose.navigation3.internal.lifecycle

import org.junit.Test

/**
 * Checks the nav lease decisions of whole scenarios against golden transcripts in
 * `src/test/resources/nav-lease-goldens`, so that a change to the lease policy shows up as a diff
 * of what it changes. See [leaseScenario] to update them.
 *
 * Scenarios compose content when a device does, as Compose composes a view once it's attached to a
 * window. Content an Activity shows at launch composes once the Activity, and its Fragments, have
 * resumed. A Fragment added to a running Activity composes as soon as its view is created, while
 * its view lifecycle is still CREATED. A Fragment handle stands for its view's lifecycle, so a
 * Fragment whose view is destroyed and created again, e.g., when it's replaced and popped back, is
 * a new handle.
 */
class NavLeaseGoldenTest {

  @Test
  fun `single activity`() =
    leaseScenario(
      "single-activity",
      "One Activity with a nav root launches, navigates, and goes to the background and back.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val root = home.compose("Home")
      root.navigate("Detail")
      home.pause()
      home.stop()
      home.start()
      home.resume()
    }

  @Test
  fun `activity over activity`() =
    leaseScenario(
      "activity-over-activity",
      "An Activity with a nav root opens over another, then the user goes back to the first.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      detail.compose("Detail")
      home.stop()

      detail.pause()
      home.start()
      home.resume()
      detail.stop()
      detail.destroy()
    }

  @Test
  fun `incoming activity leaves before the outgoing one stops`() =
    leaseScenario(
      "incoming-activity-leaves-before-outgoing-stops",
      "An incoming Activity takes the lease, then its effect leaves while the outgoing Activity " +
        "is still visible, which rolls the lease back.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      val detailRoot = detail.compose("Detail")
      detailRoot.leave()

      detail.pause()
      home.resume()
      detail.stop()
      detail.destroy()
    }

  @Test
  fun `activity without a nav root covers the leaseholder`() =
    leaseScenario(
      "activity-without-nav-root-covers-leaseholder",
      "An Activity without a nav root opens over the leaseholder, which withdraws the lease, then " +
        "closes, which lets the leaseholder retry a blocked nav transaction.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")

      home.pause()
      val settings = activity(SettingsActivity::class)
      settings.create()
      settings.start()
      settings.resume()
      home.stop()

      settings.pause()
      home.start()
      home.resume()
      settings.stop()
      settings.destroy()
    }

  @Test
  fun `translucent activity over the leaseholder`() =
    leaseScenario(
      "translucent-activity-over-leaseholder",
      "A translucent Activity with a nav root opens over the leaseholder, which pauses but never " +
        "stops, then closes.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      detail.compose("Detail")

      detail.pause()
      home.resume()
      detail.stop()
      detail.destroy()
    }

  @Test
  fun `activity recreated on a configuration change`() =
    leaseScenario(
      "activity-recreated",
      "The leaseholder's Activity is destroyed and recreated, e.g., on a configuration change.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")

      home.pause()
      home.stop()
      home.destroy()

      val recreated = activity(HomeActivity::class)
      recreated.create()
      recreated.start()
      recreated.resume()
      recreated.compose("Home")
    }

  @Test
  fun `view pager pages with nav roots`() =
    leaseScenario(
      "view-pager-pages-with-nav-roots",
      "ViewPager2 shows one page with a nav root and preloads the next, which has one too. The " +
        "user swipes to the next page and back.",
    ) {
      val pager = activity(PagerActivity::class)
      pager.create()
      pager.start()
      pager.resume()
      val first = pager.fragment("FirstPage")
      first.create()
      first.compose("First")
      first.start()
      first.resume()

      val second = pager.fragment("SecondPage")
      second.create()
      second.compose("Second")
      second.start()

      first.pause()
      second.resume()

      second.pause()
      first.resume()
    }

  @Test
  fun `view pager page without a nav root`() =
    leaseScenario(
      "view-pager-page-without-nav-root",
      "ViewPager2 shows a page with a nav root next to one without. The user swipes to the page " +
        "without and back.",
    ) {
      val pager = activity(PagerActivity::class)
      pager.create()
      pager.start()
      pager.resume()
      val first = pager.fragment("FirstPage")
      first.create()
      first.compose("First")
      first.start()
      first.resume()

      val second = pager.fragment("PlainPage")
      second.create()
      second.start()

      first.pause()
      second.resume()

      second.pause()
      first.resume()
    }

  @Test
  fun `fragment replaced by another`() =
    leaseScenario(
      "fragment-replaced",
      "A Fragment with a nav root replaces another in the same Activity, then is popped. The " +
        "replaced Fragment's view is destroyed, so popping back creates a new one.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val list = home.fragment("ListFragment")
      list.create()
      list.start()
      list.resume()
      list.compose("List")

      list.pause()
      list.stop()
      val detail = home.fragment("DetailFragment")
      detail.create()
      detail.compose("Detail")
      detail.start()
      detail.resume()
      list.destroy()

      detail.pause()
      detail.stop()
      val poppedList = home.fragment("ListFragment")
      poppedList.create()
      poppedList.compose("List")
      poppedList.start()
      poppedList.resume()
      detail.destroy()
    }

  @Test
  fun `dialog fragment with a nav root over a fragment`() =
    leaseScenario(
      "dialog-fragment-over-fragment",
      "A DialogFragment with a nav root shows over a Fragment that stays resumed, then is " +
        "dismissed.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val main = home.fragment("MainFragment")
      main.create()
      main.start()
      main.resume()
      main.compose("Main")

      val dialog = home.fragment("PickerDialog")
      dialog.create()
      dialog.start()
      dialog.resume()
      dialog.compose("Picker")

      dialog.pause()
      dialog.stop()
      dialog.destroy()
    }

  @Test
  fun `activity opens with a dialog fragment over a fragment`() =
    leaseScenario(
      "dialog-fragment-shown-at-launch",
      "An Activity opens showing a DialogFragment with a nav root over a Fragment with one. The " +
        "dialog's window composes first, then the Fragment underneath, and the user dismisses " +
        "the dialog.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val main = home.fragment("MainFragment")
      val dialog = home.fragment("PickerDialog")
      main.create()
      dialog.create()
      main.start()
      dialog.start()
      main.resume()
      dialog.resume()
      dialog.compose("Picker")
      main.compose("Main")

      dialog.pause()
      dialog.stop()
      dialog.destroy()
    }

  @Test
  fun `activity with two fragment nav roots goes to the background`() =
    leaseScenario(
      "two-fragment-roots-backgrounded",
      "An Activity shows two Fragments with nav roots side by side and goes to the background. " +
        "The Activity pauses before its Fragments.",
    ) {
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
      list.compose("List")
      detail.compose("Detail")

      home.pause()
      detail.pause()
      list.pause()
      home.stop()
      detail.stop()
      list.stop()

      home.start()
      list.start()
      detail.start()
      home.resume()
      list.resume()
      detail.resume()
    }

  @Test
  fun `the sdk provides no scope while an activity opens over the leaseholder`() =
    leaseScenario(
      "no-scope-while-activity-opens",
      "The SDK provides no scope (e.g., it's closed) while an Activity with a nav root opens over " +
        "the leaseholder, then provides one again before the user goes back.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")

      val detail = activity(DetailActivity::class)
      withoutScope {
        home.pause()
        detail.create()
        detail.start()
        detail.resume()
        detail.compose("Detail")
        home.stop()
      }

      detail.pause()
      home.start()
      home.resume()
      detail.stop()
      detail.destroy()
    }
}

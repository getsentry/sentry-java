package io.sentry.compose.navigation3.internal.lifecycle

import org.junit.Test

/**
 * Checks the nav lease decisions of whole scenarios against golden transcripts in
 * `src/test/resources/nav-lease-goldens`, so that a change to the lease policy shows up as a diff
 * of what it changes. See [leaseScenario] to update them.
 *
 * A composition's effects run once its view is attached to a window, so an effect attaches after
 * its Activity resumes, or after its Fragment's view is created.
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
      val root = home.navRoot()
      root.navigate("Home")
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
      val homeRoot = home.navRoot()
      homeRoot.navigate("Home")

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      val detailRoot = detail.navRoot()
      detailRoot.navigate("Detail")
      home.stop()

      detail.pause()
      home.start()
      home.resume()
      detail.stop()
      detail.destroy()
      detailRoot.leave()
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
      home.navRoot().navigate("Home")

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      val detailRoot = detail.navRoot()
      detailRoot.navigate("Detail")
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
      home.navRoot().navigate("Home")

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
      home.navRoot().navigate("Home")

      home.pause()
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      val detailRoot = detail.navRoot()
      detailRoot.navigate("Detail")

      detail.pause()
      home.resume()
      detail.stop()
      detail.destroy()
      detailRoot.leave()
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
      val oldRoot = home.navRoot()
      oldRoot.navigate("Home")

      home.pause()
      home.stop()
      home.destroy()
      oldRoot.leave()

      val recreated = activity(HomeActivity::class)
      recreated.create()
      recreated.start()
      recreated.resume()
      recreated.navRoot().navigate("Home")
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
      first.start()
      val firstRoot = first.navRoot()
      firstRoot.navigate("First")
      first.resume()

      val second = pager.fragment("SecondPage")
      second.create()
      second.start()
      second.navRoot().navigate("Second")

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
      first.start()
      first.navRoot().navigate("First")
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
      "A Fragment with a nav root replaces another in the same Activity, then is popped.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val list = home.fragment("ListFragment")
      list.create()
      list.start()
      val listRoot = list.navRoot()
      listRoot.navigate("List")
      list.resume()

      list.pause()
      list.stop()
      val detail = home.fragment("DetailFragment")
      detail.create()
      detail.start()
      val detailRoot = detail.navRoot()
      detailRoot.navigate("Detail")
      detail.resume()

      detail.pause()
      detail.stop()
      list.start()
      list.resume()
      detailRoot.leave()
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
      main.navRoot().navigate("Main")
      main.resume()

      val dialog = home.fragment("PickerDialog")
      dialog.create()
      dialog.start()
      dialog.resume()
      val dialogRoot = dialog.navRoot()
      dialogRoot.navigate("Picker")

      dialog.pause()
      dialog.stop()
      dialogRoot.leave()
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
      list.create()
      list.start()
      list.navRoot().navigate("List")
      list.resume()
      val detail = home.fragment("DetailPane")
      detail.create()
      detail.start()
      detail.navRoot().navigate("Detail")
      detail.resume()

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
      home.navRoot().navigate("Home")

      val detail = activity(DetailActivity::class)
      withoutScope {
        home.pause()
        detail.create()
        detail.start()
        detail.resume()
        detail.navRoot().navigate("Detail")
        home.stop()
      }

      detail.pause()
      home.start()
      home.resume()
      detail.stop()
      detail.destroy()
    }
}

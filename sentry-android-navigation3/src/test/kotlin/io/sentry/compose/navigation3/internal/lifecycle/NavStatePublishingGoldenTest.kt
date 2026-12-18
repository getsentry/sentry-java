package io.sentry.compose.navigation3.internal.lifecycle

import org.junit.Test

/**
 * Checks what the nav state publishing system decides in whole scenarios, i.e., the
 * [NavRootDecisionLog] lines they produce, against the transcripts in the golden files in
 * `src/test/resources/nav-state-publishing-golden-transcripts`, so that a change to the selection
 * or publishing policy shows up as a diff of the decisions it changes. See [publishingScenario] for
 * how to update the golden files, and this package's `TESTING.md` for how to read a transcript and
 * why a scenario's event order must be checked against a device.
 *
 * Scenarios compose content when a device does, as Compose composes a view once it's attached to a
 * window. Content an Activity shows at launch composes once the Activity, and its Fragments, have
 * resumed. A Fragment added to a running Activity composes as soon as its view is created, while
 * its view lifecycle is still CREATED. A Fragment handle stands for its view's lifecycle, so a
 * Fragment whose view is destroyed and created again, e.g., when it's replaced and popped back, is
 * a new handle.
 */
class NavStatePublishingGoldenTest {

  @Test
  fun `single activity`() =
    publishingScenario(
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
    publishingScenario(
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
    publishingScenario(
      "incoming-activity-leaves-before-outgoing-stops",
      "An incoming Activity's nav root is published, then its effect leaves while the outgoing " +
        "Activity is still visible. Nothing is published until that Activity resumes.",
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
  fun `activity without a nav root over another activity`() =
    publishingScenario(
      "activity-without-nav-root-over-activity",
      "An Activity without a nav root opens over one with a nav root, then closes, which lets the " +
        "nav root beneath retry a blocked nav transaction.",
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
  fun `translucent activity over another activity`() =
    publishingScenario(
      "translucent-activity-over-activity",
      "A translucent Activity with a nav root opens over another, which pauses but never " +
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
    publishingScenario(
      "activity-recreated",
      "An Activity with a nav root is destroyed and recreated, e.g., on a configuration change.",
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
    publishingScenario(
      "view-pager-pages-with-nav-roots",
      "ViewPager2 shows the first of three pages with nav roots and preloads the second. The " +
        "user swipes to the second page, which preloads the third, and back.",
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

      val third = pager.fragment("ThirdPage")
      third.create()
      third.compose("Third")
      third.start()
      first.pause()
      second.resume()

      second.pause()
      first.resume()
    }

  @Test
  fun `view pager page without a nav root`() =
    publishingScenario(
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
    publishingScenario(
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
    publishingScenario(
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

      val dialog = home.dialogFragment("PickerDialog")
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
    publishingScenario(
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
      val dialog = home.dialogFragment("PickerDialog")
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
    publishingScenario(
      "two-fragment-roots-backgrounded",
      "An Activity shows two Fragments with nav roots side by side and goes to the background. " +
        "The Activity pauses before its Fragments, which pause in the order they were added.",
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
      list.pause()
      detail.pause()
      home.stop()
      list.stop()
      detail.stop()

      home.start()
      list.start()
      detail.start()
      home.resume()
      list.resume()
      detail.resume()
    }

  @Test
  fun `the sdk provides no scope while an activity opens over another`() =
    publishingScenario(
      "no-scope-while-activity-opens",
      "The SDK provides no scope (e.g., it's closed) while an Activity with a nav root opens over " +
        "another, then provides one again before the user goes back.",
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

  @Test
  fun `activity with a nav root opens in the other pane of a split screen`() =
    publishingScenario(
      "activity-opens-in-other-pane",
      "An Activity with a nav root opens beside another in split screen. Android resumes the " +
        "first again before the new Activity's content composes. Then the first Activity " +
        "pauses, e.g., as Android recreates it in its new size. Recorded on API 37.",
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
      home.resume()
      detail.compose("Detail")

      home.pause()
    }

  @Test
  fun `activity without a nav root opens in the other pane of a split screen`() =
    publishingScenario(
      "activity-without-nav-root-opens-in-other-pane",
      "Two Activities with nav roots share a split screen, where both are resumed. An Activity " +
        "without a nav root opens over the one whose nav root isn't published, then closes. The " +
        "published one stays resumed and navigates meanwhile. Recorded on API 37.",
    ) {
      val detail = activity(DetailActivity::class)
      detail.create()
      detail.start()
      detail.resume()
      detail.compose("Detail")
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      val homeRoot = home.compose("Home")

      detail.pause()
      val settings = activity(SettingsActivity::class)
      settings.create()
      settings.start()
      settings.resume()
      detail.stop()
      homeRoot.navigate("List")

      settings.pause()
      detail.start()
      detail.resume()
      settings.stop()
      settings.destroy()
    }

  @Test
  fun `back to an activity without a nav root`() =
    publishingScenario(
      "back-to-activity-without-nav-root",
      "An Activity with a nav root opens over one without, then the user goes back. The " +
        "Activity beneath resumes, which unpublishes the nav root of the paused one.",
    ) {
      val settings = activity(SettingsActivity::class)
      settings.create()
      settings.start()
      settings.resume()

      settings.pause()
      val home = activity(HomeActivity::class)
      home.create()
      home.start()
      home.resume()
      home.compose("Home")
      settings.stop()

      home.pause()
      settings.start()
      settings.resume()
      home.stop()
      home.destroy()
    }

  @Test
  fun `the sdk provides a scope again as the outgoing activity stops`() =
    publishingScenario(
      "scope-returns-as-outgoing-activity-stops",
      "The user goes back from an Activity with a nav root to another while the SDK briefly " +
        "provides no scope, so the returning nav root isn't published when it resumes. The " +
        "scope is back when the outgoing Activity stops, which publishes the returning nav root.",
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
      withoutScope {
        home.start()
        home.resume()
      }
      detail.stop()
      detail.destroy()
    }

  @Test
  fun `a fragment's host activity is recreated`() =
    publishingScenario(
      "fragment-host-recreated",
      "The host Activity of a Fragment with a nav root is destroyed and recreated, e.g., on a " +
        "configuration change. The Activity is destroyed before its Fragment, so below API 29 " +
        "the publisher hears of it while the Fragment's nav root is still published.",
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

      home.pause()
      list.pause()
      home.stop()
      list.stop()
      home.destroy()

      val recreated = activity(HomeActivity::class)
      recreated.create()
      recreated.start()
      recreated.resume()
      val recreatedList = recreated.fragment("ListFragment")
      recreatedList.create()
      recreatedList.start()
      recreatedList.resume()
      recreatedList.compose("List")
    }

  @Test
  fun `an activity is recreated with a dialog fragment showing`() =
    publishingScenario(
      "dialog-fragment-restored-after-recreation",
      "A DialogFragment with a nav root, opened over a Fragment with one, is published when " +
        "their Activity is recreated, e.g., on a configuration change. Both are restored " +
        "together, the dialog's window composes first, and it stays published as the Fragment beneath composes.",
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
      val dialog = home.dialogFragment("PickerDialog")
      dialog.create()
      dialog.start()
      dialog.resume()
      dialog.compose("Picker")

      home.pause()
      main.pause()
      dialog.pause()
      home.stop()
      main.stop()
      dialog.stop()
      home.destroy()

      val recreated = activity(HomeActivity::class)
      recreated.create()
      recreated.start()
      recreated.resume()
      val restoredMain = recreated.fragment("MainFragment")
      val restoredDialog = recreated.dialogFragment("PickerDialog")
      restoredMain.create()
      restoredDialog.create()
      restoredMain.start()
      restoredDialog.start()
      restoredMain.resume()
      restoredDialog.resume()
      restoredDialog.compose("Picker")
      restoredMain.compose("Main")
    }

  @Test
  fun `an activity is recreated in a preserved window with a dialog fragment showing`() =
    publishingScenario(
      "dialog-fragment-restored-in-preserved-window",
      "An Activity with a DialogFragment over a Fragment, both with nav roots, is recreated as it " +
        "enters split screen. Android reuses the Activity's window, so the Fragment beneath " +
        "composes as soon as its view is created, before the Activity resumes. The dialog's new " +
        "window composes once the dialog has resumed. Recorded on API 37.",
    ) {
      val home = activity(HomeActivity::class)
      home.create()
      val main = home.fragment("MainFragment")
      main.create()
      main.compose("Main")
      val dialog = home.dialogFragment("PickerDialog")
      dialog.create()
      home.start()
      main.start()
      dialog.start()
      home.resume()
      main.resume()
      dialog.resume()
      dialog.compose("Picker")
    }

  @Test
  fun `predictive back between activities, cancelled and then committed`() =
    publishingScenario(
      "predictive-back-between-activities",
      "The user starts a back gesture from an Activity with a nav root to another, which " +
        "starts the Activity beneath without resuming it, cancels the gesture, which stops it " +
        "again, then goes back.",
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

      home.start()
      home.stop()

      home.start()
      detail.pause()
      home.resume()
      detail.stop()
      detail.destroy()
    }
}

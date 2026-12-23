package io.sentry.compose.navigation3.internal.lifecycle

/**
 * The end of the description of each scenario in which two Activities with nav effects are resumed
 * at once.
 */
private const val UNSUPPORTED_MULTI_RESUME_SETUP =
  "Multi-resume with a nav effect in each resumed Activity is an unsupported setup, so the " +
    "transcript records what the policy does there, not behavior that the SDK promises. Below " +
    "API 29, Android resumes one Activity at a time unless the device and the app opt in to " +
    "multi-resume, so a device below API 29 isn't expected to produce this event order. No " +
    "device below API 29 has been checked for it."

private val NOT_CHECKED_IN_MULTI_RESUME =
  DeviceCheck.NotChecked(
    "The device check script has no multi-resume flow, because multi-resume with a nav effect in " +
      "each resumed Activity is an unsupported setup. The steps follow a decision log recorded " +
      "on API 37.",
  )

private val NOT_CHECKED_WITHOUT_A_SCOPE =
  DeviceCheck.NotChecked(
    "The device check app can't withhold the scope without closing the SDK, which also stops " +
      "the decision log from reaching logcat. Apart from the scope, the scenario's steps are " +
      "those of activity-over-activity, which has a recorded device check.",
  )

// A single Activity

private val singleActivity =
  GoldenScenario(
    "single-activity",
    "One Activity with a nav effect launches, navigates, and goes to the background and back.",
    DeviceCheck.Recorded,
  ) {
    val home = activity(HomeActivity::class)
    home.create()
    home.start()
    home.resume()
    val effect = home.compose("Home")
    effect.navigate("Detail")
    home.pause()
    home.stop()
    home.start()
    home.resume()
  }

private val activityRecreated =
  GoldenScenario(
    "activity-recreated",
    "An Activity with a nav effect is destroyed and recreated, e.g., on a configuration change.",
    DeviceCheck.Recorded,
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

// An Activity over another Activity

private val activityOverActivity =
  GoldenScenario(
    "activity-over-activity",
    "An Activity with a nav effect opens over another, then the user goes back to the first.",
    DeviceCheck.Recorded,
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

private val translucentActivityOverActivity =
  GoldenScenario(
    "translucent-activity-over-activity",
    "A translucent Activity with a nav effect opens over another, which pauses but never " +
      "stops, then closes.",
    DeviceCheck.Recorded,
  ) {
    val home = activity(HomeActivity::class)
    home.create()
    home.start()
    home.resume()
    home.compose("Home")

    home.pause()
    val detail = activity(TranslucentDetailActivity::class)
    detail.create()
    detail.start()
    detail.resume()
    detail.compose("Detail")

    detail.pause()
    home.resume()
    detail.stop()
    detail.destroy()
  }

private val incomingActivityLeavesBeforeOutgoingStops =
  GoldenScenario(
    "incoming-activity-leaves-before-outgoing-stops",
    "A translucent Activity with a nav effect opens over another, which pauses but never stops. " +
      "The incoming Activity's nav effect is published, then leaves the composition. " +
      "Nothing is published until the outgoing Activity resumes.",
    DeviceCheck.Recorded,
  ) {
    val home = activity(HomeActivity::class)
    home.create()
    home.start()
    home.resume()
    home.compose("Home")

    home.pause()
    val detail = activity(TranslucentDetailActivity::class)
    detail.create()
    detail.start()
    detail.resume()
    val detailEffect = detail.compose("Detail")
    detailEffect.leave()

    detail.pause()
    home.resume()
    detail.stop()
    detail.destroy()
  }

private val predictiveBackBetweenActivities =
  GoldenScenario(
    "predictive-back-between-activities",
    "The user starts a back gesture from an Activity with a nav effect to another. The gesture " +
      "starts the Activity beneath without resuming it. The user cancels the gesture, which " +
      "stops the Activity beneath again, then goes back.",
    DeviceCheck.Recorded,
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

private val activityWithoutNavEffectOverActivity =
  GoldenScenario(
    "activity-without-nav-effect-over-activity",
    "An Activity without a nav effect opens over one with a nav effect, then closes, which lets the " +
      "nav effect beneath retry a blocked nav transaction.",
    DeviceCheck.Recorded,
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

private val backToActivityWithoutNavEffect =
  GoldenScenario(
    "back-to-activity-without-nav-effect",
    "An Activity with a nav effect opens over one without, then the user goes back. The " +
      "Activity beneath resumes, which unpublishes the nav effect of the paused one.",
    DeviceCheck.Recorded,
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

// Fragments

private val fragmentReplaced =
  GoldenScenario(
    "fragment-replaced",
    "A Fragment with a nav effect replaces another in the same Activity, then is popped. The " +
      "replaced Fragment's view is destroyed, so popping back creates a new one.",
    DeviceCheck.Recorded,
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

private val fragmentHostRecreated =
  GoldenScenario(
    "fragment-host-recreated",
    "The host Activity of a Fragment with a nav effect is destroyed and recreated, e.g., on a " +
      "configuration change. The Activity is destroyed before its Fragment, so below API 29 " +
      "the nav state pipeline hears of the Activity's destruction while the Fragment's nav " +
      "effect is still published.",
    DeviceCheck.Recorded,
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

private val viewPagerPagesWithNavEffects =
  GoldenScenario(
    "view-pager-pages-with-nav-effects",
    "ViewPager2 shows the first of three pages with nav effects and preloads the second. The " +
      "user swipes to the second page, which preloads the third, and back.",
    DeviceCheck.Recorded,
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

private val viewPagerPageWithoutNavEffect =
  GoldenScenario(
    "view-pager-page-without-nav-effect",
    "ViewPager2 shows a page with a nav effect next to one without. The user swipes to the page " +
      "without and back.",
    DeviceCheck.Recorded,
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

// DialogFragments

private val dialogFragmentOverFragment =
  GoldenScenario(
    "dialog-fragment-over-fragment",
    "A DialogFragment with a nav effect shows over a Fragment that stays resumed, then is " +
      "dismissed.",
    DeviceCheck.Recorded,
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

private val dialogFragmentShownAtLaunch =
  GoldenScenario(
    "dialog-fragment-shown-at-launch",
    "An Activity opens showing a DialogFragment with a nav effect over a Fragment with one. The " +
      "dialog's window composes first, then the Fragment beneath, and the user dismisses the " +
      "dialog.",
    DeviceCheck.Recorded,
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

private val dialogFragmentRestoredAfterRecreation =
  GoldenScenario(
    "dialog-fragment-restored-after-recreation",
    "A DialogFragment with a nav effect, opened over a Fragment with one, is published when " +
      "their Activity is recreated, e.g., on a configuration change. Both are restored " +
      "together, and the dialog's window composes first. The DialogFragment's nav effect stays " +
      "published as the Fragment beneath composes.",
    DeviceCheck.Recorded,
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

private val dialogFragmentRestoredInPreservedWindow =
  GoldenScenario(
    "dialog-fragment-restored-in-preserved-window",
    "An Activity with a DialogFragment over a Fragment, both with nav effects, is recreated when " +
      "the size of its window changes in split screen, e.g., as the Activity enters split " +
      "screen. Android reuses the Activity's window, so the Fragment beneath composes as soon " +
      "as its view is created, before the Activity resumes. The dialog's new window composes " +
      "once the dialog has resumed.",
    DeviceCheck.Recorded,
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
    val restoredMain = recreated.fragment("MainFragment")
    restoredMain.create()
    restoredMain.compose("Main")
    val restoredDialog = recreated.dialogFragment("PickerDialog")
    restoredDialog.create()
    recreated.start()
    restoredMain.start()
    restoredDialog.start()
    recreated.resume()
    restoredMain.resume()
    restoredDialog.resume()
    restoredDialog.compose("Picker")
  }

// Hidden Fragments

private val hiddenFragmentRestoredInPreservedWindow =
  GoldenScenario(
    "hidden-fragment-restored-in-preserved-window",
    "An Activity with a visible and a hidden Fragment, both with nav effects, is recreated in " +
      "a preserved window in split screen, e.g., as the Activity enters split screen. The hidden " +
      "Fragment never resumes, because the host app has capped its lifecycle at STARTED with " +
      "setMaxLifecycle(). Android reuses the Activity's window, so both Fragments compose " +
      "as soon as their views are created, before the Activity resumes, and the hidden one " +
      "composes last. The visible Fragment's nav effect is published again once it resumes.",
    DeviceCheck.Recorded,
  ) {
    val home = activity(HomeActivity::class)
    home.create()
    home.start()
    home.resume()
    val list = home.fragment("ListFragment")
    val hiddenDetail = home.fragment("DetailFragment")
    list.create()
    hiddenDetail.create()
    list.start()
    hiddenDetail.start()
    list.resume()
    list.compose("List")
    hiddenDetail.compose("Detail")

    home.pause()
    list.pause()
    home.stop()
    list.stop()
    hiddenDetail.stop()
    home.destroy()

    val recreated = activity(HomeActivity::class)
    recreated.create()
    val restoredList = recreated.fragment("ListFragment")
    restoredList.create()
    restoredList.compose("List")
    val restoredHiddenDetail = recreated.fragment("DetailFragment")
    restoredHiddenDetail.create()
    restoredHiddenDetail.compose("Detail")
    recreated.start()
    restoredList.start()
    restoredHiddenDetail.start()
    recreated.resume()
    restoredList.resume()
  }

// Without a scope

private val noScopeWhileActivityOpens =
  GoldenScenario(
    "no-scope-while-activity-opens",
    "The SDK provides no scope (e.g., it's closed) while an Activity with a nav effect opens over " +
      "another, then provides one again before the user goes back.",
    NOT_CHECKED_WITHOUT_A_SCOPE,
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

private val scopeReturnsAsOutgoingActivityStops =
  GoldenScenario(
    "scope-returns-as-outgoing-activity-stops",
    "The user goes back from an Activity with a nav effect to another while the SDK briefly " +
      "provides no scope, so the returning nav effect isn't published when it resumes. The " +
      "scope is back when the outgoing Activity stops, which publishes the returning nav effect.",
    NOT_CHECKED_WITHOUT_A_SCOPE,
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

// Unsupported setups

private val twoFragmentEffectsBackgrounded =
  GoldenScenario(
    "two-fragment-effects-backgrounded",
    "An Activity shows two Fragments with nav effects side by side, and goes to the background " +
      "and back. The Activity pauses before its Fragments, which pause in the order they were " +
      "added. " +
      "Two Fragments with nav effects that the user can interact with at once are an unsupported " +
      "setup, so the transcript records what the policy does there, not behavior that the SDK " +
      "promises.",
    DeviceCheck.NotChecked(
      "The device check app shows no two Fragments with nav effects side by side, because that " +
        "is an unsupported setup.",
    ),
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

private val activityOpensInOtherPane =
  GoldenScenario(
    "activity-opens-in-other-pane",
    "On API 29+, an Activity with a nav effect opens beside another in split screen. Android " +
      "resumes the first again, so that both are resumed (multi-resume), before the new " +
      "Activity's content composes. Then the first Activity pauses, e.g., as Android recreates " +
      "it in its new size. " +
      UNSUPPORTED_MULTI_RESUME_SETUP,
    NOT_CHECKED_IN_MULTI_RESUME,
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

private val activityWithoutNavEffectOpensInOtherPane =
  GoldenScenario(
    "activity-without-nav-effect-opens-in-other-pane",
    "On API 29+, two Activities with nav effects share a split screen, where both are resumed " +
      "(multi-resume). An Activity without a nav effect opens over the one whose nav effect isn't " +
      "published, then closes. The published one stays resumed and navigates meanwhile. " +
      UNSUPPORTED_MULTI_RESUME_SETUP,
    NOT_CHECKED_IN_MULTI_RESUME,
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
    val homeEffect = home.compose("Home")

    detail.pause()
    val settings = activity(SettingsActivity::class)
    settings.create()
    settings.start()
    settings.resume()
    detail.stop()
    homeEffect.navigate("List")

    settings.pause()
    detail.start()
    detail.resume()
    settings.stop()
    settings.destroy()
  }

/**
 * The scenarios whose transcripts [NavStatePublishingGoldenTest] checks against the golden files.
 *
 * Scenarios compose content when a device does, as Compose composes a view once it's attached to a
 * window. Content an Activity shows at launch composes once the Activity, and its Fragments, have
 * resumed. A Fragment added to a running Activity composes as soon as its view is created, while
 * its view lifecycle is still CREATED. A Fragment handle stands for its view's lifecycle, so a
 * Fragment whose view is destroyed and created again, e.g., when it's replaced and popped back, is
 * a new handle.
 */
internal val goldenScenarios: List<GoldenScenario> =
  listOf(
    singleActivity,
    activityRecreated,
    activityOverActivity,
    translucentActivityOverActivity,
    incomingActivityLeavesBeforeOutgoingStops,
    predictiveBackBetweenActivities,
    activityWithoutNavEffectOverActivity,
    backToActivityWithoutNavEffect,
    fragmentReplaced,
    fragmentHostRecreated,
    viewPagerPagesWithNavEffects,
    viewPagerPageWithoutNavEffect,
    dialogFragmentOverFragment,
    dialogFragmentShownAtLaunch,
    dialogFragmentRestoredAfterRecreation,
    dialogFragmentRestoredInPreservedWindow,
    hiddenFragmentRestoredInPreservedWindow,
    noScopeWhileActivityOpens,
    scopeReturnsAsOutgoingActivityStops,
    twoFragmentEffectsBackgrounded,
    activityOpensInOtherPane,
    activityWithoutNavEffectOpensInOtherPane,
  ) + severalNavEffectsScenarios

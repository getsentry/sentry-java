package io.sentry.compose.navigation3.internal.lifecycle

import io.sentry.compose.navigation3.internal.NavEffectKind.AUTO
import io.sentry.compose.navigation3.internal.NavEffectKind.MANUAL
import kotlin.reflect.KClass

// Scenarios in which an Activity or Fragment has several nav effects, or has one that the Sentry
// Android Gradle Plugin (SAGP) added to a NavDisplay.
//
// A manual nav effect that the app calls for a NavDisplay's back stack sees the same navigation as
// the NavDisplay's auto nav effect, so the scenarios navigate both.
//
// A NavDisplay in an entry of another one gets no auto nav effect, so no scenario has one.
// SentryNavAutoInstrumentationTest covers nesting.

private const val UNSUPPORTED_PANES =
  "Two Fragments with nav effects that the user can interact with at once are an unsupported " +
    "setup, so the transcript records what the policy does there, not behavior that the SDK " +
    "promises."

private val autoEffectAlone =
  GoldenScenario(
    "sagp-auto-effect-alone",
    "One Activity whose only nav effect is auto launches, navigates, and goes to the background " +
      "and back.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val effects = home.composeWith("Home", AUTO)
    home.navigate(effects, "Detail")
    home.pause()
    home.stop()
    home.start()
    home.resume()
  }

private val manualThenAuto =
  GoldenScenario(
    "sagp-manual-then-auto",
    "One Activity calls SentryNavEffect before its auto-instrumented NavDisplay, for the same " +
      "back stack, then navigates. Only the manual nav effect records.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val effects = home.composeWith("Home", MANUAL, AUTO)
    home.navigate(effects, "Detail")
  }

private val autoThenManual =
  GoldenScenario(
    "sagp-auto-then-manual",
    "One Activity calls SentryNavEffect after its auto-instrumented NavDisplay, for the same " +
      "back stack, then navigates. The manual nav effect takes over in the frame in which both " +
      "compose, and the pipeline sees one nav effect throughout.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val effects = home.composeWith("Home", AUTO, MANUAL)
    home.navigate(effects, "Detail")
  }

private val manualLeaves =
  GoldenScenario(
    "sagp-manual-leaves",
    "One Activity calls SentryNavEffect before its auto-instrumented NavDisplay, then stops " +
      "calling it, e.g., behind a condition, and navigates. The auto nav effect takes over " +
      "without a change to what's published.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val (manual, auto) = home.composeWith("Home", MANUAL, AUTO)
    home.navigate(listOf(manual, auto), "Detail")
    home.leave(manual)
    home.navigate(listOf(auto), "Settings")
  }

private val manualJoinsAndLeaves =
  GoldenScenario(
    "sagp-manual-effect-joins-and-leaves",
    "One Activity with an auto-instrumented NavDisplay starts calling SentryNavEffect for the " +
      "NavDisplay's back stack, navigates, stops calling it, and navigates again.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val (auto) = home.composeWith("Home", AUTO)
    val manual = home.join(MANUAL, "Home")
    home.navigate(listOf(auto, manual), "Detail")
    home.leave(manual)
    home.navigate(listOf(auto), "Settings")
  }

private val firstNavDisplayLeaves =
  GoldenScenario(
    "sagp-first-nav-display-leaves",
    "One Activity shows a second auto-instrumented NavDisplay beside its first. The second " +
      "takes over and navigates. Then the first leaves, which changes nothing, and the second " +
      "navigates again.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val (first) = home.composeWith("List", AUTO)
    val second = home.join(AUTO, "Detail")
    home.navigate(listOf(second), "Item")
    home.leave(first)
    home.navigate(listOf(second), "Item 2")
  }

private val siblingNavDisplaysLeaveTogether =
  GoldenScenario(
    "sagp-sibling-nav-displays-leave-together",
    "One Activity shows two auto-instrumented NavDisplays side by side, then stops showing both " +
      "in one frame. Compose disposes the second one's nav effect first, the reverse of the " +
      "order they were composed in, so the first one takes over just before it leaves too.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val (first, second) = home.composeWith("List", AUTO, AUTO)
    home.leave(second, first)
  }

private val manualJoinsUnpublishedPane =
  GoldenScenario(
    "sagp-manual-effect-in-pane-beside-published-pane",
    "Two Fragment panes are resumed side by side, each with an auto-instrumented NavDisplay. The " +
      "detail pane composes last and is published. The list pane starts calling " +
      "SentryNavEffect, navigates, stops calling it, and navigates again. The detail pane stays " +
      "published throughout. " +
      UNSUPPORTED_PANES,
    DeviceCheck.Recorded,
  ) {
    val (_, list, detail) = launchPanes()
    val (auto) = list.composeWith("List", AUTO)
    detail.composeWith("Detail", AUTO)
    val manual = list.join(MANUAL, "List")
    list.navigate(listOf(auto, manual), "Item")
    list.leave(manual)
    list.navigate(listOf(auto), "Item 2")
  }

private val siblingOutlivesFirstInUnpublishedPane =
  GoldenScenario(
    "sagp-sibling-nav-display-in-pane-beside-published-pane",
    "Two Fragment panes are resumed side by side, each with an auto-instrumented NavDisplay. The " +
      "detail pane composes last and is published. The list pane shows a second NavDisplay, " +
      "which takes over in that pane and navigates. Then the list pane stops showing its first, " +
      "and the second navigates again. The detail pane stays published throughout. " +
      UNSUPPORTED_PANES,
    DeviceCheck.Recorded,
  ) {
    val (_, list, detail) = launchPanes()
    val (first) = list.composeWith("List", AUTO)
    detail.composeWith("Detail", AUTO)
    val second = list.join(AUTO, "Item")
    list.navigate(listOf(second), "Item 2")
    list.leave(first)
    list.navigate(listOf(second), "Item 3")
  }

private val paneHostRecreated =
  GoldenScenario(
    "sagp-pane-host-recreated-with-several-effects",
    "The list pane of two Fragment panes has a manual and two auto nav effects. The Activity is " +
      "recreated, e.g., on a configuration change, which restores both panes with the same nav " +
      "effects. " +
      UNSUPPORTED_PANES,
    DeviceCheck.Recorded,
  ) {
    val (home, list, detail) = launchPanes()
    list.composeWith("List", MANUAL, AUTO, AUTO)
    detail.composeWith("Detail", AUTO)

    home.pause()
    list.pause()
    detail.pause()
    home.stop()
    list.stop()
    detail.stop()
    home.destroy()

    val (_, recreatedList, recreatedDetail) = launchPanes()
    recreatedList.composeWith("List", MANUAL, AUTO, AUTO)
    recreatedDetail.composeWith("Detail", AUTO)
  }

private val autoActivityOverManualActivity =
  GoldenScenario(
    "sagp-auto-activity-over-manual-activity",
    "An Activity with an auto-instrumented NavDisplay opens over one that calls SentryNavEffect, " +
      "then the user goes back.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    home.composeWith("Home", MANUAL)

    home.pause()
    val detail = launch(DetailActivity::class)
    detail.composeWith("Detail", AUTO)
    home.stop()

    detail.pause()
    home.start()
    home.resume()
    detail.stop()
    detail.destroy()
  }

private val manualInNav2Destination =
  GoldenScenario(
    "sagp-manual-effect-in-nav2-destination",
    "A Navigation 2 destination calls SentryNavEffect before its auto-instrumented NavDisplay, " +
      "navigates, stops calling it, and navigates again. Both nav effects belong to the Activity " +
      "that hosts the destination, so the auto one takes over from the manual one.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val destination = home.nav2Destination("ShopDestination")
    destination.create()
    val (manual, auto) = destination.composeWith("Shop", MANUAL, AUTO)
    destination.start()
    destination.resume()
    destination.navigate(listOf(manual, auto), "Cart")
    destination.leave(manual)
    destination.navigate(listOf(auto), "Checkout")
  }

private val manualNav2DestinationOpens =
  GoldenScenario(
    "sagp-nav2-destination-with-manual-effect-opens",
    "A Navigation 2 destination opens over another, then the user goes back. Each calls " +
      "SentryNavEffect before its auto-instrumented NavDisplay. All of the nav effects belong to " +
      "the Activity, so the newest manual one takes over as the transition starts.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val shop = home.nav2Destination("ShopDestination")
    shop.create()
    val (shopManual, shopAuto) = shop.composeWith("Shop", MANUAL, AUTO)
    shop.start()
    shop.resume()

    shop.pause()
    shop.stop()
    val cart = home.nav2Destination("CartDestination")
    cart.create()
    cart.start()
    val (cartManual, cartAuto) = cart.composeWith("Cart", MANUAL, AUTO)
    shop.leave(shopAuto, shopManual)
    cart.resume()

    cart.pause()
    cart.stop()
    shop.start()
    shop.composeWith("Shop", MANUAL, AUTO)
    cart.leave(cartAuto, cartManual)
    shop.resume()
    cart.destroy()
  }

private val autoNav2DestinationOpens =
  GoldenScenario(
    "sagp-nav2-destination-opens",
    "A Navigation 2 destination opens over another, then the user goes back. Each has an " +
      "auto-instrumented NavDisplay and no SentryNavEffect. Both auto nav effects belong to the " +
      "Activity, so the newest one takes over as the transition starts.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val shop = home.nav2Destination("ShopDestination")
    shop.create()
    val (shopAuto) = shop.composeWith("Shop", AUTO)
    shop.start()
    shop.resume()

    shop.pause()
    shop.stop()
    val cart = home.nav2Destination("CartDestination")
    cart.create()
    cart.start()
    val (cartAuto) = cart.composeWith("Cart", AUTO)
    shop.leave(shopAuto)
    cart.resume()

    cart.pause()
    cart.stop()
    shop.start()
    shop.composeWith("Shop", AUTO)
    cart.leave(cartAuto)
    shop.resume()
    cart.destroy()
  }

private val nav2BackGesture =
  GoldenScenario(
    "sagp-nav2-back-gesture",
    "The user starts a back gesture from a Navigation 2 destination to another, cancels it, then " +
      "goes back with a second gesture. Each destination calls SentryNavEffect before its " +
      "auto-instrumented NavDisplay. Each gesture composes the destination beneath, whose manual " +
      "nav effect takes over. Cancelling the first gesture hands back to the current " +
      "destination's.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val shop = home.nav2Destination("ShopDestination")
    shop.create()
    val (shopManual, shopAuto) = shop.composeWith("Shop", MANUAL, AUTO)
    shop.start()
    shop.resume()

    shop.pause()
    shop.stop()
    val cart = home.nav2Destination("CartDestination")
    cart.create()
    cart.start()
    val (cartManual, cartAuto) = cart.composeWith("Cart", MANUAL, AUTO)
    shop.leave(shopAuto, shopManual)
    cart.resume()

    cart.pause()
    shop.start()
    val (previewManual, previewAuto) = shop.composeWith("Shop", MANUAL, AUTO)
    shop.leave(previewAuto, previewManual)
    shop.stop()
    cart.resume()

    cart.pause()
    shop.start()
    shop.composeWith("Shop", MANUAL, AUTO)
    cart.leave(cartAuto, cartManual)
    shop.resume()
    cart.destroy()
  }

private val crossfadeBetweenNavEffects =
  GoldenScenario(
    "crossfade-between-nav-effects",
    "An Activity fades from a login screen to a home screen, e.g., with Crossfade. Each calls " +
      "SentryNavEffect. The home screen's nav effect takes over as it composes, not when the " +
      "login screen's leaves at the end of the animation. Then the home screen navigates.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val (loginEffect) = home.composeWith("Login", MANUAL)
    val homeEffect = home.join(MANUAL, "Home")
    home.leave(loginEffect)
    home.navigate(listOf(homeEffect), "Detail")
  }

private val composeDialogOverActivity =
  GoldenScenario(
    "compose-dialog-over-activity",
    "An Activity with a nav effect shows a Compose Dialog with one, which navigates, then closes. " +
      "Both nav effects have the Activity's lifecycle, but each records.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    home.compose("Home")
    val dialog = home.showComposeDialog("Picker")
    dialog.navigate("Picked")
    dialog.leave()
  }

private val composeDialogRestoredAfterRecreation =
  GoldenScenario(
    "compose-dialog-restored-after-recreation",
    "An Activity with a nav effect shows a Compose Dialog with one, and is recreated, e.g., on a " +
      "configuration change, which shows the Dialog again. The Dialog's nav effect leaves first, " +
      "so the one beneath is published just before it leaves too.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    home.compose("Home")
    home.showComposeDialog("Picker")

    home.pause()
    home.stop()
    home.destroy()

    val recreated = launch(HomeActivity::class)
    recreated.compose("Home")
    recreated.showComposeDialog("Picker")
  }

private val navDisplayInComposeDialog =
  GoldenScenario(
    "sagp-nav-display-in-compose-dialog",
    "An Activity with an auto-instrumented NavDisplay shows a Compose Dialog with another one, " +
      "which navigates. Then the Dialog closes, and the first navigates. Both nav " +
      "effects have the Activity as their owner, but each records. The first one's nav state is " +
      "staged while the Dialog is shown, and published again once it closes.",
    DeviceCheck.Recorded,
  ) {
    val home = launch(HomeActivity::class)
    val (first) = home.composeWith("Home", AUTO)
    val dialog = home.showComposeDialog("Picker", AUTO)
    dialog.navigate("Picked")
    dialog.leave()
    home.navigate(listOf(first), "Detail")
  }

internal val severalNavEffectsScenarios: List<GoldenScenario> =
  listOf(
    autoEffectAlone,
    manualThenAuto,
    autoThenManual,
    manualLeaves,
    manualJoinsAndLeaves,
    firstNavDisplayLeaves,
    siblingNavDisplaysLeaveTogether,
    manualJoinsUnpublishedPane,
    siblingOutlivesFirstInUnpublishedPane,
    paneHostRecreated,
    autoActivityOverManualActivity,
    manualInNav2Destination,
    manualNav2DestinationOpens,
    autoNav2DestinationOpens,
    nav2BackGesture,
    crossfadeBetweenNavEffects,
    composeDialogOverActivity,
    composeDialogRestoredAfterRecreation,
    navDisplayInComposeDialog,
  )

/** An Activity of [type] that has been created, started, and resumed. */
private fun NavStatePublishingScenario.launch(
  type: KClass<out ScenarioActivity>,
): NavStatePublishingScenario.ActivityHandle =
  activity(type).apply {
    create()
    start()
    resume()
  }

/** An Activity, [home], and the two Fragments that it shows side by side. */
private data class Panes(
  val home: NavStatePublishingScenario.ActivityHandle,
  val list: NavStatePublishingScenario.FragmentHandle,
  val detail: NavStatePublishingScenario.FragmentHandle,
)

/** Launches an Activity whose two panes have been created, started, and resumed with it. */
private fun NavStatePublishingScenario.launchPanes(): Panes {
  val home = launch(HomeActivity::class)
  val list = home.fragment("ListPane")
  val detail = home.fragment("DetailPane")
  list.create()
  detail.create()
  list.start()
  detail.start()
  list.resume()
  detail.resume()
  return Panes(home, list, detail)
}
